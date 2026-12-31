package com.yuybox.app.system

import com.yuybox.app.service.ActiveMeta
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.SessionNetwork
import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.core.config.RouteProbeListener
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
        val source = RouteProbeListener(20001, "b".repeat(64))
        val meta = ActiveMeta(routeProbe = source, finalTag = "p_default", network = SessionNetwork(false, emptyList()))
        for (mixed in listOf(false, true)) {
            val settings = enabled.copy(localMixedEnabled = mixed)
            val session = ServiceState.RoutingSession(settings, meta)
            assertEquals(source, session.routeProbe)
            assertEquals(meta.finalTag, session.finalTag)
            assertFalse(session.toString().contains(source.password))
            if (mixed) assertEquals(LocalProxyEndpoint(port = settings.localSocksPort),
                (session.proxy as GeoDataProxyRoute.Ready).endpoint)
            else assertTrue(session.proxy is GeoDataProxyRoute.Unavailable)
            for (other in listOf(settings.copy(routeMode = RouteMode.GLOBAL), settings.copy(routeMode = RouteMode.DIRECT),
                settings.copy(localSocksPort = source.port))) {
                assertEquals(null, ServiceState.RoutingSession(other, meta).routeProbe)
            }
            assertEquals(null, ServiceState.RoutingSession(settings, meta.copy(network = null)).routeProbe)
            assertEquals(null, ServiceState.RoutingSession(settings, meta.copy(routeProbe = null)).routeProbe)
        }
    }
}
