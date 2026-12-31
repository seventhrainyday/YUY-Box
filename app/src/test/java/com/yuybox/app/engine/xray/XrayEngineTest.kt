package com.yuybox.app.engine.xray

import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.EngineException
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.mihomo.ListenVerifyPath
import com.yuybox.app.engine.mihomo.ListenVerifyResult
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.HealthProbeResponse
import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.engine.TunRequest
import com.yuybox.app.service.ActiveMeta
import com.yuybox.app.service.HealthProbeAttribution
import com.yuybox.app.service.HealthProbeErrorCode
import com.yuybox.app.service.NodeHealthPolicy
import com.yuybox.app.service.SessionNetwork
import com.yuybox.app.service.sessionProbe
import com.yuybox.app.service.toEngineSession
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * 纯 JVM 测试：用 FakeBridge/FakeHost 验证 XrayEngine 的启动、TUN 请求、遥测、
 * 降级、停止、reload 与不支持操作；不加载 libxray，不触碰 Android API。
 */
class XrayEngineTest {
    private data class StartCall(val config: String, val tunFd: Int, val homeDir: String, val owner: XrayOwnerCallback)

    private class FakeBridge : XrayBridge {
        val startCalls = ArrayList<StartCall>()
        var stopCalls = 0
        var statsCalls = 0
        var startError: String? = null
        var stopError: String? = null
        var versionProvider: () -> String = { "26.12.22" }
        var statsProvider: () -> String = { "{}" }
        var onStart: (() -> Unit)? = null
        var onStop: (() -> Unit)? = null

        @Synchronized
        override fun start(configJson: String, tunFd: Int, homeDir: String, owner: XrayOwnerCallback): String? {
            startCalls += StartCall(configJson, tunFd, homeDir, owner)
            onStart?.invoke()
            return startError
        }

        @Synchronized
        override fun stop(): String? {
            stopCalls++
            onStop?.invoke()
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
        var owner: SocketOwner? = null
        var lookupFails = false
        var tuple: List<Any> = emptyList()

        override fun ownerForUid(uid: Int): SocketOwner? = owner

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
        ): SocketOwner? {
            tuple = listOf(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort)
            if (lookupFails) throw SecurityException("unavailable owner")
            return owner
        }

        override fun interfaces(): List<HostInterface> = emptyList()
        override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
        override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
        override fun registerTunInterface(name: String) = Unit
        override fun underlyingNetwork(): HostNetwork? = null
    }

    private fun session(
        settings: AppSettings = AppSettings(localMixedEnabled = false),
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
    fun httpsTargetRejectionsDoNotCountAsNodeFailuresOrSuccessfulLatency() {
        for (code in listOf(200, 204, 301, 399)) assertEquals(7, HealthProbeResponse(code, 7).checkedDelay())
        for (code in listOf(400, 403, 405, 407, 429, 500, 503, 599)) {
            val failure = runCatching { HealthProbeResponse(code, 7).checkedDelay() }.exceptionOrNull()
            assertTrue(failure is EngineException)
            val message = failure?.message.orEmpty()
            assertTrue("HTTP $code" in message)
            assertEquals(HealthProbeErrorCode.TARGET_HTTP_STATUS, HealthProbeErrorCode.parse(message))
            val attribution = NodeHealthPolicy.skippedAttributionForTriggerError(message)
            assertEquals(HealthProbeAttribution.TARGET_HTTP_STATUS, attribution)
            assertFalse(checkNotNull(attribution).countsAsNodeFailure)
        }
        assertNull(NodeHealthPolicy.skippedAttributionForTriggerError("节点 HTTPS 探活失败或超时"))
    }

    @Test
    fun privateHealthConnectUsesTheCommittedAccountOnStartReloadAndRollback() = runBlocking {
        val dir = Files.createTempDirectory("xray-health").toFile()
        val bridge = FakeBridge()
        val engine = XrayEngine(bridge = bridge, verifyProbePeer = { it.inetAddress.isLoopbackAddress })
        val settings = AppSettings(defaultEngine = KernelEngine.XRAY, localMixedEnabled = false)
        fun listener() = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 15_000 }
        fun build(server: ServerSocket, mode: RouteMode): EngineSession {
            val current = settings.copy(routeMode = mode)
            val probe = checkNotNull(sessionProbe(current, null) { server.localPort })
            val meta = ActiveMeta(engine = KernelEngine.XRAY, format = ConfigFormat.XRAY_JSON,
                finalTag = "p_a", profileTags = mapOf("a" to "p_a"), network = SessionNetwork(false, emptyList()),
                routeProbe = probe)
            val active = meta.toEngineSession(CONFIG_WITH_STATS, current, dir, File(dir, "active"))
            assertTrue(active.routeProbe === probe)
            return active
        }
        suspend fun checkConnect(server: ServerSocket, active: EngineSession) {
            val probe = checkNotNull(active.routeProbe)
            val auth = okhttp3.Credentials.basic(RouteProbeListener.HEALTH_USER, probe.healthPassword)
            val received = FutureTask {
                server.accept().use { client ->
                    client.soTimeout = 3_000
                    val input = client.getInputStream().bufferedReader()
                    assertEquals("CONNECT health.example:443 HTTP/1.1", input.readLine())
                    val headers = generateSequence { input.readLine()?.takeIf(String::isNotEmpty) }.toList()
                    assertTrue(headers.single { it.startsWith("Proxy-Authorization:", true) }.endsWith(" $auth"))
                    client.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\n\r\n".toByteArray())
                }
            }
            Thread(received).start()
            val error = runCatching { engine.urlTestForHealth("p_a", "https://health.example/", 3_000) }.exceptionOrNull()
            received.get(5, TimeUnit.SECONDS)
            assertEquals(HealthProbeErrorCode.LOCAL_INBOUND_UNAVAILABLE, HealthProbeErrorCode.parse(error?.message.orEmpty()))
            assertFalse(error?.message.orEmpty().contains(probe.healthPassword))
        }
        try {
            listener().use { first ->
                listener().use { second ->
                    val original = build(first, RouteMode.RULE)
                    val updated = build(second, RouteMode.GLOBAL)
                    engine.start(original, FakeHost())
                    checkConnect(first, original)
                    engine.reload(updated)
                    checkConnect(second, updated)
                    bridge.startError = "bad config"
                    assertTrue(runCatching { engine.reload(original) }.isFailure)
                    bridge.startError = null
                    engine.reload(updated)
                    checkConnect(second, updated)
                }
            }
        } finally {
            engine.stop()
            dir.deleteRecursively()
        }
    }

    @Test
    fun ownerCallbackUsesOriginalTupleAndEmitsOnlyReportedDecisionsAcrossReload() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        try {
            engine.start(session(), host)
            val callback = bridge.startCalls.single().owner
            fun uid() = callback.lookup(17, "2001:db8::2", 42222, "2001:db8::3", 443)
            assertEquals(-1, uid())
            host.owner = SocketOwner(userId = 0)
            assertEquals(-1, uid())
            host.owner = SocketOwner(userId = 10123, packages = listOf("com.example.target"))
            host.lookupFails = true
            assertEquals(-1, uid())
            host.lookupFails = false
            assertEquals(10123, uid())
            assertEquals(listOf(17, "2001:db8::2", 42222, "2001:db8::3", 443), host.tuple)
            callback.report(10123, "yuy-app-PACKAGE-0", "p_selected", domain = true)
            engine.reload(session())
            val next = bridge.startCalls.last().owner
            assertTrue(callback !== next)
            next.report(-1, "owner-unavailable", "reject", domain = false)
            val logs = withTimeout(2_000) {
                engine.events.filterIsInstance<EngineEvent.Logs>()
                    .filter { event -> event.entries.any { it.message.startsWith("[app-route]") } }
                    .take(2).toList().flatMap { it.entries }
            }
            assertEquals("[app-route] engine=xray package=com.example.target uid=10123 rule=PACKAGE-0 outbound=p_selected destination=domain", logs.first().message)
            assertEquals("[app-route] engine=xray package=<unknown> uid=-1 rule=owner-unavailable outbound=reject", logs.last().message)
            assertEquals(EngineLogLevel.ERROR, logs.last().level)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun startVpnOpensTunAndPassesFdAndHomeToNative() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val settings = AppSettings(
            localMixedEnabled = false,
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
        assertEquals("26.12.22", engine.version)

        engine.stop()
        assertEquals(1, host.closeCount)
        assertFalse(host.active)
    }

    @Test
    fun proxyOnlyModeSkipsTunAndPassesNoFd() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        engine.start(session(settings = AppSettings(serviceMode = ServiceMode.PROXY_ONLY, localMixedEnabled = false)), host)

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
    fun failedStartCancelsTailSoRetryReadsFirstLineFromZero() = runBlocking {
        val failedDir = Files.createTempDirectory("xray-log-failed-start").toFile().absolutePath
        val retryDir = Files.createTempDirectory("xray-log-retry-start").toFile().absolutePath
        val bridge = FakeBridge().apply { startError = "boom" }
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val seen = CopyOnWriteArrayList<String>()
        val collector = launch(Dispatchers.Default) {
            engine.events.collect { ev ->
                if (ev is EngineEvent.Logs) seen += ev.entries.map { it.message }
            }
        }
        var firstAttempt = true
        bridge.onStart = {
            val dir = if (firstAttempt) failedDir else retryDir
            val line = if (firstAttempt) {
                "2026/12/27 00:00:00 from 172.19.0.1:9 accepted tcp:failed.example:443 [tun-in >> direct]\n"
            } else {
                "2026/12/27 00:00:01 from 172.19.0.1:10 accepted tcp:retry.example:443 [tun-in >> direct]\n"
            }
            File(dir, "xray-access.log").appendText(line)
        }
        try {
            val first = runCatching { engine.start(session(workingDir = failedDir), host) }
            assertTrue("首次启动应失败", first.isFailure)
            firstAttempt = false
            bridge.startError = null
            engine.start(session(workingDir = retryDir), host)

            withTimeout(5000) {
                while (seen.none { it.contains("retry.example:443") }) delay(10)
            }
            // 再多等一轮 tail，确认失败启动留下的 job 不会把旧目录日志重放进来。
            delay(800)
            assertTrue("重试启动后必须从新目录 offset=0 读到首行", seen.any { it.contains("retry.example:443") })
            assertTrue("失败启动遗留的 tail 不得读旧目录", seen.none { it.contains("failed.example:443") })
        } finally {
            runCatching { engine.stop() }
            collector.cancel()
        }
    }

    @Test
    fun xrayTailKeepsIncompleteTrailingLineUntilComplete() = runBlocking {
        val dir = Files.createTempDirectory("xray-log-partial").toFile().absolutePath
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val seen = CopyOnWriteArrayList<String>()
        val collector = launch(Dispatchers.Default) {
            engine.events.collect { ev ->
                if (ev is EngineEvent.Logs) seen += ev.entries.map { it.message }
            }
        }
        try {
            engine.start(session(workingDir = dir), host)
            val access = File(dir, "xray-access.log")
            val partial = "2026/12/27 00:00:00 from 1.2.3.4:1 accepted tcp:half.example:443 [tun-in >> direct]"
            access.appendText(partial)
            delay(1200)
            assertTrue("没有换行符的半行不得提前消费", seen.none { it.contains("half.example:443") })
            assertEquals("未完整消费的半行不得被截断", partial.toByteArray().size.toLong(), access.length())

            access.appendText("\n")
            withTimeout(5000) {
                while (seen.none { it.contains("half.example:443") }) delay(10)
            }
            assertTrue("补齐换行后整行必须正常进入日志", seen.any { it.contains("half.example:443") })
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
                var gotAccess = false
                var gotError = false
                while (!(gotAccess && gotError)) {
                    val ev = events.receive()
                    if (ev is EngineEvent.Logs) {
                        gotAccess = gotAccess || ev.entries.any { it.message.contains("old.example:443") }
                        gotError = gotError || ev.entries.any { it.message.contains("old error") }
                    }
                }
            }
            engine.clearLogs()
            assertEquals(0L, File(dir, "xray-access.log").length())
            assertEquals(0L, File(dir, "xray-error.log").length())
            File(dir, "xray-access.log").appendText("2026/12/27 00:00:02 from 1.2.3.4:2 accepted tcp:new.example:443 [tun-in >> p_a]\n")
            File(dir, "xray-error.log").appendText("2026/12/27 00:00:02 [Error] new error\n")
            var newAccess = false
            var newError = false
            var oldReplayed = false
            withTimeout(5000) {
                while (!(newAccess && newError)) {
                    val ev = events.receive()
                    if (ev is EngineEvent.Logs) {
                        for (entry in ev.entries) {
                            val message = entry.message
                            if (message.contains("new.example:443")) newAccess = true
                            if (message.contains("new error")) newError = true
                            if (message.contains("old.example:443") || message.contains("old error")) {
                                oldReplayed = true
                            }
                        }
                    }
                }
            }
            assertTrue("清空后 access 新行必须正常 tail", newAccess)
            assertTrue("清空后 error 新行必须正常 tail", newError)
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
        val hardCap = XrayLogFiles.rotateIfNeeded(file, XrayLogFiles.MAX_BYTES)
        assertEquals("硬上限下未消费也立即截断", 0L, hardCap.offset)
        assertTrue("丢弃字节应被报告", hardCap.droppedBytes > 0L)
        assertEquals("截断后源文件必须为 0", 0L, file.length())
    }

    @Test
    fun xrayClearLogsAfterStopStillTruncatesLastSourceFiles() = runBlocking {
        val dir = Files.createTempDirectory("xray-log-clear-after-stop").toFile().absolutePath
        val engine = XrayEngine(bridge = FakeBridge(), pollIntervalMs = 60_000L)
        engine.start(session(workingDir = dir), FakeHost())
        engine.stop()
        val access = File(dir, "xray-access.log")
        val error = File(dir, "xray-error.log")
        access.writeText("stale access\n")
        error.writeText("stale error\n")
        engine.clearLogs()
        assertEquals("停止后清空仍应截断 access 源文件", 0L, access.length())
        assertEquals("停止后清空仍应截断 error 源文件", 0L, error.length())
    }

    @Test
    fun xrayLogFileRotationAndClearBoundaries() {
        val dir = Files.createTempDirectory("xray-log-boundary").toFile()
        val file = File(dir, "xray-access.log")
        val missing = File(dir, "missing.log")

        assertEquals("缺失文件不改变 offset", 42L, XrayLogFiles.rotateIfNeeded(missing, 42L).offset)
        assertFalse("缺失文件不得被创建", missing.exists())
        XrayLogFiles.clear(missing)
        assertFalse("清空缺失文件不得创建文件", missing.exists())

        java.io.RandomAccessFile(file, "rw").use { it.setLength(XrayLogFiles.MAX_BYTES) }
        val exact = XrayLogFiles.rotateIfNeeded(file, XrayLogFiles.MAX_BYTES)
        assertEquals("恰好 1 MiB 属于上限内，不截断", XrayLogFiles.MAX_BYTES, exact.offset)
        assertEquals(0L, exact.droppedBytes)
        assertEquals(XrayLogFiles.MAX_BYTES, file.length())

        java.io.RandomAccessFile(file, "rw").use { it.setLength(XrayLogFiles.MAX_BYTES + 1) }
        val over = XrayLogFiles.rotateIfNeeded(file, XrayLogFiles.MAX_BYTES)
        assertEquals("超过硬上限必须立即截断（即使 tail 未完全追上）", 0L, over.offset)
        assertEquals("未读 1 字节计入 droppedBytes 供 WARN 日志", 1L, over.droppedBytes)
        assertEquals(0L, file.length())

        file.writeText("old log line\n")
        XrayLogFiles.clear(file)
        assertEquals("clear 原地截断到 0", 0L, file.length())

        // 异核/停服清空：按 filesDir 同时清 access/error 源文件。
        File(dir, "xray-access.log").writeText("a\n")
        File(dir, "xray-error.log").writeText("b\n")
        XrayLogFiles.clearAll(dir)
        assertEquals(0L, File(dir, "xray-access.log").length())
        assertEquals(0L, File(dir, "xray-error.log").length())
    }

    @Test
    fun directFailureLogsFollowTheSessionAcrossModeReloads() = runBlocking {
        val dir = Files.createTempDirectory("xray-log-route-mode").toFile().absolutePath
        val bridge = FakeBridge()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        suspend fun nextTimeout(): String = withTimeout(6000) {
            var found: String? = null
            while (found == null) {
                val event = events.receive()
                if (event is EngineEvent.Logs) found = event.entries.firstOrNull { it.message.startsWith("直连连接超时") }?.message
            }
            found
        }
        try {
            engine.start(session(workingDir = dir, settings = AppSettings(routeMode = RouteMode.DIRECT)), FakeHost())
            File(dir, "xray-error.log").appendText("2026/12/27 00:00:00 [Warning] [901] proxy/freedom: i/o timeout\n")
            val direct = nextTimeout()
            assertTrue(direct, direct.contains("routeMode=direct"))
            assertTrue(direct, direct.contains("当前为全直连模式"))
            bridge.onStop = {
                File(dir, "xray-error.log").appendText(
                    "2026/12/27 00:00:01 [Warning] [903] proxy/freedom: final old i/o timeout\nincomplete old line",
                )
            }
            engine.reload(session(workingDir = dir, settings = AppSettings(routeMode = RouteMode.RULE)))
            bridge.onStop = null
            val oldTail = nextTimeout()
            assertTrue(oldTail, oldTail.contains("final old"))
            assertTrue(oldTail, oldTail.contains("routeMode=direct"))
            File(dir, "xray-error.log").appendText("2026/12/27 00:00:01 [Warning] [902] proxy/freedom: i/o timeout\n")
            val rule = nextTimeout()
            assertTrue(rule, rule.contains("routeMode=rule"))
            assertFalse(rule, rule.contains("当前为全直连模式"))
            assertFalse(rule, rule.contains("incomplete old"))
        } finally {
            runCatching { engine.stop() }
            collector.cancel()
            File(dir).deleteRecursively()
        }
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
    fun xrayLogLevelsFollowHeadersAndReplayedConnectionLinesAreDeduped() = runBlocking {
        val dir = Files.createTempDirectory("xray-log-levels").toFile().absolutePath
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        val seen = CopyOnWriteArrayList<Pair<EngineLogLevel, String>>()
        val collector = launch(Dispatchers.Default) {
            engine.events.collect { ev ->
                if (ev is EngineEvent.Logs) {
                    for (entry in ev.entries) seen += entry.level to entry.message
                }
            }
        }
        try {
            engine.start(session(workingDir = dir), host)
            File(dir, "xray-access.log").appendText(
                "2026/12/27 00:00:00 from 1.2.3.4:1 accepted tcp:access.example:443 [tun-in >> direct]\n",
            )
            File(dir, "xray-error.log").appendText(
                "2026/12/27 00:00:01.000000 [Debug] [100] debug header line\n" +
                    "2026/12/27 00:00:02.000000 [Info] [101] info header line\n" +
                    "2026/12/27 00:00:03.000000 [Warning] [102] warning header line\n" +
                    "2026/12/27 00:00:04.000000 [Error] [103] error header line\n" +
                    "2026/12/27 00:00:05.000000 [Warning] [104] replayed error line\n" +
                    "2026/12/27 00:00:06.000000 [Warning] [104] replayed error line\n" +
                    "2026/12/27 00:00:07.000000 [Info] [105] app/proxyman/outbound: failed to process outbound traffic > EOF\n",
            )
            withTimeout(6000) {
                while (
                    !(seen.any { it.second.contains("access.example:443") } &&
                        seen.any { it.second.contains("debug header line") } &&
                        seen.any { it.second.contains("error header line") } &&
                        seen.any { it.second.contains("failed to process outbound") })
                ) {
                    delay(10)
                }
            }
            // 再多等一轮 tail，确认重复行若未被去重会进入收集列表。
            delay(800)
            fun levelOf(fragment: String): EngineLogLevel =
                seen.first { it.second.contains(fragment) }.first
            assertEquals("access 无级别头应默认 INFO", EngineLogLevel.INFO, levelOf("access.example:443"))
            assertEquals("Xray [Debug] 应映射 DEBUG", EngineLogLevel.DEBUG, levelOf("debug header line"))
            assertEquals("Xray [Info] 不得标成 WARN", EngineLogLevel.INFO, levelOf("info header line"))
            assertEquals("Xray [Warning] 应映射 WARN", EngineLogLevel.WARN, levelOf("warning header line"))
            assertEquals("Xray [Error] 应映射 ERROR", EngineLogLevel.ERROR, levelOf("error header line"))
            assertEquals(
                "Xray [Info] 出站失败应提升为 WARN，普通 Info 仍为 INFO",
                EngineLogLevel.WARN,
                levelOf("failed to process outbound"),
            )
            assertEquals(
                "同连接 ID 同内容重复行只应进入一次",
                1,
                seen.count { it.second.contains("replayed error line") },
            )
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
        assertUnsupported("closeConnection") { engine.closeConnection("conn-1") }
        assertUnsupported("closeConnections") { engine.closeConnections() }
        assertEquals(0, bridge.startCalls.size)
        assertEquals(0, bridge.stopCalls)
        assertEquals(0, bridge.statsCalls)
    }

    @Test
    fun urlTestNotConnectedFailsClearlyWithoutFakeDelay() = runBlocking {
        val engine = XrayEngine(bridge = FakeBridge(), pollIntervalMs = 60_000L)
        val thrown = runCatching { engine.urlTest("p_a") }.exceptionOrNull()
        assertTrue(thrown is EngineException)
        assertTrue(thrown?.message.orEmpty().contains("请先连接后测速"))
        assertTrue(thrown?.message.orEmpty().contains("不会返回假延迟"))
    }

    @Test
    fun urlTestConnectedUsesAppLayerHeadThroughLocalMixedAndEmitsAppDelay() = runBlocking {
        var seenUrl = ""
        var seenPort = 0
        var seenTimeout = 0
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(
            bridge = bridge,
            pollIntervalMs = 60_000L,
            appUrlTester = XrayAppUrlTester { url, endpoint, timeoutMs ->
                seenUrl = url
                seenPort = endpoint.port
                seenTimeout = timeoutMs
                37
            },
            localMixedProbe = localMixedOkProbe,
        )
        val testUrl = "https://www.gstatic.com/generate_204"
        val generation = engine.advanceGeneration()
        engine.start(
            session(
                settings = AppSettings(localMixedEnabled = true, localSocksPort = 2080),
                config = CONFIG_WITH_LOCAL_MIXED,
            ),
            host,
        )
        try {
            engine.urlTest("p_a", url = testUrl, timeoutMs = 1500)
            val event = withTimeout(2_000) { engine.events.filterIsInstance<EngineEvent.Delays>().first() }
            assertEquals(generation, event.generation)
            val delay = event.delays.getValue("p_a")
            assertEquals("app", delay.type)
            assertEquals(37, delay.delayMs)
            assertEquals(testUrl, seenUrl)
            assertEquals(2080, seenPort)
            assertEquals(1500, seenTimeout)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun urlTestRejectsNonCurrentLinkAndDisabledMixedInbound() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(
            bridge = bridge,
            pollIntervalMs = 60_000L,
            appUrlTester = XrayAppUrlTester { _, _, _ -> 11 },
        )
        engine.start(session(), host)
        try {
            val wrongLink = runCatching { engine.urlTest("p_else") }.exceptionOrNull()
            assertTrue(wrongLink is EngineException)
            assertTrue(wrongLink?.message.orEmpty().contains("只能测当前链路"))
        } finally {
            engine.stop()
        }
        val bridge2 = FakeBridge()
        val host2 = FakeHost()
        val engine2 = XrayEngine(
            bridge = bridge2,
            pollIntervalMs = 60_000L,
            appUrlTester = XrayAppUrlTester { _, _, _ -> 11 },
        )
        engine2.start(session(settings = AppSettings(localMixedEnabled = false)), host2)
        try {
            val noMixed = runCatching { engine2.urlTest("p_a") }.exceptionOrNull()
            assertTrue(noMixed is EngineException)
            assertTrue(noMixed?.message.orEmpty().contains("本地混合入站"))
        } finally {
            engine2.stop()
        }
    }

    @Test
    fun urlTestFailureIsHumanReadableAndDoesNotEmitFakeDelay() = runBlocking {
        val engine = XrayEngine(
            bridge = FakeBridge(),
            pollIntervalMs = 60_000L,
            appUrlTester = XrayAppUrlTester { _, _, _ -> throw java.io.IOException("测速地址返回 HTTP 500") },
            localMixedProbe = localMixedOkProbe,
        )
        val host = FakeHost()
        engine.start(
            session(
                settings = AppSettings(localMixedEnabled = true, localSocksPort = 2080),
                config = CONFIG_WITH_LOCAL_MIXED,
            ),
            host,
        )
        try {
            val thrown = runCatching { engine.urlTest("p_a") }.exceptionOrNull()
            assertTrue(thrown is EngineException)
            assertTrue(thrown?.message.orEmpty().contains("应用层 URL 测速失败：测速地址返回 HTTP 500"))
            assertFalse(thrown?.message.orEmpty().contains("p_a"))
        } finally {
            engine.stop()
        }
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
        assertEquals("26.12.22", XrayEngine(bridge = throwing).version)

        val prefixed = FakeBridge().apply { versionProvider = { "v26.12.22" } }
        assertEquals("26.12.22", XrayEngine(bridge = prefixed).version)

        val blank = FakeBridge().apply { versionProvider = { "  " } }
        assertEquals("26.12.22", XrayEngine(bridge = blank).version)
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
        assertEquals(listOf(Cidr("fdfe:dcba:9876::1", 126)), disabled.ipv6Addresses)
        assertEquals(listOf(Cidr("::", 0)), disabled.ipv6Routes)
        assertTrue(disabled.ipv6ExcludeRoutes.isEmpty())
        assertEquals(listOf("223.5.5.5"), disabled.dnsServers)
        assertTrue(disabled.addDnsServers)
        assertNull(disabled.perApp)

        val proxyOnly = buildXrayTunRequest(AppSettings(ipv6Mode = Ipv6Mode.PROXY_ONLY))
        assertEquals(listOf(Cidr("fdfe:dcba:9876::1", 126)), proxyOnly.ipv6Addresses)
        assertEquals(12, proxyOnly.ipv6ExcludeRoutes.size)
        fun excluded(ip: String): Boolean {
            val bytes = java.net.InetAddress.getByName(ip).address
            return proxyOnly.ipv6ExcludeRoutes.any { cidr ->
                val network = java.net.InetAddress.getByName(cidr.address).address
                (0 until cidr.prefix).all { bit ->
                    val mask = 128 shr (bit % 8)
                    (network[bit / 8].toInt() and mask) == (bytes[bit / 8].toInt() and mask)
                }
            }
        }
        assertFalse("FakeIP first address must remain in TUN", excluded("fc00::1"))
        assertFalse("FakeIP last address must remain in TUN", excluded("fc00:3fff:ffff:ffff:ffff:ffff:ffff:ffff"))
        assertTrue(excluded("fc00:4000::"))
        assertTrue(excluded("fd00::53"))
        assertTrue(excluded("fe80::1"))

        val noIpDns = buildXrayTunRequest(
            AppSettings(
                dns = DnsSettings(
                    remote = DnsServerConfig(host = "dns.google"),
                    direct = DnsServerConfig(host = "dns.alidns.com"),
                ),
            ),
        )
        assertEquals(listOf("192.0.2.53"), noIpDns.dnsServers)
        assertTrue(noIpDns.addDnsServers)
        val onlyV6 = DnsSettings(
            remote = DnsServerConfig(host = "fd00::123"),
            direct = DnsServerConfig(host = "dns.alidns.com"),
        )
        for (mode in listOf(Ipv6Mode.DISABLED, Ipv6Mode.PROXY_ONLY)) {
            val filtered = buildXrayTunRequest(AppSettings(ipv6Mode = mode, dns = onlyV6))
            assertEquals(listOf("192.0.2.53"), filtered.dnsServers)
        }
    }

    @Test
    fun outboundTrafficIsDiscardedWhenGenerationAdvancesDuringStatsFetch() = runBlocking {
        var engineRef: XrayEngine? = null
        val bridge = FakeBridge().apply {
            statsProvider = {
                // 模拟服务 reload/stop 在取数期间推进代次：本批 stats 属于旧代次。
                engineRef?.advanceGeneration()
                """{"p_a":{"uplink":100,"downlink":50}}"""
            }
        }
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        engineRef = engine
        engine.start(session(), host)

        // start 内首轮采样 + 显式一轮采样都在取数期间被推进代次：整批丢弃，不 emit。
        engine.pollStatsOnce()
        val staleOutbound = withTimeoutOrNull(300L) {
            engine.events.filterIsInstance<EngineEvent.OutboundTraffic>().first()
        }
        assertNull("取数期间代次被推进时不得 emit OutboundTraffic", staleOutbound)
        val staleTraffic = withTimeoutOrNull(200L) {
            engine.events.filterIsInstance<EngineEvent.Traffic>().first()
        }
        assertNull("取数期间代次被推进时不得 emit Traffic", staleTraffic)

        // 代次稳定后同一批 stats 正常上报，且盖的是取数前快照的代次戳（不是 emit 时现读）。
        bridge.statsProvider = { """{"p_a":{"uplink":100,"downlink":50}}""" }
        val generationBefore = engine.generation
        engine.pollStatsOnce()
        val fresh = withTimeout(2_000L) {
            engine.events.filterIsInstance<EngineEvent.OutboundTraffic>().first()
        }
        assertEquals(generationBefore, fresh.generation)
        assertEquals("p_a", fresh.tag)
        assertEquals(100L, fresh.uplinkTotal)
        assertEquals(50L, fresh.downloadTotal)
        engine.stop()
    }

    @Test
    fun localMixedPostcheckFailureInStartStopsNativeKernelBeforeReportingFailure() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L)
        // 本地入站端口无效 → LocalMixedPostcheck 立即后验失败（不依赖真实 /proc / 端口）。
        val badSettings = AppSettings(localMixedEnabled = true, localSocksPort = 0)
        val thrown = runCatching { engine.start(session(settings = badSettings), host) }.exceptionOrNull()
        assertTrue("后验失败必须抛错：$thrown", thrown is IllegalStateException)
        assertTrue(thrown!!.message.orEmpty().contains("本地入站端口设置无效"))
        // 1.0.16 #4：原生内核已 start 成功 → 清理必须 bridge.stop() 关内核，不能留下在跑的内核。
        assertEquals("后验失败必须关闭原生内核", 1, bridge.stopCalls)
        assertEquals("TUN 必须关闭", 1, host.closeCount)
        assertFalse(host.active)
        // 失败后不得对外表现成在跑（urlTest 明确拒绝，不返回假延迟）。
        val urlTestError = runCatching { engine.urlTest("p_a") }.exceptionOrNull()
        assertTrue(urlTestError is EngineException)
        // 失败后 stop 不应再调用一次原生 stop（内核已关）。
        engine.stop()
        assertEquals(1, bridge.stopCalls)
    }

    @Test
    fun localMixedPostcheckFailureInReloadStopsNewKernelAndKeepsHostForOldConfigRestore() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L, localMixedProbe = localMixedOkProbe)
        val old = session(
            settings = AppSettings(localMixedEnabled = true, localSocksPort = 2080),
            config = CONFIG_WITH_LOCAL_MIXED,
        )
        engine.start(old, host)
        assertEquals(1, bridge.startCalls.size)
        assertEquals(0, bridge.stopCalls)

        val bad = old.copy(
            config = """{"stats":{},"policy":{"system":{"statsOutboundUplink":true,"statsOutboundDownlink":true}},"changed":true}""",
            settings = AppSettings(localMixedEnabled = true, localSocksPort = 0),
        )
        val thrown = runCatching { engine.reload(bad) }.exceptionOrNull()
        assertTrue("重载后验失败必须抛错：$thrown", thrown is IllegalStateException)
        assertTrue(thrown!!.message.orEmpty().contains("本地入站端口设置无效"))
        // 1.0.16 #4：失败的新内核必须被 bridge.stop() 关掉（不能两个内核同时在跑/继续占端口）。
        // 1 次是 reload 开头停旧内核，另 1 次是后验失败后关闭新内核。
        assertEquals("重载后验失败必须关闭新内核", 2, bridge.stopCalls)
        assertEquals("保留 TUN fd 供旧配置恢复", 0, host.closeCount)
        assertTrue(host.active)

        // 服务层随后用旧配置恢复：上一个失败内核已停，恢复重载直接 start，不再多调一次 stop。
        engine.reload(old)
        assertEquals(3, bridge.startCalls.size)
        assertEquals(2, bridge.stopCalls)
        assertEquals(0, host.closeCount)

        engine.stop()
        assertEquals(3, bridge.stopCalls)
        assertEquals(1, host.closeCount)
        assertFalse(host.active)
    }

    @Test
    fun localMixedEnabledButConfigMissingInboundFailsInsteadOfSkipping() = runBlocking {
        // 1.0.16 #5c：配置里没有本地 mixed 入站（旧实现用 config.contains(port) 跳过后验 → 假成功）。
        // 即使端口数字作为子串出现在配置别处，也必须判失败并关闭已启动的原生内核。
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = XrayEngine(bridge = bridge, pollIntervalMs = 60_000L, localMixedProbe = localMixedOkProbe)
        val missingInbound = session(
            settings = AppSettings(localMixedEnabled = true, localSocksPort = 2080),
            config = """{"stats":{},"note":"timeout=12080 and port 2080"}""",
        )
        val thrown = runCatching { engine.start(missingInbound, host) }.exceptionOrNull()
        assertTrue("缺失本地入站必须报失败而不是跳过：$thrown", thrown is IllegalStateException)
        assertTrue(thrown!!.message.orEmpty().contains("本地入站配置缺失"))
        assertEquals("后验失败必须关闭原生内核", 1, bridge.stopCalls)
        assertEquals("TUN 必须关闭", 1, host.closeCount)
        assertFalse(host.active)
    }

    /** 1.0.16 #5c：本地入站后验用的注入探测（不依赖真实 /proc 与端口）。 */
    private val localMixedOkProbe: (Int, Boolean, Long) -> ListenVerifyResult = { _, _, _ ->
        ListenVerifyResult(
            ok = true,
            path = ListenVerifyPath.PROC_OWNED,
            detail = "injected ok",
            wildcardVerified = true,
        )
    }

    companion object {
        private const val CONFIG_WITH_STATS =
            """{"stats":{},"policy":{"system":{"statsOutboundUplink":true,"statsOutboundDownlink":true}}}"""

        /** 1.0.16 #5c：结构化声明了 2080 本地 mixed 入站的 Xray 配置。 */
        private const val CONFIG_WITH_LOCAL_MIXED =
            """{"inbounds":[{"tag":"mixed-in","protocol":"mixed","listen":"127.0.0.1","port":2080}],"stats":{},"policy":{"system":{"statsOutboundUplink":true,"statsOutboundDownlink":true}}}"""
    }
}
