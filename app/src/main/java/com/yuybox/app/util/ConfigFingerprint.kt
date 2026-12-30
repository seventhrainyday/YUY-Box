package com.yuybox.app.util

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.model.KernelEngine
import java.util.UUID

/** The full hash is for equality only. Logs use short, process-local identifiers even for DNS and TUN. */
internal class ConfigFingerprint(
    private val engine: KernelEngine,
    format: ConfigFormat,
    config: String,
    tun: String,
    data: String,
) {
    val hash = ConfigHash.of(engine, format, config, tun, data)
    val fields = "format=${format.wire} config=${id(config)} tun=${id(tun)} data=${id(data)}"

    fun applied(generation: Long): String =
        "[route-fingerprint] applied engine=${engine.wire} generation=$generation hash=${id(hash)} $fields"

    companion object {
        private val salt = UUID.randomUUID().toString()
        fun id(value: String?): String = if (value.isNullOrBlank()) "none" else Hashes.sha256Hex("$salt|$value").take(12)

        fun inputs(request: ConfigRequest): String = with(request) {
            "profiles=${profiles.size} groups=${groups.size} rules=${rules.count { it.enabled }} selected=${id(selectedProfileId)} " +
                "ipv6=${settings.ipv6Mode.name} available=${platform.ipv6Available} " +
                "dnsCount=${platform.lanDnsServers.size} dns=${id(platform.lanDnsServers.joinToString())} " +
                "probe=${platform.routeProbe != null} geo=$geoDataAvailable srs=${availableRuleSets.size}"
        }
    }
}
