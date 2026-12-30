package com.yuybox.app.engine

import com.yuybox.core.model.Ipv6Mode

/** DISABLED 仍接管整个 IPv6 地址族，由内核的 ::/0 拒绝规则丢弃，绝不经物理网络绕过。 */
internal fun TunRequest.withIpv6Capture(mode: Ipv6Mode): TunRequest = when (mode) {
    Ipv6Mode.DISABLED -> copy(
        ipv6Addresses = ipv6Addresses.ifEmpty { listOf(Cidr("fdfe:dcba:9876::1", 126)) },
        ipv6Routes = listOf(Cidr("::", 0)),
        ipv6ExcludeRoutes = emptyList(),
        dnsServers = dnsServers.filterNot { ':' in it },
    )
    // 仅代理模式可能把 ULA 和链路本地地址排除在 TUN 之外，不向系统提供落在旁路的 v6 DNS。
    Ipv6Mode.PROXY_ONLY -> copy(dnsServers = dnsServers.filterNot { ':' in it })
    else -> this
}

/** fc00::/7 减 fc00::/18（FakeIP）：从第 8 位至 18 位依次取兄弟前缀，再排除链路本地。 */
internal val localIpv6ExclusionsWithoutFakeIp = listOf(
    Cidr("fc00:4000::", 18), Cidr("fc00:8000::", 17), Cidr("fc01::", 16), Cidr("fc02::", 15),
    Cidr("fc04::", 14), Cidr("fc08::", 13), Cidr("fc10::", 12), Cidr("fc20::", 11),
    Cidr("fc40::", 10), Cidr("fc80::", 9), Cidr("fd00::", 8), Cidr("fe80::", 10),
)
