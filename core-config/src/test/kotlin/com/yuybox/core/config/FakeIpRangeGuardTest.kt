package com.yuybox.core.config

import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeIpRangeGuardTest {
    @Test
    fun detectsOverlapsWithAllThreeKernelFakeIpRanges() {
        assertTrue(FakeIpRangeGuard.overlapsFakeIpRange("198.18.0.0/15"))
        assertTrue(FakeIpRangeGuard.overlapsFakeIpRange("198.18.1.0/24"))
        assertTrue(FakeIpRangeGuard.overlapsFakeIpRange("198.19.255.0/24"))
        assertTrue(FakeIpRangeGuard.overlapsFakeIpRange("198.18.0.0/16"))
        assertTrue(FakeIpRangeGuard.overlapsFakeIpRange("198.16.0.0/14"))
        assertTrue(FakeIpRangeGuard.overlapsFakeIpRange("fc00::/18"))
        assertTrue(FakeIpRangeGuard.overlapsFakeIpRange("2001:2::/48"))
        assertFalse(FakeIpRangeGuard.overlapsFakeIpRange("1.1.1.0/24"))
        assertFalse(FakeIpRangeGuard.overlapsFakeIpRange("10.0.0.0/8"))
        assertFalse(FakeIpRangeGuard.overlapsFakeIpRange("not-a-cidr"))
    }

    @Test
    fun userFakeIpCidrDirectRuleIsRejectedOnAllEnginesWithFakeIpOnAndOff() {
        for (fakeIp in listOf(true, false)) {
            val base = EngineFixtures.bypassCnScenario(bypassCn = false, fakeIp = fakeIp)
        val conflict = RouteRule(
            id = "r1", type = RuleType.IP_CIDR, value = "198.18.0.0/15",
            outbound = OutboundRefs.DIRECT, sortOrder = 0,
        )
        val request = base.copy(rules = listOf(conflict))
            for (engine in com.yuybox.core.model.KernelEngine.values()) {
                val result = EngineConfigs.generate(request, engine)
                assertTrue("$engine(fakeIp=$fakeIp) 应拦截 FakeIP 段 DIRECT 用户规则：$result", result is EngineConfigResult.Failure)
                assertTrue(
                    "$engine(fakeIp=$fakeIp) 错误码应为 FAKEIP_RANGE_DIRECT：${(result as EngineConfigResult.Failure).errors}",
                    result.errors.any { it.code.endsWith("FAKEIP_RANGE_DIRECT") },
                )
            }
        }
    }

    @Test
    fun fakeIpOffResidualFakeIpGetsFallbackRejectOrBlackhole() {
        val base = EngineFixtures.bypassCnScenario(bypassCn = false, fakeIp = false)
        val rule = RouteRule(
            id = "r1", type = RuleType.IP_CIDR, value = "1.1.1.0/24",
            outbound = OutboundRefs.PROXY, sortOrder = 0,
        )
        val request = base.copy(rules = listOf(rule))
        val singBox = (EngineConfigs.generate(request, com.yuybox.core.model.KernelEngine.SING_BOX) as EngineConfigResult.Success).content
        val mihomo = (EngineConfigs.generate(request, com.yuybox.core.model.KernelEngine.MIHOMO) as EngineConfigResult.Success).content
        val xray = (EngineConfigs.generate(request, com.yuybox.core.model.KernelEngine.XRAY) as EngineConfigResult.Success).content
        assertTrue("sing-box FakeIP 关闭应 reject 残留假 IP", singBox.contains("198.18.0.0/15") && singBox.contains("\"action\": \"reject\""))
        assertTrue("Mihomo FakeIP 关闭应 REJECT 残留假 IP", mihomo.contains("IP-CIDR,198.18.0.0/15,REJECT,no-resolve"))
        assertTrue("Xray 应无条件 blackhole FakeIP 段", xray.contains("198.18.0.0/15") && xray.contains("\"outboundTag\": \"block\""))
    }
}
