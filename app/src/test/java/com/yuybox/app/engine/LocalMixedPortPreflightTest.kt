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

    @Test
    fun samePortReloadDoesNotReportSelfOccupiedListener() {
        withListener { occupied ->
            val old = AppSettings(
                localMixedEnabled = true,
                localSocksPort = occupied.localPort,
                lanShareEnabled = false,
            )
            // 其它设置变化触发 reload，但本地入站监听与旧配置完全相同（旧引擎正在监听该端口）。
            val new = old.copy(bypassLan = !old.bypassLan)
            assertNull(
                "同一监听在 reload 预检中不能被旧引擎自己误报为端口占用",
                LocalMixedPortPreflight.reloadFailureMessage(old, new),
            )
        }
    }

    @Test
    fun changedPortToOccupiedIsRejected() {
        withListener { occupied ->
            val oldPort = freeTcpPort()
            val old = AppSettings(localMixedEnabled = true, localSocksPort = oldPort)
            val new = old.copy(localSocksPort = occupied.localPort)
            val message = LocalMixedPortPreflight.reloadFailureMessage(old, new)
            assertNotNull("reload 改到占用端口必须被拒绝，不能假成功/停掉旧引擎", message)
            assertTrue(message!!.contains("127.0.0.1:${occupied.localPort}"))
            assertTrue(message.contains("占用"))
        }
    }

    @Test
    fun enablingLocalMixedChecksOccupiedNewPort() {
        withListener { occupied ->
            val old = AppSettings(
                localMixedEnabled = false,
                localSocksPort = occupied.localPort,
            )
            val new = old.copy(localMixedEnabled = true)
            assertNotNull(
                "localMixed 关闭->开启必须在 reload 前预检新端口",
                LocalMixedPortPreflight.reloadFailureMessage(old, new),
            )
        }
    }

    @Test
    fun disablingLocalMixedSkipsPortCheck() {
        withListener { occupied ->
            val old = AppSettings(
                localMixedEnabled = true,
                localSocksPort = occupied.localPort,
            )
            val new = old.copy(localMixedEnabled = false)
            assertNull(
                "关闭 localMixed 后不再监听本地端口，reload 不应被旧监听阻塞",
                LocalMixedPortPreflight.reloadFailureMessage(old, new),
            )
        }
    }

    @Test
    fun lanShareChangeIsRechecked() {
        withListener { occupied ->
            val old = AppSettings(
                localMixedEnabled = true,
                localSocksPort = occupied.localPort,
                lanShareEnabled = false,
            )
            val new = old.copy(lanShareEnabled = true)
            val message = LocalMixedPortPreflight.reloadFailureMessage(old, new)
            assertNotNull("lanShare 改变监听地址后必须重新预检新地址", message)
            assertTrue(message!!.contains("占用"))
        }
    }

    @Test
    fun lanShareChangeToFreePortPasses() {
        val port = freeTcpPort()
        val old = AppSettings(
            localMixedEnabled = true,
            localSocksPort = port,
            lanShareEnabled = false,
        )
        val new = old.copy(lanShareEnabled = true)
        assertNull(LocalMixedPortPreflight.reloadFailureMessage(old, new))
    }
}
