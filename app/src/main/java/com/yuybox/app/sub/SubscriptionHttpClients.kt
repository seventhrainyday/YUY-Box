package com.yuybox.app.sub

import android.content.Context
import okhttp3.Credentials
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * 订阅下载用 HTTP 客户端（纯 JVM，可用本地假 HTTP 代理做单测）。
 *
 * 经代理时显式绑定 HTTP 代理到当前代理的本地 mixed 入站（127.0.0.1:localSocksPort）。
 * 混合入站支持 SOCKS/HTTP，这里用 HTTP 代理协议（HTTP 目标走绝对 URL，HTTPS 目标走 CONNECT）；
 * 连接目标不可达/本地入口未监听时会抛出 IOException，由 [SubscriptionUpdatePolicy.transportFailureMessage]
 * 明确标注为 proxy 路径失败，绝不回退直连。
 */
object SubscriptionHttpClients {
    private const val CONNECT_TIMEOUT_SECONDS = 15L
    private const val READ_TIMEOUT_SECONDS = 30L
    private const val CALL_TIMEOUT_SECONDS = 60L

    /** Follow Android's default network and configured system proxy, including an external VPN. */
    internal fun system(): OkHttpClient = baseBuilder().build()

    fun direct(): OkHttpClient = baseBuilder().proxy(Proxy.NO_PROXY).build()

    /** Both DNS and sockets are bound outside the VPN; losing that network is a visible failure. */
    fun direct(context: Context): OkHttpClient {
        val binding = UnderlyingNetworkHttp(context)
        return direct(binding.socketFactory, binding.dns)
    }

    internal fun direct(socketFactory: SocketFactory, dns: Dns): OkHttpClient =
        baseBuilder().proxy(Proxy.NO_PROXY).socketFactory(socketFactory).dns(dns).build()

    fun viaProxy(endpoint: LocalProxyEndpoint): OkHttpClient {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(endpoint.host, endpoint.port))
        val builder = baseBuilder().proxy(proxy)
        val username = endpoint.username
        if (!username.isNullOrBlank()) {
            builder.proxyAuthenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) {
                    null
                } else {
                    response.request.newBuilder()
                        .header("Proxy-Authorization", Credentials.basic(username, endpoint.password.orEmpty()))
                        .build()
                }
            }
        }
        return builder.build()
    }

    private fun baseBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
        .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(true)
        // 在发送任何跨 TLS 边界的重定向请求前拒绝，不能等最终响应才发现凭据走过明文。
        .followSslRedirects(false)
}
