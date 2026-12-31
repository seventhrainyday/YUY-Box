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

class GroupTagConsistencyTest {
    private val first = EngineFixtures.profile("first", Protocols.SOCKS, server = "first.example.com", groupId = "x-y")
    private val second = EngineFixtures.profile("second", Protocols.SOCKS, server = "second.example.com", groupId = "xy")
    private val rule = EngineFixtures.rule("r", RuleType.DOMAIN, "example.org", OutboundRefs.group("xy"))

    private fun success(request: ConfigRequest, engine: KernelEngine): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, engine)
        if (result is EngineConfigResult.Failure) throw AssertionError("$engine: ${result.errors}")
        return result as EngineConfigResult.Success
    }

    private fun conflict(request: ConfigRequest, engine: KernelEngine, path: String) {
        val result = EngineConfigs.generate(request, engine)
        assertTrue("$engine should reject the ambiguous tag", result is EngineConfigResult.Failure)
        val errors = (result as EngineConfigResult.Failure).errors
        assertTrue("$engine: $errors", errors.any { it.code.endsWith("DUPLICATE_TAG") && it.path.startsWith(path) })
    }

    @Test
    fun activePoolsAndChainsCannotShareNormalizedTagsWithAnotherActiveOutlet() {
        for (type in listOf(GroupType.SELECTOR, GroupType.URL_TEST, GroupType.CHAIN)) {
            val chain = type == GroupType.CHAIN
            val a = ProxyGroup("x-y", "A", type, members = if (chain) listOf(first.id, second.id) else emptyList())
            val b = a.copy(id = "xy", name = "B", members = a.members.reversed())
            val profiles = if (chain) listOf(first.copy(groupId = null), second.copy(groupId = null)) else listOf(first, second)
            for (engine in KernelEngine.entries) for (groups in listOf(listOf(a, b), listOf(b, a))) {
                val request = EngineFixtures.request(profiles, groups, listOf(rule), selected = a.id)
                // Xray compiles the selected selector to a node and disallows selector rules.
                if (type != GroupType.SELECTOR || engine != KernelEngine.XRAY) conflict(request, engine, "groups[")
                for (inactive in listOf(
                    request.copy(rules = listOf(rule.copy(enabled = false))),
                    request.copy(settings = EngineFixtures.baseSettings(RouteMode.GLOBAL)),
                )) {
                    val cfg = success(inactive, engine)
                    assertEquals(setOf(a.id), cfg.groupTags.keys)
                    assertEquals(cfg.groupTags.getValue(a.id), cfg.finalTag)
                    if (chain) {
                        assertEquals(setOf(a.id), cfg.chainHopTags.keys)
                        assertEquals(a.members, cfg.chainHopProfiles.getValue(a.id))
                        assertEquals(ChainTags.hopTag(a.id, 1), cfg.finalTag)
                    }
                }
            }
        }
    }

    @Test
    fun dormantSelectorCannotClaimSelectedMembersOrRuleGroupsTag() {
        val dormant = ProxyGroup("x-y", "Dormant", GroupType.SELECTOR)
        val active = ProxyGroup("xy", "Active", GroupType.URL_TEST)
        val base = first.copy(id = "base", groupId = null)
        for (engine in KernelEngine.entries) {
            val request = EngineFixtures.request(listOf(first, second, base), listOf(dormant, active), selected = second.id)
            val byMember = success(request, engine)
            assertEquals(mapOf(active.id to "g_xy"), byMember.groupTags)
            assertEquals("g_xy", byMember.finalTag)
            val byRule = success(request.copy(selectedProfileId = base.id, rules = listOf(rule)), engine)
            assertEquals(byMember.groupTags, byRule.groupTags)
            if (engine != KernelEngine.XRAY) {
                assertTrue(byRule.warnings.any { it.path.startsWith("groups[0]") && it.code == "GROUP_SKIPPED" })
            }
        }
    }

    @Test
    fun nestedActiveChainHopsTakePrecedenceOverDormantChainsAndPools() {
        val dormantPool = ProxyGroup("x-y", "Dormant", GroupType.SELECTOR)
        val activePool = ProxyGroup("xy", "Active", GroupType.SELECTOR)
        val inner = ProxyGroup("in-ner", "Inner", GroupType.CHAIN, members = listOf(OutboundRefs.group(activePool.id), first.id))
        val dormant = inner.copy(id = "inner", members = listOf(second.id, first.id))
        val outer = inner.copy(id = "outer", members = listOf(OutboundRefs.group(inner.id), second.id))
        val groups = listOf(dormant, dormantPool, inner, activePool, outer)
        val request = EngineFixtures.request(listOf(first, second), groups, selected = outer.id)
        val cfg = success(request, KernelEngine.SING_BOX)
        assertEquals(setOf(inner.id, activePool.id, outer.id), cfg.groupTags.keys)
        assertEquals(listOf("g_xy", "c_inner_1"), cfg.chainHopTags.getValue(inner.id))
        assertEquals(listOf("c_inner_1", "c_outer_1"), cfg.chainHopTags.getValue(outer.id))
        assertFalse("c_inner_0" in cfg.content)
        conflict(request.copy(rules = listOf(rule.copy(outbound = OutboundRefs.group(dormant.id)))), KernelEngine.SING_BOX, "groups[")
    }

    @Test
    fun selectorReservesExplicitDefaultAndItsEntireDialerBeforeOtherMembers() {
        val chosen = second.copy(id = "no-de", sortOrder = 8)
        val other = first.copy(id = "node", groupId = chosen.groupId)
        val relay = first.copy(id = "di-al", groupId = null, server = "dial.example.com")
        val pool = ProxyGroup("xy", "Active", GroupType.SELECTOR, defaultMemberId = " ${chosen.id} ")
        for (engine in KernelEngine.entries) for (profiles in listOf(
            listOf(other, chosen),
            listOf(other.copy(id = "dial"), chosen.copy(detourProfileId = relay.id), relay),
        )) for (order in listOf(profiles, profiles.reversed())) {
            val request = EngineFixtures.request(order, listOf(pool), selected = pool.id)
            val cfg = success(request, engine)
            assertTrue("$engine: ${cfg.profileTags}", chosen.id in cfg.profileTags)
            assertFalse(other.server in cfg.content)
            assertTrue(chosen.server in cfg.content)
            if (relay in profiles) assertTrue(relay.id in cfg.profileTags && relay.server in cfg.content)
            if (engine == KernelEngine.XRAY) assertEquals(cfg.profileTags.getValue(chosen.id), cfg.finalTag)
        }
    }
}
