package com.yuybox.core.config

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DormantChainTest {
    private val socks = EngineFixtures.profile("socks", Protocols.SOCKS)
    private val chain = ProxyGroup("chain", "Chain", GroupType.CHAIN, members = listOf(socks.id, "missing"))
    private val rule = EngineFixtures.rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.group(chain.id))

    private fun success(request: ConfigRequest, engine: KernelEngine): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, engine)
        if (result is EngineConfigResult.Failure) throw AssertionError("$engine ${request.settings.routeMode}: ${result.errors}")
        return result as EngineConfigResult.Success
    }

    private fun assertSkipped(request: ConfigRequest, engine: KernelEngine): EngineConfigResult.Success {
        val issues = EngineCapabilities.validate(request, engine)
        assertTrue("$engine: $issues", EngineCapabilities.errorsOf(issues).isEmpty())
        val result = success(request, engine)
        for (messages in listOf(issues, result.warnings)) {
            assertTrue("$engine: $messages", messages.any { it.code == "CHAIN_SKIPPED" && it.path.startsWith("groups[0]") })
        }
        assertFalse(chain.id in result.groupTags)
        assertFalse(chain.id in result.chainHopTags)
        assertFalse(chain.id in result.chainHopProfiles)
        assertTrue(ChainTags.hopTags(chain.id, 2).none { it in result.content })
        return result
    }

    private fun assertRejected(request: ConfigRequest, engine: KernelEngine, path: String) {
        val issues = EngineCapabilities.errorsOf(EngineCapabilities.validate(request, engine))
        assertTrue("$engine: $issues", issues.any { it.path == path })
        val result = EngineConfigs.generate(request, engine)
        assertTrue("$engine accepted a broken chain", result is EngineConfigResult.Failure)
        result as EngineConfigResult.Failure
        assertTrue("$engine: ${result.errors}", result.errors.any { it.path == path })
    }

    @Test
    fun sameIdDormantChainCannotChangeTheSelectedNodeEngine() {
        val selected = socks.copy(id = chain.id, engineOverride = KernelEngine.MIHOMO)
        val last = socks.copy(engineOverride = KernelEngine.XRAY)
        val dormant = chain.copy(members = listOf("missing", last.id))
        val request = EngineFixtures.request(listOf(selected, last), listOf(dormant), selected = selected.id)
        assertEquals(KernelEngine.MIHOMO, EngineSelection.resolve(request))
        val result = assertSkipped(request, KernelEngine.MIHOMO)
        assertEquals(result.profileTags.getValue(selected.id), result.finalTag)
        assertRejected(request.copy(rules = listOf(rule)), KernelEngine.MIHOMO, "rules[0].outbound")
    }

    @Test
    fun ignoredSelectionsAndRulesDoNotRequireBrokenProxySettings() {
        val auto = ProxyGroup("auto", "Auto", GroupType.URL_TEST, testIntervalSeconds = 0)
        val bad = socks.copy(id = "bad", groupId = auto.id, detourProfileId = "missing")
        val badRule = rule.copy(outbound = OutboundRefs.group(auto.id))
        val global = EngineFixtures.request(listOf(socks, bad), listOf(auto), listOf(badRule), socks.id,
            settings = EngineFixtures.baseSettings(RouteMode.GLOBAL))
        val direct = global.copy(settings = EngineFixtures.baseSettings(RouteMode.DIRECT))
        for (engine in KernelEngine.entries) {
            for (request in listOf(global, direct.copy(selectedProfileId = bad.id), direct.copy(selectedProfileId = auto.id))) {
                val result = success(request, engine)
                assertFalse(auto.id in result.groupTags || bad.id in result.profileTags)
                assertTrue(result.warnings.any { it.code == "GROUP_PARAM_INVALID" })
            }
            assertTrue(EngineConfigs.generate(global.copy(selectedProfileId = auto.id), engine) is EngineConfigResult.Failure)
        }
    }

    @Test
    fun missingHopBlocksSelectionAndActiveRulesOnly() {
        val request = EngineFixtures.request(listOf(socks), groups = listOf(chain))
        val referenced = request.copy(rules = listOf(rule))
        val global = referenced.copy(settings = EngineFixtures.baseSettings(RouteMode.GLOBAL))
        for (engine in KernelEngine.entries) {
            for (dormant in listOf(request, request.copy(rules = listOf(rule.copy(enabled = false))), global)) {
                val result = assertSkipped(dormant, engine)
                assertEquals(result.profileTags.getValue(socks.id), result.finalTag)
            }
            assertRejected(referenced, engine, "rules[0].outbound")
            for (mode in listOf(request, global)) {
                assertRejected(mode.copy(selectedProfileId = chain.id), engine, "groups[0].members[1]")
            }
        }
    }

    @Test
    fun socksToWireGuardDependsOnTheEngineAndTheActualSelection() {
        val wg = EngineFixtures.profile("wg", Protocols.WIREGUARD, server = "198.51.100.50", fields = mapOf(
            FieldKeys.PRIVATE_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY + "=",
            FieldKeys.PEER_PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY + "=",
            FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32",
        ))
        val group = chain.copy(members = listOf(socks.id, OutboundRefs.profile(wg.id)))
        val request = EngineFixtures.request(listOf(socks, wg), groups = listOf(group))
        val selected = request.copy(selectedProfileId = chain.id)
        for (engine in listOf(KernelEngine.XRAY, KernelEngine.SING_BOX)) {
            assertSkipped(request, engine)
            assertRejected(selected, engine, "groups[0].members[1]")
            assertRejected(request.copy(rules = listOf(rule)), engine, "rules[0].outbound")
        }
        val supported = success(selected, KernelEngine.MIHOMO)
        assertEquals(ChainTags.hopTag(chain.id, 1), supported.finalTag)
        assertEquals(listOf(socks.id, wg.id), supported.chainHopProfiles.getValue(chain.id))
    }

    @Test
    fun unsupportedMemberOfDormantChainDoesNotBlockAnotherChainSharingItsFirstHop() {
        val legacy = EngineFixtures.profile("legacy", Protocols.SOCKS, fields = mapOf(FieldKeys.SOCKS_VERSION to "4"))
        val exit = EngineFixtures.profile("exit", Protocols.SOCKS)
        val dormant = chain.copy(members = listOf(socks.id, OutboundRefs.profile(legacy.id)))
        val active = chain.copy(id = "active", members = listOf(socks.id, exit.id))
        val request = EngineFixtures.request(listOf(socks, legacy, exit), listOf(dormant, active), selected = active.id)
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            val result = assertSkipped(request, engine)
            assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[1]" })
            assertFalse(legacy.id in result.profileTags)
            assertEquals(ChainTags.hopTag(active.id, 1), result.finalTag)
            assertEquals(active.members, result.chainHopProfiles.getValue(active.id))
            assertRejected(request.copy(rules = listOf(rule)), engine, "groups[0].members[1]")
        }
    }

    @Test
    fun dormantChainDoesNotRequireMembersInAnEmptyFirstHopGroup() {
        for (type in listOf(GroupType.SELECTOR, GroupType.URL_TEST)) {
            val empty = ProxyGroup("empty", "Empty", type)
            val nested = chain.copy(members = listOf(OutboundRefs.group(empty.id), socks.id))
            val request = EngineFixtures.request(listOf(socks), listOf(nested, empty))
            for (engine in KernelEngine.entries) {
                val result = assertSkipped(request, engine)
                assertFalse(empty.id in result.groupTags)
                assertRejected(request.copy(selectedProfileId = chain.id), engine, "groups[0].members[0]")
            }
        }
    }
}
