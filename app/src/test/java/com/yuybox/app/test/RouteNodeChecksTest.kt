package com.yuybox.app.test

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RouteNodeChecksTest {
    private fun node(id: String) = ProxyProfile(id, Protocols.VLESS, "personal", "node.example", 443)
    private fun rule(id: String) = RouteRule(id, RuleType.DOMAIN, "irrelevant.example", outbound = OutboundRefs.profile(id))

    @Test fun onlyActiveReferencedTcpNodesAreContactedOnceAndFailuresAreNotRepaired() = runBlocking {
        val profiles = listOf(node("selected"), node("down"), node("unused"), node("unapplied"),
            node("udp").copy(type = Protocols.TUIC), node("detour").copy(detourProfileId = "first"),
            node("disabled").copy(enabled = false))
        val contacted = mutableListOf<String>()
        val results = RouteNodeChecks.check(profiles, emptyList(), profiles.map {
            rule(it.id).copy(enabled = it.id != "unused")
        }, AppSettings(selectedProfileId = "selected"), profiles.map { it.id }.toSet() - "unapplied", emptyMap(), { true }) { p, timeout ->
            contacted += p.id
            assertTrue(timeout in 500..5000)
            if (p.id == "down") TcpProbeOutcome.Unreachable else TcpProbeOutcome.Ok(8)
        }.associateBy { it.profileId }
        assertEquals(listOf("selected", "down"), contacted)
        assertEquals(RouteProbeLevel.PASS, results.getValue("selected").level)
        assertEquals(RouteProbeLevel.FAILED, results.getValue("down").level)
        assertEquals(RouteProbeLevel.FAILED, results.getValue("disabled").level)
        for (id in listOf("detour", "udp", "unapplied")) assertEquals(RouteProbeLevel.WARNING, results.getValue(id).level)
        assertTrue(results.values.none { "personal" in it.reason || "node.example" in it.reason })
    }

    @Test fun groupsUseOnlyConfirmedMemberAndChainsAreNeverProbedDirectly() = runBlocking {
        val profiles = listOf(node("one").copy(groupId = "selector"), node("two").copy(groupId = "selector"))
        val groups = listOf(ProxyGroup("selector", "s", GroupType.SELECTOR), ProxyGroup("chain", "c", GroupType.CHAIN))
        val rules = groups.map { rule(it.id).copy(outbound = OutboundRefs.group(it.id)) }
        val contacted = mutableListOf<String>()
        val checks = RouteNodeChecks.check(profiles, groups, rules, AppSettings(), setOf("one", "two"),
            mapOf("selector" to "two", "chain" to "one"), { true }) { node, _ ->
            contacted += node.id
            TcpProbeOutcome.ProtectFailed
        }
        assertEquals(listOf("two"), contacted)
        assertEquals(2, checks.size)
        assertTrue(checks.all { it.level == RouteProbeLevel.WARNING })
    }

    @Test fun connectionChangeDiscardsMeasurementsAndNoLongerDials() = runBlocking {
        var valid = true
        val nodes = listOf(node("one"), node("two"))
        val checks = RouteNodeChecks.check(nodes, emptyList(), nodes.map { rule(it.id) }, AppSettings(testConcurrency = 1),
            nodes.map { it.id }.toSet(), emptyMap(), { valid }) { _, _ ->
            assertTrue(valid)
            valid = false
            TcpProbeOutcome.Ok(1)
        }
        assertTrue(checks.all { it.level == RouteProbeLevel.WARNING })
    }
}
