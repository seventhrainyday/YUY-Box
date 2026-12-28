package com.yuybox.app.logging

import com.yuybox.core.config.LogRedactor

/** 把内核/连接错误消息归类，补上出站名/目标（能解析时），方便区分目标拒绝与代理握手失败。 */
object NetworkLogClassifier {
    private val outboundRegex = Regex("""outbound/[A-Za-z0-9_-]+\[([^\]]+)]""")
    private val targetRegex = Regex("""(?i)(?:to |--> )([A-Za-z0-9_.\-\[\]:]+:\d{1,5})""")
    private val refusedRegex = Regex("""(?i)connection refused|connect: connection refused|握手.*refused""")
    private val timeoutRegex = Regex("""(?i)i/o timeout|context deadline exceeded|timed out""")
    private val xrayOutboundFailureRegex = Regex("""(?i)failed\s+to\s+process\s+outbound""")

    /**
     * Xray 出站失败日志（例如 `app/proxyman/outbound: failed to process outbound traffic > ...`）。
     * 允许时间戳/级别/连接 ID 前缀，忽略大小写，并先移除 ANSI 转义，避免彩色码夹在短语中间。
     */
    fun isXrayOutboundFailure(message: String): Boolean =
        xrayOutboundFailureRegex.containsMatchIn(LogRedactor.stripAnsi(message))

    fun classify(message: String): String {
        val outbound = outboundRegex.find(message)?.groupValues?.getOrNull(1)
        val target = targetRegex.find(message)?.groupValues?.getOrNull(1)
        val ctx = buildList {
            if (!outbound.isNullOrBlank()) add("outbound=$outbound")
            if (!target.isNullOrBlank()) add("target=$target")
        }.joinToString(", ")
        val suffix = if (ctx.isBlank()) "" else "（$ctx）"
        return when {
            refusedRegex.containsMatchIn(message) ->
                "连接被拒绝：目标端口拒绝或代理服务器不可达$suffix；原始：$message"
            timeoutRegex.containsMatchIn(message) ->
                "连接超时：目标/代理无响应$suffix；原始：$message"
            else -> message
        }
    }
}
