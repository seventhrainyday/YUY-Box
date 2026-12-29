package com.yuybox.app.logging

import com.yuybox.core.config.LogRedactor
import java.util.regex.PatternSyntaxException

/** The production pattern declarations, shared by the parser and Android's ICU regression. */
internal class LogReplayPatterns(
    private val compiler: (String, RegexOption) -> Regex = { pattern, option -> Regex(pattern, option) },
) {
    private fun compile(pattern: String): Regex? = try {
        compiler(pattern, RegexOption.IGNORE_CASE)
    } catch (_: PatternSyntaxException) {
        // Retain an unparseable log rather than guessing its identity or aborting startup.
        null
    }

    /** Xray: `2026/... [Info] [123456] proxy/...: ...` or `[123456] ...`. */
    val xray = compile(
        """^$TIMESTAMP(?:\[(?:Debug|Info|Warning|Warn|Error|Fatal|Panic)\]\s+)?\[(\d+)\]\s+(.*)$""",
    )

    /** sing-box: `2026-... INFO[0000] [123456 12ms] inbound/...: ...`. */
    val singBox = compile(
        """^$TIMESTAMP(?:[A-Za-z]+(?:\[\d+\])?\s+)?\[(\d+)\s+[^\]]+\]\s+(.*)$""",
    )

    private companion object {
        const val TIMESTAMP =
            """(?:\d{4}[/-]\d{1,2}[/-]\d{1,2}[ T]\d{1,2}:\d{1,2}:\d{1,2}(?:\.\d+)?(?:Z|[+-]\d{2}:?\d{2})?\s+)?"""
    }
}

/**
 * 内核日志「重放」幂等去重。
 *
 * 只对能解析出连接/会话 ID 的日志行生效，键为 (连接 ID, 正文)：
 * - 相同连接 ID 且相同正文（忽略时间戳/级别前缀/连接 ID 前缀与 sing-box 耗时）只记录一次；
 * - 不同连接 ID 即使正文相同也各自保留；
 * - 同一连接 ID 但正文不同也各自保留；
 * - 无法解析出连接 ID 的日志永不丢弃（避免误删周期性的普通日志）。
 *
 * 已知来源：
 * - Xray error 日志格式：`时间 [级别] [连接ID] 正文`（common/errors 会附带 context ID）；
 * - sing-box 格式：`LEVEL[uptime] [连接ID 耗时] 正文`（重连后内核缓冲会带着同一 ID/正文重放）。
 *
 * 缓存按插入顺序淘汰，容量有上限，内存不会随运行时间增长。
 */
class LogReplayDeduplicator internal constructor(
    private val maxEntries: Int,
    private val patterns: () -> LogReplayPatterns,
) {
    constructor(maxEntries: Int = DEFAULT_MAX_ENTRIES) : this(maxEntries, { productionPatterns })

    private val seen = object : LinkedHashMap<String, Unit>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?): Boolean =
            size > maxEntries
    }
    private val lock = Any()

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    /** true 表示应记录；false 表示是相同连接 ID + 相同正文的重复重放。 */
    fun accept(message: String): Boolean {
        val key = connectionKey(message, patterns()) ?: return true
        synchronized(lock) {
            if (seen.containsKey(key)) return false
            seen[key] = Unit
            return true
        }
    }

    fun reset() {
        synchronized(lock) { seen.clear() }
    }

    internal fun sizeForTest(): Int = synchronized(lock) { seen.size }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 512

        private val productionPatterns by lazy { LogReplayPatterns() }

        private fun connectionKey(message: String, patterns: LogReplayPatterns): String? {
            // 与导出共用 ANSI 剥离规则（CSI/SGR/OSC/嵌套），避免彩色行解析不出连接 ID。
            val line = LogRedactor.stripAnsi(message).trim()
            if (line.isEmpty()) return null
            // NetworkLogClassifier 会在连接错误前加中文说明并保留「；原始：<原行>」，
            // 去重必须仍能从原行里取到连接 ID 与正文。
            val candidate = line.substringAfterLast("；原始：", line).trim()
            val match = patterns.singBox?.matchEntire(candidate) ?: patterns.xray?.matchEntire(candidate) ?: return null
            val id = match.groupValues[1]
            val body = match.groupValues[2].trim()
            if (body.isEmpty()) return null
            return "id=$id|body=$body"
        }
    }
}
