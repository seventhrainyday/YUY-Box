package com.yuybox.app.sub

import com.yuybox.app.engine.mihomo.FakeHttpServer
import com.yuybox.app.engine.mihomo.FakeHttpResponse
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import okhttp3.Dns
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class UnderlyingNetworkHttpTest {
    private class TrackingFactory : SocketFactory() {
        val calls = AtomicInteger()
        private fun socket(): Socket { calls.incrementAndGet(); return Socket() }
        override fun createSocket(): Socket = socket()
        override fun createSocket(host: String, port: Int): Socket = socket()
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = socket()
        override fun createSocket(host: InetAddress, port: Int): Socket = socket()
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = socket()
    }

    @Test fun directRequestUsesBothInjectedNetworkDnsAndBoundSocketFactory() {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, "physical network") }
            val factory = TrackingFactory()
            val lookedUp = mutableListOf<String>()
            val client = SubscriptionHttpClients.direct(DirectNetworkSocketFactory { factory }, object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    lookedUp += hostname
                    return listOf(InetAddress.getByName("127.0.0.1"))
                }
            })
            client.newCall(Request.Builder().url("http://physical-only.invalid:" + server.port + "/data").build())
                .execute().use { assertEquals("physical network", it.body?.string()) }
            assertEquals(listOf("physical-only.invalid"), lookedUp)
            assertEquals(1, factory.calls.get())
            assertEquals(1, server.requests.size)
            assertEquals(java.net.Proxy.NO_PROXY, client.proxy)
        }
    }

    @Test fun lossOfUnderlyingNetworkFailsWithoutDefaultSocketFallback() {
        FakeHttpServer().use { server ->
            val client = SubscriptionHttpClients.direct(DirectNetworkSocketFactory {
                throw IOException("physical network gone")
            }, object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(InetAddress.getByName("127.0.0.1"))
            })
            val failure = runCatching {
                client.newCall(Request.Builder().url(server.baseUrl).build()).execute().close()
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test fun everySocketOverloadUsesSelectedFactoryInsteadOfJvmDefault() {
        val factory = TrackingFactory()
        var selected = 0
        val bound = DirectNetworkSocketFactory { selected++; factory }
        val address = InetAddress.getByName("127.0.0.1")
        listOf(bound.createSocket(), bound.createSocket("invalid.test", 1),
            bound.createSocket("invalid.test", 1, address, 0), bound.createSocket(address, 1),
            bound.createSocket(address, 1, address, 0)).forEach { it.close() }
        assertEquals(5, selected)
        assertEquals(5, factory.calls.get())
    }
}
