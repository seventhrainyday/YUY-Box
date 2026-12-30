package com.yuybox.app.ui.screens

import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Test

class RoutingPresentationTest {
    @Test
    fun filtersPreservePriorityAndNeverDropNonstandardOutbounds() {
        val rules = listOf(
            RouteRule("direct", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.DIRECT),
            RouteRule("profile", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.profile("node")),
            RouteRule("block", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.BLOCK),
            RouteRule("proxy", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.PROXY),
            RouteRule("group", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.group("group")),
            RouteRule("dns", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.DNS),
        )
        assertEquals(listOf("profile", "proxy", "group"), filterRoutingRules(rules, "proxy").map { it.id })
        assertEquals(listOf("direct"), filterRoutingRules(rules, "direct").map { it.id })
        assertEquals(listOf("block", "dns"), filterRoutingRules(rules, "other").map { it.id })
        assertEquals(rules, filterRoutingRules(rules, "all"))
        assertEquals(rules, filterRoutingRules(rules, "unknown"))
        assertEquals(6, rules.size)
    }
}
