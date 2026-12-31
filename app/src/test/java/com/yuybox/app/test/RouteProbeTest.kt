package com.yuybox.app.test

import com.yuybox.app.service.ActiveMeta
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.ConnectionView
import com.yuybox.app.service.LogLine
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.SessionNetwork
import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.app.system.GeoDataProxyRoute
import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.config.RouteProbeSource
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RouteProbeTest {
    @Test fun fixedSamplesCoverConfiguredPublicCategoriesWithoutDialingPastedHosts() {
        val all = RoutingCategory.entries.map { RouteRule(it.name, RuleType.GEOSITE, it.sites) }
        val samples = RouteProbes.samples(all + RouteRule("untrusted", RuleType.DOMAIN, "private.example"))
        assertEquals(RoutingCategory.entries.filterNot { it.sensitive || it == RoutingCategory.PRIVATE }.toSet(),
            samples.mapNotNull { it.category }.toSet())
        assertEquals(samples.size, samples.distinctBy { it.host }.size)
        assertFalse(samples.any { it.host == "private.example" })
        val minimum = RouteProbes.samples(all.map { it.copy(enabled = false) })
        assertEquals(listOf("EXIT", "YOUTUBE", "TELEGRAM", "GOOGLE", "CHINA", "GFW"), minimum.map { it.name })
    }

    @Test fun exactSocketAndAuthorityRequiredForAllThreeEngines() {
        val source = "127.1.2.3:53124"
        val host = "unit.example"
        val logs = mapOf(
            KernelEngine.SING_BOX to listOf(
                "[12 3ms] inbound/http[route-probe]: inbound connection from $source",
                "[12 3ms] inbound/http[route-probe]: inbound connection to $host:443",
                "[13 3ms] outbound/direct[direct]: outbound connection to $host:443",
                "[12 5ms] outbound/socks[p_a]: outbound connection to $host:443",
            ),
            KernelEngine.XRAY to listOf("2026/12/30 from $source accepted //$host:443 [route-probe -> p_a]"),
            KernelEngine.MIHOMO to listOf("[TCP] $source --> $host:443 match Domain($host) using p_a"),
        )
        for ((engine, lines) in logs) {
            assertEquals(setOf("p_a"), RouteProbeEvidence.fromLogs(engine, lines, source, host))
            assertTrue(RouteProbeEvidence.fromLogs(engine, lines, source.dropLast(1), host).isEmpty())
            assertTrue(RouteProbeEvidence.fromLogs(engine, lines, source, "wrong.example").isEmpty())
            assertTrue(RouteProbeEvidence.fromLogs(engine, lines + lines.last().replace("p_a", "p_b"), source, host).isEmpty())
        }
    }

    @Test fun nativeEvidenceKeepsTheRoutedGroupDistinctFromItsSelectedMember() {
        val source = "127.1.2.3:53000"
        val host = "unit.example"
        val context = listOf(
            "[7 1ms] inbound/http[route-probe]: inbound connection from $source",
            "[7 1ms] inbound/http[route-probe]: [test] inbound connection to $host:443",
        )
        fun sing(vararg lines: String) = RouteProbeEvidence.fromLogs(KernelEngine.SING_BOX, context + lines, source, host)
        val member = "[7 1ms] outbound/socks[p_one]: outbound connection to $host:443"
        val reject = "[7 1ms] router: match[4] domain=$host => reject"
        assertEquals(setOf("block"), sing(reject))
        assertTrue(sing(reject, member).isEmpty())
        assertTrue(sing("[7 1ms] router: connection closed: rejected").isEmpty())
        assertTrue(sing(member, "[7 1ms] inbound/http[route-probe]: inbound connection to other.example:443").isEmpty())
        assertEquals(setOf("g_pool"), sing("[7 1ms] router: match[4] domain=$host => route(g_pool)", member))
        val clash = listOf("[TCP] $source(uid=1234) --> $host:443 match Domain($host) using g_pool[p_one]")
        assertEquals(setOf("g_pool"), RouteProbeEvidence.fromLogs(KernelEngine.MIHOMO, clash, source, host))
    }

    @Test fun connectionsMustBeFreshFromThePrivateListenerAndMatchPortAndSource() {
        val source = "127.1.2.3:53000"
        val host = "unit.example"
        val view = ConnectionView("new", "tcp", source, "$host:443", "", host, "tls", "route-probe", "p_one", "", "",
            listOf("p_one", "g_pool"), -1, "", 0, 0, 0, 0, 0, 0)
        fun observed(vararg items: ConnectionView) = RouteProbeEvidence.fromConnections(
            KernelEngine.SING_BOX, items.toList(), setOf("old"), source, host,
        )
        assertEquals(setOf("g_pool"), observed(view))
        assertTrue(observed(view, view.copy(id = "also-new")).isEmpty())
        assertTrue(observed(view.copy(id = "old"), view.copy(inbound = "mixed-in"), view.copy(inbound = "tun-in"), view.copy(network = "udp"),
            view.copy(destination = "$host:8443"), view.copy(source = source.dropLast(1))).isEmpty())
        assertTrue(observed(view.copy(outbound = "p_other")).isEmpty())
    }

    private fun session(probe: RouteProbeListener?, mixed: Boolean = false) = ServiceState.RoutingSession(
        AppSettings(localMixedEnabled = mixed, localSocksPort = 12345),
        ActiveMeta(engine = KernelEngine.MIHOMO, finalTag = "p_default", routeProbe = probe,
            network = SessionNetwork(false, emptyList())),
    )

    private fun withRunningEngine(block: suspend (KernelEngine) -> Unit) = runBlocking {
        val oldStatus = ServiceState.status.value
        val oldMode = ServiceState.routeMode.value
        val oldProxy = ServiceState.committedRouting
        val oldHash = ServiceState.appliedConfigHash.value
        val oldEngine = ServiceState.engine.value
        try {
            ServiceState.status.value = ConnectionStatus.STARTED
            ServiceState.routeMode.value = RouteMode.RULE
            ServiceState.engine.value = KernelEngine.MIHOMO
            ServiceState.committedRouting = session(RouteProbeListener(20001, "a".repeat(64)))
            ServiceState.appliedConfigHash.value = "live"
            block(KernelEngine.MIHOMO)
        } finally {
            ServiceState.status.value = oldStatus
            ServiceState.routeMode.value = oldMode
            ServiceState.committedRouting = oldProxy
            ServiceState.appliedConfigHash.value = oldHash
            ServiceState.engine.value = oldEngine
            ServiceState.clearLogs()
        }
    }

    @Test fun skippedProbeLogsAllSamplesOnceAtInfoEvenWithStrictFilter() = withRunningEngine { engine ->
        val samples = listOf(RouteProbeSample.EXIT, RouteProbeSample.YOUTUBE, RouteProbeSample.EXIT)
        val old = ServiceState.logLevelThreshold
        try {
            ServiceState.configureLogs(500, ServiceState.LEVEL_ERROR)
            val baseline = ServiceState.logs.value.lastOrNull()?.id ?: 0L
            val results = RouteProbes.run(engine, samples, "stale") { error("not expected") }
            assertEquals(2, results.size)
            val log = ServiceState.logs.value.single { it.id > baseline }
            assertTrue(log.pinned)
            assertEquals(ServiceState.LEVEL_INFO, log.level)
            assertEquals("[route-probe] engine=mihomo EXIT=WARNING YOUTUBE=WARNING", log.message)
        } finally {
            ServiceState.configureLogs(500, old)
        }
    }

    @Test fun cancelledOrAbortedProbeNeverClaimsResultsOrLogsTheException() = withRunningEngine { engine ->
        for ((exception, status) in listOf(CancellationException("private detail") to "CANCELLED",
            IllegalStateException("private detail") to "ABORTED")) {
            val failure = runCatching {
                RouteProbes.run(engine, listOf(RouteProbeSample.EXIT), "live") { throw exception }
            }.exceptionOrNull()
            assertEquals(exception.javaClass, failure?.javaClass)
            val summary = ServiceState.logs.value.last()
            assertTrue(summary.pinned)
            assertEquals(ServiceState.LEVEL_INFO, summary.level)
            assertEquals("[route-probe] engine=mihomo status=$status samples=1", summary.message)
        }
    }

    @Test fun missingOrStaleConfigNeverReachesTheNetwork() = withRunningEngine { engine ->
        for (hash in listOf(null, "", "pending")) {
            val result = RouteProbes.run(engine, listOf(RouteProbeSample.EXIT), hash) { error("stale config") }.single()
            assertEquals(RouteProbeLevel.WARNING, result.level)
            assertTrue("未发送" in result.reason)
            val node = RouteNodeChecks.run(emptyList(), emptyList(), emptyList(), AppSettings(defaultEngine = engine), hash).single()
            assertEquals(RouteProbeLevel.WARNING, node.level)
            assertTrue("未探测" in node.reason)
            for (message in listOf(result.reason, node.reason)) {
                assertEquals(hash.isNullOrBlank(), "无法生成自检配置指纹" in message)
                assertEquals(!hash.isNullOrBlank(), "不一致" in message)
            }
        }
        val changed = RouteProbes.run(engine, listOf(RouteProbeSample.EXIT), "live") {
            ServiceState.appliedConfigHash.value = "reloaded"
            null
        }.single()
        assertEquals(RouteProbeLevel.WARNING, changed.level)
        assertTrue("作废" in changed.reason)
    }

    @Test fun legacyOrConflictingListenerNeverFallsBackToThePublicProxy() = withRunningEngine { engine ->
        for (probe in listOf(null, RouteProbeListener(12345, "b".repeat(64)))) {
            ServiceState.committedRouting = session(probe, mixed = true)
            assertTrue(ServiceState.geoProxyRoute() is GeoDataProxyRoute.Ready)
            val result = RouteProbes.run(engine, listOf(RouteProbeSample.EXIT), "live") { error("unavailable") }.single()
            assertTrue("未发送" in result.reason && "重新连接" in result.reason && "入站" !in result.reason)
            assertEquals(RouteProbeLevel.WARNING, result.level)
        }
    }

    @Test fun currentSessionNeedsAFreshSocketVerdictAndWritesOnlySafeAttribution() = withRunningEngine { engine ->
        val sample = RouteProbeSample.ADS
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            val probe = RouteProbeListener(listener.localPort, "a".repeat(64))
            ServiceState.committedRouting = session(probe)
            assertTrue(ServiceState.geoProxyRoute() is GeoDataProxyRoute.Unavailable)
            val addresses = mutableSetOf<String>()
            repeat(2) {
                val accepted = FutureTask {
                    listener.accept().use { client ->
                        client.soTimeout = 3_000
                        val lines = client.getInputStream().bufferedReader()
                        val connect = lines.readLine()
                        val headers = generateSequence { lines.readLine()?.takeIf(String::isNotEmpty) }.toList()
                        val auth = okhttp3.Credentials.basic(probe.username, probe.password)
                        assertTrue(headers.any { it == "Proxy-Authorization: $auth" })
                        val address = checkNotNull(client.inetAddress.hostAddress)
                        assertTrue(RouteProbeSource.valid(address))
                        val source = address + ":" + client.port
                        assertEquals("CONNECT " + sample.host + ":443 HTTP/1.1", connect)
                        client.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray())
                        // Verify the first record inside the authenticated tunnel, not just its port.
                        val tls = DataInputStream(client.getInputStream())
                        assertEquals(22, tls.readUnsignedByte()) // TLS handshake
                        assertEquals(3, tls.readUnsignedByte()) // record version major
                        tls.readUnsignedByte()
                        assertTrue(tls.readUnsignedShort() >= 4)
                        assertEquals(1, tls.readUnsignedByte()) // ClientHello
                        val line = "[TCP] $source --> " + sample.host + ":443 match Domain using REJECT"
                        ServiceState.appendLogs(listOf(LogLine(1, ServiceState.LEVEL_INFO, "info", line)), force = true)
                        address
                    }
                }
                Thread(accepted).start()
                val result = RouteProbes.run(engine, listOf(sample), "live", verifyPeer = { it.port == listener.localPort }) {
                    RouteProbeExpected(OutboundRefs.BLOCK, 1, "REJECT")
                }.single()
                addresses.add(accepted.get(6, TimeUnit.SECONDS))
                assertEquals(RouteProbeLevel.PASS, result.level)
            }
            assertEquals(2, addresses.size)
            val report = ServiceState.logs.value.map { it.message }.filter { it.startsWith("[route-probe]") }
            assertTrue(report.any { "ADS=PASS" in it })
            assertTrue(report.none { line -> sample.host in line || probe.password in line || addresses.any { it in line } })
        }
    }

    @Test fun mappedAddressMustMatchTheExactLoopbackTuple() {
        val endpoint = InetSocketAddress("127.1.2.3", 21001)
        val mapped = Inet6Address.getByAddress(null, ByteArray(10) + byteArrayOf(-1, -1, 127, 1, 2, 3), -1)
        assertTrue(ProbePeer.matches(InetSocketAddress(mapped, endpoint.port), endpoint))
        assertFalse(ProbePeer.matches(InetSocketAddress(mapped, endpoint.port + 1), endpoint))
        assertFalse(ProbePeer.matches(InetSocketAddress("127.1.2.4", endpoint.port), endpoint))
        assertFalse(ProbePeer.matches(null, endpoint))
    }

    @Test fun lateAcceptUsesTheWholeBudgetAndPollingBacksOff() {
        var elapsed = 0L
        val pauses = mutableListOf<Long>()
        assertTrue(ProbePeer.awaitAccepted({ true }, { elapsed }, { pauses += it; elapsed += it }) {
            elapsed >= TimeUnit.MILLISECONDS.toNanos(1500)
        })
        assertTrue(pauses.size > 12)
        assertTrue(pauses.first() < pauses.last())
        assertTrue(pauses.all { it in 1..TimeUnit.MILLISECONDS.toNanos(100) })
        assertTrue(elapsed < TimeUnit.SECONDS.toNanos(2))
    }

    @Test fun missingLateAndCancelledDescriptorsNeverPassVerification() {
        val budget = TimeUnit.SECONDS.toNanos(2)
        var elapsed = 0L
        assertThrows(ProbePeerTimeout::class.java) {
            ProbePeer.awaitAccepted({ true }, { elapsed }, { elapsed += it }) { false }
        }
        assertEquals(budget, elapsed)
        for (checkDuringScan in listOf(true, false)) {
            elapsed = 0L
            assertThrows(ProbePeerTimeout::class.java) {
                ProbePeer.awaitAccepted({ true }, { elapsed }, { error("late scan") }) { checkActive ->
                    elapsed = budget
                    if (checkDuringScan) checkActive() else true
                }
            }
        }
        var open = true
        assertFalse(ProbePeer.awaitAccepted({ open }, pause = { error("closed") }) {
            open = false
            true
        })
        try {
            assertFalse(ProbePeer.awaitAccepted({ true }, pause = { throw InterruptedException() }) { false })
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test fun unownedPeerAndSessionChangeDuringConnectSendNoCredentials() = withRunningEngine { engine ->
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5000
            val probe = RouteProbeListener(listener.localPort, "a".repeat(64))
            for (mode in listOf("unknown", "denied", "deadline", "reload")) {
                ServiceState.committedRouting = session(probe)
                val received = FutureTask {
                    listener.accept().use { socket ->
                        socket.soTimeout = 3000
                        socket.getInputStream().read()
                    }
                }
                Thread(received).start()
                val result = RouteProbes.run(engine, listOf(RouteProbeSample.GOOGLE), "live", verifyPeer = { socket ->
                    assertTrue(socket.isConnected && socket.port == listener.localPort)
                    when (mode) {
                        "unknown" -> false
                        "denied" -> throw SecurityException("private-error")
                        "deadline" -> throw ProbePeerTimeout()
                        else -> {
                            ServiceState.committedRouting = session(probe)
                            true
                        }
                    }
                }) { RouteProbeExpected(OutboundRefs.DIRECT, 1, "DIRECT") }.single()
                assertEquals(-1, received.get(6, TimeUnit.SECONDS))
                assertEquals(RouteProbeLevel.WARNING, result.level)
                when (mode) {
                    "reload" -> assertTrue("作废" in result.reason)
                    "deadline" -> {
                        assertEquals(RouteProbeIssue.LISTENER_TIMEOUT, result.issue)
                        assertTrue("未发送认证信息" in result.reason)
                    }
                    else -> assertEquals(RouteProbeIssue.LISTENER, result.issue)
                }
                assertFalse("private-error" in result.reason)
            }
        }
    }

    @Test fun rejectedAuthAndTimeoutAreDistinctAndNeverProveBlocking() = withRunningEngine { engine ->
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5000
            val probe = RouteProbeListener(listener.localPort, "a".repeat(64))
            ServiceState.committedRouting = session(probe)
            for (issue in listOf(RouteProbeIssue.AUTHENTICATION, RouteProbeIssue.TIMEOUT)) {
                val accepted = FutureTask {
                    listener.accept().use { socket ->
                        socket.soTimeout = 10000
                        val lines = socket.getInputStream().bufferedReader()
                        val headers = generateSequence { lines.readLine()?.takeIf(String::isNotEmpty) }.toList()
                        assertEquals(1, headers.count { it.startsWith("Proxy-Authorization: Basic ") })
                        if (issue == RouteProbeIssue.AUTHENTICATION) {
                            val challenge = "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                "Proxy-Authenticate: Basic realm=private-challenge\r\nContent-Length: 0\r\n\r\n"
                            socket.getOutputStream().write(challenge.toByteArray())
                        } else {
                            assertEquals(-1, lines.read()) // OkHttp call deadline closes the pending CONNECT.
                        }
                    }
                }
                Thread(accepted).start()
                val result = RouteProbes.run(engine, listOf(RouteProbeSample.ADS), "live",
                    verifyPeer = { it.port == listener.localPort }) { RouteProbeExpected(OutboundRefs.BLOCK, 1, "REJECT") }.single()
                accepted.get(11, TimeUnit.SECONDS)
                assertEquals(RouteProbeLevel.WARNING, result.level)
                assertEquals(issue, result.issue)
                assertEquals(issue.reason, result.reason)
                assertFalse(ServiceState.logs.value.any { "private-challenge" in it.message || probe.password in it.message })
            }
        }
    }

    @Test fun resultsKeepObservedOutboundsEvenWhenTheyDisagreeWithThePrediction() {
        val expected = RouteProbeExpected(OutboundRefs.profile("expected"), 3, "p_expected")
        val mismatch = RouteProbePolicy.evaluate(RouteProbeSample.TELEGRAM, expected, "p_expected",
            setOf("p_actual"), 200, null)
        assertEquals(RouteProbeLevel.FAILED, mismatch.level)
        assertEquals(setOf("p_actual"), mismatch.actualOutbounds)
        val missing = RouteProbePolicy.evaluate(RouteProbeSample.TELEGRAM, expected, "p_expected",
            emptySet(), 200, null)
        assertEquals(RouteProbeLevel.WARNING, missing.level)
        assertTrue(missing.actualOutbounds.isEmpty())
    }

    @Test fun categoryResultsNeverDisplayAnIpFromAnotherSample() {
        val expected = RouteProbeExpected(OutboundRefs.DIRECT, 1, "direct")
        val result = RouteProbePolicy.evaluate(RouteProbeSample.TELEGRAM, expected, "direct",
            setOf("direct"), 200, "192.0.2.10")
        assertEquals(RouteProbeLevel.PASS, result.level)
        assertNull(result.exitIp)
        assertEquals(setOf("direct"), result.actualOutbounds)
    }

    @Test fun unreachableIsNotProofOfBlockingAndAResponseDoesNotProveRouting() {
        fun outcome(expected: String, tag: String, actual: String?, http: Int?) =
            RouteProbePolicy.evaluate(RouteProbeSample.GOOGLE, RouteProbeExpected(expected, 3, tag), tag,
                setOfNotNull(actual), http, null).level
        val block = OutboundRefs.BLOCK
        val node = OutboundRefs.profile("test")
        assertEquals(RouteProbeLevel.WARNING, outcome(block, "REJECT", null, null))
        assertEquals(RouteProbeLevel.FAILED, outcome(block, "REJECT", "REJECT", 200))
        assertEquals(RouteProbeLevel.PASS, outcome(block, "REJECT", "REJECT", null))
        assertEquals(RouteProbeLevel.WARNING, outcome(node, "p_a", null, 200))
        assertEquals(RouteProbeLevel.WARNING, outcome(node, "p_a", "p_a", 403))
        assertEquals(RouteProbeLevel.FAILED, outcome(node, "p_a", "p_b", 200))
        assertEquals(RouteProbeLevel.FAILED, outcome(node, "p_a", "direct", 200))
        assertEquals(RouteProbeLevel.FAILED, outcome(node, "p_a", "p_a", null))
        assertEquals(RouteProbeLevel.PASS, outcome(node, "p_a", "p_a", 204))
        assertEquals(RouteProbeLevel.WARNING, outcome(node, "p_a", "***", 200))
        assertEquals(RouteProbeLevel.FAILED, RouteProbePolicy.evaluate(RouteProbeSample.GOOGLE,
            RouteProbeExpected(node, 1, "p_a"), "p_a", setOf("p_a", "direct"), 200, null).level)
        assertEquals(RouteProbeLevel.WARNING, RouteProbePolicy.evaluate(RouteProbeSample.GOOGLE,
            RouteProbeExpected(node, 1), "p_a", setOf("p_a"), 200, null).level)
    }

    @Test fun redactionNeverIncludesServerErrorsNodeNamesOrAddresses() {
        for (body in listOf("{}", "null", """{"success":false,"ip":"192.0.2.1"}""", """{"success":true,"ip":"user.example"}""",
            """{"success":"true","ip":"192.0.2.1"}""")) {
            assertNull(RouteProbePolicy.exitIp(body))
        }
        val ip = RouteProbePolicy.exitIp("""{"success":true,"ip":"2001:db8::2"}""")
        assertEquals("2001:db8::2", ip)
        val result = RouteProbePolicy.evaluate(RouteProbeSample.EXIT,
            RouteProbeExpected("profile:personal", 5, "p_myNode"), "p_myNode", setOf("p_myNode"), 200, ip)
        assertEquals(RouteProbeLevel.PASS, result.level)
        assertEquals(ip, result.exitIp)
        for (secret in listOf("myNode", "personal", "2001:db8", "ipwho")) assertFalse(result.reason.contains(secret))
    }

    @Test fun committedLocalInboundReceivesBoundConnectOnlyAndNeverFallsBack() {
        val sample = RouteProbeSample.YOUTUBE
        val source = RouteProbeSource.newAddress()
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val socket = ProbeLoopbackSockets(source, verifyPeer = { it.port == listener.localPort }) { true }
        listener.use {
            listener.soTimeout = 5_000
            val accepted = FutureTask {
                listener.accept().use { client ->
                    client.soTimeout = 3_000
                    val firstLine = client.getInputStream().bufferedReader().readLine()
                    client.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    (client.inetAddress.hostAddress + ":" + client.port) to firstLine
                }
            }
            Thread(accepted).start()
            assertThrows(IllegalArgumentException::class.java) { socket.call(LocalProxyEndpoint(port = listener.localPort), sample) }
            val call = socket.call(LocalProxyEndpoint(port = listener.localPort, username = "fixture", password = "a".repeat(64)), sample)
            assertThrows(IOException::class.java) { call.execute().close() }
            val (client, firstLine) = accepted.get(6, TimeUnit.SECONDS)
            assertEquals(socket.boundSource, client)
            assertEquals("CONNECT " + sample.host + ":443 HTTP/1.1", firstLine)
        }
        assertThrows(IllegalArgumentException::class.java) {
            socket.call(LocalProxyEndpoint(host = "untrusted.example", port = 1234), sample)
        }
        val stale = ProbeLoopbackSockets(source) { false }
        assertThrows(IOException::class.java) { stale.createSocket() }
    }
}
