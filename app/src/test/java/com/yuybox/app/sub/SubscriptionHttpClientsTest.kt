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
