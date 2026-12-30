package com.yuybox.app.logging

import com.yuybox.core.config.LogRedactor
import java.util.regex.PatternSyntaxException

/** Live declarations for Android ICU checks; unavailable patterns only disable annotations. */
internal class NetworkLogPatterns(private val compiler: (String) -> Regex = { Regex(it) }) {
    private fun compile(pattern: String): Regex? = try {
        compiler(pattern)
    } catch (_: PatternSyntaxException) {
        null
    }

    val outbound = compile("""outbound/[A-Za-z0-9_-]+\[([^\]]+)]""")
    val target = compile("""(?i)(?:to |--> )([A-Za-z0-9_.\-\[\]:]+:\d{1,5})""")
    val refused = compile("""(?i)connection refused|connect: connection refused|握手.*refused""")
    val timeout = compile("""(?i)i/o timeout|context deadline exceeded|timed out""")
    val xrayOutboundFailure = compile("""(?i)failed\s+to\s+process\s+outbound""")
}

/** 把内核/连接错误消息归类，补上出站名/目标（能解析时），方便区分目标拒绝与代理握手失败。 */
object NetworkLogClassifier {
    private val patterns by lazy { NetworkLogPatterns() }

    /**
     * Xray 出站失败日志（例如 `app/proxyman/outbound: failed to process outbound traffic > ...`）。
     * 允许时间戳/级别/连接 ID 前缀，忽略大小写，并先移除 ANSI 转义，避免彩色码夹在短语中间。
     */
    fun isXrayOutboundFailure(message: String): Boolean =
        isXrayOutboundFailure(message, patterns)

    internal fun isXrayOutboundFailure(message: String, patterns: NetworkLogPatterns): Boolean =
        patterns.xrayOutboundFailure?.containsMatchIn(LogRedactor.stripAnsi(message)) == true

    fun classify(message: String): String = classify(message, patterns)

    internal fun classify(message: String, patterns: NetworkLogPatterns): String {
        val outbound = patterns.outbound?.find(message)?.groupValues?.getOrNull(1)
        val target = patterns.target?.find(message)?.groupValues?.getOrNull(1)
        val ctx = buildList {
            if (!outbound.isNullOrBlank()) add("outbound=$outbound")
            if (!target.isNullOrBlank()) add("target=$target")
        }.joinToString(", ")
        val suffix = if (ctx.isBlank()) "" else "（$ctx）"
        return when {
            patterns.refused?.containsMatchIn(message) == true ->
                "连接被拒绝：目标端口拒绝或代理服务器不可达$suffix；原始：$message"
            patterns.timeout?.containsMatchIn(message) == true ->
                "连接超时：目标/代理无响应$suffix；原始：$message"
            else -> message
        }
    }
}
