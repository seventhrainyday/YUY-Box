package com.yuybox.app.system

import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteMode

/** Only a committed, running engine can supply an endpoint. Never infer one from a pending edit. */
internal sealed interface GeoDataProxyRoute {
    data object Disconnected : GeoDataProxyRoute
    class Ready(
        val endpoint: LocalProxyEndpoint,
        val routeProbe: RouteProbeListener? = null,
        val finalTag: String = "",
    ) : GeoDataProxyRoute
    data class Unavailable(val reason: String, val issue: GeoDataIssue = GeoDataIssue.INBOUND) : GeoDataProxyRoute
}

enum class GeoDataPath { SYSTEM, DIRECT, PROXY, SYSTEM_THEN_PROXY }

internal object GeoDataUpdatePolicy {
    fun proxy(settings: AppSettings, routeProbe: RouteProbeListener? = null, finalTag: String = ""): GeoDataProxyRoute {
        if (settings.routeMode == RouteMode.DIRECT) {
            return GeoDataProxyRoute.Unavailable("当前是直连模式，请切换规则或全局代理模式", GeoDataIssue.DIRECT_MODE)
        }
        if (!settings.localMixedEnabled) {
            return GeoDataProxyRoute.Unavailable("本地 SOCKS/HTTP 入站未开启，请在设置中开启并连接后再更新")
        }
        if (settings.localSocksPort !in 1..65535) {
            return GeoDataProxyRoute.Unavailable("本地入站端口设置无效")
        }
        if (settings.lanShareEnabled && (settings.lanUsername.isBlank() || settings.lanPassword.isBlank())) {
            return GeoDataProxyRoute.Unavailable("本地入站认证信息不完整")
        }
        return GeoDataProxyRoute.Ready(
            LocalProxyEndpoint(
                port = settings.localSocksPort,
                username = settings.lanUsername.takeIf { settings.lanShareEnabled },
                password = settings.lanPassword.takeIf { settings.lanShareEnabled },
            ),
            routeProbe = routeProbe?.takeIf { settings.routeMode == RouteMode.RULE && it.port != settings.localSocksPort },
            finalTag = finalTag,
        )
    }
}
