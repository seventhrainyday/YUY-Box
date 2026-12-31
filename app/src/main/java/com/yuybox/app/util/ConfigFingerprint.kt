package com.yuybox.app.util

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.model.KernelEngine

/** Generation and application can straddle a kernel restart. Only compare the full hash in memory.
 * Process-local field IDs would look different across a restart, and stable IDs could expose DNS or TUN values.
 */
internal class ConfigFingerprint(
    private val engine: KernelEngine,
    private val format: ConfigFormat,
    config: String,
    tun: String,
    data: String,
) {
    val hash = ConfigHash.of(engine, format, config, tun, data)

    fun applied(generation: Long): String =
        "[route-fingerprint] applied engine=${engine.wire} generation=$generation format=${format.wire}"

    companion object {
        fun generated(engine: KernelEngine, format: ConfigFormat, request: ConfigRequest): String =
            "[route-fingerprint] generated engine=${engine.wire} format=${format.wire} ${inputs(request)}"

        fun inputs(request: ConfigRequest): String = with(request) {
            "profiles=${profiles.size} groups=${groups.size} rules=${rules.count { it.enabled }} " +
                "ipv6=${settings.ipv6Mode.name} available=${platform.ipv6Available} " +
                "dnsCount=${platform.lanDnsServers.size} " +
                "probe=${platform.routeProbe != null} geo=$geoDataAvailable srs=${availableRuleSets.size}"
        }
    }
}
