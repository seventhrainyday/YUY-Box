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
}
