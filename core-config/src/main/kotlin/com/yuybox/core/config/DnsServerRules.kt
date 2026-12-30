package com.yuybox.core.config

import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsServerConfig

/**
 * 三内核统一的 DNS 服务器 host/port/path 规范化与校验。
 *
 * - host：去掉方括号后只允许 IP 字面量 / 主机名字符，拒绝空白、`/`、`?`、`#`、`@` 等元字符；
 * - path：DoH 路径统一补前导 `/`，拒绝空白与控制字符；
 * - port：0 表示协议默认端口，其余必须在 1..65535。
 */
internal object DnsServerRules {
    /** 局域网域名常驻过滤（三内核一致）：规则/全局/直连模式都直连，避免 LAN 名字落入代理或 FakeIP。 */
    val LAN_DOMAIN_SUFFIXES = listOf("lan", "local", "home.arpa", "internal", "localhost")

    /** 只接受真实私网 DNS；公网/环回/假 IP 不得成为局域网名称的明文上游。IPv6 scope 地址另需平台绑定，暂不接受。 */
    fun lanServers(platform: ConfigPlatform, ipv6Enabled: Boolean): List<String> =
        platform.lanDnsServers.map(::normalizeHost).filter { host ->
            isIpLiteral(host) && !FakeIpRangeGuard.overlapsFakeIpRange(host) &&
                (LanBypassRules.IPV4.any { FakeIpRangeGuard.containsAddress(it, host) } ||
                    (ipv6Enabled && FakeIpRangeGuard.containsAddress("fc00::/7", host)))
        }.distinct()

    fun isLanDomain(value: String): Boolean {
        val domain = value.trim().lowercase().trimEnd('.').removePrefix("+.").removePrefix("*.").trimStart('.')
        return LAN_DOMAIN_SUFFIXES.any { domain == it || domain.endsWith(".$it") }
    }

    /** DNS 关键字规则禁止的前缀（防止把关键字注入成 geosite:/regexp: 等匹配器）。 */
    val DNS_RULE_PREFIXES = listOf(
        "geosite:", "geoip:", "regexp:", "domain:", "full:", "keyword:", "ext:", "include:",
    )

    fun isSafeDnsKeyword(raw: String): Boolean {
        val v = raw.trim().lowercase()
        if (v.isEmpty() || v.any { it.isWhitespace() }) return false
        return DNS_RULE_PREFIXES.none { v.startsWith(it) }
    }

    private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val IPV6_CHARS_REGEX = Regex("""^[0-9a-fA-F:.]+$""")
    private val HOST_CHARS_REGEX = Regex("""^[A-Za-z0-9._\-:\[\]]+$""")

    fun normalizeHost(raw: String): String =
        raw.trim().removePrefix("[").removeSuffix("]").trim()

    fun isValidHost(raw: String): Boolean {
        val host = normalizeHost(raw)
        if (host.isEmpty()) return false
        if (!HOST_CHARS_REGEX.matches(host)) return false
        if (host.startsWith(".") || host.endsWith(".") || host.contains("..")) return false
        if (!host.contains(':') && host.split('.').any { it.length > 63 }) return false
        return true
    }

    fun isIpLiteral(raw: String): Boolean = FakeIpRangeGuard.isIpLiteral(raw)

    fun hostForUrl(raw: String): String {
        val host = normalizeHost(raw)
        return if (host.contains(':')) "[$host]" else host
    }

    fun defaultPort(protocol: DnsProtocol): Int = when (protocol) {
        DnsProtocol.UDP, DnsProtocol.TCP -> 53
        DnsProtocol.TLS, DnsProtocol.QUIC -> 853
        DnsProtocol.HTTPS -> 443
    }

    fun resolvePort(config: DnsServerConfig): Int =
        if (config.port == 0) defaultPort(config.protocol) else config.port

    fun isValidPort(port: Int): Boolean = port in 0..65535

    /** DoH path 规范化；空白/控制字符/查询串返回 null。 */
    fun normalizePath(raw: String): String? {
        val path = raw.trim()
        if (path.isEmpty()) return "/dns-query"
        if (path.any { it.isWhitespace() || it.isISOControl() || it == '?' || it == '#' }) return null
        return if (path.startsWith("/")) path else "/$path"
    }

    /** 供生成器复用的 IPv6 URL 方括号包装（调用方已 normalizeHost）。 */
    fun bracketIfIpv6(host: String): String = if (host.contains(':')) "[$host]" else host
}
