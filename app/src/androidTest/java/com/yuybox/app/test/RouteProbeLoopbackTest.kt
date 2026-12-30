package com.yuybox.app.test

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yuybox.core.config.RouteProbeSource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RouteProbeLoopbackTest {
    @Test fun listenerSeesTheBoundSourceAcrossProbeRounds() {
        val sources = mutableSetOf<String>()
        try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                listener.soTimeout = 3_000
                repeat(3) {
                    val address = RouteProbeSource.newAddress()
                    assertTrue(RouteProbeSource.valid(address))
                    sources += address
                    val source = InetAddress.getByName(address)
                    assertTrue(source.isLoopbackAddress)
                    Socket(Proxy.NO_PROXY).use { client ->
                        client.bind(InetSocketAddress(source, 0))
                        val port = client.localPort
                        assertTrue(port > 0)
                        client.connect(listener.localSocketAddress, 3_000)
                        listener.accept().use { peer ->
                            assertTrue("Probe source address changed", peer.inetAddress == source)
                            assertTrue("Probe source port changed", peer.port == port)
                        }
                    }
                }
            }
        } catch (error: Exception) {
            // Socket exceptions may include the selected address and port in the test report.
            throw AssertionError("Loopback probe failed (${error.javaClass.simpleName})")
        }
        assertTrue("Probe source was constant", sources.size > 1)
    }
}
