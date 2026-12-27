package com.yuybox.app.engine.xray

import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.EngineException
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.engine.TunRequest
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 纯 JVM 测试：用 FakeBridge/FakeHost 验证 XrayEngine 的启动、TUN 请求、遥测、
 * 降级、停止、reload 与不支持操作；不加载 libxray，不触碰 Android API。
 */
class XrayEngineTest {
    private data class StartCall(val config: String, val tunFd: Int, val homeDir: String)

    private class FakeBridge : XrayBridge {
        val startCalls = ArrayList<StartCall>()
        var stopCalls = 0
        var statsCalls = 0
        var startError: String? = null
        var stopError: String? = null
        var versionProvider: () -> String = { "26.9.30" }
        var statsProvider: () -> String = { "{}" }
        var onStart: (() -> Unit)? = null

        @Synchronized
        override fun start(configJson: String, tunFd: Int, homeDir: String): String? {
            startCalls += StartCall(configJson, tunFd, homeDir)
            onStart?.invoke()
            return startError
        }

        @Synchronized
        override fun stop(): String? {
            stopCalls++
            return stopError
        }

        override fun version(): String = versionProvider()

        @Synchronized
        override fun queryStats(): String {
            statsCalls++
            return statsProvider()
        }
    }

    private class FakeHost : EngineHost {
        var openCount = 0
        var closeCount = 0
        var active = false
        var nextFd = 42
        var lastRequest: TunRequest? = null

        override fun openTun(request: TunRequest): Int {
            check(!active) { "同一时刻只允许一个 TUN" }
            active = true
            openCount++
            lastRequest = request
            return nextFd
        }

        override fun closeTun() {
            closeCount++
            active = false
        }

        override fun protectSocket(fd: Int): Boolean = true

        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String,
            sourcePort: Int,
            destinationAddress: String,
            destinationPort: Int,
        ): SocketOwner? = null

        override fun interfaces(): List<HostInterface> = emptyList()
        override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
        override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
        override fun registerTunInterface(name: String) = Unit
        override fun underlyingNetwork(): HostNetwork? = null
    }

    private fun session(
        settings: AppSettings = AppSettings(),
        config: String = CONFIG_WITH_STATS,
        workingDir: String = "/files",
    ): EngineSession = EngineSession(
        engine = KernelEngine.XRAY,
        config = config,
        format = ConfigFormat.XRAY_JSON,
        configPath = "$workingDir/active/config.json",
        workingDir = workingDir,
        settings = settings,
        profileTags = mapOf("profile-1" to "p_a"),
        tagProfiles = mapOf("p_a" to "profile-1"),
        finalTag = "p_a",
        chainHopTags = mapOf("chain-1" to listOf("c_1_0", "c_1_1")),
        groupTags = mapOf("group-1" to "g_b"),
    )

    private fun assertUnsupported(operation: String, block: suspend () -> Unit) {
        val thrown = runBlocking { runCatching { block() }.exceptionOrNull() }
        assertTrue("$operation 应抛 EngineException，实际=$thrown", thrown is EngineException)
        val message = thrown?.message.orEmpty()
        assertTrue("$operation 应明确说明 Xray 不支持：$message", message.contains("Xray 不支持"))
    }

    @Test
    fun startVpnOpensTunAndPassesFdAndHomeToNative() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val settings = AppSettings(
            ipv6Mode = Ipv6Mode.ENABLED,
            perAppVpnEnabled = true,
            perAppVpnMode = PerAppVpnMode.ALLOWLIST,
            perAppVpnPackages = listOf("com.a", " ", "com.b"),
            allowBypass = true,
            tunMtu = 1500,
        )
        engine.start(session(settings = settings), host)

        assertEquals(1, host.openCount)
        val request = host.lastRequest
        assertNotNull(request)
        request!!
        assertEquals("YUY-Box", request.sessionName)
        assertEquals(1500, request.mtu)
        assertEquals(listOf(Cidr("172.19.0.1", 30)), request.ipv4Addresses)
        assertEquals(listOf(Cidr("fdfe:dcba:9876::1", 126)), request.ipv6Addresses)
        assertEquals(listOf("1.1.1.1", "223.5.5.5"), request.dnsServers)
        assertTrue(request.addDnsServers)
        assertTrue(request.autoRoute)
        assertEquals(PerAppPolicy(PerAppVpnMode.ALLOWLIST, listOf("com.a", "com.b")), request.perApp)
        assertTrue(request.allowBypass)
        assertFalse(request.metered)

        val call = bridge.startCalls.single()
        assertEquals(CONFIG_WITH_STATS, call.config)
        assertEquals(42, call.tunFd)
        assertEquals("/files", call.homeDir)
        assertEquals("26.9.30", engine.version)

        engine.stop()
        assertEquals(1, host.closeCount)
        assertFalse(host.active)
    }

    @Test
    fun proxyOnlyModeSkipsTunAndPassesNoFd() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        engine.start(session(settings = AppSettings(serviceMode = ServiceMode.PROXY_ONLY)), host)

        assertEquals(0, host.openCount)
        assertNull(host.lastRequest)
        assertEquals(-1, bridge.startCalls.single().tunFd)
        engine.stop()
        assertEquals(1, host.closeCount)
    }

    @Test
    fun xrayTailStartsBeforeKernelAndKeepsFirstLines() = runBlocking {
        val dir = Files.createTempDirectory("xray-log-start-race").toFile().absolutePath
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        bridge.onStart = {
            // 模拟内核启动瞬间立刻写第一行：tail 必须在 start 之前已从 offset=0 挂好。
            File(dir, "xray-access.log").appendText("2026/12/27 00:00:00 from 172.19.0.1:9999 accepted tcp:first.example:443 [tun-in >> direct]\n")
        }
        try {
            engine.start(session(workingDir = dir), host)
            var seen = false
            withTimeout(5000) {
                while (!seen) {
                    val ev = events.receive()
                    if (ev is EngineEvent.Logs) seen = ev.entries.any { it.message.contains("first.example:443") }
                }
            }
            assertTrue("启动最初几行不能丢", seen)
        } finally {
            runCatching { engine.stop() }
            collector.cancel()
        }
    }

    @Test
    fun xrayClearLogsTruncatesSourceFilesAndDoesNotReplayOldLines() = runBlocking {
        val dir = Files.createTempDirectory("xray-log-clear").toFile().absolutePath
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        try {
            engine.start(session(workingDir = dir), host)
            File(dir, "xray-access.log").appendText("2026/12/27 00:00:00 from 1.2.3.4:1 accepted tcp:old.example:443 [tun-in >> direct]\n")
            File(dir, "xray-error.log").appendText("2026/12/27 00:00:01 [Error] old error\n")
            withTimeout(5000) {
                var got = false
                while (!got) {
                    val ev = events.receive()
                    if (ev is EngineEvent.Logs) got = ev.entries.any { it.message.contains("old.example:443") }
                }
            }
            engine.clearLogs()
            assertEquals(0L, File(dir, "xray-access.log").length())
            assertEquals(0L, File(dir, "xray-error.log").length())
            File(dir, "xray-access.log").appendText("2026/12/27 00:00:02 from 1.2.3.4:2 accepted tcp:new.example:443 [tun-in >> p_a]\n")
            var newSeen = false
            var oldReplayed = false
            withTimeout(5000) {
                while (!newSeen) {
                    val ev = events.receive()
                    if (ev is EngineEvent.Logs) {
                        newSeen = ev.entries.any { it.message.contains("new.example:443") }
                        if (ev.entries.any { it.message.contains("old.example:443") }) oldReplayed = true
                    }
                }
            }
            assertTrue("清空后新行必须正常 tail", newSeen)
            assertTrue("清空后旧行不得重放", !oldReplayed)
        } finally {
            runCatching { engine.stop() }
            collector.cancel()
        }
    }

    @Test
    fun xraySourceLogRotationIsBoundedAndOnlyAfterFullConsume() {
        val dir = Files.createTempDirectory("xray-log-rotate").toFile()
        val file = File(dir, "xray-access.log")
        java.io.RandomAccessFile(file, "rw").use { it.setLength(XrayLogFiles.MAX_BYTES + 10) }
        assertEquals("未完整消费（offset<length）不得截断", XrayLogFiles.MAX_BYTES, XrayLogFiles.rotateIfNeeded(file, XrayLogFiles.MAX_BYTES))
        assertEquals("完整消费且超限时应截断并返回 0", 0L, XrayLogFiles.rotateIfNeeded(file, file.length()))
        assertEquals("截断后源文件必须为 0", 0L, file.length())
    }

    @Test
    fun xrayAccessAndErrorLogsAreTailoredIntoEngineLogs() = runBlocking {
        val dir = Files.createTempDirectory("xray-log-tail").toFile().absolutePath
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        try {
            engine.start(session(workingDir = dir), host)
            File(dir, "xray-access.log").appendText("2026/12/27 00:00:00 from 172.19.0.1:1234 accepted tcp:example.com:443 [tun-in >> direct]\n")
            File(dir, "xray-error.log").appendText("2026/12/27 00:00:01 [Error] outbound/vless[p_a]: connection refused to example.com:443\n")
            val seen = ArrayList<String>()
            withTimeout(6000) {
                while (!(seen.any { it.contains("accepted tcp:example.com:443") } && seen.any { it.contains("连接被拒绝") })) {
                    val ev = events.receive()
                    if (ev is EngineEvent.Logs) seen += ev.entries.map { it.message }
                }
            }
            assertTrue("Xray access 日志应进入应用日志", seen.any { it.contains("[tun-in >> direct]") })
            assertTrue("Xray error/classifier 应带出站/目标", seen.any { it.contains("outbound=p_a") || it.contains("target=example.com:443") })
        } finally {
            runCatching { engine.stop() }
            collector.cancel()
        }
    }

    @Test
    fun startFailureClosesTunAndDoesNotLeaveHalfState() = runBlocking {
        val bridge = FakeBridge().apply { startError = "boom" }
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val thrown = runCatching { engine.start(session(), host) }.exceptionOrNull()
        assertTrue(thrown is EngineException)
        assertTrue(thrown!!.message.orEmpty().contains("boom"))
        assertEquals(1, host.openCount)
        assertEquals(1, host.closeCount)
        assertFalse(host.active)

        // 失败后引擎可被 stop 清理，且不应再次调用原生 stop（原生从未成功启动）。
        engine.stop()
        assertEquals(0, bridge.stopCalls)
    }

    @Test
    fun statsProduceTrafficAndOutboundTrafficWithTagMapping() = runBlocking {
        val bridge = FakeBridge().apply {
            statsProvider = {
                """
                    {
                      "p_a": {"uplink": 100, "downlink": 50},
                      "g_b": {"uplink": 10, "downlink": 5},
                      "profile-1": {"uplink": 7, "downlink": 3},
                      "unknown": {"uplink": 1, "downlink": 2}
                    }
                """.trimIndent()
            }
        }
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        engine.start(session(), host)

        val traffic = withTimeout(2_000) {
            engine.events.filterIsInstance<EngineEvent.Traffic>().first().traffic
        }
        assertEquals(118L, traffic.uploadTotal)
        assertEquals(60L, traffic.downloadTotal)
        assertEquals(0L, traffic.uplinkBps)
        assertEquals(0L, traffic.downlinkBps)
        assertTrue(traffic.available)

        val outbound = withTimeout(2_000) {
            engine.events.filterIsInstance<EngineEvent.OutboundTraffic>().take(4).toList()
        }
        val byTag = outbound.groupBy { it.tag }
        assertEquals(setOf("p_a", "g_b", "unknown"), byTag.keys)
        val pA = byTag.getValue("p_a")
        assertEquals(2, pA.size)
        assertEquals(107L, pA.sumOf { it.uplinkTotal })
        assertEquals(53L, pA.sumOf { it.downloadTotal })
        assertEquals(10L, byTag.getValue("g_b").single().uplinkTotal)
        assertEquals(2L, byTag.getValue("unknown").single().downloadTotal)
        engine.stop()
    }

    @Test
    fun ratesUsePreviousSampleAndHandleCounterReset() = runBlocking {
        var stats = """{"p_a":{"uplink":100,"downlink":50}}"""
        var now = 1_000L
        val bridge = FakeBridge().apply { statsProvider = { stats } }
        val engine = XrayEngine(
            bridge = bridge,
            pollIntervalMs = 60_000L,
            clock = { now },
        )
        val host = FakeHost()
        engine.start(session(), host)

        val first = withTimeout(2_000) {
            engine.events.filterIsInstance<EngineEvent.Traffic>().first().traffic
        }
        assertEquals(100L, first.uploadTotal)
        assertEquals(50L, first.downloadTotal)
        assertEquals(0L, first.uplinkBps)

        now = 2_000L
        stats = """{"p_a":{"uplink":300,"downlink":150}}"""
        engine.pollStatsOnce()
        val second = withTimeout(2_000) {
            engine.events.filterIsInstance<EngineEvent.Traffic>().first().traffic
        }
        assertEquals(300L, second.uploadTotal)
        assertEquals(150L, second.downloadTotal)
        assertEquals(200L, second.uplinkBps)
        assertEquals(100L, second.downlinkBps)

        // 计数器回退按新值起算，不出现负速率。
        now = 2_500L
        stats = """{"p_a":{"uplink":50,"downlink":20}}"""
        engine.pollStatsOnce()
        val third = withTimeout(2_000) {
            engine.events.filterIsInstance<EngineEvent.Traffic>().first().traffic
        }
        assertEquals(50L, third.uploadTotal)
        assertEquals(100L, third.uplinkBps)
        assertEquals(40L, third.downlinkBps)
        engine.stop()
    }

    @Test
    fun statsPollingFailureDegradesTelemetryWithoutRestartOrFailedEvent() = runBlocking {
        var failing = true
        val bridge = FakeBridge().apply {
            statsProvider = {
                if (failing) throw IllegalStateException("stats down")
                """{"p_a":{"uplink":10,"downlink":20}}"""
            }
        }
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val collected = ArrayList<EngineEvent>()
        val collector = launch {
            engine.events.collect { collected += it }
        }
        try {
            engine.start(session(), host)
            withTimeout(2_000) {
                while (collected.none { it is EngineEvent.Traffic && !it.traffic.available }) {
                    delay(10)
                }
            }
            assertTrue(
                collected.filterIsInstance<EngineEvent.Logs>().any { logs ->
                    logs.entries.any { it.level == EngineLogLevel.WARN && it.message.contains("流量统计") }
                },
            )
            assertFalse(collected.any { it is EngineEvent.Failed })
            assertEquals(1, bridge.startCalls.size)
            assertEquals(0, bridge.stopCalls)

            failing = false
            engine.pollStatsOnce()
            withTimeout(2_000) {
                while (collected.none { it is EngineEvent.Traffic && it.traffic.available && it.traffic.uploadTotal == 10L }) {
                    delay(10)
                }
            }
            assertFalse(collected.any { it is EngineEvent.Failed })
            assertEquals(1, bridge.startCalls.size)
            assertEquals(0, bridge.stopCalls)
        } finally {
            collector.cancel()
            engine.stop()
        }
    }

    @Test
    fun stopCancelsPollingAndClosesNativeAndTunExactlyOnce() = runBlocking {
        val bridge = FakeBridge().apply {
            statsProvider = { """{"p_a":{"uplink":1,"downlink":2}}""" }
        }
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 20L)
        engine.start(session(), host)
        withTimeout(2_000) {
            while (bridge.statsCalls < 3) delay(10)
        }
        engine.stop()
        val statsAtStop = bridge.statsCalls
        assertEquals(1, bridge.stopCalls)
        assertEquals(1, host.closeCount)
        assertFalse(host.active)

        delay(150)
        assertEquals(statsAtStop, bridge.statsCalls)
    }

    @Test
    fun unsupportedOperationsThrowExplicitEngineException() {
        val bridge = FakeBridge()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        assertUnsupported("selectOutbound") { engine.selectOutbound("g_b", "p_a") }
        assertUnsupported("urlTest") { engine.urlTest("p_a") }
        assertUnsupported("closeConnection") { engine.closeConnection("conn-1") }
        assertUnsupported("closeConnections") { engine.closeConnections() }
        assertEquals(0, bridge.startCalls.size)
        assertEquals(0, bridge.stopCalls)
        assertEquals(0, bridge.statsCalls)
    }

    @Test
    fun clearLogsEmitsLogsCleared() = runBlocking {
        val engine = XrayEngine(bridge = FakeBridge(), pollIntervalMs = 60_000L)
        engine.clearLogs()
        val event = withTimeout(1_000) { engine.events.first() }
        assertEquals(EngineEvent.LogsCleared, event)
    }

    @Test
    fun reloadReusesTunAndRecoversAfterFailedReload() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val old = session(workingDir = "/files-old")
        val changed = old.copy(
            config = """{"stats":{},"policy":{"system":{"statsOutboundUplink":true,"statsOutboundDownlink":true}},"changed":true}""",
            workingDir = "/files-new",
        )
        engine.start(old, host)
        assertEquals(1, host.openCount)
        val fd = bridge.startCalls.single().tunFd

        engine.reload(changed)
        // 复用同一个 host TUN，不重复 open/close。
        assertEquals(1, host.openCount)
        assertEquals(0, host.closeCount)
        assertEquals(1, bridge.stopCalls)
        assertEquals(2, bridge.startCalls.size)
        val reloaded = bridge.startCalls[1]
        assertEquals(changed.config, reloaded.config)
        assertEquals(fd, reloaded.tunFd)
        assertEquals("/files-new", reloaded.homeDir)

        // 新配置失败：抛错、保留 host/tun，供服务层 reload(old) 恢复。
        bridge.startError = "bad config"
        val failed = runCatching { engine.reload(old) }.exceptionOrNull()
        assertTrue(failed is EngineException)
        assertTrue(failed!!.message.orEmpty().contains("bad config"))
        assertEquals(1, host.openCount)
        assertEquals(0, host.closeCount)
        assertTrue(host.active)
        assertEquals(2, bridge.stopCalls)

        bridge.startError = null
        engine.reload(old)
        assertEquals(1, host.openCount)
        assertEquals(0, host.closeCount)
        // 上一次失败后原生未在运行，恢复重载时无需再调 stop。
        assertEquals(2, bridge.stopCalls)
        assertEquals(4, bridge.startCalls.size)
        assertEquals(old.config, bridge.startCalls[3].config)
        assertEquals(fd, bridge.startCalls[3].tunFd)

        engine.stop()
        assertEquals(1, host.closeCount)
        assertFalse(host.active)
    }

    @Test
    fun eventsEmittedBeforeCollectorAreBufferedAndNotLost() = runBlocking {
        val bridge = FakeBridge().apply {
            statsProvider = { """{"p_a":{"uplink":1,"downlink":2}}""" }
        }
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        engine.start(session(), host)

        // start 返回后才开始收集：缓冲中的启动前日志、Traffic、OutboundTraffic 都不丢。
        val first = withTimeout(2_000) { engine.events.first() }
        assertTrue(first is EngineEvent.Logs)
        val startup = (first as EngineEvent.Logs).entries.single()
        assertTrue(startup.pinned)
        assertTrue(startup.message.contains("Xray 内核启动中"))

        val traffic = withTimeout(2_000) {
            engine.events.filterIsInstance<EngineEvent.Traffic>().first().traffic
        }
        assertEquals(1L, traffic.uploadTotal)
        assertEquals(2L, traffic.downloadTotal)
        val outbound = withTimeout(2_000) {
            engine.events.filterIsInstance<EngineEvent.OutboundTraffic>().first()
        }
        assertEquals("p_a", outbound.tag)
        assertEquals(1L, outbound.uplinkTotal)
        assertEquals(2L, outbound.downloadTotal)
        engine.stop()
    }

    @Test
    fun versionFallsBackSafelyWhenBridgeFails() {
        val throwing = FakeBridge().apply {
            versionProvider = { throw IllegalStateException("no jni") }
        }
        assertEquals("26.9.30", XrayEngine(bridge = throwing).version)

        val prefixed = FakeBridge().apply { versionProvider = { "v26.9.30" } }
        assertEquals("26.9.30", XrayEngine(bridge = prefixed).version)

        val blank = FakeBridge().apply { versionProvider = { "  " } }
        assertEquals("26.9.30", XrayEngine(bridge = blank).version)
    }

    @Test
    fun tunRequestFollowsIpv6DnsAndPerAppSettings() {
        val disabled = buildXrayTunRequest(
            AppSettings(
                ipv6Mode = Ipv6Mode.DISABLED,
                dns = DnsSettings(
                    remote = DnsServerConfig(host = "dns.google"),
                    direct = DnsServerConfig(host = "223.5.5.5"),
                ),
                perAppVpnEnabled = false,
                perAppVpnPackages = listOf("com.a"),
            ),
        )
        assertTrue(disabled.ipv6Addresses.isEmpty())
        assertEquals(listOf("223.5.5.5"), disabled.dnsServers)
        assertTrue(disabled.addDnsServers)
        assertNull(disabled.perApp)

        val proxyOnly = buildXrayTunRequest(AppSettings(ipv6Mode = Ipv6Mode.PROXY_ONLY))
        assertEquals(listOf(Cidr("fdfe:dcba:9876::1", 126)), proxyOnly.ipv6Addresses)
        assertEquals(listOf(Cidr("fc00::", 7), Cidr("fe80::", 10)), proxyOnly.ipv6ExcludeRoutes)

        val noIpDns = buildXrayTunRequest(
            AppSettings(
                dns = DnsSettings(
                    remote = DnsServerConfig(host = "dns.google"),
                    direct = DnsServerConfig(host = "dns.alidns.com"),
                ),
            ),
        )
        assertTrue(noIpDns.dnsServers.isEmpty())
        assertFalse(noIpDns.addDnsServers)
    }

    companion object {
        private const val CONFIG_WITH_STATS =
            """{"stats":{},"policy":{"system":{"statsOutboundUplink":true,"statsOutboundDownlink":true}}}"""
    }
}
