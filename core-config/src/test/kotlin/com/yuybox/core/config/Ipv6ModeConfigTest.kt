package com.yuybox.core.config

import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ipv6ModeConfigTest {
    private fun request(mode: Ipv6Mode, ipv6Available: Boolean, fakeIp: Boolean = false): ConfigRequest {
        val base = EngineFixtures.bypassCnScenario(bypassCn = false, fakeIp = fakeIp)
        return base.copy(
            settings = base.settings.copy(ipv6Mode = mode),
            platform = base.platform.copy(ipv6Available = ipv6Available),
        )
    }

    private fun content(req: ConfigRequest, engine: KernelEngine): String {
        val result = EngineConfigs.generate(req, engine)
        assertTrue("$engine 生成失败：$result", result is EngineConfigResult.Success)
        return (result as EngineConfigResult.Success).content
    }

    @Test
    fun singBoxIpv6OffAutoAndOnHaveDistinctGeneratedConfig() {
        val off = content(request(Ipv6Mode.DISABLED, true), KernelEngine.SING_BOX)
        val autoOff = content(request(Ipv6Mode.AUTO, false), KernelEngine.SING_BOX)
        val autoOn = content(request(Ipv6Mode.AUTO, true), KernelEngine.SING_BOX)
        val on = content(request(Ipv6Mode.ENABLED, true), KernelEngine.SING_BOX)
        assertTrue(off.contains("\"strategy\": \"ipv4_only\""))
        assertTrue(off.contains("\"rcode\": \"NOERROR\""))
        assertTrue("IPv6 disabled still assigns a ULA TUN address", off.contains("fdfe:dcba:9876::1/126"))
        assertEquals("AUTO 无 IPv6 网络应与关闭等价", off, autoOff)
        assertEquals("AUTO 有 IPv6 网络应与开启等价", on, autoOn)
        assertTrue(on.contains("fdfe:dcba:9876::1/126"))
        assertFalse(on.contains("\"strategy\": \"ipv4_only\""))
    }

    @Test
    fun xrayIpv6OffAutoAndOnResolveToFakeDnsAndStrategy() {
        val off = content(request(Ipv6Mode.DISABLED, true, fakeIp = true), KernelEngine.XRAY)
        val autoOff = content(request(Ipv6Mode.AUTO, false, fakeIp = true), KernelEngine.XRAY)
        val autoOn = content(request(Ipv6Mode.AUTO, true, fakeIp = true), KernelEngine.XRAY)
        val on = content(request(Ipv6Mode.ENABLED, true, fakeIp = true), KernelEngine.XRAY)
        assertTrue(off.contains("\"queryStrategy\":\"UseIPv4\"") || off.contains("\"queryStrategy\": \"UseIPv4\""))
        assertFalse(off.contains("2001:2::/48"))
        assertTrue(off.contains("yuy-block-ipv6"))
        assertFalse(on.contains("yuy-block-ipv6"))
        assertEquals(off, autoOff)
        assertEquals(on, autoOn)
        assertTrue(on.contains("2001:2::/48"))
    }

    @Test
    fun mihomoIpv6OffAutoAndOnToggleIpv6AndLanRules() {
        val off = content(request(Ipv6Mode.DISABLED, true), KernelEngine.MIHOMO)
        val autoOff = content(request(Ipv6Mode.AUTO, false), KernelEngine.MIHOMO)
        val autoOn = content(request(Ipv6Mode.AUTO, true), KernelEngine.MIHOMO)
        val on = content(request(Ipv6Mode.ENABLED, true), KernelEngine.MIHOMO)
        assertTrue(off.contains("ipv6: false"))
        // 1.0.16：IPv6 DISABLED 时 TUN 若捕获 IPv6 流量会 REJECT（::/0），但仍不得生成 IPv6 私有/FakeIP 段规则。
        assertTrue(off.contains("IP-CIDR6,::/0,REJECT,no-resolve"))
        assertFalse(off.contains("IP-CIDR6,fc00::/18"))
        assertFalse(off.contains("IP-CIDR6,2001:2::/48"))
        assertEquals(off, autoOff)
        assertEquals(on, autoOn)
        assertTrue(on.contains("ipv6: true"))
        assertTrue(on.contains("IP-CIDR6"))
    }
}
