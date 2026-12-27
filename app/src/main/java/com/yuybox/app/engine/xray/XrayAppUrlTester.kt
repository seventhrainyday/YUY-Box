package com.yuybox.app.engine.xray

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Base64

/** Xray 应用层 URL 测速使用的本地 mixed/HTTP 入口（127.0.0.1 + 可选局域网认证）。 */
data class LocalMixedEndpoint(
    val host: String = "127.0.0.1",
    val port: Int,
    val username: String? = null,
    val password: String? = null,
)

/** 可替换 seam：JVM 单测注入 fake；生产用 [HttpHeadLatencyTester]。 */
fun interface XrayAppUrlTester {
    fun measure(url: String, endpoint: LocalMixedEndpoint, timeoutMs: Int): Int
}

/**
 * Xray 没有内核 URL 测速 API：经已启动的本地 mixed 入口向测速 URL 发 HEAD，测到响应头的耗时。
 * 走当前 Xray TUN/链路的本地 mixed 入口，因此链式配置下测的是整条链路端到端延迟。
 */
object HttpHeadLatencyTester : XrayAppUrlTester {
    override fun measure(url: String, endpoint: LocalMixedEndpoint, timeoutMs: Int): Int {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(endpoint.host, endpoint.port))
        val connection = URL(url).openConnection(proxy) as HttpURLConnection
        connection.requestMethod = "HEAD"
        connection.instanceFollowRedirects = true
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.useCaches = false
        if (!endpoint.username.isNullOrEmpty()) {
            val token = Base64.getEncoder().encodeToString(
                "${endpoint.username}:${endpoint.password.orEmpty()}".toByteArray(Charsets.UTF_8),
            )
            connection.setRequestProperty("Proxy-Authorization", "Basic $token")
        }
        val startedAt = System.nanoTime()
        try {
            connection.connect()
            val code = connection.responseCode
            val elapsedMs = ((System.nanoTime() - startedAt) / 1_000_000L).toInt().coerceAtLeast(1)
            if (code == 407) throw IOException("本地混合入站认证失败（HTTP 407）")
            if (code !in 200..399) throw IOException("测速地址返回 HTTP $code")
            return elapsedMs
        } catch (t: SocketTimeoutException) {
            throw IOException("请求超时", t)
        } catch (t: UnknownHostException) {
            throw IOException("测速地址无法解析", t)
        } finally {
            runCatching { connection.disconnect() }
        }
    }
}
