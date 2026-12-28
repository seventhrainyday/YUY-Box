package com.yuybox.core.config

import com.yuybox.core.model.ProxyGroup
import java.net.URI

/**
 * URL_TEST（自动测速）分组参数校验（三内核生成器共用）：上下限 + testUrl 格式。
 * 被规则/选中项引用的组参数错误是 error；未被引用的组只给 warning 并跳过该组，不阻断整条连接生成。
 */
object GroupParamRules {
    const val MIN_INTERVAL_SECONDS: Int = 10
    const val MAX_INTERVAL_SECONDS: Int = 86_400
    const val MAX_TOLERANCE_MS: Int = 60_000
    const val DEFAULT_TEST_URL: String = "https://www.gstatic.com/generate_204"

    /**
     * 未引用分组参数错误时的统一后缀（三内核生成器 + 生成前校验器同一文案）：
     * 这类分组只给 warning 并跳过，不阻断整条连接生成。
     */
    const val UNREFERENCED_NOTE: String = "（该分组当前未被规则/选中项引用，已跳过不阻断生成）"

    data class Problem(val field: String, val message: String, val hint: String = "")

    fun validate(group: ProxyGroup): List<Problem> {
        if (group.type != com.yuybox.core.model.GroupType.URL_TEST) return emptyList()
        val out = ArrayList<Problem>()
        if (group.testIntervalSeconds < MIN_INTERVAL_SECONDS) {
            out += Problem(
                "testIntervalSeconds",
                "URL 测速间隔不能小于 $MIN_INTERVAL_SECONDS 秒（当前 ${group.testIntervalSeconds}）",
                "建议 60 到 300 秒",
            )
        }
        if (group.testIntervalSeconds > MAX_INTERVAL_SECONDS) {
            out += Problem(
                "testIntervalSeconds",
                "URL 测速间隔不能大于 $MAX_INTERVAL_SECONDS 秒（当前 ${group.testIntervalSeconds}）",
                "建议 60 到 300 秒",
            )
        }
        if (group.toleranceMs < 0) {
            out += Problem("toleranceMs", "URL 测速容差不能为负数", "填写 0 或更大的毫秒数")
        }
        if (group.toleranceMs > MAX_TOLERANCE_MS) {
            out += Problem(
                "toleranceMs",
                "URL 测速容差不能大于 $MAX_TOLERANCE_MS 毫秒（当前 ${group.toleranceMs}）",
                "通常填写 50 到 500 毫秒",
            )
        }
        if (group.testUrl.isNotBlank() && !isValidHttpUrl(group.testUrl)) {
            out += Problem(
                "testUrl",
                "测速 URL 必须是 http:// 或 https:// 开头的完整地址",
                "示例：https://www.gstatic.com/generate_204",
            )
        }
        return out
    }

    fun isValidHttpUrl(raw: String): Boolean {
        val value = raw.trim()
        if (value.isEmpty() || value.any { it.isWhitespace() }) return false
        return try {
            val uri = URI(value)
            val scheme = uri.scheme?.lowercase()
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        } catch (t: Throwable) {
            false
        }
    }

    /** 生成配置时实际使用的测速 URL（组内 → 全局 → 默认）。 */
    fun effectiveUrl(group: ProxyGroup, settingsTestUrl: String): String =
        group.testUrl.trim().ifBlank { settingsTestUrl.trim() }.ifBlank { DEFAULT_TEST_URL }
}
