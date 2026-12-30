package com.yuybox.app.system

import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoDataUpdatePolicyTest {
    private val enabled = AppSettings(localMixedEnabled = true)

    private fun unavailable(settings: AppSettings, reason: String) {
        val route = GeoDataUpdatePolicy.proxy(settings)
        assertTrue(route is GeoDataProxyRoute.Unavailable)
        assertTrue((route as GeoDataProxyRoute.Unavailable).reason.contains(reason))
    }

    @Test fun proxyCannotClaimProxyPathInDirectMode() =
        unavailable(enabled.copy(routeMode = RouteMode.DIRECT), "直连模式")

    @Test fun proxyRequestedWithoutLocalInboundIsUnavailable() =
        unavailable(AppSettings(), "本地 SOCKS/HTTP 入站未开启")

    @Test fun proxyRequestedWithInvalidPortIsUnavailable() {
        for (port in listOf(0, 65536)) unavailable(enabled.copy(localSocksPort = port), "端口")
    }

    @Test fun missingAuthenticationIsNotSilentlyDropped() {
        unavailable(enabled.copy(lanShareEnabled = true, lanUsername = "u"), "认证信息")
        unavailable(enabled.copy(lanShareEnabled = true, lanPassword = "p"), "认证信息")
    }

    @Test fun proxyReadyUsesLocalMixedInboundEndpointAndOnlyActiveLanAuth() {
        val settings = enabled.copy(lanUsername = "sample-user", lanPassword = "p")
        val plain = GeoDataUpdatePolicy.proxy(settings) as GeoDataProxyRoute.Ready
        assertEquals(LocalProxyEndpoint(port = settings.localSocksPort), plain.endpoint)
        val authed = GeoDataUpdatePolicy.proxy(settings.copy(lanShareEnabled = true)) as GeoDataProxyRoute.Ready
        assertEquals(plain.endpoint.copy(username = settings.lanUsername, password = settings.lanPassword), authed.endpoint)
        assertFalse(authed.toString().contains(settings.lanUsername))
    }

    @Test fun diagnosticsUseOnlyThePrivateListenerOfTheCommittedRuleSession() {
        val source = com.yuybox.core.config.RouteProbeListener(20001, "b".repeat(64))
        val ready = GeoDataUpdatePolicy.proxy(enabled, source, "p_default") as GeoDataProxyRoute.Ready
        assertEquals(source, ready.routeProbe)
        assertEquals("p_default", ready.finalTag)
        assertEquals(null, ready.endpoint.password)
        assertFalse(ready.toString().contains(source.password))
        for (other in listOf(enabled.copy(routeMode = RouteMode.GLOBAL), enabled.copy(localSocksPort = source.port))) {
            assertEquals(null, (GeoDataUpdatePolicy.proxy(other, source) as GeoDataProxyRoute.Ready).routeProbe)
        }
        assertEquals(null, (GeoDataUpdatePolicy.proxy(enabled) as GeoDataProxyRoute.Ready).routeProbe)
        assertTrue(GeoDataUpdatePolicy.proxy(AppSettings(), source, "p_default") is GeoDataProxyRoute.Unavailable)
    }
}
