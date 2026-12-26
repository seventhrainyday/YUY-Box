package com.yuybox.core.model

import java.util.Locale

/**
 * hop_interval / heartbeat 等 duration 字段的共享归一化。
 *
 * - 保留单位（`30s` 不再被剥成 `30`；`500ms`、`2m`、`1h` 原样保留单位）；
 * - 纯数字按秒补 `s`（`30` → `30s`），因为 sing-box 的 duration 字段写裸数字会被当成非法值；
 * - 去除空白并统一小写单位；小数去掉末尾多余的 0（`1.50s` → `1.5s`）；
 * - 空串或非法格式返回 null，调用方必须报错/跳过，禁止静默回退默认值。
 */
fun normalizeHopInterval(raw: String?): String? {
    val v = raw?.trim()?.lowercase(Locale.ROOT)?.replace(" ", "").orEmpty()
    if (v.isEmpty()) return null
    val match = Regex("^(\\d+(?:\\.\\d+)?)(ms|s|m|h)?$").matchEntire(v) ?: return null
    val number = match.groupValues[1].let { if (it.contains('.')) it.trimEnd('0').trimEnd('.') else it }
    if (number.isEmpty()) return null
    val unit = match.groupValues[2].ifEmpty { "s" }
    return number + unit
}

/** duration 归一化结果是否为正数（`0s`/`0ms` 等无效）。 */
fun isPositiveDuration(normalized: String?): Boolean {
    if (normalized.isNullOrBlank()) return false
    val number = Regex("^(\\d+(?:\\.\\d+)?)(ms|s|m|h)$").matchEntire(normalized)?.groupValues?.get(1) ?: return false
    return (number.toDoubleOrNull() ?: 0.0) > 0.0
}
