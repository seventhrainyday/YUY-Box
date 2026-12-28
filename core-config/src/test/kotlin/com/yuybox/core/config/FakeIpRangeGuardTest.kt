package com.yuybox.core.config

import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun userFakeIpCidrDirectRuleIsRejectedOnAllEnginesWhenFakeIpOn() {
        val base = EngineFixtures.bypassCnScenario(bypassCn = false, fakeIp = true)
        val conflict = RouteRule(
            id = "r1", type = RuleType.IP_CIDR, value = "198.18.0.0/15",
            outbound = OutboundRefs.DIRECT, sortOrder = 0,
        )
        val request = base.copy(rules = listOf(conflict))
        for (engine in com.yuybox.core.model.KernelEngine.values()) {
            val result = EngineConfigs.generate(request, engine)
            assertTrue("$engine(fakeIp=true) 应拦截 FakeIP 段 DIRECT 用户规则：$result", result is EngineConfigResult.Failure)
            assertTrue(
                "$engine(fakeIp=true) 错误码应为 FAKEIP_RANGE_DIRECT：${(result as EngineConfigResult.Failure).errors}",
                result.errors.any { it.code.endsWith("FAKEIP_RANGE_DIRECT") },
            )
        }
    }

    @Test
    fun fakeIpOffAllowsUserIpCidrDirectRuleForSameRange() {
        // 1.0.16：仅 FakeIP 开启时按当前内核 FakeIP 段判；关闭 FakeIP 时 198.18/15 只是普通 IP-CIDR。
        val base = EngineFixtures.bypassCnScenario(bypassCn = false, fakeIp = false)
        val rule = RouteRule(
            id = "r1", type = RuleType.IP_CIDR, value = "198.18.0.0/15",
            outbound = OutboundRefs.DIRECT, sortOrder = 0,
        )
        val request = base.copy(rules = listOf(rule))
        for (engine in com.yuybox.core.model.KernelEngine.values()) {
            val result = EngineConfigs.generate(request, engine)
            assertTrue("$engine(fakeIp=false) 不应拦截普通 IP-CIDR：$result", result is EngineConfigResult.Success)
        }
    }

    @Test
    fun perEngineFakeIpRangesDifferAndLiteralParserHandlesBareAndMappedAddresses() {
        val engines = com.yuybox.core.model.KernelEngine.values()
        for (engine in engines) {
            assertTrue("$engine 198.18/15 冲突", FakeIpRangeGuard.conflictsWithFakeIpRange("198.18.0.0/15", engine, true, true))
        }
        // sing-box / Mihomo 的 IPv6 段是 fc00::/18，Xray 是 2001:2::/48。
        assertTrue(FakeIpRangeGuard.conflictsWithFakeIpRange("fc00::/18", com.yuybox.core.model.KernelEngine.SING_BOX, true, true))
        assertFalse(FakeIpRangeGuard.conflictsWithFakeIpRange("fc00::/18", com.yuybox.core.model.KernelEngine.XRAY, true, true))
        assertTrue(FakeIpRangeGuard.conflictsWithFakeIpRange("2001:2::/48", com.yuybox.core.model.KernelEngine.XRAY, true, true))
        assertFalse(FakeIpRangeGuard.conflictsWithFakeIpRange("2001:2::/48", com.yuybox.core.model.KernelEngine.MIHOMO, true, true))
        // IPv6 关闭后 IPv6 FakeIP 段不参与判断。
        assertFalse(FakeIpRangeGuard.conflictsWithFakeIpRange("fc00::/18", com.yuybox.core.model.KernelEngine.SING_BOX, true, false))
        // FakeIP 关闭时不判断。
        assertFalse(FakeIpRangeGuard.conflictsWithFakeIpRange("198.18.0.0/15", com.yuybox.core.model.KernelEngine.SING_BOX, false, true))
        // 裸 IP 与 IPv4-mapped IPv6 字面量（不得触发真实 DNS）。
        assertTrue(FakeIpRangeGuard.conflictsWithFakeIpRange("198.18.1.1", com.yuybox.core.model.KernelEngine.SING_BOX, true, true))
        assertTrue(FakeIpRangeGuard.conflictsWithFakeIpRange("::ffff:198.18.1.1", com.yuybox.core.model.KernelEngine.SING_BOX, true, true))
        assertTrue(FakeIpRangeGuard.isIpLiteral("::ffff:198.18.1.1"))
        assertFalse(FakeIpRangeGuard.isIpLiteral("not-an-ip.example.com"))
        // invert 补集语义：取反规则匹配 cidr 之外的所有地址，补集仍覆盖 FakeIP 段即冲突。
        assertTrue(FakeIpRangeGuard.conflictsWithFakeIpRange("192.0.2.0/24", com.yuybox.core.model.KernelEngine.SING_BOX, true, true, invert = true))
        assertFalse(FakeIpRangeGuard.conflictsWithFakeIpRange("0.0.0.0/0", com.yuybox.core.model.KernelEngine.SING_BOX, true, false, invert = true))
        assertTrue(FakeIpRangeGuard.conflictsWithFakeIpRange("0.0.0.0/0", com.yuybox.core.model.KernelEngine.SING_BOX, true, true, invert = false))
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

    @Test
    fun fakeIpRangeRejectedInEveryRouteModeAndFakeIpStateOnAllEngines() {
        val userRule = RouteRule(
            id = "r-fake-proxy", type = RuleType.IP_CIDR, value = "198.18.0.0/15",
            outbound = OutboundRefs.PROXY, sortOrder = 0,
        )
        for (engine in com.yuybox.core.model.KernelEngine.values()) {
            for (mode in RouteMode.values()) {
                for (fakeIp in listOf(false, true)) {
                    val base = EngineFixtures.bypassCnScenario(bypassCn = false, fakeIp = fakeIp)
                    val request = base.copy(
                        rules = listOf(userRule),
                        settings = base.settings.copy(routeMode = mode, bypassLan = true),
                    )
                    val result = EngineConfigs.generate(request, engine)
                    assertTrue("$engine $mode fakeIp=$fakeIp 应生成成功：$result", result is EngineConfigResult.Success)
                    val success = result as EngineConfigResult.Success
                    val label = "$engine $mode fakeIp=$fakeIp"
                    when (engine) {
                        com.yuybox.core.model.KernelEngine.SING_BOX -> {
                            val rules = Json.parseToJsonElement(success.content).jsonObject["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
                            val firstFake = rules.indexOfFirst { r ->
                                r["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "198.18.0.0/15" } == true
                            }
                            assertTrue("$label 缺少 198.18.0.0/15 规则：$rules", firstFake >= 0)
                            assertTrue("$label FakeIP 段 reject 只能排在 sniff + hijack-dns 之后: $rules", firstFake == 2)
                            assertTrue(
                                "$label 第一条命中假 IP 段的规则必须是 reject：$rules",
                                rules[firstFake]["action"]?.jsonPrimitive?.content == "reject",
                            )
                            assertNull("$label FakeIP 段 reject 规则不能带 outbound", rules[firstFake]["outbound"])
                        }
                        com.yuybox.core.model.KernelEngine.MIHOMO -> {
                            assertTrue("$label Mihomo 顶层必须为 mode: rule:\n${success.content}", success.content.contains("mode: \"rule\""))
                            assertTrue(
                                "$label Mihomo 缺少 FakeIP 段 REJECT:\n${success.content}",
                                success.content.contains("IP-CIDR,198.18.0.0/15,REJECT,no-resolve"),
                            )
                            assertFalse(
                                "$label Mihomo 不得把 FakeIP 段交给 DIRECT:\n${success.content}",
                                success.content.contains("IP-CIDR,198.18.0.0/15,DIRECT"),
                            )
                            val rejectAt = success.content.indexOf("IP-CIDR,198.18.0.0/15,REJECT,no-resolve")
                            val userAt = success.content.indexOf("IP-CIDR,198.18.0.0/15,p_bypassnode")
                            if (userAt >= 0) {
                                assertTrue("$label Mihomo 用户假 IP 规则必须排在兜底 REJECT 之后", rejectAt < userAt)
                            }
                        }
                        com.yuybox.core.model.KernelEngine.XRAY -> {
                            val rules = Json.parseToJsonElement(success.content).jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
                            val firstFake = rules.indexOfFirst { r ->
                                r["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "198.18.0.0/15" } == true
                            }
                            assertTrue("$label Xray 缺少 198.18.0.0/15 规则", firstFake >= 0)
                            assertTrue(
                                "$label Xray 第一条命中假 IP 的规则必须是 block",
                                rules[firstFake]["outboundTag"]?.jsonPrimitive?.content == "block",
                            )
                            assertNull("$label Xray blackhole 不应走 balancer", rules[firstFake]["balancerTag"])
                        }
                    }
                }
            }
        }
    }
}
