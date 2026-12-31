package com.yuybox.app.logging

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode

object SessionSettingsLog {
    fun describe(
        settings: AppSettings,
        configuredMode: Ipv6Mode = settings.ipv6Mode,
        effectiveMode: Ipv6Mode = settings.ipv6Mode,
    ): String {
        val ipv6 = when (configuredMode) {
            Ipv6Mode.AUTO -> when (effectiveMode) {
                Ipv6Mode.ENABLED ->
                    "IPv6 mode=auto (configured, effective=enabled: current network has global IPv6; TUN IPv6 address/routes enabled; AAAA resolved normally)"
                Ipv6Mode.DISABLED ->
                    "IPv6 mode=auto (configured, effective=disabled: no global IPv6 address or default route; TUN IPv6 captured and blocked; AAAA queries return empty NOERROR)"
                else ->
                    "IPv6 mode=auto (configured, effective=${effectiveMode.name.lowercase()}: effective mode was not resolved for this session)"
            }
            Ipv6Mode.DISABLED ->
                "IPv6 mode=disabled by setting: TUN IPv6 captured and blocked; AAAA queries return empty NOERROR"
            Ipv6Mode.ENABLED ->
                "IPv6 mode=enabled by setting: TUN IPv6 address/routes enabled; AAAA resolved normally"
            Ipv6Mode.PROXY_ONLY ->
                "IPv6 mode=proxy-only by setting: public IPv6 proxied, LAN IPv6 bypassed"
        }
        return "settings: routeMode=${settings.routeMode.name.lowercase()} logLevel=${settings.logLevel.wire} bypassCn=${settings.bypassCn} bypassLan=${settings.bypassLan} sniffEnabled=${settings.sniffEnabled} $ipv6"
    }
}
