package com.yuybox.app.engine.mihomo

import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.ServiceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/** 会话参数纯 JVM 测试：随机端口/secret 安全约束、TUN 请求与 sing-box 生成器语义一致。 */
class MihomoSessionTest {
    @Test
    fun secretIsRandom64Hex() {
        val random = SecureRandom()
        val first = MihomoSession.newSecret(random)
        val second = MihomoSession.newSecret(random)
        assertEquals(64, first.length)
        assertTrue(first.matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(first, second)
    }

    @Test
    fun controllerIsLoopbackRandomPortWithSecret() {
        val random = SecureRandom()
        val a = MihomoSession.newController(random)
        val b = MihomoSession.newController(random)
        assertEquals("127.0.0.1:${a.port}", a.address)
        assertTrue(a.address.startsWith("127.0.0.1:"))
        assertFalse("控制器绝不能监听 0.0.0.0", a.address.contains("0.0.0.0"))
        assertTrue(a.port in 1..65535)
        assertEquals("http://127.0.0.1:${a.port}", a.baseUrl)
        assertEquals(64, a.secret.length)
        assertTrue(a.secret.isNotBlank())
        assertNotEquals(a.secret, b.secret)
    }

    @Test
    fun tunRequestMatchesGeneratedMihomoTunConfig() {
        val request = MihomoSession.buildTunRequest(AppSettings())
        requireNotNull(request)
        assertEquals("YUY-Box", request.sessionName)
        assertEquals(9000, request.mtu)
        assertEquals(listOf(Cidr("172.19.0.1", 30)), request.ipv4Addresses)
        assertEquals(listOf(Cidr("fdfe:dcba:9876::1", 126)), request.ipv6Addresses)
        assertEquals(listOf("172.19.0.2", "fdfe:dcba:9876::2"), request.dnsServers)
        assertTrue(request.addDnsServers)
        assertTrue(request.autoRoute)
        assertTrue(request.ipv4Routes.isEmpty())
        assertTrue(request.ipv6Routes.isEmpty())
        assertTrue(request.ipv6ExcludeRoutes.isEmpty())
        assertNull(request.perApp)
    }

    @Test
    fun tunRequestRespectsIpv6DisabledPerAppAndMtu() {
        val settings = AppSettings(
            ipv6Mode = Ipv6Mode.DISABLED,
            perAppVpnEnabled = true,
            perAppVpnMode = PerAppVpnMode.ALLOWLIST,
            perAppVpnPackages = listOf("com.example.a", "  "),
            tunMtu = 1400,
        )
        val request = requireNotNull(MihomoSession.buildTunRequest(settings))
        assertEquals(listOf(Cidr("fdfe:dcba:9876::1", 126)), request.ipv6Addresses)
        assertEquals(listOf(Cidr("::", 0)), request.ipv6Routes)
        assertTrue(request.ipv6ExcludeRoutes.isEmpty())
        assertEquals(listOf("172.19.0.2"), request.dnsServers)
        assertEquals(1400, request.mtu)
        assertEquals(PerAppPolicy(PerAppVpnMode.ALLOWLIST, listOf("com.example.a")), request.perApp)
    }

    @Test
    fun tunMtuIsClampedToValidRange() {
        val low = requireNotNull(MihomoSession.buildTunRequest(AppSettings(tunMtu = 100)))
        assertEquals(1280, low.mtu)
        val high = requireNotNull(MihomoSession.buildTunRequest(AppSettings(tunMtu = 100000)))
        assertEquals(65535, high.mtu)
    }

    @Test
    fun ipv6ProxyOnlyExcludesLocalIpv6Routes() {
        val request = requireNotNull(MihomoSession.buildTunRequest(AppSettings(ipv6Mode = Ipv6Mode.PROXY_ONLY)))
        assertEquals(listOf("172.19.0.2"), request.dnsServers)
        assertEquals(12, request.ipv6ExcludeRoutes.size)
        fun excluded(ip: String): Boolean {
            val bytes = java.net.InetAddress.getByName(ip).address
            return request.ipv6ExcludeRoutes.any { cidr ->
                val network = java.net.InetAddress.getByName(cidr.address).address
                (0 until cidr.prefix).all { bit ->
                    val mask = 128 shr (bit % 8)
                    (network[bit / 8].toInt() and mask) == (bytes[bit / 8].toInt() and mask)
                }
            }
        }
        assertFalse(excluded("fc00::1"))
        assertFalse(excluded("fc00:3fff:ffff:ffff:ffff:ffff:ffff:ffff"))
        assertTrue(excluded("fc00:4000::"))
        assertTrue(excluded("fdfe:dcba:9876::2"))
        assertTrue(excluded("fe80::1"))
        assertFalse(excluded("2001:4860:4860::8888"))
        assertEquals(listOf(Cidr("fdfe:dcba:9876::1", 126)), request.ipv6Addresses)
    }

    @Test
    fun proxyOnlyServiceDoesNotOpenTun() {
        val request = MihomoSession.buildTunRequest(AppSettings(serviceMode = ServiceMode.PROXY_ONLY))
        assertNull(request)
    }

    @Test
    fun perAppDisabledOrEmptyPackagesGivesNoPolicy() {
        assertNull(MihomoSession.buildTunRequest(AppSettings(perAppVpnEnabled = false, perAppVpnPackages = listOf("com.a")))?.perApp)
        assertNull(MihomoSession.buildTunRequest(AppSettings(perAppVpnEnabled = true, perAppVpnPackages = listOf(" ")))?.perApp)
    }
}
