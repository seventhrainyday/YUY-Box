package com.yuybox.core.config

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrayDetourReachabilityTest {
    private val relay = EngineFixtures.profile("relay", Protocols.SOCKS, server = "relay.example.com")
    private val good = EngineFixtures.profile("good", Protocols.SOCKS, groupId = "pool", detour = relay.id)
    private val wg = EngineFixtures.profile(
        "wg", Protocols.WIREGUARD, server = "198.51.100.10", detour = relay.id,
        fields = mapOf(
            FieldKeys.PRIVATE_KEY to "private-key-placeholder",
            FieldKeys.PEER_PUBLIC_KEY to "peer-key-placeholder",
            FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32",
        ),
    )
    private val broken = EngineFixtures.profile("broken", Protocols.SOCKS, server = "broken.example.com", groupId = "pool", detour = wg.id)
    private val rule = EngineFixtures.rule("app", RuleType.UID, "10123")

    private fun assertPreflight(req: ConfigRequest, accepted: Boolean) {
        val editor = EngineCapabilities.rulePreflight(
            KernelEngine.XRAY, req.rules.single(), req.profiles, req.groups,
            req.settings.copy(selectedProfileId = req.selectedProfileId), platform = req.platform,
        )
        for (issues in listOf(editor, EngineCapabilities.validate(req, KernelEngine.XRAY))) {
            assertEquals(issues.toString(), accepted, EngineCapabilities.errorsOf(issues).isEmpty())
        }
    }

    @Test
    fun candidateDetoursAreFilteredBeforeSelectingOrProbingGroupMembers() {
        for (type in listOf(GroupType.SELECTOR, GroupType.URL_TEST)) {
            val pool = ProxyGroup("pool", "pool", type = type, defaultMemberId = good.id)
            // The second invalid detour fails only at Xray field validation, after the shared preflight.
            val invalid = relay.copy(id = "invalid", server = "invalid.example.com", port = 0)
            val other = broken.copy(id = "other", detourProfileId = invalid.id)
            val req = EngineFixtures.request(listOf(broken, wg, other, invalid, good, relay), listOf(pool), listOf(rule), pool.id)
            assertPreflight(req, true)
            val result = EngineConfigs.generate(req, KernelEngine.XRAY)
            assertTrue("$type: $result", result is EngineConfigResult.Success)
            result as EngineConfigResult.Success
            assertEquals(setOf(good.id, relay.id), result.profileTags.keys)
            for (index in 0..3) {
                assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[$index]" })
            }
            assertFalse("broken.example.com" in result.content || "invalid.example.com" in result.content)
            val json = Json.parseToJsonElement(result.content).jsonObject
            val outs = json.getValue("outbounds").jsonArray.map { it.jsonObject }.associateBy { it.getValue("tag").jsonPrimitive.content }
            val tag = result.profileTags.getValue(good.id)
            val dialer = outs.getValue(tag).getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject
                .getValue("dialerProxy").jsonPrimitive.content
            assertEquals(result.profileTags.getValue(relay.id), dialer)
            assertTrue(dialer in outs)
            if (type == GroupType.SELECTOR) {
                assertEquals(tag, result.finalTag)
            } else {
                val probes = json.getValue("observatory").jsonObject.getValue("subjectSelector").jsonArray
                assertEquals(listOf(tag), probes.map { it.jsonPrimitive.content })
            }
        }
    }

    @Test
    fun explicitSelectionsAndRulesCannotFallBackToAnotherMember() {
        val pool = ProxyGroup("pool", "pool", type = GroupType.URL_TEST)
        val req = EngineFixtures.request(listOf(broken, wg, good, relay), listOf(pool), listOf(rule), pool.id)
        val target = rule.copy(outbound = OutboundRefs.profile(broken.id))
        for (invalid in listOf(
            req.copy(selectedProfileId = broken.id),
            req.copy(rules = listOf(target)),
            req.copy(profiles = req.profiles - good),
        )) {
            assertPreflight(invalid, false)
            assertTrue(EngineConfigs.generate(invalid, KernelEngine.XRAY) is EngineConfigResult.Failure)
        }
    }

    @Test
    fun tagCollisionsMatterOnlyWhenBothOutboundsAreEmitted() {
        val unused = relay.copy(id = "re-lay")
        val req = EngineFixtures.request(listOf(relay, unused), selected = relay.id)
        assertTrue(EngineConfigs.generate(req, KernelEngine.XRAY) is EngineConfigResult.Success)
        val active = req.copy(rules = listOf(rule.copy(outbound = OutboundRefs.profile(unused.id))))
        val result = EngineConfigs.generate(active, KernelEngine.XRAY)
        assertTrue(result is EngineConfigResult.Failure && result.errors.any { it.code == "DUPLICATE_TAG" })
    }

    @Test
    fun selectedMemberOwnsItsTagRegardlessOfInputOrder() {
        val chosen = good.copy(detourProfileId = null, server = "chosen.example.com")
        val other = chosen.copy(id = "go-od", server = "other.example.com")
        for (type in listOf(GroupType.SELECTOR, GroupType.URL_TEST)) {
            val pool = ProxyGroup("pool", "pool", type, defaultMemberId = other.id)
            for (profiles in listOf(listOf(chosen, other), listOf(other, chosen))) {
                val req = EngineFixtures.request(profiles, listOf(pool), selected = chosen.id)
                val result = EngineConfigs.generate(req, KernelEngine.XRAY)
                assertTrue("$type: $result", result is EngineConfigResult.Success)
                result as EngineConfigResult.Success
                assertEquals(setOf(chosen.id), result.profileTags.keys)
                assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[${profiles.indexOf(other)}]" })
                assertFalse(other.server in result.content)
                val tag = result.profileTags.getValue(chosen.id)
                if (type == GroupType.SELECTOR) {
                    assertEquals(tag, result.finalTag)
                } else {
                    val json = Json.parseToJsonElement(result.content).jsonObject
                    val balancer = json.getValue("routing").jsonObject.getValue("balancers").jsonArray.single().jsonObject
                    assertEquals(result.finalTag, balancer.getValue("tag").jsonPrimitive.content)
                    assertEquals(tag, balancer.getValue("fallbackTag").jsonPrimitive.content)
                    assertEquals(tag, balancer.getValue("selector").jsonArray.single().jsonPrimitive.content)
                    assertEquals(tag, json.getValue("observatory").jsonObject.getValue("subjectSelector").jsonArray.single().jsonPrimitive.content)
                }
            }
        }
    }

    @Test
    fun memberWithConflictingDetourIsRemovedInsteadOfSharingAnotherNodesDialer() {
        val duplicate = relay.copy(id = "re-lay", server = "other.example.com")
        val mid = relay.copy(id = "mid", server = "mid.example.com", detourProfileId = duplicate.id)
        val candidate = broken.copy(detourProfileId = mid.id)
        val profiles = listOf(duplicate, mid, candidate, good, relay)
        val pinned = rule.copy(outbound = OutboundRefs.profile(relay.id))
        for (type in listOf(GroupType.SELECTOR, GroupType.URL_TEST)) {
            val pool = ProxyGroup("pool", "pool", type, defaultMemberId = candidate.id)
            val req = EngineFixtures.request(profiles, listOf(pool), listOf(pinned), pool.id)
            val result = EngineConfigs.generate(req, KernelEngine.XRAY)
            assertTrue("$type: $result", result is EngineConfigResult.Success)
            result as EngineConfigResult.Success
            assertEquals(setOf(good.id, relay.id), result.profileTags.keys)
            for (index in 0..2) {
                assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[$index]" })
                assertFalse(profiles[index].server in result.content)
            }
            val selected = EngineConfigs.generate(req.copy(selectedProfileId = candidate.id), KernelEngine.XRAY)
            assertTrue(selected is EngineConfigResult.Failure && selected.errors.any { it.code == "DUPLICATE_TAG" })
            val empty = EngineConfigs.generate(req.copy(profiles = profiles - good), KernelEngine.XRAY)
            assertTrue(empty is EngineConfigResult.Failure && empty.errors.any { it.code == "EMPTY_GROUP" })
        }
    }

    @Test
    fun explicitMemberCannotBeReplacedByThePoolWhenItsIdOrTypeIsInvalid() {
        val pool = ProxyGroup("pool", "pool", GroupType.URL_TEST)
        val reserved = good.copy(id = "builtin", type = Protocols.DIRECT, detourProfileId = null)
        val req = EngineFixtures.request(listOf(reserved, good, relay), listOf(pool), selected = pool.id)
        val result = EngineConfigs.generate(req, KernelEngine.XRAY)
        assertTrue(result is EngineConfigResult.Success && result.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[0]" })
        assertTrue(EngineConfigs.generate(req.copy(selectedProfileId = reserved.id), KernelEngine.XRAY) is EngineConfigResult.Failure)
        val repeated = req.copy(profiles = listOf(good, relay, relay.copy(server = "other.example.com")), selectedProfileId = good.id)
        val failure = EngineConfigs.generate(repeated, KernelEngine.XRAY)
        assertTrue(failure is EngineConfigResult.Failure && failure.errors.any { it.code.endsWith("DUPLICATE_TAG") })
    }

    @Test
    fun wireGuardDisclosureFollowsTheSelectorAfterFieldValidation() {
        val preferred = good.copy(detourProfileId = null)
        val tunnel = wg.copy(groupId = "pool", detourProfileId = null)
        for ((invalid, valid) in listOf(preferred to tunnel, tunnel to preferred)) {
            val pool = ProxyGroup("pool", "pool", GroupType.SELECTOR, defaultMemberId = invalid.id)
            val req = EngineFixtures.request(listOf(invalid.copy(port = 0), valid), listOf(pool), listOf(rule), pool.id)
            val result = EngineConfigs.generate(req, KernelEngine.XRAY)
            assertTrue("$result", result is EngineConfigResult.Success)
            result as EngineConfigResult.Success
            assertEquals(result.profileTags.getValue(valid.id), result.finalTag)
            assertEquals(if (valid == tunnel) 1 else 0, result.warnings.count { it.code == "APP_ROUTE_WIREGUARD_IP" })
        }
    }
}
