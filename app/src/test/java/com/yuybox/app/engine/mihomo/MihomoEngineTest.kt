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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * MihomoEngine 集成测试（纯 JVM）：用假 JNI 桥 + 假 EngineHost + 假 Clash API（自写 ServerSocket HTTP，
 * 不依赖 com.sun.net.httpserver），验证 start 的 TUN/随机 controller+secret、遥测事件映射
 * （connections/traffic/groups/delays/logs）、selectOutbound/urlTest/clearLogs、
 * 遥测断线不重启内核、reload 成功与失败恢复、stop 清理。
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

        override fun start(
            configYaml: String,
            tunFd: Int,
            homeDir: String,
            controllerAddr: String,
            secret: String,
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
                server.responder = { request -> clashRoute(request) }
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

        override fun version(): String = "v1.19.0"
    }

    private class FakeHost : EngineHost {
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

    companion object {
        private fun clashRoute(request: FakeHttpRequest): FakeHttpResponse {
            val path = request.path.substringBefore('?')
            return when {
                request.method == "GET" && path == "/version" ->
                    FakeHttpResponse(200, "{\"version\":\"v1.19.0\",\"meta\":true}")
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

    private fun sampleSession(workingDir: String, config: String = "mode: rule\nrules:\n  - MATCH,p_exit\n"): EngineSession =
        EngineSession(
            engine = KernelEngine.MIHOMO,
            config = config,
            format = ConfigFormat.MIHOMO_YAML,
            configPath = "$workingDir/config.yaml",
            workingDir = workingDir,
            settings = AppSettings(),
            profileTags = mapOf("p" to "p_exit"),
            tagProfiles = mapOf("p_exit" to "p"),
            finalTag = "p_exit",
            groupTags = mapOf("g" to "g_sel"),
        )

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

    @Test
    fun parseWildcardListenerDetectsListenOnWildcardOnly() {
        val lines = listOf(
            "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode",
            "   0: 0100007F:0820 00000000:0000 0A 00000000:00000000 00:00000000 00000000  0 0 1",
            "   1: 00000000:0820 00000000:0000 0A 00000000:00000000 00:00000000 00000000  0 0 2",
            "   2: 00000000:0821 00000000:0000 0A 00000000:00000000 00:00000000 00000000  0 0 3",
        )
        assertTrue("wildcard 0.0.0.0:2080 应识别为 LISTEN", MihomoEngine.parseWildcardListener(lines, 2080))
        assertFalse("只有 127.0.0.1:2080 不算通配监听", MihomoEngine.parseWildcardListener(lines.take(2), 2080))
        assertFalse("2081 没有通配监听", MihomoEngine.parseWildcardListener(lines, 2081))
        val closed = listOf("   1: 00000000:0820 00000000:0000 01 00000000:00000000 00:00000000 00000000  0 0 2")
        assertFalse("非 LISTEN 状态(01) 不算监听", MihomoEngine.parseWildcardListener(closed, 2080))
    }
}
