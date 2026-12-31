package com.yuybox.app.ui.state

import com.yuybox.app.engine.TunFingerprint
import com.yuybox.app.service.ActiveLoadResult
import com.yuybox.app.service.ActiveMeta
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.LanDnsNetworkPolicy
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.SessionNetwork
import com.yuybox.app.service.sessionProbe
import com.yuybox.app.service.testActiveStore
import com.yuybox.app.system.GeoDataProxyRoute
import com.yuybox.app.test.RouteProbeExpected
import com.yuybox.app.test.RouteProbeSample
import com.yuybox.app.test.RouteProbes
import com.yuybox.app.util.ConfigFingerprint
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.config.planRoutingRules
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.LogLevel
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RouteReconnectTest {
    private val engine = KernelEngine.XRAY
    private val settings = AppSettings(defaultEngine = engine, selectedProfileId = "selected", ipv6Mode = Ipv6Mode.AUTO,
        localMixedEnabled = false, routeMode = RouteMode.RULE)
    private val nodes = listOf("selected", "telegram").map { ProxyProfile(it, Protocols.SOCKS, it, "$it.example.org", 443) }
    private val target = OutboundRefs.profile("telegram")
    private val plan = planRoutingRules(emptyList(), RoutingTemplate.FEW, overrides = mapOf(RoutingCategory.TELEGRAM to target))
    private val editor = ConfigRequest(nodes, emptyList(), plan.after, settings.selectedProfileId, settings)

    @Test fun templateSurvivesTwoReconnectionsAndIssuesAuthenticatedConnectWithLocalProxyOff() = runBlocking {
        val wifi = LanDnsNetworkPolicy.Candidate(true, false, true, false, true, listOf(InetAddress.getByName("192.168.42.1")))
        val cell = LanDnsNetworkPolicy.Candidate(false, false, true, true, false, listOf(InetAddress.getByName("10.0.0.53")))
        val vpn = wifi.copy(vpn = true, validated = true)
        val before = SessionNetwork(true, LanDnsNetworkPolicy.select(listOf(wifi, cell)), kernelLogLevel = settings.logLevel)
        val after = SessionNetwork(false, LanDnsNetworkPolicy.select(listOf(wifi.copy(active = false), cell, vpn)))
        assertNotEquals(before.lanDnsServers, after.lanDnsServers)
        val dir = Files.createTempDirectory("route-reconnect").toFile()
        val store = testActiveStore(dir)
        val oldStatus = ServiceState.status.value
        val oldMode = ServiceState.routeMode.value
        val oldEngine = ServiceState.engine.value
        val oldHash = ServiceState.appliedConfigHash.value
        val oldGeneration = ServiceState.appliedGeneration.value
        val oldSession = ServiceState.committedRouting
        val oldTags = ServiceState.profileTags.value
        try {
            for (generation in 1L..2L) {
                ServiceState.status.value = ConnectionStatus.STOPPED
                assertNull(ServiceState.activeRouting())
                ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                    listener.soTimeout = 5000
                    val probe = checkNotNull(sessionProbe(settings, null) { listener.localPort })
                    val request = before.bind(editor, probe)
                    val generated = EngineConfigs.generate(request, engine) as EngineConfigResult.Success
                    store.writeCommitted(ActiveMeta(engine = engine, format = generated.format, finalTag = generated.finalTag,
                        routeProbe = probe, network = before), generated.content, generation)
                    val loaded = store.load() as ActiveLoadResult.Ready
                    val applied = ConfigFingerprint(engine, loaded.meta.format, loaded.config,
                        TunFingerprint.of(engine, request.settings), "geo").hash
                    assertNotEquals(ServiceState.appliedConfigHash.value, applied)
                    ServiceState.commitRouting(settings, loaded.meta)
                    ServiceState.engine.value = engine
                    ServiceState.profileTags.value = generated.profileTags
                    ServiceState.routeMode.value = RouteMode.RULE
                    ServiceState.appliedConfigHash.value = applied
                    ServiceState.appliedGeneration.value = generation
                    ServiceState.status.value = ConnectionStatus.STARTED
                    assertTrue(ServiceState.geoProxyRoute() is GeoDataProxyRoute.Unavailable)
                    val changedFilter = editor.copy(settings = settings.copy(logLevel = LogLevel.DEBUG))
                    val check = changedFilter.forDiagnostics(ServiceState.activeRouting()) { error("must not resample the VPN") }
                    assertEquals(LogLevel.INFO, check.settings.logLevel)
                    assertEquals(LogLevel.DEBUG, changedFilter.forDiagnostics(null) { after }.settings.logLevel)
                    assertSame(loaded.meta.routeProbe, check.platform.routeProbe)
                    assertEquals(Ipv6Mode.ENABLED, check.settings.ipv6Mode)
                    assertEquals(after.lanDnsServers, editor.forDiagnostics(null) { after }.platform.lanDnsServers)
                    fun hash(input: ConfigRequest) = RouteConfigIdentity.generate(input, engine, "geo").hash
                    val expected = hash(check)
                    assertEquals(applied, expected)
                    // Each independent source of drift was sufficient to block the entire run.
                    assertNotEquals(applied, hash(after.copy(ipv6Available = true).bind(editor, probe)))
                    assertNotEquals(applied, hash(before.copy(ipv6Available = false).bind(editor, probe)))
                    assertNotEquals(applied, hash(check.copy(rules = emptyList())))
                    val sample = RouteProbeSample.TELEGRAM
                    val received = FutureTask {
                        listener.accept().use { client ->
                            client.soTimeout = 3000
                            val reader = client.getInputStream().bufferedReader()
                            val first = reader.readLine()
                            val headers = generateSequence { reader.readLine()?.takeIf(String::isNotEmpty) }.toList()
                            val auth = okhttp3.Credentials.basic(probe.username, probe.password)
                            assertTrue(headers.any { it == "Proxy-Authorization: $auth" })
                            client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
                            first
                        }
                    }
                    Thread(received).start()
                    val result = RouteProbes.run(engine, listOf(sample), expected, verifyPeer = { it.port == listener.localPort }) {
                        RouteProbeExpected(target, plan.after.indexOfFirst { it.outbound == target } + 1, generated.profileTags["telegram"])
                    }.single()
                    assertEquals("CONNECT ${sample.host}:443 HTTP/1.1", received.get(6, TimeUnit.SECONDS))
                    assertTrue("HTTPS 不可达" in result.reason) // Real request, deliberately no upstream.
                }
            }
        } finally {
            ServiceState.status.value = oldStatus
            ServiceState.routeMode.value = oldMode
            ServiceState.engine.value = oldEngine
            ServiceState.profileTags.value = oldTags
            ServiceState.appliedGeneration.value = oldGeneration
            ServiceState.appliedConfigHash.value = oldHash
            ServiceState.committedRouting = oldSession
            ServiceState.clearLogs()
            dir.deleteRecursively()
        }
    }
}
