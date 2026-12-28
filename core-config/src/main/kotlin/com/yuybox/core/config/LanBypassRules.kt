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
 *
 * 1.0.16 追加审计：IPv6 ULA `fc00::/7` 仍覆盖 sing-box FakeIP 池 `fc00::/18`（三核 FakeIP 安全
 * block/REJECT 规则都排在 bypassLan 之前，所以 bypassLan 自身不需要再切分）。但**排在 FakeIP 之前的
 * 直连旁路**（Xray 私有 IP:53 → direct）必须用 [dnsBypassRanges] 挖掉 FakeIP 段，不能直接用 [ranges]。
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

    /** 三核 FakeIP 假 IP 段：IPv4 198.18.0.0/15；IPv6 含 sing-box 池 fc00::/18 与 Xray 当前内核池 2001:2::/48。 */
    val FAKE_IP_V4: List<String> = listOf("198.18.0.0/15")
    val FAKE_IP_V6: List<String> = listOf("fc00::/18", "2001:2::/48")

    /**
     * IPv6 ULA `fc00::/7` 挖掉 FakeIP `fc00::/18` 后的补集前缀（与 sing-box PROXY_ONLY TUN 排除列表同一份切分）。
     * 各前缀互不重叠，并集恰为 `fc00::/7 - fc00::/18`。
     */
    val IPV6_ULA_WITHOUT_FAKEIP: List<String> = listOf(
        "fc00:4000::/18", "fc00:8000::/17", "fc01::/16", "fc02::/15", "fc04::/14",
        "fc08::/13", "fc10::/12", "fc20::/11", "fc40::/10", "fc80::/9", "fd00::/8",
    )

    /** 按 IPv6 开关返回本次应直连的私网段：IPv4 始终输出，IPv6 仅在未禁用时输出。 */
    fun ranges(ipv6Enabled: Boolean): List<String> = if (ipv6Enabled) IPV4 + IPV6 else IPV4

    /**
     * 1.0.16 追加审计：Xray「私有 IP:53 → direct」DNS 直连旁路用的私网段。
     *
     * 与 [ranges] 同源但**挖掉 FakeIP 段**：IPv4 的 198.18.0.0/15 本就不在 [IPV4] 中（仍显式过滤），
     * IPv6 的 `fc00::/7` 覆盖 FakeIP `fc00::/18`，必须换成 [IPV6_ULA_WITHOUT_FAKEIP]；同时剔除
     * 2001:2::/48（Xray 当前内核 IPv6 假池）。调用方仍须把该规则排在 FakeIP blackhole 之后（双保险）。
     */
    fun dnsBypassRanges(ipv6Enabled: Boolean): List<String> {
        val out = ArrayList<String>()
        out += IPV4.filterNot { it in FAKE_IP_V4 }
        if (ipv6Enabled) {
            out += IPV6_ULA_WITHOUT_FAKEIP
            out += "fe80::/10"
        }
        return out.filterNot { it in FAKE_IP_V4 || it in FAKE_IP_V6 }
    }
}
