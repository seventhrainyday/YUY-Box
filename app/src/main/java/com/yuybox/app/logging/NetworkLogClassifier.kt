package com.yuybox.app.logging

import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.RouteMode
import java.util.Locale
import java.util.regex.PatternSyntaxException

/** Live declarations for Android ICU checks; unavailable patterns only disable annotations. */
internal class NetworkLogPatterns(private val compiler: (String) -> Regex = { Regex(it) }) {
    private fun compile(pattern: String): Regex? = try {
        compiler(pattern)
    } catch (_: PatternSyntaxException) {
        null
    }

    val outbound = compile("""outbound/([A-Za-z0-9_-]+)\[([^\]]+)]""")
    val mihomoDial = compile("""(?i)\bdial\s+([A-Za-z0-9_.-]+)(?:\[([^\]]+)])?\s+\(match\b""")
    val xrayRoute = compile("""\[[^\]\r\n]*\s(?:>>|->)\s*([^\]\s]+)]""")
    val xrayFreedom = compile("""(?:^|[\s>])proxy/freedom:""")
    val target = compile("""(?i)(?:to |--> |accepted (?:tcp|udp):)([A-Za-z0-9_.\-\[\]:]+:\d{1,5})""")
    val refused = compile("""(?i)connection refused|connect: connection refused|握手.*refused""")
    val timeout = compile("""(?i)i/o timeout|context deadline exceeded|timed out""")
    val tcpSocketDial = compile("""(?i)\bdial\s+tcp(?:4|6)?\s+(?:\[[0-9a-f:%.]+]|[A-Za-z0-9_.-]+):\d{1,5}:\s""")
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

    /** [routeMode] comes from the engine session that produced this log, never pending UI settings. */
    fun classify(message: String, routeMode: RouteMode? = null): String = classify(message, patterns, routeMode)

    internal fun classify(message: String, patterns: NetworkLogPatterns, routeMode: RouteMode? = null): String {
        val plain = LogRedactor.stripAnsi(message)
        val singBox = patterns.outbound?.find(plain)
        val mihomo = patterns.mihomoDial?.find(plain)
        val xrayTag = patterns.xrayRoute?.find(plain)?.groupValues?.getOrNull(1)
        val freedom = patterns.xrayFreedom?.containsMatchIn(plain) == true
        val outbound = singBox?.groupValues?.getOrNull(2)
            ?: mihomo?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
            ?: mihomo?.groupValues?.getOrNull(1) ?: xrayTag ?: if (freedom) "direct" else null
        // Match native adapter types or exact reserved tags. A proxy name containing "direct"
        // must never turn a proxy failure into a claimed direct failure.
        val direct = when {
            singBox != null -> singBox.groupValues[1] == "direct"
            mihomo != null -> outbound.equals("DIRECT", ignoreCase = true)
            xrayTag != null -> xrayTag == "direct" || xrayTag == "direct-lan"
            else -> freedom
        }
        val target = patterns.target?.find(plain)?.groupValues?.getOrNull(1)
        val ctx = buildList {
            if (!outbound.isNullOrBlank()) add("outbound=$outbound")
            if (!target.isNullOrBlank()) add("target=$target")
            if (routeMode != null) add("routeMode=${routeMode.name.lowercase(Locale.ROOT)}")
        }.joinToString(", ")
        val suffix = if (ctx.isBlank()) "" else "（$ctx）"
        val directChoice = if (direct && routeMode == RouteMode.DIRECT)
            "；当前为全直连模式，代理节点与用户分流规则不参与此连接，可切换规则或全局模式后重试" else ""
        return when {
            plain.contains("[proxy-stage] stage=tls-first-response outcome=timeout") ->
                "TLS 首次响应超时：代理传输已建立且已发送客户端数据，尚未收到响应；需核查节点侧解析及目标链路$suffix；原始：$message"
            direct && patterns.refused?.containsMatchIn(plain) == true ->
                "直连连接被拒绝：直连目标端口拒绝连接$suffix$directChoice；原始：$message"
            direct && patterns.timeout?.containsMatchIn(plain) == true ->
                "直连连接超时：直连目标或当前网络无响应$suffix$directChoice；原始：$message"
            singBox != null && !direct && patterns.tcpSocketDial?.containsMatchIn(plain) == true &&
                patterns.timeout?.containsMatchIn(plain) == true ->
                "代理端点 TCP 连接超时：当前网络到节点的 TCP 连接未建立$suffix；原始：$message"
            singBox != null && !direct && patterns.tcpSocketDial?.containsMatchIn(plain) == true &&
                patterns.refused?.containsMatchIn(plain) == true ->
                "代理端点 TCP 连接被拒绝：节点端口拒绝了当前网络的连接$suffix；原始：$message"
            patterns.refused?.containsMatchIn(plain) == true ->
                "连接被拒绝：目标端口拒绝或代理服务器不可达$suffix；原始：$message"
            patterns.timeout?.containsMatchIn(plain) == true ->
                "连接超时：目标/代理无响应$suffix；原始：$message"
            else -> message
        }
    }
}
