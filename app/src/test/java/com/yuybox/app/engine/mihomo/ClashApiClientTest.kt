package com.yuybox.app.engine.mihomo

import com.sun.net.httpserver.HttpServer
import com.yuybox.app.engine.EngineLogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Clash API 客户端与解析纯 JVM 测试：用 JDK 内置 HttpServer 起假 Clash API
 * （只监听 127.0.0.1），验证 URL/鉴权/请求体与解析映射；不依赖 Android / Go 内核。
 */
class ClashApiClientTest {
    private class FakeClashApi : Closeable {
        data class Recorded(val method: String, val uri: String, val auth: String?, val body: String)

        val requests = CopyOnWriteArrayList<Recorded>()

        @Volatile
        var responder: (Recorded) -> Pair<Int, String> = { 200 to "{}" }

        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        init {
            server.createContext("/") { exchange ->
                val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val recorded = Recorded(
                    method = exchange.requestMethod,
                    uri = exchange.requestURI.toString(),
                    auth = exchange.requestHeaders.getFirst("Authorization"),
                    body = body,
                )
                requests += recorded
                val (code, text) = responder(recorded)
                val bytes = text.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.executor = Executors.newFixedThreadPool(2)
            server.start()
        }

        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

        override fun close() {
            server.stop(0)
        }
    }

    @Test
    fun serverRejectsNonLoopbackAndBlankSecret() {
        var rejected = false
        try {
            ClashApiClient("http://0.0.0.0:9090", "secret")
        } catch (t: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("0.0.0.0 必须被拒绝", rejected)
        rejected = false
        try {
            ClashApiClient("http://127.0.0.1:9090", "  ")
        } catch (t: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("空 secret 必须被拒绝", rejected)
    }

    @Test
    fun versionSendsBearerSecret() {
        FakeClashApi().use { api ->
            api.responder = { 200 to "{\"version\":\"v1.19.0\",\"meta\":true}" }
            val client = ClashApiClient(api.baseUrl, "test-secret")
            assertEquals("v1.19.0", client.version())
            val request = api.requests.single()
            assertEquals("GET", request.method)
            assertEquals("/version", request.uri)
            assertEquals("Bearer test-secret", request.auth)
        }
    }

    @Test
    fun proxiesParsesGroupsAndDelays() {
        val text = """
            {"proxies":{
              "GLOBAL":{"type":"Selector","now":"p_exit","all":["p_exit","g_sel"],"history":[]},
              "g_sel":{"type":"URLTest","now":"p_exit","all":["p_exit"],"history":[]},
              "p_exit":{"type":"Vless","history":[{"time":"2026-12-27T04:00:00Z","delay":88}]}
            }}
        """.trimIndent()
        val parsed = ClashApiParser.parseProxies(text)
        val global = parsed.groups.getValue("GLOBAL")
        assertEquals("Selector", global.type)
        assertEquals("p_exit", global.selectedTag)
        assertTrue(global.selectable)
        val urlTest = parsed.groups.getValue("g_sel")
        assertFalse(urlTest.selectable)
        assertEquals("p_exit", urlTest.selectedTag)
        val delay = parsed.delays.getValue("p_exit")
        assertEquals(88, delay.delayMs)
        assertEquals(Instant.parse("2026-12-27T04:00:00Z").epochSecond, delay.timeSeconds)
        assertNull(parsed.delays["GLOBAL"])
    }

    @Test
    fun connectionsMapsMetadataChainsRuleAndProcess() {
        val text = """
            {"uploadTotal":10,"downloadTotal":20,"memory":30,"connections":[{
              "id":"c1",
              "metadata":{"network":"tcp","type":"TUN","sourceIP":"172.19.0.2","sourcePort":"1234",
                "destinationIP":"1.1.1.1","destinationPort":"443","host":"example.com",
                "inboundName":"DEFAULT-TUN","process":"com.example.app","processPath":"/data/app/x",
                "uid":10123},
              "upload":5,"download":6,"start":"2026-12-27T04:00:00Z",
              "chains":["p_exit","g_sel"],"rule":"DomainSuffix","rulePayload":"example.com"
            }]}
        """.trimIndent()
        val snapshot = ClashApiParser.parseConnections(text)
        assertEquals(10L, snapshot.uploadTotal)
        assertEquals(20L, snapshot.downloadTotal)
        assertEquals(30L, snapshot.memory)
        val connection = snapshot.connections.single()
        assertEquals("c1", connection.id)
        assertEquals("tcp", connection.network)
        assertEquals("172.19.0.2:1234", connection.source)
        assertEquals("example.com:443", connection.destination)
        assertEquals("example.com", connection.domain)
        assertEquals("DEFAULT-TUN", connection.inbound)
        assertEquals("p_exit", connection.outbound)
        assertEquals(listOf("p_exit", "g_sel"), connection.chain)
        assertEquals("DomainSuffix(example.com)", connection.rule)
        assertEquals(10123, connection.userId)
        assertEquals("com.example.app", connection.packageName)
        assertEquals(5L, connection.uploadTotal)
        assertEquals(6L, connection.downloadTotal)
        assertEquals(Instant.parse("2026-12-27T04:00:00Z").toEpochMilli(), connection.createdAt)
    }

    @Test
    fun connectionsFormatsIpv6DestinationInBrackets() {
        val text = """
            {"connections":[{"id":"c6","metadata":{"network":"udp","sourceIP":"fdfe:dcba:9876::2","sourcePort":"5353",
              "destinationIP":"2001:db8::1","destinationPort":"443"},"upload":0,"download":0,"chains":[]}]}
        """.trimIndent()
        val connection = ClashApiParser.parseConnections(text).connections.single()
        assertEquals("[fdfe:dcba:9876::2]:5353", connection.source)
        assertEquals("[2001:db8::1]:443", connection.destination)
        assertEquals("", connection.outbound)
    }

    @Test
    fun trafficAndLogLineParsing() {
        assertEquals(ClashTrafficSample(1, 2), ClashApiParser.parseTrafficLine("{\"up\":1,\"down\":2}"))
        assertNull(ClashApiParser.parseTrafficLine("not-json"))
        val log = ClashApiParser.parseLogLine("{\"type\":\"warning\",\"payload\":\"hello\"}")
        assertEquals("warning", log?.type)
        assertEquals("hello", log?.payload)
        assertEquals(EngineLogLevel.WARN, ClashApiParser.engineLogLevel("warning"))
        assertEquals(EngineLogLevel.ERROR, ClashApiParser.engineLogLevel("error"))
        assertEquals(EngineLogLevel.DEBUG, ClashApiParser.engineLogLevel("debug"))
        assertNull(ClashApiParser.parseLogLine("{\"type\":\"silent\",\"payload\":\"x\"}"))
    }

    @Test
    fun selectProxySendsEncodedPut() {
        FakeClashApi().use { api ->
            api.responder = { 200 to "{}" }
            val client = ClashApiClient(api.baseUrl, "s")
            client.selectProxy("g_选择 组", "p_exit")
            val request = api.requests.single()
            assertEquals("PUT", request.method)
            assertEquals("/proxies/g_%E9%80%89%E6%8B%A9%20%E7%BB%84", request.uri)
            assertEquals("{\"name\":\"p_exit\"}", request.body)
        }
    }

    @Test
    fun delayEncodesQueryUrlAndTimeout() {
        FakeClashApi().use { api ->
            api.responder = { 200 to "{\"delay\":77}" }
            val client = ClashApiClient(api.baseUrl, "s")
            val delay = client.delay("p_exit", "https://www.gstatic.com/generate_204?x=1&y=2", 5000)
            assertEquals(77, delay)
            val uri = api.requests.single().uri
            assertTrue(uri.startsWith("/proxies/p_exit/delay?"))
            assertTrue(uri, uri.contains("url=https%3A%2F%2Fwww.gstatic.com%2Fgenerate_204%3Fx%3D1%26y%3D2"))
            assertTrue(uri, uri.contains("timeout=5000"))
        }
    }

    @Test
    fun groupDelayReturnsMemberMap() {
        FakeClashApi().use { api ->
            api.responder = { 200 to "{\"p_a\":12,\"p_b\":34}" }
            val client = ClashApiClient(api.baseUrl, "s")
            val result = client.groupDelay("g_sel", "https://example.com", 3000)
            assertEquals(mapOf("p_a" to 12, "p_b" to 34), result)
            assertEquals("/group/g_sel/delay?url=https%3A%2F%2Fexample.com&timeout=3000", api.requests.single().uri)
        }
    }

    @Test
    fun closeConnectionsDeleteEndpoints() {
        FakeClashApi().use { api ->
            api.responder = { 200 to "" }
            val client = ClashApiClient(api.baseUrl, "s")
            client.closeConnections()
            client.closeConnection("id 1")
            assertEquals("DELETE", api.requests[0].method)
            assertEquals("/connections", api.requests[0].uri)
            assertEquals("DELETE", api.requests[1].method)
            assertEquals("/connections/id%201", api.requests[1].uri)
        }
    }

    @Test
    fun trafficAndLogsStreamReadLines() {
        FakeClashApi().use { api ->
            api.responder = { request ->
                when {
                    request.uri.startsWith("/traffic") -> 200 to "{\"up\":11,\"down\":22}\n{\"up\":33,\"down\":44}\n"
                    request.uri.startsWith("/logs") -> 200 to "{\"type\":\"info\",\"payload\":\"line one\"}\n{\"type\":\"error\",\"payload\":\"line two\"}\n"
                    else -> 404 to "{}"
                }
            }
            val client = ClashApiClient(api.baseUrl, "s")
            val traffic = ArrayList<String>()
            client.traffic { traffic += it }
            assertEquals(2, traffic.size)
            assertEquals(ClashTrafficSample(11, 22), ClashApiParser.parseTrafficLine(traffic[0]))
            assertEquals(ClashTrafficSample(33, 44), ClashApiParser.parseTrafficLine(traffic[1]))

            val logs = ArrayList<String>()
            client.logs("warning") { logs += it }
            assertEquals(2, logs.size)
            assertEquals("line one", ClashApiParser.parseLogLine(logs[0])?.payload)
            assertEquals("error", ClashApiParser.parseLogLine(logs[1])?.type)
            assertTrue(api.requests.any { it.uri == "/logs?level=warning" })
        }
    }

    @Test
    fun httpErrorThrowsWithStatus() {
        FakeClashApi().use { api ->
            api.responder = { 401 to "{\"message\":\"Unauthorized\"}" }
            val client = ClashApiClient(api.baseUrl, "wrong")
            var status = 0
            try {
                client.version()
            } catch (t: ClashApiException) {
                status = t.status
            }
            assertEquals(401, status)
        }
    }
}
