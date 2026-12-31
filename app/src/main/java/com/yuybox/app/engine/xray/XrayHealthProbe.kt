package com.yuybox.app.engine.xray

import com.yuybox.app.engine.EngineException
import com.yuybox.app.service.HealthProbeErrorCode
import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.app.test.ProbeLoopbackSockets
import com.yuybox.app.test.ProbePeer
import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.config.RouteProbeSource
import java.io.IOException
import java.net.Socket
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/** Only authenticated CONNECT + TLS on 443 is allowed on the private probe listener. */
internal object XrayHealthProbe {
    fun target(url: String) = url.trim().toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty()
    }

    fun measure(
        listener: RouteProbeListener,
        url: String,
        timeoutMs: Int,
        verifyPeer: (Socket) -> Boolean = ProbePeer::acceptedHere,
        current: () -> Boolean,
    ): Int {
        val target = target(url) ?: throw EngineException(HealthProbeErrorCode.encode(
            HealthProbeErrorCode.UNSUPPORTED, "Xray 节点健康检查需要 HTTPS 测速地址（443 端口，无账号密码）",
        ))
        val sockets = ProbeLoopbackSockets(RouteProbeSource.newAddress(), verifyPeer, current)
        val endpoint = LocalProxyEndpoint(port = listener.port, username = RouteProbeListener.HEALTH_USER,
            password = listener.healthPassword)
        val call = sockets.call(endpoint, Request.Builder().url(target).head().build(), timeoutMs)
        val start = System.nanoTime()
        val code = try {
            call.execute().use { it.code }
        } catch (_: IOException) {
            if (!sockets.tunnelEstablished || !current()) {
                throw EngineException(HealthProbeErrorCode.encode(
                    HealthProbeErrorCode.LOCAL_INBOUND_UNAVAILABLE, "独立探活通道连接或认证失败，请重新连接",
                ))
            }
            // Never propagate the target URL, credentials or proxy challenge text.
            throw EngineException("节点 HTTPS 探活失败或超时")
        }
        checkTargetStatus(code)
        return ((System.nanoTime() - start) / 1_000_000L).toInt().coerceAtLeast(1)
    }

    /** Only responses inside the TLS tunnel arrive here. A CONNECT 407 is handled before TLS. */
    internal fun checkTargetStatus(code: Int) {
        if (code !in 200..399) throw EngineException(HealthProbeErrorCode.encode(
            HealthProbeErrorCode.TARGET_HTTP_STATUS, "探活目标返回 HTTP $code，无法确认节点健康状态，请检查测速地址",
        ))
    }
}
