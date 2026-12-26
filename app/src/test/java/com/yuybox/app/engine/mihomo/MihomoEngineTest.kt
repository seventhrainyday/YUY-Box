package com.yuybox.app.engine.mihomo

import com.sun.net.httpserver.HttpServer
import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.engine.TunRequest
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * MihomoEngine 集成测试（纯 JVM）：用假 JNI 桥 + 假 EngineHost + 假 Clash API HTTP 服务，
 * 验证 start 的 TUN/随机 controller+secret、遥测事件映射（connections/traffic/groups/delays/logs）、
 * selectOutbound/urlTest/clearLogs、遥测断线不重启内核、reload 成功与失败恢复、stop 清理。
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
        var api: FakeClashApi? = null

        override fun start(
            configYaml: String,
            tunFd: Int,
            homeDir: String,
            controllerAddr: String,
            secret: String,
        ): String? {
            startCalls += StartCall(configYaml, tunFd, homeDir, controllerAddr, secret)
            if (failNextStart) {
                failNextStart = false
                return "invalid mihomo config"
            }
            return try {
                api = FakeClashApi(controllerAddr)
                null
            } catch (t: Throwable) {
                "fake api bind failed: ${t.message}"
            }
        }

        override fun stop(): String? {
            stopCalls.incrementAndGet()
            api?.close()
            api = null
            return null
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

    private class FakeClashApi private constructor(
        private val server: HttpServer,
        private val executor: java.util.concurrent.ExecutorService,
    ) : Closeable {
        data class Recorded(val method: String, val uri: String, val auth: String?, val body: String)

        val requests = CopyOnWriteArrayList<Recorded>()

        companion object {
            fun bind(controllerAddr: String): FakeClashApi {
                val port = controllerAddr.substringAfterLast(':').toInt()
                val executor = Executors.newCachedThreadPool()
                val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
                val api = FakeClashApi(server, executor)
                server.createContext("/") { exchange ->
                    val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val recorded = Recorded(
                        method = exchange.requestMethod,
                        uri = exchange.requestURI.toString(),
                        auth = exchange.requestHeaders.getFirst("Authorization"),
                        body = body,
                    )
                    api.requests += recorded
                    val (code, text) = api.respond(recorded)
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(code, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                server.executor = executor
                server.start()
                return api
            }
        }

        private fun respond(request: Recorded): Pair<Int, String> {
            val path = request.uri.substringBefore('?')
            return when {
                request.method == "GET" && path == "/version" -> 200 to "{\"version\":\"v1.19.0\",\"meta\":true}"
                request.method == "GET" && path == "/traffic" -> 200 to "{\"up\":5,\"down\":6}\n"
                request.method == "GET" && path == "/logs" -> 200 to "{\"type\":\"info\",\"payload\":\"hello-mihomo\"}\n"
                request.method == "GET" && path == "/connections" ->
                    200 to """
                        {"uploadTotal":100,"downloadTotal":200,"memory":300,"connections":[{
                          "id":"c1","metadata":{"network":"tcp","type":"TUN","sourceIP":"172.19.0.2","sourcePort":"1111",
                            "destinationIP":"1.1.1.1","destinationPort":"443","host":"example.com","inboundName":"DEFAULT-TUN"},
                          "upload":10,"download":20,"start":"2026-12-27T04:00:00Z","chains":["p_exit"],"rule":"Match","rulePayload":""
                        }]}
                    """.trimIndent()
                request.method == "GET" && path == "/proxies" ->
                    200 to """
                        {"proxies":{
                          "GLOBAL":{"type":"Selector","now":"p_exit","all":["p_exit","g_sel"],"history":[]},
                          "g_sel":{"type":"Selector","now":"p_exit","all":["p_exit"],"history":[]},
                          "p_exit":{"type":"Vless","history":[{"time":"2026-12-27T04:00:00Z","delay":88}]}
                        }}
                    """.trimIndent()
                request.method == "PUT" && path.startsWith("/proxies/") -> 200 to "{}"
                request.method == "GET" && path.endsWith("/delay") && path.startsWith("/proxies/") -> 200 to "{\"delay\":42}"
                request.method == "GET" && path.endsWith("/delay") && path.startsWith("/group/") -> 200 to "{\"p_a\":11}"
                request.method == "DELETE" && path.startsWith("/connections") -> 200 to ""
                else -> 404 to "{\"message\":\"not found\"}"
            }
        }

        override fun close() {
            runCatching { server.stop(0) }
            runCatching { executor.shutdownNow() }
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
            assertEquals("/proxies/g_sel", put.uri)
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
    fun reloadRestartsAndRestoresOldSessionOnFailure() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = MihomoEngine(bridge = bridge, connectionsPollMs = 100, proxiesPollMs = 100, random = SecureRandom())
        val events = Channel<EngineEvent>(Channel.UNLIMITED)
        val collector = launch(Dispatchers.Default) { engine.events.collect { events.trySend(it) } }
        val workingDir = Files.createTempDirectory("mihomo-engine-reload-test").toFile().absolutePath
        val old = sampleSession(workingDir)
        val newConfig = "mode: rule\nrules:\n  - MATCH,p_exit\n# new\n"
        try {
            engine.start(old, host)
            assertEquals(1, bridge.startCalls.size)
            engine.reload(old.copy(config = newConfig))
            assertEquals(2, bridge.startCalls.size)
            assertEquals(newConfig, bridge.startCalls[1].configYaml)
            assertNotEquals(
                bridge.startCalls[0].secret + bridge.startCalls[0].controllerAddr,
                bridge.startCalls[1].secret + bridge.startCalls[1].controllerAddr,
            )

            bridge.failNextStart = true
            var failed = false
            try {
                engine.reload(old)
            } catch (t: IllegalStateException) {
                failed = true
            }
            assertTrue("新配置失败必须抛错让服务感知", failed)
            // 第 3 次是失败的新配置，第 4 次是自动恢复的旧配置。
            assertEquals(4, bridge.startCalls.size)
            assertEquals(old.config, bridge.startCalls[3].configYaml)

            // 恢复后命令仍可用（client 指向恢复后的 controller）。
            bridge.api!!.requests.clear()
            engine.selectOutbound("g_sel", "p_exit")
            assertTrue(bridge.api!!.requests.any { it.method == "PUT" })
        } finally {
            engine.stop()
            collector.cancel()
        }
    }
}
