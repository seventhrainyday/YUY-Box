package com.yuybox.app.service

import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.config.resolvedIpv6
import kotlinx.serialization.Serializable

/** Network inputs that can change solely because the new VPN became the default network. */
@Serializable
data class SessionNetwork(val ipv6Available: Boolean, val lanDnsServers: List<String>) {
    override fun toString() = "SessionNetwork(ipv6Available=$ipv6Available, dnsCount=${lanDnsServers.size})"

    /** Leave app ownership, selection, rules and data availability on the caller's current snapshot. */
    internal fun bind(request: ConfigRequest, probe: RouteProbeListener?): ConfigRequest = request.copy(
        settings = request.settings.resolvedIpv6(ipv6Available),
        platform = request.platform.copy(
            ipv6Available = ipv6Available, lanDnsServers = lanDnsServers, routeProbe = probe,
        ),
    )
}
