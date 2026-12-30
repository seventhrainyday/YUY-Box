package com.yuybox.app.ui.state

import com.yuybox.core.config.ConfigMessage
import com.yuybox.core.config.EngineCapabilities
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType

/** 等待用户三选一的「不支持规则降级」提示。 */
data class RuleDegradePrompt(
    val items: List<RuleDegradePolicy.Item>,
    /** true=来自 connect()；false=来自运行中 reload（重试走 reloadIfConnected）。 */
    val retryConnect: Boolean,
)

/**
 * 「仅本次跳过」的规则 id 状态（纯 JVM，可单测）。
 *
 * - 只记录规则 id，不记录 `rules[N]` 下标：规则被过滤/排序后下标会漂移（跳过按 id 不按下标）；
 * - 断开 / 重连 / 切换内核 / 规则本身变化时必须清空，不能在内存里悬空沿用到下一次连接；
 * - 只要跳过生效，每次连接都必须通过 [RuleDegradePolicy.skippedNotice] 明确提示，不能静默。
 */
object RuleSkipState {
    enum class Reason { DISCONNECT, RECONNECT, ENGINE_SWITCH, SELECTION_CHANGED, RULE_CHANGED }

    /** 这些生命周期事件之后「仅本次跳过」一律失效（下次连接要重新提示）。 */
    val CLEARING_REASONS: Set<Reason> = setOf(
        Reason.DISCONNECT,
        Reason.RECONNECT,
        Reason.ENGINE_SWITCH,
        Reason.SELECTION_CHANGED,
        Reason.RULE_CHANGED,
    )

    /** 事件发生后的跳过集合：断开/重连/切核/改规则一律清空，其它事件保持。 */
    fun after(reason: Reason, current: Set<String>): Set<String> =
        if (reason in CLEARING_REASONS) emptySet() else current

    /** 追加跳过（按规则 id 去重；空 id 忽略）。 */
    fun add(current: Set<String>, ruleIds: Collection<String>): Set<String> {
        val ids = ruleIds.filter { it.isNotBlank() }.toSet()
        return if (ids.isEmpty()) current else current + ids
    }

    /** 只移除指定 id（「自动禁用」后重试时用）。 */
    fun remove(current: Set<String>, ruleIds: Collection<String>): Set<String> =
        if (ruleIds.isEmpty()) current else current - ruleIds.toSet()

    /** build 实际使用的规则：只按 id 排除并保持原顺序（与 EngineValidator 的 rules[N] 下标一致）。 */
    fun effectiveRules(rules: List<RouteRule>, skippedRuleIds: Set<String>): List<RouteRule> =
        if (skippedRuleIds.isEmpty()) rules else rules.filterNot { it.id in skippedRuleIds && it.type != RuleType.PACKAGE && it.type != RuleType.UID }
}

/**
 * 一条不支持规则不许绑架整份配置：当 build 失败的全部阻断 error 都来自「规则本身在当前内核不支持」
 * （UNSUPPORTED_RULE / UNSUPPORTED_GROUP，且路径为 `rules[N]`）时，界面弹三选一：
 * 跳过这些规则（本次）、自动禁用这些规则、取消（默认阻断，保持 fail-closed）。
 *
 * error code 兼容带/不带 `ERROR_` 前缀两种历史写法（生成器/校验器已统一为 `ERROR_` 前缀，
 * 但旧版本/第三方调用方可能仍是无前缀错误码），绝不因异码整份放弃候选。
 * 只要还存在任何其它阻断错误（节点/分组/DNS/选中项等），返回 null，不提供降级（避免掩盖真正问题）。
 */
object RuleDegradePolicy {
    /** 规则级「当前内核不支持」error code 的基线名（不带 `ERROR_` 前缀）。 */
    val BASE_CODES: Set<String> = setOf("UNSUPPORTED_RULE", "UNSUPPORTED_GROUP")

    /** 兼容旧调用方：统一后的完整 error code 集合。 */
    val CODES: Set<String> = setOf(
        EngineCapabilities.CODE_UNSUPPORTED_RULE,
        EngineCapabilities.CODE_UNSUPPORTED_GROUP,
    )

    /** 跳过生效时每次连接都要提示的 warning code。 */
    const val CODE_RULE_SKIPPED_THIS_SESSION = "RULE_SKIPPED_THIS_SESSION"

    /**
     * 1.0.16 追加审计：应用锁定期间的降级弹窗不许绕过锁 —— 「跳过本次 / 自动禁用」必须禁用
     * （UI 置灰 + ViewModel 同口径拒绝），只允许取消 / 保持 fail-closed 阻断；解锁后才可选。
     */
    fun bypassAllowed(locked: Boolean): Boolean = !locked

    data class Item(val ruleId: String, val label: String, val reason: String)

    private val RULE_PATH = Regex("""^rules\[(\d+)]""")

    /** 去掉可选的 `ERROR_` 前缀并大写：`ERROR_UNSUPPORTED_RULE` / `UNSUPPORTED_RULE` 归一成同一基线码。 */
    fun baseCode(code: String): String {
        val upper = code.trim().uppercase()
        return if (upper.startsWith(EngineCapabilities.ERROR_CODE_PREFIX)) {
            upper.removePrefix(EngineCapabilities.ERROR_CODE_PREFIX)
        } else {
            upper
        }
    }

    /** 是否属于「规则级不支持」错误码（按前缀/集合识别，兼容带/不带 `ERROR_` 前缀）。 */
    fun isRuleCapabilityCode(code: String): Boolean {
        val base = baseCode(code)
        return BASE_CODES.any { base == it || base.startsWith(it + "_") }
    }

    /**
     * [rules] 必须与 EngineValidator 收到的顺序一致（snapshotRules = ORDER BY sortOrder ASC）。
     * [skippedRuleIds] 为「仅本次跳过」的规则 id：先按 id 过滤，再按 `rules[N]` 下标取规则，
     * 保证 build 期间过滤后的下标与这里完全一致（跳过按 id 不按下标）。
     */
    fun candidates(
        errors: List<ConfigMessage>,
        rules: List<RouteRule>,
        skippedRuleIds: Set<String> = emptySet(),
    ): List<Item>? {
        if (errors.isEmpty()) return null
        val effective = RuleSkipState.effectiveRules(rules, skippedRuleIds)
        val merged = LinkedHashMap<String, Item>()
        for (error in errors) {
            val match = RULE_PATH.find(error.path) ?: return null
            if (!isRuleCapabilityCode(error.code)) return null
            val index = match.groupValues[1].toIntOrNull() ?: return null
            val rule = effective.getOrNull(index) ?: continue
            if (!rule.enabled) continue
            if (rule.type == RuleType.PACKAGE || rule.type == RuleType.UID) return null
            val existing = merged[rule.id]
            merged[rule.id] = when {
                existing == null -> Item(rule.id, label(rule), error.message)
                else -> existing.copy(reason = mergeReason(existing.reason, error.message))
            }
        }
        return merged.values.toList().ifEmpty { null }
    }

    /**
     * 同一规则的多条原因合并（错误去重）：校验器/生成器对同一根因的两种措辞（完全相同或互为包含）
     * 只保留更完整的一条，不重复拼接；确实不同的原因才用「；」串联。
     */
    private fun mergeReason(existing: String, incoming: String): String {
        val message = incoming.trim()
        if (message.isEmpty()) return existing
        val parts = existing.split("；").map { it.trim() }.filter { it.isNotEmpty() }
        val covered = parts.any { it == message || it.contains(message) || message.contains(it) }
        if (!covered) return existing + "；" + message
        return parts
            .map { part -> if (message.length > part.length && message.contains(part)) message else part }
            .distinct()
            .joinToString("；")
    }

    /** 跳过生效时的显式提示（不能静默）：列明被跳过的规则与原因，提醒仅本次有效。 */
    fun skippedNotice(skippedRuleIds: Set<String>, rules: List<RouteRule>): ConfigMessage? {
        if (skippedRuleIds.isEmpty()) return null
        val skipped = rules.filter { it.id in skippedRuleIds }
        val detail = if (skipped.isEmpty()) {
            "本次连接仍跳过 ${skippedRuleIds.size} 条当前内核不支持的规则（仅 id：${skippedRuleIds.joinToString()}）"
        } else {
            "本次连接跳过了 ${skipped.size} 条当前内核不支持的规则：${skipped.joinToString("；") { label(it) }}"
        }
        return ConfigMessage(
            code = CODE_RULE_SKIPPED_THIS_SESSION,
            path = "rules",
            message = "$detail（仅本次生效、未修改存储；断开/重连/切核后自动清除并重新提示）",
            hint = "在「路由规则」里禁用/修改这些规则，或切换支持它们的节点/内核",
        )
    }

    fun label(rule: RouteRule): String {
        val name = rule.name.trim()
        val head = if (name.isEmpty()) rule.type.name else "$name（${rule.type.name}）"
        val value = rule.value.replace('\n', ' ').take(40).ifBlank { "(空值)" }
        return "$head $value → ${rule.outbound}"
    }
}
