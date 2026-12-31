package com.yuybox.core.config

import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.TunStack
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A 线（1.0.16）：三核统一规则顺序与 Mihomo 按应用/进程查找生成语义的纯 JVM 断言。
 *
 * 统一顺序：FakeIP 段 REJECT / DNS 劫持最前 → 用户规则（sortOrder）→ bypassLan → bypassCn → MATCH/final。
 * 全局/直连模式下用户规则不生效：必须产生 RULES_IGNORED_ROUTE_MODE warning，且 bypassLan 三核都不生成。
 */
class UnifiedRuleOrderTest {
    private val node = EngineFixtures.profile(
        id = "order-node",
        type = com.yuybox.core.model.Protocols.VLESS,
        server = "example.com",
        port = 443,
        fields = mapOf(
            com.yuybox.core.model.FieldKeys.UUID to EngineFixtures.FAKE_UUID,
            com.yuybox.core.model.FieldKeys.TLS to "true",
            com.yuybox.core.model.FieldKeys.SNI to "edge.example.com",
        ),
        name = "Order Node",
    )

    private fun request(
        mode: RouteMode = RouteMode.RULE,
        bypassLan: Boolean = true,
        bypassCn: Boolean = true,
        rules: List<com.yuybox.core.model.RouteRule> = emptyList(),
        packageUidMap: Map<String, Int> = mapOf("com.example.app" to 10123),
        dnsRules: List<DnsRule> = emptyList(),
    ): ConfigRequest {
        val base = EngineFixtures.bypassCnScenario(bypassCn = bypassCn)
        return base.copy(
            profiles = listOf(node),
            selectedProfileId = node.id,
            rules = rules,
            packageUidMap = packageUidMap,
            settings = base.settings.copy(
                routeMode = mode,
                bypassLan = bypassLan,
                bypassCn = bypassCn,
                dns = base.settings.dns.copy(rules = dnsRules),
            ),
        )
    }

    private fun success(req: ConfigRequest, engine: KernelEngine): EngineConfigResult.Success {
        val result = EngineConfigs.generate(req, engine)
        assertTrue("$engine 生成应成功：$result", result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    private fun yamlRuleLines(content: String): List<String> {
        val lines = content.lines()
        val start = lines.indexOfFirst { it.startsWith("rules:") }
        assertTrue("缺少 rules 段:\n$content", start >= 0)
        val out = ArrayList<String>()
        for (i in start + 1 until lines.size) {
            val line = lines[i]
            if (line.isNotEmpty() && !line.startsWith(" ")) break
            val t = line.trim()
            if (t.startsWith("- ")) out += t.removePrefix("- ").trim().trim('"')
        }
        return out
    }

    private fun xrayRules(content: String): List<kotlinx.serialization.json.JsonObject> =
        Json.parseToJsonElement(content).jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }

    private fun singboxRules(content: String): List<kotlinx.serialization.json.JsonObject> =
        Json.parseToJsonElement(content).jsonObject["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }

    @Test
    fun mihomoUserRulesBeforeBypassLanAndBypassCnWithSortOrder() {
        val req = request(
            rules = listOf(
                EngineFixtures.rule("r-domain", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.DIRECT, sortOrder = 20),
                EngineFixtures.rule("r-pkg", RuleType.PACKAGE, "com.example.app", OutboundRefs.PROXY, sortOrder = 10),
            ),
            packageUidMap = mapOf("com.example.app" to 10123),
        )
        val lines = yamlRuleLines(success(req, KernelEngine.MIHOMO).content)
        val fake = lines.indexOfFirst { it.startsWith("IP-CIDR,198.18.0.0/15,REJECT") }
        val uid = lines.indexOfFirst { it.startsWith("UID,10123,") }
        val domain = lines.indexOfFirst { it.startsWith("DOMAIN-SUFFIX,example.com,") }
        val lan = lines.indexOfFirst { it.startsWith("IP-CIDR,10.0.0.0/8,DIRECT") }
        val cnSite = lines.indexOf("GEOSITE,cn,DIRECT")
        val match = lines.indexOfFirst { it.startsWith("MATCH,") }
        assertTrue("顺序应为 fakeIP → 用户规则(sortOrder) → bypassLan → bypassCn → MATCH: $lines",
            fake >= 0 && uid > fake && domain > uid && lan > domain && cnSite > lan && match > cnSite)
    }

    @Test
    fun xrayUserRulesBeforeBypassLanAndBypassCnAndFakeIpFirst() {
        val req = request(
            rules = listOf(
                EngineFixtures.rule("r-domain", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.DIRECT, sortOrder = 1),
            ),
        )
        val rules = xrayRules(success(req, KernelEngine.XRAY).content)
        val fakeBlock = rules.indexOfFirst {
            it["ip"]?.jsonArray?.any { ip -> ip.jsonPrimitive.content == "198.18.0.0/15" } == true &&
                it["outboundTag"]?.jsonPrimitive?.content == "block"
        }
        val hijack = rules.indexOfFirst {
            it["port"]?.jsonPrimitive?.content == "53" && it["outboundTag"]?.jsonPrimitive?.content == "dns"
        }
        // 1.0.16 追加审计：私有 IP:53 → direct 的 DNS 直连旁路必须排在 FakeIP 兜底之后、DNS 劫持之前。
        val privateDnsBypass = rules.indexOfFirst {
            it["port"]?.jsonPrimitive?.content == "53" && it["outboundTag"]?.jsonPrimitive?.content == "direct"
        }
        val user = rules.indexOfFirst { it["domain"]?.jsonArray?.any { d -> d.jsonPrimitive.content == "domain:example.com" } == true }
        // bypassLan 规则（无 port 条件）——排除 C 线的「私有 IP:53 直连 DNS 旁路」规则（带 port=53）。
        val lan = rules.indexOfFirst {
            it["ip"]?.jsonArray?.any { ip -> ip.jsonPrimitive.content == "10.0.0.0/8" } == true && it["port"] == null
        }
        val cnSite = rules.indexOfFirst { it["domain"]?.jsonArray?.any { d -> d.jsonPrimitive.content == "geosite:cn" } == true }
        val cnIp = rules.indexOfFirst { it["ip"]?.jsonArray?.any { ip -> ip.jsonPrimitive.content == "geoip:cn" } == true }
        val finalRule = rules.indexOfFirst { it["network"]?.jsonPrimitive?.content == "tcp,udp" }
        assertTrue(
            "Xray 顺序：FakeIP 段 block 最前 → 私有 IP:53 直连旁路 → DNS 劫持 → 用户规则 → bypassLan → bypassCn → MATCH: $rules",
            fakeBlock >= 0 && privateDnsBypass > fakeBlock && hijack > privateDnsBypass &&
                user > hijack && lan > user && cnSite > lan && cnIp > cnSite && finalRule > cnIp,
        )
    }

    @Test
    fun singboxKeepsUserRulesBeforeBypassLanAndBypassCn() {
        val req = request(
            rules = listOf(
                EngineFixtures.rule("r-domain", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.DIRECT, sortOrder = 1),
            ),
        )
        val rules = singboxRules(success(req, KernelEngine.SING_BOX).content)
        val user = rules.indexOfFirst {
            it["domain_suffix"]?.jsonArray?.any { s -> s.jsonPrimitive.content == "example.com" } == true
        }
        // 1.0.16 #8：sing-box bypassLan 改为显式 ip_cidr（RFC1918+链路本地，三核同一 [LanBypassRules]）。
        val lan = rules.indexOfFirst {
            it["ip_cidr"]?.jsonArray?.any { cidr -> cidr.jsonPrimitive.content == "10.0.0.0/8" } == true &&
                it["outbound"]?.jsonPrimitive?.content == "direct" && it["port"] == null
        }
        val cn = rules.indexOfFirst { it["rule_set"]?.jsonArray?.any { s -> s.jsonPrimitive.content == "geosite-cn" } == true }
        assertTrue("sing-box 保持 用户规则 → bypassLan → bypassCn", user >= 0 && lan > user && cn > lan)
    }

    @Test
    fun globalAndDirectModesEmitIgnoredRulesWarningAndNoBypassLanForAllEngines() {
        val userRule = EngineFixtures.rule("r", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.DIRECT, sortOrder = 1)
        for (engine in KernelEngine.values()) {
            for (mode in listOf(RouteMode.GLOBAL, RouteMode.DIRECT)) {
                val req = request(mode = mode, rules = listOf(userRule))
                val ok = success(req, engine)
                assertTrue(
                    "$engine $mode 必须对不生效的用户规则发出 RULES_IGNORED_ROUTE_MODE warning：${ok.warnings}",
                    ok.warnings.any { it.code == "RULES_IGNORED_ROUTE_MODE" },
                )
                val content = ok.content
                when (engine) {
                    KernelEngine.MIHOMO -> {
                        assertFalse("$mode Mihomo 不生成 bypassLan: $content", content.contains("IP-CIDR,10.0.0.0/8,DIRECT"))
                        assertFalse("$mode Mihomo 不生成用户规则", content.contains("DOMAIN-SUFFIX,example.com,"))
                    }
                    KernelEngine.XRAY -> {
                        val rules = xrayRules(content)
                        assertTrue("$mode Xray 不生成 bypassLan",
                            rules.none {
                                it["ip"]?.jsonArray?.any { ip -> ip.jsonPrimitive.content == "10.0.0.0/8" } == true &&
                                    it["port"] == null
                            })
                        assertTrue("$mode Xray 不生成用户规则",
                            rules.none { it["domain"]?.jsonArray?.any { d -> d.jsonPrimitive.content == "domain:example.com" } == true })
                    }
                    KernelEngine.SING_BOX -> {
                        val rules = singboxRules(content)
                        assertTrue("$mode sing-box 不生成 bypassLan（三核统一）",
                            rules.none {
                                it["ip_cidr"]?.jsonArray?.any { cidr -> cidr.jsonPrimitive.content == "10.0.0.0/8" } == true &&
                                    it["outbound"]?.jsonPrimitive?.content == "direct" && it["port"] == null
                            })
                        assertTrue("$mode sing-box 不生成用户规则",
                            rules.none {
                                it["domain_suffix"]?.jsonArray?.any { s -> s.jsonPrimitive.content == "example.com" } == true
                            })
                    }
                }
            }
        }
    }

    @Test
    fun mihomoFindProcessAlwaysOnlyWhenAppRulesExist() {
        val withoutApp = success(request(rules = emptyList()), KernelEngine.MIHOMO).content
        assertFalse("无 PACKAGE/UID 规则不应写 find-process-mode", withoutApp.contains("find-process-mode"))
        val withPackage = success(
            request(
                rules = listOf(EngineFixtures.rule("r-pkg", RuleType.PACKAGE, "com.example.app", OutboundRefs.PROXY, sortOrder = 1)),
                packageUidMap = mapOf("com.example.app" to 10123),
            ),
            KernelEngine.MIHOMO,
        ).content
        assertTrue("有 PACKAGE 规则必须 find-process-mode: always:\n$withPackage", withPackage.contains("find-process-mode: \"always\""))
    }

    @Test
    fun mihomoAndroidAppRulesKeepTcpInsideTunAndReportTheEffectiveStack() {
        val app = EngineFixtures.rule("app", RuleType.PACKAGE, "com.example.app", OutboundRefs.PROXY)
        val uid = EngineFixtures.rule("uid", RuleType.UID, "10123", OutboundRefs.DIRECT)
        for (stack in TunStack.entries) {
            val original = request()
            val base = original.copy(settings = original.settings.copy(tunStack = stack))
            for (rule in listOf(app, uid, app.copy(enabled = false))) {
                val result = success(base.copy(rules = listOf(rule)), KernelEngine.MIHOMO)
                val actual = result.content.lineSequence().first { it.trimStart().startsWith("stack:") }.trim()
                val expected = if (rule.enabled) TunStack.GVISOR else stack
                assertEquals("stack: \"${expected.wire}\"", actual)
                assertEquals(rule.enabled && stack != TunStack.GVISOR, result.warnings.any { it.code == "MIHOMO_APP_TUN_GVISOR" })
                assertEquals(rule.enabled, yamlRuleLines(result.content).any { it.startsWith("UID,10123,") })
            }
        }
    }

    @Test
    fun mihomoAndroidAllowlistKeepsTcpInTunEvenWithoutAppRules() {
        val original = request()
        for (stack in TunStack.entries) {
            for (mode in RouteMode.entries) {
                val settings = original.settings.copy(
                    tunStack = stack,
                    routeMode = mode,
                    perAppVpnEnabled = true,
                    perAppVpnMode = PerAppVpnMode.ALLOWLIST,
                    perAppVpnPackages = listOf("com.example.app"),
                )
                val result = success(original.copy(settings = settings), KernelEngine.MIHOMO)
                assertTrue(result.content.lineSequence().any { it.trim() == "stack: \"gvisor\"" })
                assertEquals(stack != TunStack.GVISOR, result.warnings.any { it.code == "MIHOMO_APP_TUN_GVISOR" })
                assertFalse(result.content.contains("find-process-mode"))
            }
        }
    }

    @Test
    fun androidPackageRequiresUniqueUidWithoutProcessNameFallback() {
        val missing = request(
            rules = listOf(EngineFixtures.rule("app", RuleType.PACKAGE, "com.example.app", OutboundRefs.PROXY)),
            packageUidMap = emptyMap(),
        )
        for (engine in KernelEngine.entries) {
            val result = EngineConfigs.generate(missing, engine)
            assertTrue("$engine: $result", result is EngineConfigResult.Failure)
            assertTrue((result as EngineConfigResult.Failure).errors.any { it.code.endsWith("PACKAGE_UID_UNRESOLVED") })
        }
    }

    @Test
    fun mihomoDnsRulesFollowSortOrder() {
        val dnsRules = listOf(
            DnsRule(id = "d2", type = DnsRuleType.DOMAIN_SUFFIX, value = "second.example", target = DnsTarget.DIRECT, sortOrder = 20),
            DnsRule(id = "d1", type = DnsRuleType.DOMAIN_SUFFIX, value = "first.example", target = DnsTarget.DIRECT, sortOrder = 10),
        )
        val content = success(request(dnsRules = dnsRules), KernelEngine.MIHOMO).content
        val first = content.indexOf("+.first.example")
        val second = content.indexOf("+.second.example")
        assertTrue("Mihomo DNS 规则必须按 sortOrder 排序：first=$first second=$second", first >= 0 && second > first)
    }

    @Test
    fun singboxFindProcessOnlyWithAppRules() {
        val withoutApp = success(request(rules = emptyList()), KernelEngine.SING_BOX).content
        assertFalse("无 PACKAGE/UID 规则不应写 find_process", withoutApp.contains("\"find_process\""))
        val withApp = success(
            request(rules = listOf(EngineFixtures.rule("r-pkg", RuleType.PACKAGE, "com.example.app", OutboundRefs.PROXY, sortOrder = 1))),
            KernelEngine.SING_BOX,
        ).content
        assertNotNull("有 PACKAGE 规则应写 find_process", Regex("\"find_process\"\\s*:\\s*true").find(withApp))
    }
}
