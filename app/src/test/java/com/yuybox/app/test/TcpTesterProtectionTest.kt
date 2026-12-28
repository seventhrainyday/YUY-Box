package com.yuybox.app.test

import com.yuybox.app.service.ConnectionStatus
import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress

/**
 * 1.0.14 #4：TCP 测速在已连接 VPN 时必须先 protect(fd) 成功才 connect；
 * 保护失败必须关闭 socket 并返回失败，不能 fail-open 让 TUN 代答假延迟。
 */
class TcpTesterProtectionTest {
    private class FakeProbe(
        private val events: MutableList<String>,
        private val fdValue: Int? = 42,
        private val connectFailure: Throwable? = null,
    ) : ProbeSocket {
        override fun setNoDelay() {
            events += "noDelay"
        }

        override fun fd(): Int? {
            events += "fd"
            return fdValue
        }

        override fun connect(address: InetSocketAddress, timeoutMs: Int) {
            events += "connect:$timeoutMs"
            connectFailure?.let { throw it }
        }

        override fun close() {
            events += "close"
        }
    }

    private fun fakeFactory(events: MutableList<String>, fdValue: Int? = 42): ProbeSocketFactory =
        ProbeSocketFactory { FakeProbe(events, fdValue) }

    @Test
    fun vpnConnectedProtectsBeforeConnectAndSucceeds() {
        val events = mutableListOf<String>()
        val guard = VpnSocketGuard(
            needsProtection = { true },
            protect = { fd -> events += "protect:$fd"; true },
        )

        val result = runBlocking { TcpTester.test("127.0.0.1", 443, 1500, guard, fakeFactory(events)) }

        assertNotNull(result)
        assertEquals(listOf("noDelay", "fd", "protect:42", "connect:1500", "close"), events)
        assertTrue(events.indexOf("protect:42") < events.indexOf("connect:1500"))
    }

    @Test
    fun protectFailureAbortsAndClosesWithoutConnecting() {
        val events = mutableListOf<String>()
        var created = 0
        val factory = ProbeSocketFactory { created++; FakeProbe(events) }
        val guard = VpnSocketGuard(
            needsProtection = { true },
            protect = { fd -> events += "protect:$fd"; false },
        )

        val result = runBlocking { TcpTester.test("127.0.0.1", 443, 1500, guard, factory) }

        assertNull(result)
        assertEquals(1, created) // 失败即结束：不重试、不复用、不回落直连
        assertFalse(events.any { it.startsWith("connect") })
        assertEquals("close", events.last())
    }

    @Test
    fun protectExceptionAbortsAndClosesWithoutConnecting() {
        val events = mutableListOf<String>()
        val guard = VpnSocketGuard(
            needsProtection = { true },
            protect = { throw IllegalStateException("protect failed") },
        )

        val result = runBlocking { TcpTester.test("127.0.0.1", 443, 1500, guard, fakeFactory(events)) }

        assertNull(result)
        assertFalse(events.any { it.startsWith("connect") })
        assertEquals("close", events.last())
    }

    @Test
    fun vpnConnectedWithoutSocketFdFailsClosed() {
        val events = mutableListOf<String>()
        var protectCalls = 0
        val guard = VpnSocketGuard(
            needsProtection = { true },
            protect = { protectCalls++; true },
        )

        val result = runBlocking {
            TcpTester.test("127.0.0.1", 443, 1500, guard, fakeFactory(events, fdValue = null))
        }

        assertNull(result)
        assertEquals(0, protectCalls)
        assertFalse(events.any { it.startsWith("connect") })
        assertEquals("close", events.last())
    }

    @Test
    fun notConnectedConnectsDirectlyWithoutProtection() {
        val events = mutableListOf<String>()
        var protectCalls = 0
        val guard = VpnSocketGuard(
            needsProtection = { false },
            protect = { protectCalls++; true },
        )

        val result = runBlocking {
            TcpTester.test("127.0.0.1", 443, 1500, guard, fakeFactory(events, fdValue = null))
        }

        assertNotNull(result)
        assertEquals(0, protectCalls)
        assertFalse(events.contains("fd")) // 无需保护时不读 fd、不调用 protect
        assertTrue(events.contains("connect:1500"))
    }

    @Test
    fun batchProtectsEveryConnectionWithFreshSocket() {
        val events = mutableListOf<String>()
        var created = 0
        val ports = listOf(443, 8443, 9443)
        val factory = ProbeSocketFactory {
            val fd = 100 + created
            created++
            FakeProbe(events, fdValue = fd)
        }
        val guard = VpnSocketGuard(
            needsProtection = { true },
            protect = { fd -> events += "protect:$fd"; true },
        )

        val results = runBlocking {
            ports.map { port -> TcpTester.test("127.0.0.1", port, 1000, guard, factory) }
        }

        assertEquals(3, created)
        assertTrue(results.all { it != null })
        assertEquals(listOf("protect:100", "protect:101", "protect:102"), events.filter { it.startsWith("protect:") })
        assertEquals(3, events.count { it.startsWith("connect:") })
        assertEquals(3, events.count { it == "close" })
    }

    @Test
    fun connectionFailureStillClosesSocketAndReturnsNull() {
        val events = mutableListOf<String>()
        val factory = ProbeSocketFactory {
            FakeProbe(events, connectFailure = IOException("unreachable"))
        }
        val guard = VpnSocketGuard(
            needsProtection = { true },
            protect = { fd -> events += "protect:$fd"; true },
        )

        val result = runBlocking { TcpTester.test("127.0.0.1", 443, 1500, guard, factory) }

        assertNull(result)
        assertTrue(events.contains("connect:1500"))
        assertEquals("close", events.last())
    }

    @Test
    fun protectionPolicyRequiresProtectOnlyForActiveVpnMode() {
        // VPN 模式：建连中/已连接/停止中都需要保护（TUN 可能仍在）
        assertTrue(VpnSocketGuard.requiresProtection(ConnectionStatus.STARTING, ServiceMode.VPN))
        assertTrue(VpnSocketGuard.requiresProtection(ConnectionStatus.STARTED, ServiceMode.VPN))
        assertTrue(VpnSocketGuard.requiresProtection(ConnectionStatus.STOPPING, ServiceMode.VPN))
        // 未连接/失败：直连
        assertFalse(VpnSocketGuard.requiresProtection(ConnectionStatus.STOPPED, ServiceMode.VPN))
        assertFalse(VpnSocketGuard.requiresProtection(ConnectionStatus.FAILED, ServiceMode.VPN))
        // 仅代理模式没有 TUN，不调用 protect（即使状态是 STARTED）
        ConnectionStatus.values().forEach { status ->
            assertFalse(VpnSocketGuard.requiresProtection(status, ServiceMode.PROXY_ONLY))
        }
    }
}
