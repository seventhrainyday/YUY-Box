package com.yuybox.app.sub

import com.yuybox.app.engine.mihomo.FakeHttpResponse
import com.yuybox.app.engine.mihomo.FakeHttpServer
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

/** 经代理订阅客户端：请求必须真的发给指定本地代理；入口不可用时抛 IOException 而不是回退直连。 */
class SubscriptionHttpClientsTest {
    @Test fun crossTlsRedirectIsRejectedBeforeSendingSecondRequest() {
        FakeHttpServer().use { server ->
            // 同一 TLS 边界策略控制 HTTPS→HTTP 和 HTTP→HTTPS；此处以真实 HTTP 入口验证
            // 不发第二次请求，而不是等重定向终点的连接失败后再拦截。
            server.responder = { FakeHttpResponse(302, "", mapOf("Location" to "https://127.0.0.1:1/must-not-request")) }
            val request = Request.Builder().url(server.baseUrl + "/redirect").build()
            SubscriptionHttpClients.direct().newCall(request).execute().use { assertEquals(302, it.code) }
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun viaProxyRoutesHttpRequestThroughSpecifiedProxy() {
        FakeHttpServer().use { proxy ->
            proxy.responder = { FakeHttpResponse(200, "ok") }
            val client = SubscriptionHttpClients.viaProxy(LocalProxyEndpoint(port = proxy.port))
            val request = Request.Builder().url("http://sub.example.invalid/list").build()
            client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", response.body?.string())
            }
            assertEquals(1, proxy.requests.size)
            assertEquals(
                "HTTP 代理应收到绝对 URL，证明流量走指定 proxy 而非直连",
                "http://sub.example.invalid/list",
                proxy.requests.single().path,
            )
        }
    }

    @Test
    fun viaProxyFailsWhenLocalEntryUnavailable() {
        val closedPort = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val client = SubscriptionHttpClients.viaProxy(LocalProxyEndpoint(port = closedPort))
        val request = Request.Builder().url("http://sub.example.invalid/list").build()
        val error = runCatching {
            client.newCall(request).execute().use { }
        }.exceptionOrNull()
        assertTrue("入口不可用应抛出 IOException", error is IOException)
        assertTrue(
            "错误应指向本地入口端口",
            error?.message.orEmpty().contains(closedPort.toString()),
        )
    }
}
