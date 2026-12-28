package com.yuybox.app.ui.state

import com.yuybox.core.config.ConfigMessage
import com.yuybox.core.model.RouteRule

/** 等待用户三选一的「不支持规则降级」提示。 */
data class RuleDegradePrompt(
    val items: List<RuleDegradePolicy.Item>,
    /** true=来自 connect()；false=来自运行中 reload（重试走 reloadIfConnected）。 */
    val retryConnect: Boolean,
)

/**
 * 一条不支持规则不许绑架整份配置：当 build 失败的全部阻断 error 都来自「规则本身在当前内核不支持」
 * （UNSUPPORTED_RULE / UNSUPPORTED_GROUP，且路径为 `rules[N]`）时，界面弹三选一：
 * 跳过这些规则（本次）、自动禁用这些规则、取消（默认阻断，保持 fail-closed）。
 *
 * 只要还存在任何其它阻断错误（节点/分组/DNS/选中项等），返回 null，不提供降级（避免掩盖真正问题）。
 */
object RuleDegradePolicy {
    val CODES: Set<String> = setOf("ERROR_UNSUPPORTED_RULE", "ERROR_UNSUPPORTED_GROUP")

    data class Item(val ruleId: String, val label: String, val reason: String)

    private val RULE_PATH = Regex("""^rules\[(\d+)]""")

    /** [rules] 必须与 EngineValidator 收到的顺序一致（snapshotRules = ORDER BY sortOrder ASC）。 */
    fun candidates(errors: List<ConfigMessage>, rules: List<RouteRule>): List<Item>? {
        if (errors.isEmpty()) return null
        val merged = LinkedHashMap<String, Item>()
        for (error in errors) {
            val match = RULE_PATH.find(error.path) ?: return null
            if (error.code !in CODES) return null
            val index = match.groupValues[1].toIntOrNull() ?: return null
            val rule = rules.getOrNull(index) ?: continue
            if (!rule.enabled) continue
            val label = label(rule)
            val existing = merged[rule.id]
            merged[rule.id] = if (existing == null) {
                Item(rule.id, label, error.message)
            } else {
                existing.copy(reason = existing.reason + "；" + error.message)
            }
        }
        return merged.values.toList().ifEmpty { null }
    }

    fun label(rule: RouteRule): String {
        val name = rule.name.trim()
        val head = if (name.isEmpty()) rule.type.name else "$name（${rule.type.name}）"
        val value = rule.value.replace('\n', ' ').take(40).ifBlank { "(空值)" }
        return "$head $value → ${rule.outbound}"
    }
}
