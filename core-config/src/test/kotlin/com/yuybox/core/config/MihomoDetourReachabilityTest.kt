package com.yuybox.core.config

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

class MihomoDetourReachabilityTest {
    private val exit = EngineFixtures.profile("exit", Protocols.SOCKS, detour = " mid ")
    private val mid = EngineFixtures.profile("mid", Protocols.SOCKS, detour = "front")
    // The shared capability check accepts SOCKS5. Only the generator rejects this port.
    private val front = EngineFixtures.profile("front", Protocols.SOCKS, port = 0)
    private val good = EngineFixtures.profile("good", Protocols.SOCKS)
    private val nodes = listOf(exit, mid, front, good)
    private val rule = EngineFixtures.rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.profile(exit.id))

    private fun success(request: ConfigRequest): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        assertTrue("$result", result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    private fun errors(request: ConfigRequest): List<ConfigMessage> {
        val result = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        assertTrue("$result", result is EngineConfigResult.Failure)
        return (result as EngineConfigResult.Failure).errors
    }

    @Test
    fun inactiveDetourIsPrunedBeforeWritingProxiesOrGlobalChoices() {
        for (mode in listOf(RouteMode.RULE, RouteMode.GLOBAL)) {
            val inactiveRule = rule.copy(enabled = mode == RouteMode.GLOBAL)
            for (profiles in listOf(nodes, nodes.reversed())) {
                val config = success(EngineFixtures.request(
                    profiles, selected = good.id, rules = listOf(inactiveRule), settings = EngineFixtures.baseSettings(mode),
                ))
                assertEquals(setOf(good.id), config.profileTags.keys)
                assertFalse("dialer-proxy:" in config.content)
                for ((index, node) in profiles.withIndex()) {
                    if (node == good) continue
                    assertFalse("p_${node.id}" in config.content)
                    assertTrue(config.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[$index]" })
                }
            }
        }
    }

    @Test
    fun selectingOrReferencingExitRequiresEveryHopAndPreservesValidDialers() {
        val selected = EngineFixtures.request(nodes, selected = exit.id)
        val referenced = selected.copy(selectedProfileId = good.id, rules = listOf(rule))
        for (request in listOf(selected, referenced)) {
            val errors = errors(request)
            for (index in 0..1) {
                assertTrue(errors.any { it.code == "MISSING_DETOUR" && it.path == "profiles[$index].detourProfileId" })
            }
            assertTrue(errors.any { it.code == "INVALID_FIELD" && it.path == "profiles[2].fields.port" })
            val fixed = success(request.copy(profiles = listOf(exit, mid, front.copy(port = 443), good)))
            assertEquals(nodes.map { it.id }.toSet(), fixed.profileTags.keys)
            assertTrue("dialer-proxy: \"p_mid\"" in fixed.content)
            assertTrue("dialer-proxy: \"p_front\"" in fixed.content)
        }
    }

    @Test
    fun mixedGroupsKeepHealthyMembersButCannotReplaceAnExplicitExit() {
        for (type in listOf(GroupType.SELECTOR, GroupType.URL_TEST)) {
            val group = ProxyGroup("mixed", "Mixed", type)
            val members = listOf(exit.copy(groupId = group.id), mid, front, good.copy(groupId = group.id))
            val base = EngineFixtures.request(members, groups = listOf(group), selected = group.id)
            val byRule = base.copy(selectedProfileId = "base", profiles = members + good.copy(id = "base"),
                rules = listOf(rule.copy(outbound = OutboundRefs.group(group.id))))
            for (request in listOf(base, byRule, base.copy(selectedProfileId = good.id))) {
                val config = success(request)
                assertTrue(group.id in config.groupTags && good.id in config.profileTags)
                assertFalse(exit.id in config.profileTags || "p_exit" in config.content)
                assertTrue(config.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[0]" })
            }
            assertTrue(errors(base.copy(selectedProfileId = exit.id)).any { it.code == "MISSING_DETOUR" })
            assertTrue(errors(base.copy(profiles = members.dropLast(1))).any { it.code == "EMPTY_GROUP" })
        }
    }

    @Test
    fun sharedPathsDoNotTurnCycleDependentsIntoCycleMembers() {
        val paths = listOf(
            exit, mid, front.copy(port = 443, detourProfileId = mid.id),
            exit.copy(id = "branch"), good.copy(id = "loop", detourProfileId = "loop"),
            good.copy(id = "missing", detourProfileId = "deleted"),
            good, exit.copy(id = "left", detourProfileId = good.id), exit.copy(id = "right", detourProfileId = good.id),
        )
        val expected = mapOf(
            "mid" to "DETOUR_CYCLE", "front" to "DETOUR_CYCLE", "loop" to "DETOUR_CYCLE",
            "exit" to "MISSING_DETOUR", "branch" to "MISSING_DETOUR", "missing" to "MISSING_DETOUR",
        )
        for (profiles in listOf(paths, paths.reversed())) {
            val byId = profiles.associateBy { it.id }
            assertEquals(expected, invalidDetours(byId, byId.keys))
            val hard = linkedSetOf(exit.id)
            hard.includeDetours(byId)
            assertEquals(setOf(exit.id, mid.id, front.id), hard)
        }
    }
}
