package com.yuybox.app.data

import com.yuybox.app.ui.state.RuleDegradePolicy
import com.yuybox.app.ui.state.RuleSkipState
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.ConfigMessage
import com.yuybox.core.config.EngineCapabilities
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private val threeRules = listOf(
        RouteRule(id = "a", type = RuleType.DOMAIN, value = "a.example.com", outbound = OutboundRefs.DIRECT, sortOrder = 0),
        RouteRule(id = "b", type = RuleType.PROTOCOL, value = "tls", outbound = OutboundRefs.BLOCK, sortOrder = 1),
        RouteRule(id = "c", type = RuleType.DOMAIN, value = "c.example.com", outbound = OutboundRefs.DIRECT, sortOrder = 2),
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

    // ------------------------------------------------------------------ 异码兼容 / 下标漂移 / 跳过提示

    @Test
    fun unprefixedLegacyCodesAreStillDegradableInsteadOfDroppingAllCandidates() {
        // 生成器曾发出无 ERROR_ 前缀的 UNSUPPORTED_RULE：不能因异码整体放弃候选。
        val errors = listOf(
            ConfigMessage(EngineCapabilities.CODE_UNSUPPORTED_RULE, "rules[0].type", "规则类型 PROTOCOL 在 mihomo 下不支持"),
            ConfigMessage("UNSUPPORTED_RULE", "rules[0].invert", "当前内核不支持规则取反"),
        )
        val items = RuleDegradePolicy.candidates(errors, rules)
        assertNotNull(items)
        assertEquals(1, items!!.size)
        assertEquals("r1", items[0].ruleId)
        assertTrue(items[0].reason.contains("PROTOCOL"))
        assertTrue(items[0].reason.contains("规则取反"))
    }

    @Test
    fun validatorAndGeneratorDuplicateReasonsAreNotRepeated() {
        val message = "规则类型 PROTOCOL 在 mihomo 下不支持"
        val errors = listOf(
            ConfigMessage(EngineCapabilities.CODE_UNSUPPORTED_RULE, "rules[0].type", message),
            ConfigMessage("UNSUPPORTED_RULE", "rules[0].type", message),
        )
        val items = RuleDegradePolicy.candidates(errors, rules)
        assertEquals(1, items!!.size)
        assertEquals(message, items[0].reason)
    }

    @Test
    fun skippedRuleIdsAreMatchedByRuleIdNotByRawIndex() {
        // build 时 id=a 已被「仅本次跳过」：EngineValidator 收到的是 [b, c]，rules[0] 是 b 而不是原列表的 a。
        val errors = listOf(
            ConfigMessage("ERROR_UNSUPPORTED_RULE", "rules[0].type", "规则类型 PROTOCOL 在 mihomo 下不支持"),
        )
        val items = RuleDegradePolicy.candidates(errors, threeRules, skippedRuleIds = setOf("a"))
        assertNotNull(items)
        assertEquals("b", items!![0].ruleId)
        assertEquals(listOf("b", "c"), RuleSkipState.effectiveRules(threeRules, setOf("a")).map { it.id })
    }

    @Test
    fun skippedNoticeIsMandatoryWheneverSkipIsActive() {
        assertNull(RuleDegradePolicy.skippedNotice(emptySet(), rules))
        val notice = RuleDegradePolicy.skippedNotice(setOf("r1"), rules)
        assertNotNull(notice)
        val n = notice!!
        assertEquals(RuleDegradePolicy.CODE_RULE_SKIPPED_THIS_SESSION, n.code)
        // 提示是 warning（非阻断 error），但不能静默。
        assertFalse(EngineCapabilities.isError(n))
        assertTrue(n.message.contains("PROTOCOL"))
        assertTrue(n.message.contains("仅本次"))
        assertTrue(n.message.contains("断开"))
        // 规则已被删除但 id 仍在跳过集合里：仍要提示 id，不能静默。
        val orphan = RuleDegradePolicy.skippedNotice(setOf("ghost"), rules)
        assertNotNull(orphan)
        val o = orphan!!
        assertTrue(o.message.contains("ghost"))
    }

    @Test
    fun skipStateClearsOnDisconnectReconnectEngineSwitchAndRuleChange() {
        val active = setOf("r1", "r2")
        RuleSkipState.CLEARING_REASONS.forEach { reason ->
            assertTrue("$reason 必须清空仅本次跳过", RuleSkipState.after(reason, active).isEmpty())
        }
        assertTrue(RuleSkipState.CLEARING_REASONS.containsAll(
            listOf(
                RuleSkipState.Reason.DISCONNECT,
                RuleSkipState.Reason.RECONNECT,
                RuleSkipState.Reason.ENGINE_SWITCH,
                RuleSkipState.Reason.SELECTION_CHANGED,
                RuleSkipState.Reason.RULE_CHANGED,
            ),
        ))
        assertTrue(RuleSkipState.after(RuleSkipState.Reason.DISCONNECT, emptySet()).isEmpty())
        assertEquals(setOf("r1", "r2"), RuleSkipState.add(emptySet(), listOf("r1", "r2", "r1", " ")))
        assertEquals(setOf("r2"), RuleSkipState.remove(active, listOf("r1")))
    }

    @Test
    fun unifiedCodesAreErrorPrefixed() {
        assertEquals("ERROR_UNSUPPORTED_RULE", EngineCapabilities.CODE_UNSUPPORTED_RULE)
        assertEquals("ERROR_UNSUPPORTED_GROUP", EngineCapabilities.CODE_UNSUPPORTED_GROUP)
        assertEquals(setOf("ERROR_UNSUPPORTED_RULE", "ERROR_UNSUPPORTED_GROUP"), RuleDegradePolicy.CODES)
        assertEquals("UNSUPPORTED_RULE", RuleDegradePolicy.baseCode("ERROR_UNSUPPORTED_RULE"))
        assertEquals("UNSUPPORTED_RULE", RuleDegradePolicy.baseCode("unsupported_rule"))
        assertTrue(RuleDegradePolicy.isRuleCapabilityCode("UNSUPPORTED_RULE"))
        assertTrue(RuleDegradePolicy.isRuleCapabilityCode("ERROR_UNSUPPORTED_GROUP"))
        assertFalse(RuleDegradePolicy.isRuleCapabilityCode("ERROR_INVALID_RULE"))
    }

    // ------------------------------------------------------------------ 主场景端到端（真实生成器错误 → 降级候选）

    private fun fixtureProfile() = ProxyProfile(
        id = "a",
        type = Protocols.SHADOWSOCKS,
        name = "node-a",
        server = "example.com",
        port = 443,
        fields = mapOf(FieldKeys.METHOD to "aes-256-gcm", FieldKeys.PASSWORD to "test-password"),
        source = ProfileSource.MANUAL,
    )

    private fun realFailureErrors(engine: KernelEngine, ruleList: List<RouteRule>): List<ConfigMessage> {
        val request = ConfigRequest(
            profiles = listOf(fixtureProfile()),
            groups = emptyList(),
            rules = ruleList,
            selectedProfileId = "a",
            settings = AppSettings(defaultEngine = engine),
        )
        val result = EngineConfigs.generate(request, engine)
        assertTrue("$engine 应失败：$result", result is EngineConfigResult.Failure)
        return (result as EngineConfigResult.Failure).errors
    }

    @Test
    fun mainDegradeScenariosProduceCandidatesFromRealGeneratorErrors() {
        val scenarios = listOf(
            KernelEngine.MIHOMO to listOf(
                RouteRule(id = "mihomo-proto", type = RuleType.PROTOCOL, value = "tls", outbound = OutboundRefs.BLOCK),
            ),
            KernelEngine.XRAY to listOf(
                RouteRule(id = "xray-pkg", type = RuleType.PACKAGE, value = "com.example.app", outbound = OutboundRefs.PROXY),
            ),
            KernelEngine.XRAY to listOf(
                RouteRule(id = "xray-uid", type = RuleType.UID, value = "10123", outbound = OutboundRefs.PROXY),
            ),
            KernelEngine.XRAY to listOf(
                RouteRule(id = "xray-invert", type = RuleType.DOMAIN, value = "example.com", outbound = OutboundRefs.DIRECT, invert = true),
            ),
        )
        for ((engine, ruleList) in scenarios) {
            val errors = realFailureErrors(engine, ruleList)
            // 生成器 + 校验器的规则级错误必须统一 ERROR_ 前缀，否则弹窗不会出现。
            assertTrue("$engine ${ruleList[0].id} 错误码必须统一 ERROR_ 前缀：$errors", errors.all { it.code.startsWith("ERROR_") })
            val items = RuleDegradePolicy.candidates(errors, ruleList)
            assertNotNull("$engine ${ruleList[0].id} 应能弹出三选一候选：$errors", items)
            val item = items!![0]
            assertEquals(ruleList[0].id, item.ruleId)
            assertTrue("原因不能为空：$item", item.reason.isNotBlank())
            assertTrue("标签必须列明规则：$item", item.label.contains(ruleList[0].type.name))
        }
    }
}
