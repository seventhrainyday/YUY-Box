package com.yuybox.core.config

import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.LogLevel
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.TunStack
import java.net.InetAddress
import java.util.Locale

/**
 * Mihomo 配置生成器使用的纯函数工具（格式归一化、校验与解析）。
 *
 * 只做字符串/地址层面的事情，不依赖 Android，便于 JVM 单测直接调用。
 * 所有解析失败都返回 null 或 false，由调用方换算成带 path 的 ConfigMessage。
 */
internal object MihomoFormats {
    private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val IPV6_CHARS_REGEX = Regex("""^[0-9a-fA-F:.]+$""")
    private val DURATION_REGEX = Regex("""^(\d+(?:\.\d+)?)(ms|s|m|h)?$""")
    private val RATE_REGEX = Regex("""^(\d+(?:\.\d+)?)(\s*[KMGT]?[Bb]ps)?$""")

    /** 只保留字母、数字与下划线，避免把用户 id 直接拼进 YAML 名称/标签。 */
    fun sanitizeTagId(id: String): String = id.filter { it.isLetterOrDigit() || it == '_' }

    /** 与 sing-box 生成器一致：逗号、换行分隔；这里额外容忍分号不是值分隔符（插件选项另解析）。 */
    fun splitValues(raw: String): List<String> =
        raw.split(',', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * 归一化网络名（比 E 矩阵的 normalizeNetwork 多保留 h2 与 http 的区别）：
     * http/h2 在 Mihomo 中是两套传输，不能合并。
     */
    fun normalizeNetwork(raw: String): String {
        val value = raw.trim().lowercase(Locale.ROOT)
        return when (value) {
            "", "tcp", "raw" -> "tcp"
            "ws", "websocket" -> "ws"
            "grpc", "gun" -> "grpc"
            "http" -> "http"
            "h2" -> "h2"
            "httpupgrade" -> "httpupgrade"
            "quic" -> "quic"
            "xhttp", "splithttp" -> "xhttp"
            "kcp", "mkcp" -> "kcp"
            else -> value
        }
    }

    fun ipFamily(address: String): Int? {
        val addr = address.trim().removePrefix("[").removeSuffix("]")
        if (addr.isEmpty() || addr.contains('%')) return null
        if (IPV4_REGEX.matches(addr)) {
            val parts = addr.split('.')
            if (parts.size == 4 && parts.all { (it.toIntOrNull() ?: 256) in 0..255 }) return 4
            return null
        }
        if (!addr.contains(':') || !IPV6_CHARS_REGEX.matches(addr)) return null
        if (addr.count { it == ':' } > 7 && !addr.contains("::")) return null
        if (addr.split("::").size > 2) return null
        return try {
            val bytes = InetAddress.getByName(addr).address
            when (bytes.size) {
                4 -> 4
                16 -> 6
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    fun isIpLiteral(value: String): Boolean = ipFamily(value) != null

    fun isValidCidrOrIp(value: String): Boolean {
        val v = value.trim()
        val slash = v.indexOf('/')
        if (slash < 0) return ipFamily(v) != null
        if (v.indexOf('/', slash + 1) >= 0) return false
        val address = v.substring(0, slash)
        val prefix = v.substring(slash + 1).toIntOrNull() ?: return false
        return when (ipFamily(address)) {
            4 -> prefix in 0..32
            6 -> prefix in 0..128
            else -> false
        }
    }

    /** 裸 IP 补全为 /32 或 /128，已有 CIDR 原样返回。 */
    fun normalizeCidr(value: String): String {
        val v = value.trim()
        if (v.contains('/')) return v
        val family = ipFamily(v) ?: return v
        return "$v/" + if (family == 4) "32" else "128"
    }

    /**
     * Hysteria/Hysteria2 端口跳跃列表：`443,20000-30000`（也接受冒号范围）。
     * 归一化为 Mihomo 接受的“逗号 + 短横线”形式；非法返回 null。
     */
    fun normalizePortSpec(raw: String): String? {
        val tokens = raw.split(',', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        val out = ArrayList<String>(tokens.size)
        for (token in tokens) {
            val parts: List<String> = when {
                token.contains('-') -> token.split('-', limit = 2)
                token.contains(':') -> token.split(':', limit = 2)
                else -> listOf(token, token)
            }
            if (parts.size != 2) return null
            val start = parts[0].trim().toIntOrNull() ?: return null
            val end = parts[1].trim().toIntOrNull() ?: return null
            if (start !in 1..65535 || end !in 1..65535 || start > end) return null
            out += if (start == end) "$start" else "$start-$end"
        }
        return out.joinToString(",")
    }

    /** hopInterval（`30s` / `30`）→ 整数秒；要求整秒且大于 0。 */
    fun parseDurationSeconds(raw: String): Int? {
        val v = raw.trim().lowercase(Locale.ROOT).replace(" ", "")
        if (v.isEmpty()) return null
        val match = DURATION_REGEX.matchEntire(v) ?: return null
        val number = match.groupValues[1].toDoubleOrNull() ?: return null
        val unit = match.groupValues[2].ifEmpty { "s" }
        val millis = when (unit) {
            "ms" -> number
            "s" -> number * 1000.0
            "m" -> number * 60_000.0
            "h" -> number * 3_600_000.0
            else -> return null
        }
        if (millis <= 0.0 || millis > Int.MAX_VALUE.toDouble()) return null
        if (millis % 1000.0 != 0.0) return null
        return (millis / 1000.0).toInt()
    }

    /** TUIC heartbeat（毫秒）；无单位按毫秒处理，要求整毫秒且大于 0。 */
    fun parseDurationMs(raw: String): Int? {
        val v = raw.trim().lowercase(Locale.ROOT).replace(" ", "")
        if (v.isEmpty()) return null
        val match = DURATION_REGEX.matchEntire(v) ?: return null
        val number = match.groupValues[1].toDoubleOrNull() ?: return null
        val unit = match.groupValues[2].ifEmpty { "ms" }
        val millis = when (unit) {
            "ms" -> number
            "s" -> number * 1000.0
            "m" -> number * 60_000.0
            "h" -> number * 3_600_000.0
            else -> return null
        }
        if (millis <= 0.0 || millis > Int.MAX_VALUE.toDouble()) return null
        if (millis % 1.0 != 0.0) return null
        return millis.toInt()
    }

    /** Hysteria/Hysteria2 带宽字段：`100` 或 `100 Mbps`，Mihomo StringToBps 接受这两种写法。 */
    fun parseRate(raw: String): String? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        if (!RATE_REGEX.matches(v)) return null
        return v
    }

    /**
     * SIP003 插件选项：`key=value;key2` 形式，裸 key 视为 `true`。
     * key 统一小写；值保留原始大小写；重复 key 以后出现为准。
     */
    fun optionPairs(raw: String): List<Pair<String, String>> {
        if (raw.isBlank()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for (token in raw.split(';', '\n', '\r')) {
            val trimmed = token.trim()
            if (trimmed.isEmpty()) continue
            val idx = trimmed.indexOf('=')
            if (idx < 0) {
                out += trimmed.lowercase(Locale.ROOT) to "true"
            } else {
                val key = trimmed.substring(0, idx).trim().lowercase(Locale.ROOT)
                val value = trimmed.substring(idx + 1).trim()
                if (key.isNotEmpty()) out += key to value
            }
        }
        return out
    }

    /** 解析布尔选项（弱类型，兼容 Clash 的 true/false 与裸标志）。 */
    fun parseBoolish(value: String): Boolean? = when (value.trim().lowercase(Locale.ROOT)) {
        "", "true", "1", "yes", "on" -> true
        "false", "0", "no", "off" -> false
        else -> null
    }

    fun logLevelWire(level: LogLevel): String = logLevelWire(level.wire)

    /**
     * Mihomo log-level：silent / error / warning / info / debug / trace。
     * 复用 [LogLevel.wire]（mihomo 只认 warning，不认 warn）；未知值回退 info，不静默写非法枚举。
     */
    fun logLevelWire(wire: String): String = when (wire.trim().lowercase(Locale.ROOT)) {
        "debug" -> "debug"
        "info" -> "info"
        "warn", "warning" -> "warning"
        "error" -> "error"
        "silent" -> "silent"
        "trace" -> "trace"
        else -> "info"
    }

    fun modeWire(mode: RouteMode): String = when (mode) {
        RouteMode.GLOBAL -> "global"
        RouteMode.RULE -> "rule"
        RouteMode.DIRECT -> "direct"
    }

    fun tunStackWire(stack: TunStack): String = stack.wire

    fun ipv6Global(ipv6Mode: Ipv6Mode): Boolean = ipv6Mode != Ipv6Mode.DISABLED
}
