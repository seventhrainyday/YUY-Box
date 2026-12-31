package com.yuybox.app.test

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.core.config.RouteProbeSource
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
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
                        assertFalse("Listening without accept must fail verification", ProbePeer.acceptedHere(client))
                        listener.accept().use { peer ->
                            assertTrue("Accepted peer was not confirmed", ProbePeer.acceptedHere(client))
                            assertTrue("Probe source address changed", peer.inetAddress == source)
                            assertTrue("Probe source port changed", peer.port == port)
                        }
                    }
                }
                // Exercise the production socket factory and Android descriptor check with a
                // deliberately delayed accept. No remote endpoint or real credentials are used.
                val accepted = FutureTask {
                    Thread.sleep(30)
                    listener.accept().use { peer ->
                        peer.soTimeout = 3000
                        val input = peer.getInputStream().bufferedReader()
                        val request = input.readLine()
                        val headers = generateSequence { input.readLine()?.takeIf(String::isNotEmpty) }.toList()
                        peer.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        request?.startsWith("CONNECT ") == true && headers.count { it.startsWith("Proxy-Authorization: Basic ") } == 1
                    }
                }
                Thread(accepted).start()
                val factory = ProbeLoopbackSockets(RouteProbeSource.newAddress()) { true }
                val local = LocalProxyEndpoint(port = listener.localPort, username = "fixture", password = "fixture")
                try {
                    factory.call(local, RouteProbeSample.EXIT).execute().close()
                } catch (_: IOException) {
                    // The local fixture rejects CONNECT after receiving the headers.
                }
                assertTrue("Verified peer did not receive authenticated CONNECT", accepted.get(5, TimeUnit.SECONDS))
            }
        } catch (error: Exception) {
            // Socket exceptions may include the selected address and port in the test report.
            throw AssertionError("Loopback probe failed (${error.javaClass.simpleName})")
        }
        assertTrue("Probe source was constant", sources.size > 1)
    }
}
