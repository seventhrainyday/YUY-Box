package com.yuybox.app.system

import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.core.model.AppSettings

/**
 * geodata 下载（geosite.dat/geoip.dat 主文件与 .sha256 边车）的路径选择：
 * - 默认 [Direct]（直连）；
 * - 用户在设置里开启 `geoDataUpdateViaProxy` 后走 [Ready]：经当前代理的本地 mixed HTTP 入站
 *   （127.0.0.1:localSocksPort，与订阅下载的 `SubscriptionHttpClients.viaProxy` 同一入口）；
 * - 已要求经代理但本地入口不可用（未连接 / 本地入站未开启 / 端口无效）时返回 [Unavailable]，
 *   由 updater 明确失败并标注 `route=proxy endpoint=unavailable`，绝不悄悄回退直连。
 */
sealed interface GeoDataProxyRoute {
    /** 直连（默认路径）。 */
    data object Direct : GeoDataProxyRoute

    /** 经当前代理的本地 mixed HTTP 入口。 */
    data class Ready(val endpoint: LocalProxyEndpoint) : GeoDataProxyRoute

    /** 要求经代理但本地入口不可用：必须明确失败，不回退直连。 */
    data class Unavailable(val reason: String) : GeoDataProxyRoute
}

object GeoDataUpdatePolicy {
    const val NO_PROXY_FALLBACK_NOTE = "已开启 geodata 经代理更新，本地入口不可用时不回退直连"
    const val FIRST_INSTALL_PROXY_HINT =
        "；新装首次下载如已开启经代理：可先关闭经代理用直连下载，或临时切换 sing-box（不需要 geodata）连接成功后再更新"

    fun route(settings: AppSettings, connected: Boolean): GeoDataProxyRoute {
        if (!settings.geoDataUpdateViaProxy) return GeoDataProxyRoute.Direct
        if (settings.routeMode == com.yuybox.core.model.RouteMode.DIRECT) {
            return GeoDataProxyRoute.Unavailable("已开启 geodata 经代理更新，但当前是直连模式；请先切换规则或全局代理模式（$NO_PROXY_FALLBACK_NOTE）")
        }
        if (!settings.localMixedEnabled) {
            return GeoDataProxyRoute.Unavailable(
                "已开启 GeoIP/GeoSite 经代理更新，但本地 SOCKS/HTTP 入站未开启；" +
                    "请先在设置中开启本地入站并连接后再更新（$NO_PROXY_FALLBACK_NOTE$FIRST_INSTALL_PROXY_HINT）",
            )
        }
        val port = settings.localSocksPort
        if (port !in 1..65535) {
            return GeoDataProxyRoute.Unavailable(
                "经代理更新 GeoIP/GeoSite 失败：本地入站端口设置无效（$port）；" +
                    "请在设置中修正端口（$NO_PROXY_FALLBACK_NOTE）",
            )
        }
        if (!connected) {
            return GeoDataProxyRoute.Unavailable(
                "已开启 GeoIP/GeoSite 经代理更新，但当前未连接代理，本地入口 127.0.0.1:$port 尚未就绪；" +
                    "请先连接后再更新（$NO_PROXY_FALLBACK_NOTE$FIRST_INSTALL_PROXY_HINT）",
            )
        }
        val useAuth = settings.lanShareEnabled && settings.lanUsername.isNotBlank()
        return GeoDataProxyRoute.Ready(
            LocalProxyEndpoint(
                host = "127.0.0.1",
                port = port,
                username = if (useAuth) settings.lanUsername else null,
                password = if (useAuth) settings.lanPassword.takeIf { it.isNotBlank() } else null,
            ),
        )
    }

    /** 日志/错误里标注实际流量路径（direct 或 proxy + 本地入口地址）。 */
    fun logPath(route: GeoDataProxyRoute): String = when (route) {
        GeoDataProxyRoute.Direct -> "route=direct endpoint=direct"
        is GeoDataProxyRoute.Ready -> "route=proxy endpoint=${route.endpoint.address}"
        is GeoDataProxyRoute.Unavailable -> "route=proxy endpoint=unavailable"
    }
}
