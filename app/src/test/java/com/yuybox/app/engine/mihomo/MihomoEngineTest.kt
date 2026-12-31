package com.yuybox.app.engine.mihomo

import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.engine.TunRequest
import com.yuybox.app.service.HealthProbeErrorCode
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.PerAppVpnMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * MihomoEngine 集成测试（纯 JVM）：用假 JNI 桥 + 假 EngineHost + 假 Clash API（自写 ServerSocket HTTP，
 * 不依赖 com.sun.net.httpserver），验证 start 的 TUN/随机 controller+secret、遥测事件映射
 * （connections/traffic/groups/delays/logs）、selectOutbound/urlTest/clearLogs、
 * 遥测断线不重启内核、reload 成功与失败恢复、stop 清理；
 * 以及 reload 后本地入站监听后验（/proc/net/tcp(6) 解析与判定、/proc 不可读时 loopback connect 兜底、
 * 后验失败回滚旧会话，见 LocalListenProbe.kt）。
 */
class MihomoEngineTest {
    private data class StartCall(
        val configYaml: String,
        val tunFd: Int,
        val homeDir: String,
        val controllerAddr: String,
        val secret: String,
    )

    private class FakeBridge : MihomoNativeBridge {
        val startCalls = CopyOnWriteArrayList<StartCall>()
        val stopCalls = AtomicInteger(0)

        @Volatile
        var failNextStart = false

        @Volatile
        var failNextStartMessage: String? = null

        @Volatile
        var failStop: String? = null

        @Volatile
        var api: FakeHttpServer? = null

        @Volatile
        var keepTrafficOpen = false

        override fun start(
            configYaml: String,
            tunFd: Int,
            homeDir: String,
            controllerAddr: String,
            secret: String,
            routes: MihomoAppRoutes,
        ): String? {
            startCalls += StartCall(configYaml, tunFd, homeDir, controllerAddr, secret)
            failNextStartMessage?.let { message ->
                failNextStartMessage = null
                return message
            }
            if (failNextStart) {
                failNextStart = false
                return "invalid mihomo config"
            }
            return try {
                val port = controllerAddr.substringAfterLast(':').toInt()
                val server = FakeHttpServer(port)
                server.responder = { request ->
                    val response = clashRoute(request)
                    if (keepTrafficOpen && request.path == "/traffic") response.copy(keepOpen = true) else response
                }
                api = server
                null
            } catch (t: Throwable) {
                "fake api bind failed: ${t.message}"
            }
        }

        override fun stop(): String? {
            stopCalls.incrementAndGet()
            runCatching { api?.close() }
            api = null
            return failStop
        }

        override fun version(): String = "v1.19.36"
    }

    private class FakeHost : EngineHost {
        @Volatile
        var interactive = true

        override fun isInteractive(): Boolean = interactive

        val tunRequests = CopyOnWriteArrayList<TunRequest>()
        val closeTunCalls = AtomicInteger(0)
        private val nextFd = AtomicInteger(10)

        override fun openTun(request: TunRequest): Int {
            tunRequests += request
            return nextFd.getAndIncrement()
        }

        override fun closeTun() {
            closeTunCalls.incrementAndGet()
        }

        override fun protectSocket(fd: Int): Boolean = true

        var owner: SocketOwner? = null
        var lookupError: Exception? = null
        var tuple: List<Any>? = null

        override fun ownerForUid(uid: Int): SocketOwner? {
            lookupError?.let { throw it }
            return owner
        }

        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String,
            sourcePort: Int,
            destinationAddress: String,
            destinationPort: Int,
        ): SocketOwner? {
            tuple = listOf(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort)
            lookupError?.let { throw it }
            return owner
        }

        override fun interfaces(): List<HostInterface> = emptyList()

        override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit

        override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit

        override fun registerTunInterface(name: String) = Unit

        override fun underlyingNetwork(): HostNetwork? = null
    }

    @Test
    fun failedDialsReportSelectedRuleWithoutSuppressingImmediateRecovery() {
        val host = FakeHost().apply { owner = SocketOwner(10123, packages = listOf("com.example.target")) }
        val logs = mutableListOf<Pair<EngineLogLevel, String>>()
        val routes = MihomoAppRoutes(host) { level, line -> logs += level to line }
        routes.record(10123, "UID[2]", "p_exit", 2)
        routes.record(10123, "UID[2]", "p_exit", 1)
        routes.record(10123, "UID[2]", "p_exit")
        routes.record(10123, "UID[2]", "p_exit", domain = true)
        val prefix = "[app-route] engine=mihomo package=com.example.target uid=10123 rule=UID[2] outbound=p_exit"
        assertEquals(listOf(
            EngineLogLevel.ERROR to "$prefix status=dial_failed reason=REALITY_AUTH",
            EngineLogLevel.ERROR to "$prefix status=dial_failed reason=DIAL_ERROR",
            EngineLogLevel.INFO to prefix,
            EngineLogLevel.INFO to "$prefix destination=domain",
        ), logs)
    }

    @Test
    fun appRoutingForwardsTheOriginalSocketTupleAndOnlyReportsActualDecisions() {
        val host = FakeHost()
        val logs = mutableListOf<Pair<EngineLogLevel, String>>()
        val routes = MihomoAppRoutes(host) { level, text -> logs += level to text }
        val next = MihomoAppRoutes(host) { _, _ -> }
        assertNotEquals(routes.epoch, next.epoch)
        fun owner() = routes.ownerUid(17, "2001:db8::1", 41234, "2001:db8::2", 443)
        assertEquals(-1, owner())
        host.owner = SocketOwner(userId = 0)
        assertEquals(-1, owner())
        host.owner = SocketOwner(userId = 10123, packages = listOf("com.example.target"))
        assertEquals(10123, owner())
        assertEquals(listOf(17, "2001:db8::1", 41234, "2001:db8::2", 443), host.tuple)
        host.lookupError = SecurityException("no permission")
        assertEquals(-1, owner())
        assertTrue(logs.isEmpty())
        host.lookupError = null
        routes.record(10123, "UID[2]", "p_exit")
        routes.record(10123, "UID[3]", "p_exit")
        host.owner = SocketOwner(10123, packages = listOf("com.one", "com.two"))
        routes.record(10123, "NOT-UID[4]", "DIRECT")
        host.lookupError = SecurityException("unavailable")
        routes.record(10123, "UID[2]", "p_exit")
        routes.record(-1, "OWNER_UNAVAILABLE", "REJECT")
        assertEquals(5, logs.size)
        assertEquals(EngineLogLevel.INFO to "[app-route] engine=mihomo package=com.example.target uid=10123 rule=UID[2] outbound=p_exit", logs.first())
        assertTrue(logs[1].second.endsWith("rule=UID[3] outbound=p_exit"))
        assertTrue(logs[2].second.endsWith("package=<shared> uid=10123 rule=NOT-UID[4] outbound=DIRECT"))
        assertTrue(logs[3].second.endsWith("package=<unknown> uid=10123 rule=UID[2] outbound=p_exit"))
        assertEquals(EngineLogLevel.ERROR to "[app-route] engine=mihomo package=<unknown> uid=-1 rule=OWNER_UNAVAILABLE outbound=REJECT", logs.last())
    }

    companion object {
        private fun clashRoute(request: FakeHttpRequest): FakeHttpResponse {
            val path = request.path.substringBefore('?')
            return when {
                request.method == "GET" && path == "/version" ->
                    FakeHttpResponse(200, "{\"version\":\"v1.19.36\",\"meta\":true}")
                request.method == "GET" && path == "/traffic" ->
                    FakeHttpResponse(200, "{\"up\":5,\"down\":6}\n")
                request.method == "GET" && path == "/logs" ->
                    FakeHttpResponse(200, "{\"type\":\"info\",\"payload\":\"hello-mihomo\"}\n")
                request.method == "GET" && path == "/connections" -> FakeHttpResponse(
                    200,
                    """
                        {"uploadTotal":100,"downloadTotal":200,"memory":300,"connections":[{
                          "id":"c1","metadata":{"network":"tcp","type":"TUN","sourceIP":"172.19.0.2","sourcePort":"1111",
                            "destinationIP":"1.1.1.1","destinationPort":"443","host":"example.com","inboundName":"DEFAULT-TUN"},
                          "upload":10,"download":20,"start":"2026-12-27T04:00:00Z","chains":["p_exit"],"rule":"Match","rulePayload":""
                        }]}
                    """.trimIndent(),
                )
                request.method == "GET" && path == "/proxies" -> FakeHttpResponse(
                    200,
                    """
                        {"proxies":{
                          "GLOBAL":{"type":"Selector","now":"p_exit","all":["p_exit","g_sel"],"history":[]},
                          "g_sel":{"type":"Selector","now":"p_exit","all":["p_exit"],"history":[]},
                          "p_exit":{"type":"Vless","history":[{"time":"2026-12-27T04:00:00Z","delay":88}]}
                        }}
                    """.trimIndent(),
                )
                request.method == "PUT" && path.startsWith("/proxies/") -> FakeHttpResponse(200, "{}")
                request.method == "GET" && path.endsWith("/delay") && path.startsWith("/proxies/") ->
                    FakeHttpResponse(200, "{\"delay\":42}")
                request.method == "GET" && path.endsWith("/delay") && path.startsWith("/group/") ->
                    FakeHttpResponse(200, "{\"p_a\":11}")
                request.method == "DELETE" && path.startsWith("/connections") -> FakeHttpResponse(200, "")
                else -> FakeHttpResponse(404, "{\"message\":\"not found\"}")
            }
        }
    }

    private suspend fun Channel<EngineEvent>.awaitEvent(match: (EngineEvent) -> Boolean): EngineEvent {
        return withTimeout(8000L) {
            var found: EngineEvent? = null
            while (found == null) {
                val event = receive()
                if (match(event)) found = event
            }
            found!!
        }
    }

    /**
     * 1.0.16 #5c：普通样本关闭本地入站（默认配置不含 mixed-port，开启本地入站会按“配置缺失”
     * 直接后验失败）。本地入站后验相关测试显式传 localMixedEnabled=true + 带 mixed-port 的配置。
     */
    private fun sampleSession(
        workingDir: String,
        config: String = "mode: rule\nrules:\n  - MATCH,p_exit\n",
        settings: AppSettings = AppSettings(localMixedEnabled = false),
    ): EngineSession =
        EngineSession(
            engine = KernelEngine.MIHOMO,
            config = config,
            format = ConfigFormat.MIHOMO_YAML,
            configPath = "$workingDir/config.yaml",
            workingDir = workingDir,
            settings = settings,
            profileTags = mapOf("p" to "p_exit"),
            tagProfiles = mapOf("p_exit" to "p"),
            finalTag = "p_exit",
            groupTags = mapOf("g" to "g_sel"),
        )

    // ===================== 本地入站监听后验（1.0.15 #3 / #6）测试工具 =====================

    /** /proc/net/tcp(6) 表头行：第一列是 "sl"，不是数据行。 */
    private val procTcpHeader =
        "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"

    /** 构造一行 /proc/net/{tcp,tcp6,udp,udp6} 数据（地址为原始十六进制，端口自动转 4 位 hex）。 */
    private fun procLine(
        sl: Int,
        addressHex: String,
        port: Int,
        state: String = "0A",
        uid: Int = 0,
        inode: Int = 1,
    ): String = String.format(
        "  %d: %s:%04X 00000000:0000 %s 00000000:00000000 00:00000000 00000000 %d 0 %d",
        sl,
        addressHex,
        port,
        state,
        uid,
        inode,
    )

    /**
     * 可注入的 [LocalListenVerifier]：/proc 表由 [proc] 提供（缺失路径按 null=读不到），
     * 时钟每次调用推进 200ms（timeoutMs=0 时只轮询一次，不会真等）。
     */
    private fun verifierWith(
        proc: Map<String, List<String>?>,
        selfUid: Int? = null,
        ownInodes: Set<String>? = null,
        connect: (Int, Int) -> Boolean = { _, _ -> false },
        clock: AtomicLong = AtomicLong(0L),
        onSleep: () -> Unit = {},
    ): LocalListenVerifier = LocalListenVerifier(
        readProcFile = { path -> proc[path] },
        selfUid = { selfUid },
        ownSocketInodes = { ownInodes },
        loopbackConnect = connect,
        nowMs = { clock.addAndGet(200L) },
        sleepMs = { onSleep() },
        pollIntervalMs = 1L,
    )

    private val localMixedConfig = "mode: rule\nrules:\n  - MATCH,p_exit\nmixed-port: 2080\n"

    private val lanShareConfig = localMixedConfig + "allow-lan: true\nbind-address: \"*\"\n"

    @Test
    fun screenOffUnsubscribesTrafficAndWakeResubscribesWithoutRestartingKernel() = runBlocking {
        val bridge = FakeBridge().apply { keepTrafficOpen = true }
        val host = FakeHost().apply { interactive = false }
        val engine = MihomoEngine(
            bridge = bridge, connectionsPollMs = 60_000, proxiesPollMs = 60_000, trafficPowerCheckMs = 20,
        )
        val workingDir = Files.createTempDirectory("mihomo-traffic-power").toFile().absolutePath
        suspend fun await(condition: () -> Boolean) = withTimeout(5_000) {
            while (!condition()) delay(10)
        }
        try {
            engine.start(sampleSession(workingDir), host)
            val api = bridge.api!!
            await { api.requests.any { it.path == "/connections" } && api.requests.any { it.path.startsWith("/logs") } }
            delay(80)
            assertFalse("starting asleep must not subscribe to native one-second traffic", api.requests.any { it.path == "/traffic" })
            host.interactive = true
            await { api.activeStreams.get() == 1 }
            host.interactive = false
            await { api.activeStreams.get() == 0 }
            val trafficRequests = api.requests.count { it.path == "/traffic" }
            delay(100)
            assertEquals(trafficRequests, api.requests.count { it.path == "/traffic" })
            engine.selectOutbound("g_sel", "p_exit")
            assertTrue("shared API survives traffic cancellation", api.requests.any { it.method == "PUT" })
            assertEquals(1, bridge.startCalls.size)
            assertEquals(0, bridge.stopCalls.get())
            assertEquals(1, host.tunRequests.size)
            assertEquals(0, host.closeTunCalls.get())

            // A reload starts a fresh telemetry driver, including when the device remains asleep.
            engine.reload(sampleSession(workingDir, config = "mode: rule\nrules:\n  - MATCH,p_exit\n# reload\n"))
            val reloadedApi = bridge.api!!
            await { reloadedApi.requests.any { it.path == "/connections" } }
            delay(80)
            assertFalse(reloadedApi.requests.any { it.path == "/traffic" })
            host.interactive = true
            await { reloadedApi.activeStreams.get() == 1 }
            withTimeout(5_000) { engine.stop() }
            await { reloadedApi.activeStreams.get() == 0 }
            val stoppedCount = reloadedApi.requests.size
            host.interactive = false
            delay(80)
            host.interactive = true
            delay(80)
            assertEquals("stop must cancel the power monitor and prevent stream resurrection", stoppedCount, reloadedApi.requests.size)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun snapshotRatesUseMonotonicDeltasAndResetWithoutSpikes() {
        val rate = MihomoSnapshotTrafficRate()
        assertEquals(0L to 0L, rate.sample(100, 200, 1_000_000_000))
        assertEquals(10L to 20L, rate.sample(200, 400, 11_000_000_000))
        assertEquals(0L to 0L, rate.sample(1, 2, 21_000_000_000))
        assertEquals(1L to 2L, rate.sample(11, 22, 31_000_000_000))
        assertEquals(0L to 0L, rate.sample(21, 42, 31_000_000_000))
        assertEquals(0L to 0L, rate.sample(31, 62, 30_000_000_000))
        assertEquals(0L to 0L, rate.sample(-1, 62, 40_000_000_000))
        assertEquals(0L to 0L, rate.sample(100, 200, 50_000_000_000))
        assertEquals(0L to 0L, MihomoSnapshotTrafficRate().sample(1_000_000, 2_000_000, 60_000_000_000))
    }

    @Test
    fun startWiresTunRandomControllerAndTelemetry() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 100, proxiesPollMs = 100, random = SecureRandom())
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        val workingDir = Files.createTempDirectory("mihomo-engine-test").toFile().absolutePath
        try {
            engine.start(sampleSession(workingDir), host)
            assertEquals(1, bridge.startCalls.size)
            val start = bridge.startCalls[0]
            assertTrue("controller 必须是 127.0.0.1 随机端口", start.controllerAddr.startsWith("127.0.0.1:"))
            assertTrue("secret 必须是 64 位随机 hex", start.secret.matches(Regex("[0-9a-f]{64}")))
            assertEquals(10, start.tunFd)
            assertEquals(1, host.tunRequests.size)
            val tun = host.tunRequests[0]
            assertEquals(listOf(Cidr("172.19.0.1", 30)), tun.ipv4Addresses)
            assertTrue(tun.autoRoute)
            assertNotNull(bridge.api)

            val connections = events.awaitEvent { it is EngineEvent.Connections } as EngineEvent.Connections
            assertTrue(connections.reset)
            assertEquals(1, connections.upsert.size)
            assertEquals("p_exit", connections.upsert[0].outbound)
            assertEquals("example.com:443", connections.upsert[0].destination)

            events.awaitEvent { it is EngineEvent.Traffic && it.traffic.uploadTotal == 100L }
            val groups = events.awaitEvent { it is EngineEvent.Groups } as EngineEvent.Groups
            assertTrue(groups.groups.containsKey("GLOBAL"))
            assertTrue(groups.groups.containsKey("g_sel"))
            val delays = events.awaitEvent { it is EngineEvent.Delays } as EngineEvent.Delays
            assertEquals(88, delays.delays["p_exit"]?.delayMs)
            events.awaitEvent { it is EngineEvent.OutboundTraffic && it.tag == "p_exit" }
            events.awaitEvent { it is EngineEvent.Logs && it.entries.any { log -> log.message == "hello-mihomo" } }

            engine.selectOutbound("g_sel", "p_exit")
            val put = bridge.api!!.requests.last { it.method == "PUT" }
            assertEquals("/proxies/g_sel", put.path)
            assertEquals("{\"name\":\"p_exit\"}", put.body)

            engine.urlTest("p_exit", "https://example.com/a?b=c", 2000)
            val proxyDelay = events.awaitEvent {
                it is EngineEvent.Delays && it.delays["p_exit"]?.delayMs == 42
            } as EngineEvent.Delays
            assertEquals(42, proxyDelay.delays["p_exit"]?.delayMs)

            engine.urlTest("g_sel", "https://example.com", 2000)
            events.awaitEvent { it is EngineEvent.Delays && it.delays.containsKey("p_a") }

            engine.clearLogs()
            events.awaitEvent { it is EngineEvent.LogsCleared }

            // 遥测流会 EOF/重连，但绝不能重启内核会话。
            val startsBefore = bridge.startCalls.size
            delay(500)
            assertEquals(startsBefore, bridge.startCalls.size)
        } finally {
            engine.stop()
            collector.cancel()
        }
        assertTrue(bridge.stopCalls.get() >= 1)
        assertTrue(host.closeTunCalls.get() >= 1)
    }

    @Test
    fun healthDistinguishesTargetHttpFromControllerStatus() = runBlocking {
        val bridge = FakeBridge()
        val engine = MihomoEngine(bridge = bridge)
        val directory = Files.createTempDirectory("mihomo-health").toFile()
        try {
            engine.start(sampleSession(directory.absolutePath), FakeHost())
            var response = FakeHttpResponse(200, """{"targetStatus":204,"delay":42}""")
            bridge.api!!.responder = { request ->
                if ("yuy-health=1" in request.path) response else clashRoute(request)
            }
            suspend fun measure() = engine.urlTestForHealth("p_exit", "https://health.example/", 2000)
            assertEquals(42, measure())
            for (code in listOf(403, 429, 503, 504)) {
                response = FakeHttpResponse(200, """{"targetStatus":$code,"delay":0}""")
                val failure = runCatching { measure() }.exceptionOrNull()
                assertEquals(HealthProbeErrorCode.TARGET_HTTP_STATUS, HealthProbeErrorCode.parse(failure?.message))
            }
            for (bad in listOf(FakeHttpResponse(503, "private detail"), FakeHttpResponse(200, """{"delay":42}"""))) {
                response = bad
                val failure = runCatching { measure() }.exceptionOrNull()
                assertEquals(HealthProbeErrorCode.ENGINE_API_ERROR, HealthProbeErrorCode.parse(failure?.message))
                assertFalse("private detail" in failure?.message.orEmpty())
            }
            response = FakeHttpResponse(504, "")
            assertEquals(0, measure())
        } finally {
            engine.stop()
            directory.deleteRecursively()
        }
    }

    @Test
    fun globalModeSelectsFinalOutboundOnStart() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 60_000, proxiesPollMs = 60_000, random = SecureRandom())
        val workingDir = Files.createTempDirectory("mihomo-global-mode").toFile().absolutePath
        val config = "mode: \"global\"\nrules:\n  - MATCH,p_exit\n"
        try {
            engine.start(sampleSession(workingDir, config), host)
            val api = bridge.api
            assertNotNull("Clash API 应已就绪", api)
            val put = api!!.requests.firstOrNull { req ->
                req.method == "PUT" && req.path == "/proxies/GLOBAL"
            }
            assertNotNull("GLOBAL 模式必须在启动后 PUT /proxies/GLOBAL 落地选中节点，实际请求=${api.requests.map { it.method + ' ' + it.path }}", put)
            assertEquals("{\"name\":\"p_exit\"}", put!!.body)
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun ruleModeDoesNotSelectGlobalOutbound() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 60_000, proxiesPollMs = 60_000, random = SecureRandom())
        val workingDir = Files.createTempDirectory("mihomo-rule-mode").toFile().absolutePath
        try {
            engine.start(sampleSession(workingDir, "mode: rule\nrules:\n  - MATCH,p_exit\n"), host)
            val api = bridge.api
            assertNotNull(api)
            val globalPuts = api!!.requests.filter { it.method == "PUT" && it.path == "/proxies/GLOBAL" }
            assertTrue("规则模式不应通过 GLOBAL 组选择节点：${api.requests.map { it.method + ' ' + it.path }}", globalPuts.isEmpty())
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun reloadRejectsTunParameterChangeWithoutTouchingCurrentTunnel() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 60_000, proxiesPollMs = 60_000, random = SecureRandom())
        val workingDir = Files.createTempDirectory("mihomo-tun-fingerprint").toFile().absolutePath
        val old = sampleSession(workingDir)
        try {
            engine.start(old, host)
            assertEquals(1, bridge.startCalls.size)
            val changed = old.copy(
                config = "mode: rule\nrules:\n  - MATCH,p_exit\n# changed\n",
                settings = old.settings.copy(tunMtu = 1400),
            )
            val error = runCatching { engine.reload(changed) }.exceptionOrNull()
            assertTrue("TUN 参数变化必须明确拒绝而非静默复用旧 TUN：$error", error is com.yuybox.app.engine.EngineReloadException)
            assertTrue((error as com.yuybox.app.engine.EngineReloadException).oldConfigRestored)
            assertTrue(error.message.orEmpty().contains("TUN 参数"))
            assertEquals("拒绝后不得重启内核", 1, bridge.startCalls.size)
            assertEquals("拒绝后不得关闭/重建 TUN", 1, host.tunRequests.size)
            assertEquals(0, host.closeTunCalls.get())
            // 旧会话仍可用。
            bridge.api!!.requests.clear()
            engine.selectOutbound("g_sel", "p_exit")
            assertTrue(bridge.api!!.requests.any { it.method == "PUT" })
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun reloadRejectsEveryTunRelevantSettingsChange() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 60_000, proxiesPollMs = 60_000, random = SecureRandom())
        val workingDir = Files.createTempDirectory("mihomo-tun-settings").toFile().absolutePath
        val base = sampleSession(workingDir)
        try {
            engine.start(base, host)
            assertEquals(1, bridge.startCalls.size)
            val variants = listOf(
                "MTU" to base.settings.copy(tunMtu = 1400),
                "IPv6 关闭" to base.settings.copy(ipv6Mode = Ipv6Mode.DISABLED),
                "IPv6 仅代理" to base.settings.copy(ipv6Mode = Ipv6Mode.PROXY_ONLY),
                "allowBypass" to base.settings.copy(allowBypass = true),
                "per-app 开启" to base.settings.copy(
                    perAppVpnEnabled = true,
                    perAppVpnPackages = listOf("com.example.a"),
                ),
                "per-app 模式" to base.settings.copy(
                    perAppVpnEnabled = true,
                    perAppVpnMode = PerAppVpnMode.ALLOWLIST,
                    perAppVpnPackages = listOf("com.example.a"),
                ),
                "per-app 包列表" to base.settings.copy(
                    perAppVpnEnabled = true,
                    perAppVpnMode = PerAppVpnMode.ALLOWLIST,
                    perAppVpnPackages = listOf("com.example.b"),
                ),
            )
            for ((name, changedSettings) in variants) {
                val error = runCatching {
                    engine.reload(base.copy(settings = changedSettings))
                }.exceptionOrNull()
                val reloadException = error as? com.yuybox.app.engine.EngineReloadException
                assertNotNull("$name 变化必须明确拒绝而非静默复用旧 TUN：$error", reloadException)
                assertTrue("$name 被拒绝时旧配置必须仍在运行", reloadException!!.oldConfigRestored)
                assertEquals("$name 拒绝后不得重启内核", 1, bridge.startCalls.size)
            }
            assertEquals("拒绝后不得关闭/重建 TUN", 1, host.tunRequests.size)
            assertEquals(0, host.closeTunCalls.get())
            // 连续拒绝后旧会话仍可用。
            bridge.api!!.requests.clear()
            engine.selectOutbound("g_sel", "p_exit")
            assertTrue(bridge.api!!.requests.any { it.method == "PUT" })
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun reloadAllowsNonTunSettingsChangeWhileReusingTun() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 60_000, proxiesPollMs = 60_000, random = SecureRandom())
        val workingDir = Files.createTempDirectory("mihomo-non-tun-settings").toFile().absolutePath
        val old = sampleSession(workingDir)
        try {
            engine.start(old, host)
            val oldFd = bridge.startCalls[0].tunFd
            // 路由/规则/DNS 设置不改 VpnService.Builder 参数，内核会以新配置重启，必须允许并复用 TUN。
            val changed = old.copy(
                settings = old.settings.copy(
                    bypassLan = !old.settings.bypassLan,
                    routeMode = com.yuybox.core.model.RouteMode.DIRECT,
                    dns = old.settings.dns.copy(cache = false),
                ),
            )
            engine.reload(changed)
            assertEquals(2, bridge.startCalls.size)
            assertEquals(oldFd, bridge.startCalls[1].tunFd)
            assertEquals("非 TUN 参数变化不应重建 TUN", 1, host.tunRequests.size)
            assertEquals(0, host.closeTunCalls.get())
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun reloadRestartsAndRestoresOldSessionOnFailure() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 100, proxiesPollMs = 100, random = SecureRandom())
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        val workingDir = Files.createTempDirectory("mihomo-engine-reload-test").toFile().absolutePath
        val old = sampleSession(workingDir)
        val newConfig = "mode: rule\nrules:\n  - MATCH,p_exit\n# new\n"
        val newSession = old.copy(config = newConfig)
        try {
            engine.start(old, host)
            assertEquals(1, bridge.startCalls.size)
            engine.reload(newSession)
            assertEquals(2, bridge.startCalls.size)
            assertEquals(newConfig, bridge.startCalls[1].configYaml)
            assertNotEquals(
                bridge.startCalls[0].secret + bridge.startCalls[0].controllerAddr,
                bridge.startCalls[1].secret + bridge.startCalls[1].controllerAddr,
            )
            // H 项：Mihomo reload 必须保留同一 TUN fd，reload 期间不关闭 TUN（避免直连泄漏窗口）。
            assertEquals("reload 期间不得关闭 TUN", 0, host.closeTunCalls.get())
            assertEquals("reload 应复用同一 TUN fd", 1, host.tunRequests.size)
            assertEquals(bridge.startCalls[0].tunFd, bridge.startCalls[1].tunFd)

            bridge.failNextStart = true
            val failingConfig = "mode: rule\nrules:\n  - MATCH,p_exit\n# failing\n"
            val failingSession = old.copy(config = failingConfig)
            var reloadError: Throwable? = null
            try {
                engine.reload(failingSession)
            } catch (t: Throwable) {
                reloadError = t
            }
            assertTrue("新配置失败必须抛错让服务感知", reloadError != null)
            val reloadException = reloadError as? com.yuybox.app.engine.EngineReloadException
            assertNotNull("失败应标记旧配置已由引擎恢复，服务层不再二次 reload", reloadException)
            assertTrue(reloadException!!.oldConfigRestored)
            // 第 3 次是失败的新配置启动；引擎内部恢复旧配置时还会再调用一次 native start（第 4 次），
            // 之后抛 EngineReloadException(oldConfigRestored=true)，服务层不再追加第 5 次 reload。
            assertEquals("失败恢复需要一次失败启动 + 一次恢复启动", 4, bridge.startCalls.size)
            assertEquals(failingConfig, bridge.startCalls[2].configYaml)
            assertEquals("恢复的应是失败前的当前会话（newConfig）", newConfig, bridge.startCalls[3].configYaml)
            // 失败启动与恢复启动都复用同一个 TUN fd，恢复过程不关闭/重建 TUN。
            assertEquals(bridge.startCalls[0].tunFd, bridge.startCalls[2].tunFd)
            assertEquals(bridge.startCalls[0].tunFd, bridge.startCalls[3].tunFd)
            assertEquals("恢复过程不得重建 TUN", 1, host.tunRequests.size)
            assertEquals("恢复过程不得关闭 TUN", 0, host.closeTunCalls.get())

            // 恢复后命令仍可用（client 指向恢复后的 controller）。
            bridge.api!!.requests.clear()
            engine.selectOutbound("g_sel", "p_exit")
            assertTrue(bridge.api!!.requests.any { it.method == "PUT" })
        } finally {
            engine.stop()
            collector.cancel()
        }
    }

    @Test
    fun reloadSurfacesNativeBindFailureAndKeepsOldSession() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 60_000, proxiesPollMs = 60_000, random = SecureRandom())
        val workingDir = Files.createTempDirectory("mihomo-bind-fail").toFile().absolutePath
        val old = sampleSession(workingDir)
        try {
            engine.start(old, host)
            bridge.failNextStartMessage =
                "mihomo mixed listener cannot bind 127.0.0.1:2080 (port may already be in use): bind: address already in use"
            val changed = old.copy(config = "mode: rule\nrules:\n  - MATCH,p_exit\n# occupied-port\n")
            val error = runCatching { engine.reload(changed) }.exceptionOrNull()
            val reloadException = error as? com.yuybox.app.engine.EngineReloadException
            assertNotNull("端口绑定失败必须上抛，不能静默假成功：$error", reloadException)
            assertTrue(reloadException!!.oldConfigRestored)
            assertTrue(
                "错误信息应保留绑定失败原因：${reloadException.message}",
                reloadException.message.orEmpty().contains("cannot bind 127.0.0.1:2080"),
            )
            // 1 初始启动 + 1 失败的新配置启动 + 1 旧配置恢复启动
            assertEquals(3, bridge.startCalls.size)
            assertEquals(old.config, bridge.startCalls[2].configYaml)
            assertEquals("恢复旧配置不能重建 TUN", 1, host.tunRequests.size)
            assertEquals("恢复旧配置不能关闭 TUN", 0, host.closeTunCalls.get())
            // 旧会话仍可处理命令（不是把旧引擎停掉后假失败）。
            bridge.api!!.requests.clear()
            engine.selectOutbound("g_sel", "p_exit")
            assertTrue(bridge.api!!.requests.any { it.method == "PUT" })
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun stopSurfacesResidualListenerPortErrorInsteadOfSwallowingIt() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 60_000, proxiesPollMs = 60_000)
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        val workingDir = Files.createTempDirectory("mihomo-stop-error").toFile().absolutePath
        try {
            engine.start(sampleSession(workingDir), host)
            bridge.failStop = "mihomo listeners not released: proxy listener 127.0.0.1:2080 still accepting connections"
            engine.stop()
            val errorLog = events.awaitEvent {
                it is EngineEvent.Logs && it.entries.any { log ->
                    log.level == EngineLogLevel.ERROR && log.message.contains("127.0.0.1:2080")
                }
            } as EngineEvent.Logs
            assertTrue(errorLog.entries.any { it.message.contains("停止未完成") })
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun reloadClearsCumulativeBaselinesAndStampsNewGenerationToken() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(
            bridge = bridge,
            connectionsPollMs = 100,
            proxiesPollMs = 100,
            random = SecureRandom(),
        )
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        val workingDir = Files.createTempDirectory("mihomo-generation-reset").toFile().absolutePath
        try {
            engine.start(sampleSession(workingDir), host)
            val first = events.awaitEvent {
                it is EngineEvent.OutboundTraffic && it.tag == "p_exit"
            } as EngineEvent.OutboundTraffic
            assertEquals(0L, first.generation)
            assertEquals(10L, first.uplinkTotal)
            assertEquals(20L, first.downloadTotal)

            val newGeneration = engine.advanceGeneration()
            assertTrue("新代次必须递增且全进程唯一", newGeneration > first.generation)
            assertEquals(newGeneration, engine.generation)
            engine.reload(
                sampleSession(workingDir, "mode: rule\nrules:\n  - MATCH,p_exit\n# cleared\n"),
            )

            // 旧代次缓冲事件被过滤；新代次同一连接必须从 0 重新累计（10/20），不能叠成 20/40 或残留旧值。
            val second = events.awaitEvent {
                it is EngineEvent.OutboundTraffic &&
                    it.tag == "p_exit" &&
                    it.generation == newGeneration
            } as EngineEvent.OutboundTraffic
            assertEquals(newGeneration, second.generation)
            assertEquals("reload 后 connectionTotals/outboundCumulative 必须清空", 10L, second.uplinkTotal)
            assertEquals(20L, second.downloadTotal)
        } finally {
            runCatching { engine.stop() }
            collector.cancel()
        }
    }

    @Test
    fun outboundTrafficFetchedBeforeGenerationAdvanceIsDiscarded() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 100, proxiesPollMs = 100)
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        val workingDir = Files.createTempDirectory("mihomo-stale-generation").toFile().absolutePath
        // 本批 /connections 数据只属于「代次推进前」的旧代次：chain 用可识别的 p_stale。
        val staleBody = """
            {"uploadTotal":100,"downloadTotal":200,"memory":300,"connections":[{
              "id":"c_stale","metadata":{"network":"tcp","type":"TUN","sourceIP":"172.19.0.2","sourcePort":"2222",
                "destinationIP":"2.2.2.2","destinationPort":"443","host":"stale.example.com","inboundName":"DEFAULT-TUN"},
              "upload":99,"download":99,"start":"2026-12-27T04:00:00Z","chains":["p_stale"],"rule":"Match","rulePayload":""
            }]}
        """.trimIndent()
        try {
            engine.start(sampleSession(workingDir), host)
            val first = events.awaitEvent {
                it is EngineEvent.OutboundTraffic && it.tag == "p_exit"
            } as EngineEvent.OutboundTraffic
            assertEquals(0L, first.generation)

            // 取数期间代次被推进（服务 reload/stop）：本批 /connections 属于旧代次，
            // 必须在 emit 前复检丢弃，绝不能用 emit 时现读的新代次给旧数据盖戳。
            val promoted = AtomicInteger(0)
            bridge.api!!.responder = { request ->
                if (request.method == "GET" && request.path.startsWith("/connections") &&
                    promoted.compareAndSet(0, 1)
                ) {
                    engine.advanceGeneration()
                    FakeHttpResponse(200, staleBody)
                } else {
                    clashRoute(request)
                }
            }
            val deadline = System.currentTimeMillis() + 8_000L
            while (System.currentTimeMillis() < deadline && promoted.get() == 0) delay(20)
            assertEquals("假 /connections 必须被取到", 1, promoted.get())
            val newGeneration = engine.generation

            // 收集代次推进之后收到的所有 OutboundTraffic：旧代次那批（p_stale）不得出现，
            // 新代次同一连接（p_exit）必须照常上报且代次戳正确。
            val captured = ArrayList<EngineEvent.OutboundTraffic>()
            var fresh: EngineEvent.OutboundTraffic? = null
            val waitUntil = System.currentTimeMillis() + 8_000L
            while (fresh == null && System.currentTimeMillis() < waitUntil) {
                val event = withTimeoutOrNull(200L) { events.receive() } ?: continue
                if (event is EngineEvent.OutboundTraffic) {
                    captured += event
                    if (event.tag == "p_exit" && event.generation == newGeneration) fresh = event
                }
            }
            assertNotNull("新代次应恢复上报 OutboundTraffic", fresh)
            assertEquals(newGeneration, fresh!!.generation)
            assertTrue(
                "旧代次取数的 OutboundTraffic 不得 emit：" +
                    captured.map { "${it.tag}@${it.generation}" },
                captured.none { it.tag == "p_stale" },
            )
        } finally {
            runCatching { engine.stop() }
            collector.cancel()
        }
    }

    // ===================== /proc/net/tcp(6) 通配监听解析（纯函数） =====================

    @Test
    fun parseWildcardListenerDetectsListenOnWildcardOnly() {
        // 每个样本单独构造，避免“样本里夹着通配 LISTEN 却断言不算”的混淆。
        val wildcardListen2080 = listOf(
            procTcpHeader,
            procLine(0, "00000000", 2080, state = "0A", inode = 2), // 0.0.0.0:2080 LISTEN（通配）
        )
        val loopbackListen2080 = listOf(
            procTcpHeader,
            procLine(0, "0100007F", 2080, state = "0A", inode = 3), // 127.0.0.1:2080 LISTEN（仅回环）
        )
        val wildcardNonListen = listOf(
            procTcpHeader,
            procLine(0, "00000000", 2080, state = "01", inode = 4), // 0.0.0.0:2080 ESTABLISHED，非 LISTEN
            procLine(1, "00000000", 2080, state = "07", inode = 5), // 0.0.0.0:2080 CLOSE，非 LISTEN
        )
        val wildcardOnlyOn2081 = listOf(
            procTcpHeader,
            procLine(0, "00000000", 2081, state = "0A", inode = 6), // 通配 LISTEN 但在 2081
        )
        assertTrue("0.0.0.0:2080 LISTEN 应识别为通配监听", LocalListenProbe.parseWildcardListener(wildcardListen2080, 2080))
        assertTrue(
            "MihomoEngine.parseWildcardListener 旧入口行为应一致",
            MihomoEngine.parseWildcardListener(wildcardListen2080, 2080),
        )
        assertFalse("只有 127.0.0.1:2080 LISTEN 不算通配监听", LocalListenProbe.parseWildcardListener(loopbackListen2080, 2080))
        assertFalse("2081 上没有监听，不能算 2080 的通配监听", LocalListenProbe.parseWildcardListener(wildcardListen2080, 2081))
        assertFalse("2081 的通配监听不能算 2080", LocalListenProbe.parseWildcardListener(wildcardOnlyOn2081, 2080))
        assertFalse("非 LISTEN 状态(01/07) 不算监听", LocalListenProbe.parseWildcardListener(wildcardNonListen, 2080))
        assertFalse("表头行不算监听", LocalListenProbe.parseWildcardListener(listOf(procTcpHeader), 2080))
        assertFalse("空表不算监听", LocalListenProbe.parseWildcardListener(emptyList(), 2080))
    }

    @Test
    fun parseWildcardListenerAcceptsIpv6WildcardButNotIpv6Loopback() {
        val ipv6Wildcard = listOf(procTcpHeader, procLine(0, "00000000000000000000000000000000", 2080, inode = 11))
        // /proc/net/tcp6 按 32 位字、主机字节序（little-endian）打印：::ffff:0.0.0.0 的第三字是 FFFF0000。
        // 1.0.16 #34：旧测试照抄了字节序写错的常量 "00000000000000000000FFFF00000000"，已修正为内核实际输出。
        val ipv6MappedWildcard = listOf(procTcpHeader, procLine(0, "0000000000000000FFFF000000000000", 2080, inode = 12))
        val ipv6Loopback = listOf(procTcpHeader, procLine(0, "00000000000000000000000001000000", 2080, inode = 13))
        val ipv6MappedLoopback = listOf(procTcpHeader, procLine(0, "0000000000000000FFFF00000100007F", 2080, inode = 14))
        assertTrue(":: LISTEN 是通配", LocalListenProbe.parseWildcardListener(ipv6Wildcard, 2080))
        assertTrue("::ffff:0.0.0.0 LISTEN（双栈绑 IPv4 通配）也是通配", LocalListenProbe.parseWildcardListener(ipv6MappedWildcard, 2080))
        assertFalse("::1 仅回环", LocalListenProbe.parseWildcardListener(ipv6Loopback, 2080))
        assertFalse("::ffff:127.0.0.1 仅回环", LocalListenProbe.parseWildcardListener(ipv6MappedLoopback, 2080))
        assertFalse("端口不同不算", LocalListenProbe.parseWildcardListener(ipv6Wildcard, 2081))
        // 映射形式回环在 evaluate 里应被认作回环（非 lanShare 时可通过，lanShare 要求通配时地址不匹配）。
        val mappedLoopbackOwned = listOf(procTcpHeader, procLine(0, "0000000000000000FFFF00000100007F", 2080, state = "0A", uid = 10123, inode = 15))
        assertEquals(
            "::ffff:127.0.0.1 是非 lanShare 的合法回环监听",
            ListenVerdict.LISTEN_OWNED,
            LocalListenProbe.evaluate(listOf(mappedLoopbackOwned, listOf(procTcpHeader)), 2080, requireWildcard = false, selfUid = 10123),
        )
        assertEquals(
            "lanShare 要求通配时 ::ffff:127.0.0.1 不算通配",
            ListenVerdict.ADDRESS_MISMATCH,
            LocalListenProbe.evaluate(listOf(mappedLoopbackOwned, listOf(procTcpHeader)), 2080, requireWildcard = true, selfUid = 10123),
        )
        // 字节序写错的旧常量不是合法回环/通配值，不能被当成通配。
        assertFalse(
            "旧错误常量不是有效映射通配",
            LocalListenProbe.WILDCARD_ADDRESS_HEX.contains("00000000000000000000FFFF00000000"),
        )
    }

    @Test
    fun parseProcNetSocketsReadsAddressPortUidAndInode() {
        val lines = listOf(
            procTcpHeader,
            procLine(0, "00000000", 2080, state = "0A", uid = 10123, inode = 55555),
            "  1: garbage line",
            "",
        )
        val sockets = LocalListenProbe.parseSockets(lines)
        assertEquals("表头/畸形行应跳过", 1, sockets.size)
        assertEquals("00000000", sockets[0].addressHex)
        assertEquals(2080, sockets[0].port)
        assertEquals("0A", sockets[0].stateHex)
        assertEquals(10123, sockets[0].uid)
        assertEquals("55555", sockets[0].inode)
        assertTrue(sockets[0].isWildcard)
        assertTrue(sockets[0].isTcpListen)
        assertFalse("0A 不是 UDP 绑定状态", sockets[0].isUdpBound)
    }

    @Test
    fun parseWildcardUdpBoundDetectsWildcardMixedUdp() {
        val wildcardUdp2080 = listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "07", inode = 21))
        val loopbackUdp2080 = listOf(procTcpHeader, procLine(0, "0100007F", 2080, state = "07", inode = 22))
        val tcpListen2080 = listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", inode = 23))
        val wildcardUdp2081 = listOf(procTcpHeader, procLine(0, "00000000", 2081, state = "07", inode = 24))
        assertTrue("0.0.0.0:2080 UDP 已绑定(07) 算通配 UDP", LocalListenProbe.parseWildcardUdpBound(wildcardUdp2080, 2080))
        assertFalse("仅回环 UDP 不算通配 UDP", LocalListenProbe.parseWildcardUdpBound(loopbackUdp2080, 2080))
        assertFalse("TCP LISTEN(0A) 不是 UDP 绑定", LocalListenProbe.parseWildcardUdpBound(tcpListen2080, 2080))
        assertFalse("端口不同不算", LocalListenProbe.parseWildcardUdpBound(wildcardUdp2081, 2080))
        // 表读不到 → 无法判定（null），不能据此告警/回滚。
        assertNull(
            "任一 UDP 表读不到就不能下结论",
            LocalListenProbe.evaluateWildcardUdpBound(listOf(wildcardUdp2080, null), 2080),
        )
        assertEquals(
            true,
            LocalListenProbe.evaluateWildcardUdpBound(listOf(wildcardUdp2080, listOf(procTcpHeader)), 2080),
        )
        assertNull(
            "一行都解析不出 → 无法判定",
            LocalListenProbe.evaluateWildcardUdpBound(listOf(listOf("garbage"), listOf(procTcpHeader)), 2080),
        )
    }

    // ===================== 监听后验判定（纯函数 evaluate） =====================

    @Test
    fun evaluateWildcardListenVerdicts() {
        val selfUid = 10123
        val wildcardOwned = listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", uid = selfUid, inode = 31))
        val wildcardOtherUid = listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", uid = 10999, inode = 32))
        val loopbackOwned = listOf(procTcpHeader, procLine(0, "0100007F", 2080, state = "0A", uid = selfUid, inode = 33))
        val emptyTcp6 = listOf(procTcpHeader) // 可读但没有 IPv6 套接字

        assertEquals(
            "通配 LISTEN 且 uid 是本进程 → 属主已确认",
            ListenVerdict.LISTEN_OWNED,
            LocalListenProbe.evaluate(listOf(wildcardOwned, emptyTcp6), 2080, requireWildcard = true, selfUid = selfUid),
        )
        assertEquals(
            "通配 LISTEN 但 uid 未知 → 仍按成功处理（不因缺属主信息回滚）",
            ListenVerdict.LISTEN_CONFIRMED,
            LocalListenProbe.evaluate(listOf(wildcardOwned, emptyTcp6), 2080, requireWildcard = true, selfUid = null),
        )
        assertEquals(
            "uid 不同但 inode 命中本进程 fd → 属主是本进程",
            ListenVerdict.LISTEN_OWNED,
            LocalListenProbe.evaluate(
                tables = listOf(wildcardOtherUid, emptyTcp6),
                port = 2080,
                requireWildcard = true,
                selfUid = selfUid,
                inodeOwnedBySelf = { it == "32" },
            ),
        )
        assertEquals(
            "通配 LISTEN 明确属于其它 uid → 端口被占用",
            ListenVerdict.FOREIGN_LISTENER,
            LocalListenProbe.evaluate(listOf(wildcardOtherUid, emptyTcp6), 2080, requireWildcard = true, selfUid = selfUid),
        )
        assertEquals(
            "lanShare 要求通配，只看到 127.0.0.1 → 地址不匹配",
            ListenVerdict.ADDRESS_MISMATCH,
            LocalListenProbe.evaluate(listOf(loopbackOwned, emptyTcp6), 2080, requireWildcard = true, selfUid = selfUid),
        )
        assertEquals(
            "非 lanShare 时回环 LISTEN 即可",
            ListenVerdict.LISTEN_OWNED,
            LocalListenProbe.evaluate(listOf(loopbackOwned, emptyTcp6), 2080, requireWildcard = false, selfUid = selfUid),
        )
        assertEquals(
            "2081 端口没有监听",
            ListenVerdict.NO_LISTENER,
            LocalListenProbe.evaluate(listOf(loopbackOwned, emptyTcp6), 2081, requireWildcard = true, selfUid = selfUid),
        )
    }

    @Test
    fun evaluateWildcardListenReturnsProcUnavailableWhenTablesUnreadable() {
        assertEquals(
            "/proc 两张表都读不到 → 无法判定（不能判失败）",
            ListenVerdict.PROC_UNAVAILABLE,
            LocalListenProbe.evaluate(listOf(null, null), 2080, requireWildcard = true),
        )
        assertEquals(
            "任一表读不到就不能下结论（双栈监听可能落在读不到的表里）",
            ListenVerdict.PROC_UNAVAILABLE,
            LocalListenProbe.evaluate(
                listOf(
                    listOf(procTcpHeader, procLine(0, "0100007F", 2080, state = "0A", inode = 41)),
                    null,
                ),
                2080,
                requireWildcard = true,
            ),
        )
        assertEquals(
            "读到了却一行都解析不出（格式差异/空表）→ 无法判定",
            ListenVerdict.PROC_UNAVAILABLE,
            LocalListenProbe.evaluate(listOf(listOf("garbage"), listOf(procTcpHeader)), 2080, requireWildcard = true),
        )
    }

    // ===================== 监听后验执行器（/proc 优先 + connect 兜底） =====================

    @Test
    fun verifierAcceptsWildcardListenerOwnedBySelfFromProc() {
        val verifier = verifierWith(
            mapOf(
                "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", uid = 10123, inode = 51)),
                "/proc/net/tcp6" to listOf(procTcpHeader),
            ),
            selfUid = 10123,
        )
        val result = verifier.verify(2080, requireWildcard = true, timeoutMs = 0)
        assertTrue("通配 LISTEN 且 uid 是本进程应通过：$result", result.ok)
        assertEquals(ListenVerifyPath.PROC_OWNED, result.path)
    }

    @Test
    fun verifierAcceptsInodeOwnedBySelfFromProcSelfFd() {
        val verifier = verifierWith(
            mapOf(
                "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", uid = 0, inode = 52)),
                "/proc/net/tcp6" to listOf(procTcpHeader),
            ),
            selfUid = null,
            ownInodes = setOf("52"),
        )
        val result = verifier.verify(2080, requireWildcard = true, timeoutMs = 0)
        assertTrue("inode 命中 /proc/self/fd 的 socket:[52] 即属主已确认：$result", result.ok)
        assertEquals(ListenVerifyPath.PROC_OWNED, result.path)
    }

    @Test
    fun verifierFallsBackToLoopbackConnectWhenProcUnreadable() {
        // Android 10+ 应用读不到 /proc/net/tcp(6)：不能因为读不到 /proc 就回滚旧会话。
        // 1.0.16 #34：lanShare（requireWildcard=true）下兜底通过必须标记为「通配未校验」，不能假报已校验通配。
        val connectCalls = AtomicInteger(0)
        val verifier = verifierWith(
            mapOf("/proc/net/tcp" to null, "/proc/net/tcp6" to null),
            connect = { _, _ ->
                connectCalls.incrementAndGet()
                true
            },
        )
        val result = verifier.verify(2080, requireWildcard = true, timeoutMs = 0)
        assertTrue("读不到 /proc 时应回退 loopback connect 兜底并通过（不因读不到而回滚）：$result", result.ok)
        assertEquals(ListenVerifyPath.FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED, result.path)
        assertFalse("兜底路径不得声称已校验通配：$result", result.wildcardVerified)
        assertTrue("detail 必须写明通配未校验：${result.detail}", result.detail.contains("wildcard NOT verified"))
        assertTrue("兜底探测应被调用", connectCalls.get() >= 1)
    }

    @Test
    fun verifierFallbackWithoutWildcardRequirementKeepsPlainFallbackPath() {
        // 非 lanShare（requireWildcard=false）的 /proc 不可读兜底：不需要通配，路径为普通 FALLBACK_LOOPBACK_CONNECT。
        val verifier = verifierWith(
            mapOf("/proc/net/tcp" to null, "/proc/net/tcp6" to null),
            connect = { _, _ -> true },
        )
        val result = verifier.verify(2080, requireWildcard = false, timeoutMs = 0)
        assertTrue("非 lanShare 读不到 /proc 时 loopback connect 通过即可：$result", result.ok)
        assertEquals(ListenVerifyPath.FALLBACK_LOOPBACK_CONNECT, result.path)
        assertFalse("connect 兜底从不宣称已校验通配", result.wildcardVerified)
    }

    @Test
    fun verifierFailsWhenProcUnreadableAndFallbackConnectFails() {
        val connectCalls = AtomicInteger(0)
        val verifier = verifierWith(
            mapOf("/proc/net/tcp" to null, "/proc/net/tcp6" to null),
            connect = { _, _ ->
                connectCalls.incrementAndGet()
                false
            },
        )
        val result = verifier.verify(2080, requireWildcard = true, timeoutMs = 0)
        assertFalse("既读不到 /proc 又连不上 → 才判失败回滚", result.ok)
        assertEquals(ListenVerifyPath.FAILED, result.path)
        assertEquals("超时 0 只应尝试一次", 1, connectCalls.get())
        assertTrue("失败原因应写明 /proc 不可用与兜底失败：${result.detail}", result.detail.contains("PROC_UNAVAILABLE"))
        assertTrue(result.detail.contains("loopback connect failed"))
    }

    @Test
    fun verifierDoesNotUseConnectWhenProcShowsOnlyLoopback() {
        // /proc 可读且只看到 127.0.0.1:2080：lanShare 的通配绑定失败，必须回滚；
        // 兜底 connect 即使能连通也不能掩盖（否则“通配失败但回环被监听”被误判成功）。
        val connectCalls = AtomicInteger(0)
        val verifier = verifierWith(
            mapOf(
                "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "0100007F", 2080, state = "0A", uid = 10123, inode = 53)),
                "/proc/net/tcp6" to listOf(procTcpHeader),
            ),
            selfUid = 10123,
            connect = { _, _ ->
                connectCalls.incrementAndGet()
                true
            },
        )
        val result = verifier.verify(2080, requireWildcard = true, timeoutMs = 0)
        assertFalse("lanShare 要求通配却只看到回环 → 判失败", result.ok)
        assertEquals(ListenVerifyPath.FAILED, result.path)
        assertEquals("读得到 /proc 时不应回退 connect", 0, connectCalls.get())
        assertTrue("失败原因应记录 ADDRESS_MISMATCH：${result.detail}", result.detail.contains("ADDRESS_MISMATCH"))
    }

    @Test
    fun verifierRejectsWildcardListenerOwnedByAnotherUid() {
        val verifier = verifierWith(
            mapOf(
                "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", uid = 10999, inode = 54)),
                "/proc/net/tcp6" to listOf(procTcpHeader),
            ),
            selfUid = 10123,
        )
        val result = verifier.verify(2080, requireWildcard = true, timeoutMs = 0)
        assertFalse("通配监听属于其它 uid → 端口被占用，判失败", result.ok)
        assertEquals(ListenVerifyPath.FAILED, result.path)
        assertTrue("失败原因应记录 FOREIGN_LISTENER：${result.detail}", result.detail.contains("FOREIGN_LISTENER"))
    }

    @Test
    fun verifierPollsUntilWildcardListenerAppears() {
        // 首次轮询内核还没绑定完成，下一次才出现通配 LISTEN → 应在超时前通过。
        var ready = false
        val clock = AtomicLong(0L)
        val polling = LocalListenVerifier(
            readProcFile = { path ->
                when {
                    path != "/proc/net/tcp" -> listOf(procTcpHeader)
                    ready -> listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", uid = 10123, inode = 55))
                    else -> listOf(procTcpHeader)
                }
            },
            selfUid = { 10123 },
            ownSocketInodes = { null },
            loopbackConnect = { _, _ -> false },
            nowMs = { clock.addAndGet(200L) },
            sleepMs = { ready = true },
            pollIntervalMs = 1L,
        )
        val result = polling.verify(2080, requireWildcard = true, timeoutMs = 5_000)
        assertTrue("轮询应在监听出现后通过：$result", result.ok)
        assertEquals(ListenVerifyPath.PROC_OWNED, result.path)
    }

    @Test
    fun verifierAcceptsLoopbackListenerWhenNotLanShare() {
        val verifier = verifierWith(
            mapOf(
                "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "0100007F", 2080, state = "0A", uid = 10123, inode = 56)),
                "/proc/net/tcp6" to listOf(procTcpHeader),
            ),
            selfUid = 10123,
        )
        val result = verifier.verify(2080, requireWildcard = false, timeoutMs = 0)
        assertTrue("非 lanShare 时 127.0.0.1 LISTEN 即可通过：$result", result.ok)
        assertEquals(ListenVerifyPath.PROC_OWNED, result.path)
    }

    @Test
    fun verifierObservesWildcardUdpWithoutLettingItDecideOutcome() {
        // UDP 只做参考记录：没有通配 UDP 绑定不改变（不阻断）reload 后验结论。
        val verifier = verifierWith(
            mapOf(
                "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", uid = 10123, inode = 57)),
                "/proc/net/tcp6" to listOf(procTcpHeader),
                "/proc/net/udp" to listOf(procTcpHeader, procLine(0, "0100007F", 2080, state = "07", inode = 58)),
                "/proc/net/udp6" to listOf(procTcpHeader),
            ),
            selfUid = 10123,
        )
        val result = verifier.verify(2080, requireWildcard = true, timeoutMs = 0)
        assertTrue("UDP 未确认不影响 TCP 结论：$result", result.ok)
        assertEquals(false, verifier.observeWildcardUdpBound(2080))
        assertNull("UDP 表读不到时返回 null（无法判定）", verifierWith(emptyMap()).observeWildcardUdpBound(2080))
        assertEquals(
            true,
            verifierWith(
                mapOf(
                    "/proc/net/udp" to listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "07", inode = 59)),
                    "/proc/net/udp6" to listOf(procTcpHeader),
                ),
            ).observeWildcardUdpBound(2080),
        )
    }

    // ===================== reload 端到端：本地入站后验通过 / 回滚 =====================

    @Test
    fun reloadVerifiesLocalMixedListenerAfterLanShareChange() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(
            bridge = bridge,
            connectionsPollMs = 60_000,
            proxiesPollMs = 60_000,
            random = SecureRandom(),
            listenVerifier = verifierWith(
                mapOf(
                    "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", uid = 10123, inode = 61)),
                    "/proc/net/tcp6" to listOf(procTcpHeader),
                    "/proc/net/udp" to listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "07", inode = 62)),
                    "/proc/net/udp6" to listOf(procTcpHeader),
                ),
                selfUid = 10123,
            ),
        )
        val workingDir = Files.createTempDirectory("mihomo-lan-listener-ok").toFile().absolutePath
        val old = sampleSession(workingDir, localMixedConfig, AppSettings(localMixedEnabled = true))
        try {
            engine.start(old, host)
            val lanSession = old.copy(
                config = lanShareConfig,
                settings = old.settings.copy(lanShareEnabled = true, lanUsername = "u", lanPassword = "p"),
            )
            engine.reload(lanSession)
            assertEquals("通配 LISTEN 已确认时应正常完成 reload", 2, bridge.startCalls.size)
            assertEquals(lanSession.config, bridge.startCalls[1].configYaml)
            bridge.api!!.requests.clear()
            engine.selectOutbound("g_sel", "p_exit")
            assertTrue("后验通过后会话应可用", bridge.api!!.requests.any { it.method == "PUT" })
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun reloadLanShareWithUnreadableProcStillPassesViaLoopbackFallbackNotWildcardVerified() = runBlocking {
        // 1.0.16 #34：Android 10+ 常读不到 /proc/net/tcp(6)。lanShare reload 时不能因此回滚打断隧道：
        // 回退 loopback connect 通过 → reload 成功，但结果只是「通配未校验」的兜底（wildcardVerified=false）。
        val bridge = FakeBridge()
        val host = FakeHost()
        val connectCalls = AtomicInteger(0)
        val verifier = verifierWith(
            mapOf("/proc/net/tcp" to null, "/proc/net/tcp6" to null),
            connect = { _, _ ->
                connectCalls.incrementAndGet()
                true
            },
        )
        val fallback = verifier.verify(2080, requireWildcard = true, timeoutMs = 0)
        assertTrue("兜底 connect 通过时仍判通过（不误回滚）", fallback.ok)
        assertEquals(ListenVerifyPath.FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED, fallback.path)
        assertFalse("lanShare 兜底不能误报已校验通配", fallback.wildcardVerified)
        assertEquals(1, connectCalls.get())

        val engine = MihomoEngine(
            bridge = bridge,
            connectionsPollMs = 60_000,
            proxiesPollMs = 60_000,
            random = SecureRandom(),
            listenVerifier = verifierWith(
                mapOf("/proc/net/tcp" to null, "/proc/net/tcp6" to null),
                connect = { _, _ -> true },
            ),
        )
        val workingDir = Files.createTempDirectory("mihomo-lan-proc-unreadable").toFile().absolutePath
        val old = sampleSession(workingDir, localMixedConfig, AppSettings(localMixedEnabled = true))
        try {
            engine.start(old, host)
            val lanSession = old.copy(
                config = lanShareConfig,
                settings = old.settings.copy(lanShareEnabled = true, lanUsername = "u", lanPassword = "p"),
            )
            engine.reload(lanSession)
            assertEquals("读不到 /proc 时 loopback 兜底通过应完成 reload（不误回滚）", 2, bridge.startCalls.size)
            assertEquals(lanSession.config, bridge.startCalls[1].configYaml)
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun reloadRollsBackWhenLocalMixedListenerMissing() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val connectCalls = AtomicInteger(0)
        val engine = MihomoEngine(
            bridge = bridge,
            connectionsPollMs = 60_000,
            proxiesPollMs = 60_000,
            random = SecureRandom(),
            // /proc 可读但只有 127.0.0.1:2080：lanShare 的通配绑定失败 → 必须回滚旧会话。
            listenVerifier = verifierWith(
                mapOf(
                    "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "0100007F", 2080, state = "0A", uid = 10123, inode = 63)),
                    "/proc/net/tcp6" to listOf(procTcpHeader),
                    "/proc/net/udp" to listOf(procTcpHeader),
                    "/proc/net/udp6" to listOf(procTcpHeader),
                ),
                selfUid = 10123,
                connect = { _, _ ->
                    connectCalls.incrementAndGet()
                    true
                },
            ),
        )
        val workingDir = Files.createTempDirectory("mihomo-lan-listener-missing").toFile().absolutePath
        val old = sampleSession(workingDir, localMixedConfig, AppSettings(localMixedEnabled = true))
        try {
            engine.start(old, host)
            val lanSession = old.copy(
                config = lanShareConfig,
                settings = old.settings.copy(lanShareEnabled = true),
            )
            val error = runCatching { engine.reload(lanSession) }.exceptionOrNull()
            val reloadException = error as? com.yuybox.app.engine.EngineReloadException
            assertNotNull("本地入站监听后验失败必须回滚并上抛：$error", reloadException)
            assertTrue(reloadException!!.oldConfigRestored)
            assertTrue(
                "错误信息应说明本地入站未在监听：${reloadException.message}",
                reloadException.message.orEmpty().contains("未在监听"),
            )
            assertTrue(
                "错误信息应保留判定细节（ADDRESS_MISMATCH）：${reloadException.message}",
                reloadException.message.orEmpty().contains("ADDRESS_MISMATCH"),
            )
            assertEquals("读得到 /proc 时不得用 connect 兜底掩盖失败", 0, connectCalls.get())
            // 1 初始启动 + 1 失败的新配置启动 + 1 旧配置恢复启动
            assertEquals(3, bridge.startCalls.size)
            assertEquals(old.config, bridge.startCalls[2].configYaml)
            assertEquals("恢复旧配置不能重建 TUN", 1, host.tunRequests.size)
            assertEquals("恢复旧配置不能关闭 TUN", 0, host.closeTunCalls.get())
            bridge.api!!.requests.clear()
            engine.selectOutbound("g_sel", "p_exit")
            assertTrue("回滚后旧会话应仍可处理命令", bridge.api!!.requests.any { it.method == "PUT" })
        } finally {
            runCatching { engine.stop() }
        }
    }

    // ===================== 1.0.16 #5c：配置缺本地入站不得跳过 =====================

    @Test
    fun reloadReportsOldConfigRestoreFailureWhenRestoredListenerPostcheckFails() = runBlocking {
        // 1.0.16 第四轮追加审计 (b)：与 sing-box 对齐 —— 新配置失败后恢复旧会话时，旧配置 startKernel
        // 成功后也必须跑本地入站监听后验；旧监听没起来必须明确报「旧配置恢复失败」，
        // 不能只凭 native start 未抛错就报「已恢复旧配置」。
        val bridge = FakeBridge()
        val host = FakeHost()
        val procPresent = mapOf(
            "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "00000000", 2080, state = "0A", uid = 10123, inode = 71)),
            "/proc/net/tcp6" to listOf(procTcpHeader),
            "/proc/net/udp" to listOf(procTcpHeader),
            "/proc/net/udp6" to listOf(procTcpHeader),
        )
        val procMissing = mapOf(
            "/proc/net/tcp" to listOf(procTcpHeader),
            "/proc/net/tcp6" to listOf(procTcpHeader),
            "/proc/net/udp" to listOf(procTcpHeader),
            "/proc/net/udp6" to listOf(procTcpHeader),
        )
        var listenerPresent = true
        val clock = AtomicLong(0L)
        val verifier = LocalListenVerifier(
            readProcFile = { path -> (if (listenerPresent) procPresent else procMissing)[path] },
            selfUid = { 10123 },
            ownSocketInodes = { null },
            loopbackConnect = { _, _ -> false },
            nowMs = { clock.addAndGet(200L) },
            sleepMs = {},
            pollIntervalMs = 1L,
        )
        val engine = MihomoEngine(
            bridge = bridge,
            connectionsPollMs = 60_000,
            proxiesPollMs = 60_000,
            random = SecureRandom(),
            listenVerifier = verifier,
        )
        val workingDir = Files.createTempDirectory("mihomo-restore-postcheck").toFile().absolutePath
        val old = sampleSession(
            workingDir,
            lanShareConfig,
            AppSettings(localMixedEnabled = true, lanShareEnabled = true),
        )
        try {
            engine.start(old, host)
            assertEquals(1, bridge.startCalls.size)
            // 新配置与旧配置都用到同一端口：把监听从 /proc 里拿掉，让新配置与旧配置后验都失败。
            listenerPresent = false
            val changed = old.copy(config = lanShareConfig + "# changed\n")
            val error = runCatching { engine.reload(changed) }.exceptionOrNull()
            assertNotNull("旧配置恢复后验失败必须上抛：$error", error)
            val failure = error!!
            assertFalse(
                "旧配置恢复失败不得标记 oldConfigRestored（服务层不能当作已恢复）：$failure",
                failure is com.yuybox.app.engine.EngineReloadException,
            )
            assertTrue(
                "必须明确报「旧配置恢复失败」：${failure.message}",
                failure.message.orEmpty().contains("旧配置恢复失败"),
            )
            assertTrue(
                "错误信息应保留旧配置后验失败原因（未在监听）：${failure.message}",
                failure.message.orEmpty().contains("未在监听"),
            )
            // 1 初始启动 + 1 失败的新配置启动 + 1 旧配置恢复启动；恢复启动成功但后验失败 → 关内核清理。
            assertEquals(3, bridge.startCalls.size)
            assertEquals("恢复启动的必须是旧配置", old.config, bridge.startCalls[2].configYaml)
            assertTrue("旧配置恢复失败必须停掉内核，不能留占端口的半启动内核", bridge.stopCalls.get() >= 2)
            // 恢复失败后会话已清空：再次 reload 不得误认为旧会话仍在运行。
            val after = runCatching { engine.reload(changed) }.exceptionOrNull()
            assertTrue(
                "旧配置恢复失败后不得保留会话：${after?.message}",
                after?.message.orEmpty().contains("尚未启动"),
            )
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun startAndReloadFailWhenLocalMixedEnabledButConfigDeclaresNoSuchInbound() = runBlocking {
        // 旧实现 configuredLocalPort(config) 为 null 就 return 跳过后验 → 配置 bug 时仍报已连接。
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(
            bridge = bridge,
            connectionsPollMs = 60_000,
            proxiesPollMs = 60_000,
            random = SecureRandom(),
            listenVerifier = verifierWith(
                mapOf(
                    "/proc/net/tcp" to listOf(procTcpHeader, procLine(0, "0100007F", 2080, state = "0A", uid = 10123, inode = 71)),
                    "/proc/net/tcp6" to listOf(procTcpHeader),
                    "/proc/net/udp" to listOf(procTcpHeader),
                    "/proc/net/udp6" to listOf(procTcpHeader),
                ),
                selfUid = 10123,
            ),
        )
        val workingDir = Files.createTempDirectory("mihomo-local-missing-inbound").toFile().absolutePath
        val old = sampleSession(workingDir, localMixedConfig, AppSettings(localMixedEnabled = true))
        try {
            engine.start(old, host)
            // mixed-port 被删掉（也顺带覆盖“端口数字只是子串”的旧误判：notes 里出现 2080）。
            val missing = old.copy(config = "mode: rule\nrules:\n  - MATCH,p_exit\n# note: 2080\n")
            val error = runCatching { engine.reload(missing) }.exceptionOrNull()
            val reloadException = error as? com.yuybox.app.engine.EngineReloadException
            assertNotNull("配置缺本地 mixed 入站必须失败而不是跳过：$error", reloadException)
            val failed = reloadException!!
            assertTrue(failed.oldConfigRestored)
            assertTrue(
                failed.message.orEmpty().contains("未声明本地 mixed 入站"),
            )
            // 1 初始启动 + 1 失败的新配置启动 + 1 旧配置恢复启动
            assertEquals(3, bridge.startCalls.size)
            assertEquals(old.config, bridge.startCalls[2].configYaml)
        } finally {
            runCatching { engine.stop() }
        }

        // 端口不一致（配置声明 2081，设置要求 2080）同样判失败。
        val bridge2 = FakeBridge()
        val host2 = FakeHost()
        val engine2 = MihomoEngine(
            bridge = bridge2,
            connectionsPollMs = 60_000,
            proxiesPollMs = 60_000,
            random = SecureRandom(),
            listenVerifier = verifierWith(emptyMap()),
        )
        val mismatch = sampleSession(
            workingDir,
            "mode: rule\nrules:\n  - MATCH,p_exit\nmixed-port: 2081\n",
            AppSettings(localMixedEnabled = true, localSocksPort = 2080),
        )
        val startError = runCatching { engine2.start(mismatch, host2) }.exceptionOrNull()
        assertNotNull("配置声明的本地端口与设置不一致必须失败：$startError", startError)
        assertTrue(startError!!.message.orEmpty().contains("未声明本地 mixed 入站"))
        assertTrue("后验失败必须停掉已启动的内核", bridge2.stopCalls.get() >= 1)
    }
}
