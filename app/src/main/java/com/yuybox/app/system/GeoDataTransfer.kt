package com.yuybox.app.system

import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.core.model.GeoDataMode
import java.io.IOException

/** Only an HTTP/transport failure may trigger a different download path. */
internal class GeoDataNetworkFailure(
    message: String,
    cause: Throwable? = null,
    val httpCode: Int? = (cause as? GeoDataNetworkFailure)?.httpCode,
) : IOException(message, cause)

internal class GeoDataProxyFailure(val issue: GeoDataIssue, message: String) : IllegalStateException(message)

/** One transfer per batch. Never reuse a connection pool after a change of system VPN. */
internal class GeoDataTransfer(
    mode: GeoDataMode,
    private val system: () -> GeoDataTransport,
    private val direct: () -> GeoDataTransport,
    private val proxyRoute: () -> GeoDataProxyRoute,
    private val proxyTransportFactory: (LocalProxyEndpoint) -> GeoDataTransport,
) {
    var path = when (mode) {
        GeoDataMode.AUTO -> GeoDataPath.SYSTEM
        GeoDataMode.DIRECT -> GeoDataPath.DIRECT
        GeoDataMode.PROXY -> GeoDataPath.PROXY
    }
        private set
    var systemError: GeoDataNetworkFailure? = null
        private set
    private var active: GeoDataTransport? = null

    /** DAT retries start with fresh checksums. SRS retries restart a single independent file. */
    fun <T> run(attempt: (GeoDataTransport) -> T): T {
        val current = active ?: when (path) {
            GeoDataPath.SYSTEM -> system()
            GeoDataPath.DIRECT -> direct()
            GeoDataPath.PROXY, GeoDataPath.SYSTEM_THEN_PROXY -> proxyTransport(proxyRoute())
        }.also { active = it }
        return try {
            attempt(current)
        } catch (e: GeoDataNetworkFailure) {
            if (path != GeoDataPath.SYSTEM) throw e
            val route = proxyRoute()
            if (route === GeoDataProxyRoute.Disconnected) throw e
            systemError = e
            path = GeoDataPath.SYSTEM_THEN_PROXY
            active = null
            val proxy = proxyTransport(route)
            active = proxy
            attempt(proxy)
        }
    }

    private fun proxyTransport(route: GeoDataProxyRoute): GeoDataTransport {
        val client = when (route) {
            GeoDataProxyRoute.Disconnected -> throw GeoDataProxyFailure(GeoDataIssue.DISCONNECTED, "当前未连接代理，请先连接 YUY-Box 并开启本地入站")
            is GeoDataProxyRoute.Unavailable -> throw GeoDataProxyFailure(route.issue, route.reason)
            is GeoDataProxyRoute.Ready -> proxyTransportFactory(route.endpoint)
        }
        return object : GeoDataTransport {
            override fun get(url: String, maxBytes: Long): GeoDataHttpResponse {
                if (proxyRoute() !== route) throw GeoDataProxyFailure(GeoDataIssue.SESSION_CHANGED, "代理会话已更换，请重新更新")
                return client.get(url, maxBytes)
            }
        }
    }
}

internal fun GeoDataTransport.fetch(url: String, limit: Long, label: String): GeoDataHttpResponse {
    val response = try {
        get(url, limit)
    } catch (e: IOException) {
        // A redirect target or signed URL may be present in the raw exception.
        throw GeoDataNetworkFailure("$label 下载失败（${e.javaClass.simpleName}）", e)
    }
    if (response.code != 200) throw GeoDataNetworkFailure("$label HTTP ${response.code}", httpCode = response.code)
    if (response.bytes.size > limit) throw IOException("$label 下载内容过大")
    return response
}
