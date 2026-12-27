package com.yuybox.app.logging

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode

object SessionSettingsLog {
    fun describe(settings: AppSettings): String {
        val ipv6 = when (settings.ipv6Mode) {
            Ipv6Mode.DISABLED ->
                "IPv6 mode=disabled by setting: TUN IPv6 disabled; AAAA queries return empty NOERROR (user-selected, not silent)"
            Ipv6Mode.ENABLED ->
                "IPv6 mode=enabled by setting: TUN IPv6 address/routes enabled; AAAA resolved normally"
            Ipv6Mode.PROXY_ONLY ->
                "IPv6 mode=proxy-only by setting: public IPv6 proxied, LAN IPv6 bypassed"
        }
        return "settings: routeMode=${settings.routeMode.name.lowercase()} bypassCn=${settings.bypassCn} bypassLan=${settings.bypassLan} $ipv6"
    }
}
