package com.yuybox.app.test

import com.yuybox.app.service.ExitIpInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

/** 出口 IP/地区检测（通过当前 VPN/代理网络发出请求）。 */
class ExitIpChecker(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build(),
) {
    suspend fun check(): ExitIpInfo = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://ipwho.is/")
            .header("User-Agent", "YUY-Box/1.0")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("出口检测失败：HTTP ${response.code}")
            val body = (response.body?.string() ?: "")
            val json = runCatching { JSONObject(body) }.getOrElse { throw IOException("出口检测返回无法解析") }
            if (!json.optBoolean("success", true)) {
                throw IOException("出口检测失败：${json.optString("message").ifBlank { "服务返回失败" }}")
            }
            val ip = json.optString("ip")
            if (ip.isBlank()) throw IOException("出口检测失败：未返回 IP")
            val connection = json.optJSONObject("connection")
            ExitIpInfo(
                ip = ip,
                country = json.optString("country"),
                region = json.optString("region"),
                city = json.optString("city"),
                isp = connection?.optString("isp").orEmpty(),
                checkedAt = System.currentTimeMillis(),
            )
        }
    }
}

object TcpTester {
    private val vpnGuard: TcpSocketGuard = VpnSocketGuard.live()
    private val realSockets = ProbeSocketFactory { RealProbeSocket() }

    /** 直接 TCP 建连耗时（毫秒）；失败返回 null。timeoutMs 建议 ≤ 15000。 */
    suspend fun test(server: String, port: Int, timeoutMs: Int): Int? =
        test(server, port, timeoutMs, vpnGuard, realSockets)

    internal suspend fun test(
        server: String,
        port: Int,
        timeoutMs: Int,
        guard: TcpSocketGuard,
        sockets: ProbeSocketFactory,
    ): Int? = withContext(Dispatchers.IO) {
        if (server.isBlank() || port !in 1..65535) return@withContext null
        val host = server.trim().removePrefix("[").removeSuffix("]")
        val socket = sockets.create()
        try {
            socket.setNoDelay()
            // 已连接 VPN 时必须先 protect 成功；保护失败直接中止，绝不落回 TUN 代答。
            if (!guard.beforeConnect { socket.fd() }) return@withContext null
            val start = System.nanoTime()
            socket.connect(InetSocketAddress(host, port), timeoutMs.coerceIn(500, 30_000))
            ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { socket.close() }
        }
    }
}
