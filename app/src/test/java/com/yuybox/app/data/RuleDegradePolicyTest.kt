package com.yuybox.app.data

import com.yuybox.app.ui.state.RuleDegradePolicy
import com.yuybox.core.config.ConfigMessage
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B 线：不支持规则三选一降级候选的分类逻辑（纯 JVM）。 */
class RuleDegradePolicyTest {
    private val rules = listOf(
        RouteRule(id = "r1", type = RuleType.PROTOCOL, value = "tls", outbound = OutboundRefs.BLOCK, sortOrder = 0),
        RouteRule(id = "r2", type = RuleType.DOMAIN, value = "example.com", sortOrder = 1),
    )

    @Test
    fun onlyRuleCapabilityErrorsProduceDegradeCandidates() {
        val errors = listOf(
            ConfigMessage("ERROR_UNSUPPORTED_RULE", "rules[0].type", "规则类型 PROTOCOL 在 mihomo 下不支持"),
            ConfigMessage("ERROR_UNSUPPORTED_RULE", "rules[0].invert", "当前内核不支持规则取反"),
        )
        val items = RuleDegradePolicy.candidates(errors, rules)
        assertNotNull(items)
        assertEquals(1, items!!.size)
        assertEquals("r1", items[0].ruleId)
        assertTrue(items[0].label.contains("PROTOCOL"))
        assertTrue(items[0].reason.contains("规则取反"))
    }

    @Test
    fun anyNonRuleErrorDisablesDegradeOffer() {
        val errors = listOf(
            ConfigMessage("ERROR_UNSUPPORTED_RULE", "rules[0].type", "规则类型不支持"),
            ConfigMessage("ERROR_MISSING_OUTBOUND", "profiles[0].detourProfileId", "节点引用问题"),
        )
        assertNull(RuleDegradePolicy.candidates(errors, rules))
    }

    @Test
    fun nonCapabilityRuleErrorCodeIsNotDegradable() {
        val errors = listOf(
            ConfigMessage("ERROR_INVALID_RULE", "rules[0].value", "规则值为空"),
        )
        assertNull(RuleDegradePolicy.candidates(errors, rules))
    }

    @Test
    fun unsupportedGroupRuleRefIsDegradable() {
        val errors = listOf(
            ConfigMessage("ERROR_UNSUPPORTED_GROUP", "rules[1].outbound", "规则引用的分组在当前内核不支持"),
        )
        val items = RuleDegradePolicy.candidates(errors, rules)
        assertNotNull(items)
        assertEquals("r2", items!![0].ruleId)
    }

    @Test
    fun emptyErrorsProduceNoPrompt() {
        assertNull(RuleDegradePolicy.candidates(emptyList(), rules))
    }
}
