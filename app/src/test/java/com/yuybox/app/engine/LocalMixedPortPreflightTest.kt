package com.yuybox.app.engine

import com.yuybox.core.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun withWildcardListener(block: (ServerSocket) -> Unit) {
        ServerSocket(0, 1, InetAddress.getByName("0.0.0.0")).use { server ->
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
    fun samePortLanShareFalseToTrueSkipsOverlappingSelfListener() {
        withListener { occupied ->
            val old = AppSettings(
                localMixedEnabled = true,
                localSocksPort = occupied.localPort,
                lanShareEnabled = false,
            )
            val new = old.copy(lanShareEnabled = true)
            assertNull(
                "同端口 127.0.0.1 -> 通配只切换 lanShare，旧监听与新监听重叠，不能误报自身占用",
                LocalMixedPortPreflight.reloadFailureMessage(old, new),
            )
        }
    }

    @Test
    fun samePortLanShareTrueToFalseSkipsOverlappingRunningWildcardListener() {
        withWildcardListener { occupied ->
            val old = AppSettings(
                localMixedEnabled = true,
                localSocksPort = occupied.localPort,
                lanShareEnabled = true,
            )
            val new = old.copy(lanShareEnabled = false)
            assertNull(
                "同端口通配 -> 127.0.0.1 地址范围仍重叠，旧通配监听不能被误报为占用",
                LocalMixedPortPreflight.reloadFailureMessage(old, new),
            )
        }
    }

    @Test
    fun samePortOverlappingListenerSkipsProbe() {
        withListener { occupied ->
            val old = AppSettings(
                localMixedEnabled = true,
                localSocksPort = occupied.localPort,
                lanShareEnabled = false,
            )
            val new = old.copy(lanShareEnabled = true, bypassLan = !old.bypassLan)
            assertTrue(LocalMixedPortPreflight.listenersOverlap(old, new))
            assertNull(LocalMixedPortPreflight.reloadFailureMessage(old, new))
        }
    }

    @Test
    fun listenersDoNotOverlapForDifferentPortOrDisabledOldListener() {
        val old = AppSettings(
            localMixedEnabled = true,
            localSocksPort = 2080,
            lanShareEnabled = false,
        )
        assertTrue(LocalMixedPortPreflight.listenersOverlap(old, old.copy(lanShareEnabled = true)))
        assertTrue(
            LocalMixedPortPreflight.listenersOverlap(
                old.copy(lanShareEnabled = true),
                old,
            ),
        )
        assertFalse(LocalMixedPortPreflight.listenersOverlap(old, old.copy(localSocksPort = 2081)))
        assertFalse(
            LocalMixedPortPreflight.listenersOverlap(
                old,
                old.copy(localMixedEnabled = false),
            ),
        )
        assertFalse(
            LocalMixedPortPreflight.listenersOverlap(
                old.copy(localMixedEnabled = false),
                old,
            ),
        )
        assertFalse(
            "旧端口无效时没有旧监听，不能算重叠",
            LocalMixedPortPreflight.listenersOverlap(
                old.copy(localSocksPort = 0),
                old.copy(localSocksPort = 0),
            ),
        )
    }

    @Test
    fun listenerScopesTreatWildcardAsCoveringLoopbackIpv4AndIpv6() {
        val loopback = LocalMixedPortPreflight.listenerScope(lanShare = false)
        val wildcard = LocalMixedPortPreflight.listenerScope(lanShare = true)
        assertEquals(LocalMixedPortPreflight.ListenerScope.LOOPBACK_V4, loopback)
        assertEquals(LocalMixedPortPreflight.ListenerScope.WILDCARD_ALL, wildcard)
        assertTrue(LocalMixedPortPreflight.scopesOverlap(loopback, loopback))
        assertTrue(LocalMixedPortPreflight.scopesOverlap(loopback, wildcard))
        assertTrue(LocalMixedPortPreflight.scopesOverlap(wildcard, loopback))
        assertTrue(LocalMixedPortPreflight.scopesOverlap(wildcard, wildcard))
    }

    @Test
    fun changedPortToFreePortPassesWhileOldListenerStillRunning() {
        withListener { oldListener ->
            val newPort = freeTcpPort()
            val old = AppSettings(
                localMixedEnabled = true,
                localSocksPort = oldListener.localPort,
            )
            val new = old.copy(localSocksPort = newPort)
            assertFalse(LocalMixedPortPreflight.listenersOverlap(old, new))
            assertNull(
                "不同端口且新端口空闲时，旧监听仍运行时 reload 预检必须通过",
                LocalMixedPortPreflight.reloadFailureMessage(old, new),
            )
        }
    }

    @Test
    fun enablingLocalMixedOnSameOccupiedPortIsRejected() {
        withListener { occupied ->
            val old = AppSettings(
                localMixedEnabled = false,
                localSocksPort = occupied.localPort,
                lanShareEnabled = true,
            )
            val new = old.copy(localMixedEnabled = true)
            assertFalse(
                "旧 localMixed 关闭时没有旧监听，不算重叠",
                LocalMixedPortPreflight.listenersOverlap(old, new),
            )
            val message = LocalMixedPortPreflight.reloadFailureMessage(old, new)
            assertNotNull("localMixed 关闭->开启，同端口被占用必须拒绝 reload", message)
            assertTrue(message!!.contains("127.0.0.1:${occupied.localPort}"))
            assertTrue(message.contains("占用"))
        }
    }

    @Test
    fun enablingLocalMixedOnDifferentOccupiedPortIsRejected() {
        withListener { occupied ->
            val old = AppSettings(
                localMixedEnabled = false,
                localSocksPort = freeTcpPort(),
            )
            val new = old.copy(
                localMixedEnabled = true,
                localSocksPort = occupied.localPort,
            )
            val message = LocalMixedPortPreflight.reloadFailureMessage(old, new)
            assertNotNull("localMixed 关闭->开启，不同端口被占用也必须拒绝 reload", message)
            assertTrue(message!!.contains("127.0.0.1:${occupied.localPort}"))
        }
    }

    @Test
    fun enablingLocalMixedOnDifferentFreePortPasses() {
        withListener { oldUnusedListener ->
            val newPort = freeTcpPort()
            val old = AppSettings(
                localMixedEnabled = false,
                localSocksPort = oldUnusedListener.localPort,
            )
            val new = old.copy(
                localMixedEnabled = true,
                localSocksPort = newPort,
            )
            assertNull(
                "localMixed 关闭->开启，新端口空闲时预检通过",
                LocalMixedPortPreflight.reloadFailureMessage(old, new),
            )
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
