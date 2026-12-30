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
        // A previous session's pooled connection can report its exit even after a VPN change.
        val client = http.newBuilder().connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
        client.newCall(request).execute().use { response ->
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

/** TCP 测速结果：区分 VPN 保护失败与超时/不可达，避免 UI 把两者混成一句。 */
sealed interface TcpProbeOutcome {
    data class Ok(val ms: Int) : TcpProbeOutcome
    data object ProtectFailed : TcpProbeOutcome
    data object Timeout : TcpProbeOutcome
    data object Unreachable : TcpProbeOutcome
}

object TcpTester {
    private val vpnGuard: TcpSocketGuard = VpnSocketGuard.live()
    private val realSockets = ProbeSocketFactory { RealProbeSocket() }

    /** 直接 TCP 建连耗时（毫秒）；失败返回 null。timeoutMs 建议 ≤ 15000。 */
    suspend fun test(server: String, port: Int, timeoutMs: Int): Int? =
        (testDetailed(server, port, timeoutMs) as? TcpProbeOutcome.Ok)?.ms

    /** 带失败原因的结果（ProtectFailed/Timeout/Unreachable），供 UI/日志区分。 */
    suspend fun testDetailed(server: String, port: Int, timeoutMs: Int): TcpProbeOutcome =
        testDetailed(server, port, timeoutMs, vpnGuard, realSockets)

    internal suspend fun test(
        server: String,
        port: Int,
        timeoutMs: Int,
        guard: TcpSocketGuard,
        sockets: ProbeSocketFactory,
    ): Int? = (testDetailed(server, port, timeoutMs, guard, sockets) as? TcpProbeOutcome.Ok)?.ms

    internal suspend fun testDetailed(
        server: String,
        port: Int,
        timeoutMs: Int,
        guard: TcpSocketGuard,
        sockets: ProbeSocketFactory,
    ): TcpProbeOutcome = withContext(Dispatchers.IO) {
        if (server.isBlank() || port !in 1..65535) return@withContext TcpProbeOutcome.Unreachable
        val host = server.trim().removePrefix("[").removeSuffix("]")
        val socket = sockets.create()
        try {
            socket.setNoDelay()
            // 已连接 VPN 时必须先 protect 成功；保护失败直接中止，绝不落回 TUN 代答。
            if (!guard.beforeConnect { socket.fd() }) return@withContext TcpProbeOutcome.ProtectFailed
            val start = System.nanoTime()
            socket.connect(InetSocketAddress(host, port), timeoutMs.coerceIn(500, 30_000))
            TcpProbeOutcome.Ok(((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1))
        } catch (t: java.net.SocketTimeoutException) {
            TcpProbeOutcome.Timeout
        } catch (t: Throwable) {
            TcpProbeOutcome.Unreachable
        } finally {
            runCatching { socket.close() }
        }
    }
}
