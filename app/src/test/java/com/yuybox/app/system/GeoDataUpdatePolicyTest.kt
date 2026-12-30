package com.yuybox.app.system

import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.core.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoDataUpdatePolicyTest {
    @Test fun proxyCannotClaimProxyPathInDirectMode() {
        val result = GeoDataUpdatePolicy.route(AppSettings(localMixedEnabled = true,
            geoDataUpdateViaProxy = true, routeMode = com.yuybox.core.model.RouteMode.DIRECT), connected = true)
        assertTrue(result is GeoDataProxyRoute.Unavailable)
        assertTrue((result as GeoDataProxyRoute.Unavailable).reason.contains("直连模式"))
    }

    @Test
    fun defaultIsDirectEvenWhenConnected() {
        assertEquals(
            GeoDataProxyRoute.Direct,
            GeoDataUpdatePolicy.route(AppSettings(), connected = true),
        )
        assertEquals("route=direct endpoint=direct", GeoDataUpdatePolicy.logPath(GeoDataProxyRoute.Direct))
    }

    @Test
    fun proxyRequestedWithoutLocalInboundIsUnavailable() {
        val route = GeoDataUpdatePolicy.route(
            AppSettings(geoDataUpdateViaProxy = true, localMixedEnabled = false),
            connected = true,
        )
        assertTrue(route is GeoDataProxyRoute.Unavailable)
        val reason = (route as GeoDataProxyRoute.Unavailable).reason
        assertTrue(reason.contains("本地 SOCKS/HTTP 入站未开启"))
        assertTrue(reason.contains("不回退直连"))
    }

    @Test
    fun proxyRequestedWhileDisconnectedIsUnavailable() {
        val route = GeoDataUpdatePolicy.route(
            AppSettings(geoDataUpdateViaProxy = true, localMixedEnabled = true),
            connected = false,
        )
        assertTrue(route is GeoDataProxyRoute.Unavailable)
        assertTrue((route as GeoDataProxyRoute.Unavailable).reason.contains("未连接代理"))
    }

    @Test
    fun proxyRequestedWithInvalidPortIsUnavailable() {
        val route = GeoDataUpdatePolicy.route(
            AppSettings(geoDataUpdateViaProxy = true, localMixedEnabled = true, localSocksPort = 0),
            connected = true,
        )
        assertTrue(route is GeoDataProxyRoute.Unavailable)
        assertTrue((route as GeoDataProxyRoute.Unavailable).reason.contains("端口"))
    }

    @Test
    fun proxyReadyUsesLocalMixedInboundEndpointAndOptionalLanAuth() {
        val route = GeoDataUpdatePolicy.route(
            AppSettings(geoDataUpdateViaProxy = true, localMixedEnabled = true, localSocksPort = 2080),
            connected = true,
        )
        assertEquals(
            GeoDataProxyRoute.Ready(LocalProxyEndpoint(host = "127.0.0.1", port = 2080)),
            route,
        )
        assertEquals("route=proxy endpoint=127.0.0.1:2080", GeoDataUpdatePolicy.logPath(route))

        val authed = GeoDataUpdatePolicy.route(
            AppSettings(
                geoDataUpdateViaProxy = true,
                localMixedEnabled = true,
                localSocksPort = 2081,
                lanShareEnabled = true,
                lanUsername = "u",
                lanPassword = "p",
            ),
            connected = true,
        )
        assertEquals(
            GeoDataProxyRoute.Ready(
                LocalProxyEndpoint(host = "127.0.0.1", port = 2081, username = "u", password = "p"),
            ),
            authed,
        )
    }

    @Test
    fun unavailablePathIsLabelledAsProxyNotDirect() {
        val path = GeoDataUpdatePolicy.logPath(GeoDataProxyRoute.Unavailable("x"))
        assertTrue(path.contains("route=proxy"))
        assertFalse(path.contains("route=direct"))
    }
}
