package com.yuybox.app.service

import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.config.resolvedIpv6
import com.yuybox.core.model.LogLevel
import kotlinx.serialization.Serializable

/** Private inputs captured alongside a generated config, kept in the encrypted envelope. */
@Serializable
data class SessionNetwork(
    val ipv6Available: Boolean,
    val lanDnsServers: List<String>,
    /** A tag alone cannot distinguish changed targets or a restored database. Legacy sessions lack this proof. */
    val latencyTargets: Map<String, String> = emptyMap(),
    /** The UI filter may change without reloading the native logger. */
    val kernelLogLevel: LogLevel? = null,
) {
    override fun toString() = "SessionNetwork(ipv6Available=$ipv6Available, dnsCount=${lanDnsServers.size})"

    /** Leave app ownership, selection, rules and data availability on the caller's current snapshot. */
    internal fun bind(request: ConfigRequest, probe: RouteProbeListener?): ConfigRequest = request.copy(
        settings = request.settings.resolvedIpv6(ipv6Available).copy(logLevel = kernelLogLevel ?: request.settings.logLevel),
        platform = request.platform.copy(
            ipv6Available = ipv6Available, lanDnsServers = lanDnsServers, routeProbe = probe,
        ),
    )
}
