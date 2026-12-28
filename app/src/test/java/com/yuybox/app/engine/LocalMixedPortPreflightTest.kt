package com.yuybox.app.engine

import com.yuybox.core.model.AppSettings
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

/**
 * 1.0.12 #2：保留默认本地端口 2080 时，启动前必须检测占用并给出明确错误。
 */
class LocalMixedPortPreflightTest {
    private fun withListener(block: (ServerSocket) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            block(server)
        }
    }

    private fun freeTcpPort(): Int {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            return server.localPort
        }
    }

    @Test
    fun occupiedPortIsReportedWithHostPortAndActionableHint() {
        withListener { occupied ->
            val message = LocalMixedPortPreflight.failureMessage(
                AppSettings(localMixedEnabled = true, localSocksPort = occupied.localPort),
            )
            assertNotNull("occupied 127.0.0.1 port must be rejected before start", message)
            assertTrue(message!!.contains("127.0.0.1:${occupied.localPort}"))
            assertTrue(message.contains("占用"))
            assertTrue(message.contains("其它端口"))
        }
    }

    @Test
    fun freePortPasses() {
        val port = freeTcpPort()
        assertNull(
            LocalMixedPortPreflight.failureMessage(
                AppSettings(localMixedEnabled = true, localSocksPort = port),
            ),
        )
    }

    @Test
    fun disabledLocalMixedSkipsPortCheck() {
        withListener { occupied ->
            assertNull(
                LocalMixedPortPreflight.failureMessage(
                    AppSettings(localMixedEnabled = false, localSocksPort = occupied.localPort),
                ),
            )
        }
    }

    @Test
    fun lanShareAlsoRejectsLoopbackListenerOnWildcardPort() {
        withListener { occupied ->
            val message = LocalMixedPortPreflight.conflictMessage(occupied.localPort, lanShare = true)
            assertNotNull("LAN share binds wildcard, loopback listener must conflict", message)
            assertTrue(message!!.contains(occupied.localPort.toString()))
        }
    }

    @Test
    fun invalidPortIsReported() {
        val message = LocalMixedPortPreflight.failureMessage(
            AppSettings(localMixedEnabled = true, localSocksPort = 0),
        )
        assertNotNull(message)
        assertTrue(message!!.contains("1 到 65535"))
    }
}
