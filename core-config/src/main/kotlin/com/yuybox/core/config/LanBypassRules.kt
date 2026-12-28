package com.yuybox.core.config

/**
 * 1.0.16 #8：三核 bypassLan（绕过局域网直连）统一的私网段定义。
 *
 * 口径（三核生成器必须共用这里，不允许各写一份私网段表）：
 * - IPv4：RFC1918（10.0.0.0/8、172.16.0.0/12、192.168.0.0/16）+ 链路本地（169.254.0.0/16）；
 * - IPv6：ULA（fc00::/7）+ 链路本地（fe80::/10）。
 *
 * 明确**不含**：0.0.0.0/8、127.0.0.0/8、100.64.0.0/10（CGNAT）、198.18.0.0/15（FakeIP 段，由三核
 * 各自的安全 REJECT/block 规则在 bypassLan 之前处理，绝不 DIRECT）、文档/组播等其余段。
 * 直连规则只在 RULE 模式生成；GLOBAL/DIRECT 模式不生成（全部流量走选中出站或直连）。
 */
internal object LanBypassRules {
    /** RFC1918 + 链路本地 IPv4；顺序即三核输出顺序（先 RFC1918 再链路本地）。 */
    val IPV4: List<String> = listOf(
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "169.254.0.0/16",
    )

    /** IPv6 ULA + 链路本地。 */
    val IPV6: List<String> = listOf("fc00::/7", "fe80::/10")

    /** 按 IPv6 开关返回本次应直连的私网段：IPv4 始终输出，IPv6 仅在未禁用时输出。 */
    fun ranges(ipv6Enabled: Boolean): List<String> = if (ipv6Enabled) IPV4 + IPV6 else IPV4
}
