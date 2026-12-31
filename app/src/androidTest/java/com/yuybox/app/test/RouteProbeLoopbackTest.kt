package com.yuybox.app.test

import android.system.Os
import android.system.OsConstants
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RouteProbeLoopbackTest {
    /** Exercise a native AF_INET listener like the Go kernels, alongside Java's dual-stack
     * ServerSocket. The exact accepted descriptor must survive verification and remain owned. */
    private fun verifyNativeAccept() {
        val listener = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)
        try {
            Os.bind(listener, InetAddress.getByName("127.0.0.1"), 0)
            Os.listen(listener, 1)
            val endpoint = Os.getsockname(listener) as InetSocketAddress
            Socket(Proxy.NO_PROXY).use { client ->
                client.bind(InetSocketAddress(RouteProbeSource.newAddress(), 0))
                client.connect(endpoint, 3000)
                try {
                    ProbePeer.acceptedHere(client)
                    throw AssertionError("A listener without accept must time out")
                } catch (_: ProbePeerTimeout) {
                    // A local listener and a completed client connect are not sufficient.
                }
                val delayed = FutureTask { ProbePeer.acceptedHere(client) }
                Thread(delayed).start()
                Thread.sleep(650)
                val accepted = Os.accept(listener, InetSocketAddress(0))
                try {
                    assertTrue("Delayed native IPv4 peer was not confirmed", delayed.get(3, TimeUnit.SECONDS))
                    assertTrue("Accepted local endpoint changed", Os.getsockname(accepted) == endpoint)
                    assertTrue("Accepted remote endpoint changed", Os.getpeername(accepted) == client.localSocketAddress)
                } finally {
                    Os.close(accepted)
                }
            }
        } finally {
            Os.close(listener)
        }
    }

    @Test fun listenerSeesTheBoundSourceAcrossProbeRounds() {
        val sources = mutableSetOf<String>()
        try {
            verifyNativeAccept()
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
