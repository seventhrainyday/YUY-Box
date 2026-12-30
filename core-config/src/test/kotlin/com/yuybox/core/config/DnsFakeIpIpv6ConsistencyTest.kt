package com.yuybox.core.config

import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.ServiceMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.16 D 线：DNS / FakeIP / IPv6 一致性（17–21 项）单测。
 * 纯配置生成断言，不运行内核二进制，不代表真机通过。
 */
class DnsFakeIpIpv6ConsistencyTest {
    private fun node(server: String = "203.0.113.10") = EngineFixtures.profile(
        id = "dns-node",
        type = Protocols.VLESS,
        server = server,
        port = 443,
        fields = mapOf(
            FieldKeys.UUID to EngineFixtures.FAKE_UUID,
            FieldKeys.TLS to "true",
            FieldKeys.SNI to "edge.example.com",
        ),
        name = "DNS Node",
    )

    private fun request(
        settings: com.yuybox.core.model.AppSettings = EngineFixtures.baseSettings(),
        server: String = "203.0.113.10",
        rules: List<RouteRule> = emptyList(),
        availableRuleSets: Set<String> = setOf("geosite-cn", "geoip-cn"),
    ): ConfigRequest = EngineFixtures.request(
        profiles = listOf(node(server)),
        rules = rules,
        settings = settings,
        availableRuleSets = availableRuleSets,
    )

    private fun success(request: ConfigRequest, engine: KernelEngine): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, engine)
        assertTrue("$engine 应生成成功：$result", result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    private fun failure(request: ConfigRequest, engine: KernelEngine): List<ConfigMessage> {
        val result = EngineConfigs.generate(request, engine)
        assertTrue("$engine 应生成失败：$result", result is EngineConfigResult.Failure)
        return (result as EngineConfigResult.Failure).errors
    }

    private fun json(content: String): JsonObject = Json.parseToJsonElement(content).jsonObject

    // ------------------------------------------------------------------ 17 解析环与 bootstrap

    @Test
    fun singBoxBootstrapAndDomainResolverForDomainHosts() {
        val base = EngineFixtures.baseSettings()
        val ok = success(request(base), KernelEngine.SING_BOX)
        val root = json(ok.content)
        assertEquals("dns-direct", root["route"]!!.jsonObject["default_domain_resolver"]!!.jsonPrimitive.content)
        val direct = root["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
            .first { it["tag"]!!.jsonPrimitive.content == "dns-direct" }
        assertNull("IP 字面量 bootstrap 不需要 domain_resolver", direct["domain_resolver"])

        // remote DNS host 为域名：显式写 domain_resolver 指向另一服务器（dns-direct）。
        val domainRemote = base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(host = "dns.example.com")))
        val ok2 = success(request(domainRemote), KernelEngine.SING_BOX)
        val remote = json(ok2.content)["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
            .first { it["tag"]!!.jsonPrimitive.content == "dns-remote" }
        assertEquals("dns-direct", remote["domain_resolver"]!!.jsonPrimitive.content)

        // direct DNS host 为域名会递归解析自身 -> 生成期报错。
        val domainDirect = base.copy(dns = base.dns.copy(direct = base.dns.direct.copy(host = "dns.example.com")))
        assertTrue(
            failure(request(domainDirect), KernelEngine.SING_BOX).any { it.code == "DNS_BOOTSTRAP_INVALID" },
        )
    }

    @Test
    fun singBoxResolveProxyRemoteRequiresIpNodesAndRemoteHost() {
        val base = EngineFixtures.baseSettings()
        val remoteMode = base.copy(dns = base.dns.copy(resolveProxyDomainsVia = DnsTarget.REMOTE))

        // 域名节点 + REMOTE -> 解析环，生成期报错。
        val domainNode = request(remoteMode, server = "node.example.com")
        assertTrue(failure(domainNode, KernelEngine.SING_BOX).any { it.code == "DNS_BOOTSTRAP_INVALID" && it.path.endsWith(".server") })

        // IP 节点 + IP remote host -> 成功，default_domain_resolver=dns-remote。
        val ok = success(request(remoteMode), KernelEngine.SING_BOX)
        assertEquals("dns-remote", json(ok.content)["route"]!!.jsonObject["default_domain_resolver"]!!.jsonPrimitive.content)

        // remote host 为域名 -> 解析环，生成期报错。
        val domainRemoteHost = base.copy(
            dns = base.dns.copy(
                remote = base.dns.remote.copy(host = "dns.example.com"),
                resolveProxyDomainsVia = DnsTarget.REMOTE,
            ),
        )
        assertTrue(failure(request(domainRemoteHost), KernelEngine.SING_BOX).any { it.code == "DNS_BOOTSTRAP_INVALID" })
    }

    @Test
    fun mihomoResolveProxyRemoteUsesProxyServerNameserverAndAllowsDohDirect() {
        val base = EngineFixtures.baseSettings()
        val remoteMode = base.copy(dns = base.dns.copy(resolveProxyDomainsVia = DnsTarget.REMOTE))
        val result = success(request(remoteMode), KernelEngine.MIHOMO)
        assertTrue(result.content.contains("proxy-server-nameserver:"))
        assertTrue("REMOTE 应把远程 DNS 写入 proxy-server-nameserver：\n${result.content}", result.content.contains("https://1.1.1.1:443/dns-query"))
        assertTrue("不再只警告 DNS_PROXY_RESOLVE_DIRECT", result.warnings.none { it.code == "DNS_PROXY_RESOLVE_DIRECT" })
        assertTrue(result.content.contains("direct-nameserver:"))
        assertTrue(result.content.contains("direct-nameserver-follow-policy: true"))

        // 允许 DoH/DoT 直连（IP 字面量 bootstrap），不强制明文 53。
        val dohDirect = base.copy(
            dns = base.dns.copy(
                direct = DnsServerConfig(DnsProtocol.HTTPS, "223.5.5.5", 443, "dns-query", DnsDetour.DIRECT),
            ),
        )
        val doh = success(request(dohDirect), KernelEngine.MIHOMO)
        assertTrue("DoH 直连 path 应规范化为前导 /：\n${doh.content}", doh.content.contains("https://223.5.5.5:443/dns-query"))
        assertTrue(doh.content.contains("default-nameserver:"))
    }

    @Test
    fun xrayResolveProxyRemoteIsExplicitError() {
        val base = EngineFixtures.baseSettings()
        val remoteMode = base.copy(dns = base.dns.copy(resolveProxyDomainsVia = DnsTarget.REMOTE))
        val errors = failure(request(remoteMode), KernelEngine.XRAY)
        assertTrue(
            "Xray resolveProxyDomainsVia=REMOTE 应明确报错：$errors",
            errors.any { it.code == "UNSUPPORTED_DNS" && it.path == "settings.dns.resolveProxyDomainsVia" } ||
                errors.any { it.code.endsWith("UNSUPPORTED_DNS") && it.path == "settings.dns.resolveProxyDomainsVia" },
        )
        val domainNodeErrors = failure(request(remoteMode, server = "node.example.com"), KernelEngine.XRAY)
        assertTrue("REMOTE 下域名节点必须报告 bootstrap 环：$domainNodeErrors", domainNodeErrors.any { it.code == "DNS_BOOTSTRAP_INVALID" && it.path.endsWith(".server") })
    }

    @Test
    fun xrayRemoteFinalDoesNotAllowDirectFallbackAndLanNamesUseDirectDns() {
        val base = EngineFixtures.baseSettings()
        val remoteFinal = base.copy(dns = base.dns.copy(finalTarget = DnsTarget.REMOTE))
        val servers = json(success(request(remoteFinal), KernelEngine.XRAY).content)["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
        val direct = servers.first { it["tag"]!!.jsonPrimitive.content == "dns-direct" }
        assertEquals("REMOTE final 时直连服务器不得作为 fallback", "true", direct["skipFallback"]!!.jsonPrimitive.content)
        val lanDns = servers.first { it["tag"]!!.jsonPrimitive.content == "dns-lan" }
        val domains = lanDns["domains"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("LAN suffix 应由直连 DNS 处理：$domains", listOf("domain:lan", "domain:local", "domain:home.arpa", "domain:internal", "domain:localhost").all { it in domains })
    }

    @Test
    fun mihomoRemoteResolverRejectsMissingRemoteAndGlobalWarningsRemainVisible() {
        val base = EngineFixtures.baseSettings()
        val missing = base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(host = ""), resolveProxyDomainsVia = DnsTarget.REMOTE))
        assertTrue(failure(request(missing), KernelEngine.MIHOMO).any { it.code == "DNS_PROXY_RESOLVE_MISSING" })
        val global = base.copy(routeMode = RouteMode.GLOBAL, dns = base.dns.copy(direct = base.dns.direct.copy(detour = DnsDetour.DIRECT), fakeIp = true))
        val warnings = success(request(global), KernelEngine.SING_BOX).warnings.map { it.code }
        assertTrue("GLOBAL 私有 DNS 提示缺失：$warnings", "DNS_GLOBAL_PRIVATE_DIRECT" in warnings)
        assertTrue("HTTPS/SVCB suppression 提示缺失：$warnings", "DNS_HTTPS_SVCB_SUPPRESSED" in warnings)
        assertTrue("DoT 853 提示缺失：$warnings", "DNS_DOT_853_UNMITIGATED" in warnings)
    }

    // ------------------------------------------------------------------ 18 final 与服务器选择

    @Test
    fun missingDnsServersAreErrorsNotSilentDrops() {
        val base = EngineFixtures.baseSettings()
        val remoteBlank = base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(host = "")))
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            val errors = failure(request(remoteBlank), engine)
            assertTrue(
                "$engine 远程 DNS 为空必须报错：$errors",
                errors.any { it.code == "MISSING_DNS_SERVER" || it.code == "MISSING_FIELD" },
            )
        }
        val bothBlank = base.copy(
            dns = base.dns.copy(
                remote = base.dns.remote.copy(host = ""),
                direct = base.dns.direct.copy(host = ""),
                fakeIp = false,
            ),
        )
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            val errors = failure(request(bothBlank), engine)
            assertTrue("$engine 两空+FakeIP 关必须报错：$errors", errors.any { it.code == "DNS_EMPTY" || it.code == "MISSING_DNS_SERVER" || it.code == "MISSING_FIELD" })
        }
    }

    @Test
    fun xrayFinalDirectTakesEffectWithSkipFallbackOnRemote() {
        val base = EngineFixtures.baseSettings()
        val directFinal = base.copy(dns = base.dns.copy(finalTarget = DnsTarget.DIRECT))
        val root = json(success(request(directFinal), KernelEngine.XRAY).content)
        val servers = root["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
        val direct = servers.first { it["tag"]!!.jsonPrimitive.content == "dns-direct" }
        val lan = servers.first { it["tag"]!!.jsonPrimitive.content == "dns-lan" }
        assertTrue(servers.indexOf(lan) < servers.indexOf(direct))
        assertEquals("true", direct["finalQuery"]!!.jsonPrimitive.content)
        assertEquals("true", lan["skipFallback"]!!.jsonPrimitive.content)
        val remote = servers.first { it["tag"]!!.jsonPrimitive.content == "dns-remote" }
        assertEquals("true", remote["skipFallback"]!!.jsonPrimitive.content)
        assertNull(remote["finalQuery"])
    }

    @Test
    fun xrayFinalRemotePreventsDirectFallback() {
        val base = EngineFixtures.baseSettings()
        val remoteFinal = base.copy(dns = base.dns.copy(finalTarget = DnsTarget.REMOTE))
        val servers = json(success(request(remoteFinal), KernelEngine.XRAY).content)["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
        val remote = servers.first { it["tag"]!!.jsonPrimitive.content == "dns-remote" }
        val direct = servers.first { it["tag"]!!.jsonPrimitive.content == "dns-direct" }
        assertEquals("REMOTE final 应由远程 DNS 兜底", "true", remote["finalQuery"]!!.jsonPrimitive.content)
        assertEquals("REMOTE final 下 direct DNS 不得 fallback", "true", direct["skipFallback"]!!.jsonPrimitive.content)
        assertNull(direct["finalQuery"])
    }

    // ------------------------------------------------------------------ 19 bypassCn DNS / LAN / FakeIP IP 规则

    @Test
    fun singBoxBypassCnInsertsGeositeCnDnsDirectBeforeFakeIp() {
        val req = EngineFixtures.bypassCnScenario(bypassCn = true, fakeIp = true)
        val root = json(success(req, KernelEngine.SING_BOX).content)
        val rules = root["dns"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val cnIndex = rules.indexOfFirst { r ->
            r["rule_set"]?.jsonArray?.any { it.jsonPrimitive.content == "geosite-cn" } == true &&
                r["server"]?.jsonPrimitive?.content == "dns-direct"
        }
        val fakeIndex = rules.indexOfFirst { r -> r["server"]?.jsonPrimitive?.content == "dns-fakeip" }
        assertTrue("缺少 geosite-cn -> dns-direct DNS 规则：$rules", cnIndex >= 0)
        assertTrue("FakeIP 规则应在 geosite-cn 直连规则之后：$rules", fakeIndex > cnIndex)
    }

    @Test
    fun lanDomainRulesAreAlwaysPresentAndHijackSkipsPrivateDestinations() {
        val req = EngineFixtures.bypassCnScenario(bypassCn = false, fakeIp = false)
        for (engine in KernelEngine.values()) {
            val content = success(req, engine).content
            when (engine) {
                KernelEngine.SING_BOX -> {
                    val rules = json(content)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
                    val lan = rules.firstOrNull { r ->
                        r["domain_suffix"]?.jsonArray?.map { it.jsonPrimitive.content }?.containsAll(
                            listOf("lan", "local", "home.arpa", "internal", "localhost"),
                        ) == true
                    }
                    assertNotNull("sing-box 缺少局域网域名常驻直连：$rules", lan)
                    assertEquals("direct-lan", lan!!["outbound"]!!.jsonPrimitive.content)
                    val hijack = rules.first { it["action"]?.jsonPrimitive?.content == "hijack-dns" }
                    assertEquals("false", hijack["ip_is_private"]!!.jsonPrimitive.content)
                }
                KernelEngine.MIHOMO -> {
                    assertTrue(content.contains("DOMAIN-SUFFIX,lan,DIRECT"))
                    assertTrue(content.contains("DOMAIN-SUFFIX,home.arpa,DIRECT"))
                }
                KernelEngine.XRAY -> {
                    assertTrue(content.contains("domain:lan"))
                    assertTrue(content.contains("domain:home.arpa"))
                }
            }
        }
    }

    @Test
    fun fakeIpIpRulesInsertResolveOrWarnExplicitly() {
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(dns = base.dns.copy(fakeIp = true))
        val rule = RouteRule(id = "r-ip", type = RuleType.IP_CIDR, value = "203.0.113.0/24", outbound = OutboundRefs.DIRECT)
        val singBox = success(request(settings, rules = listOf(rule)), KernelEngine.SING_BOX)
        val rules = json(singBox.content)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue("sing-box FakeIP 下 IP 规则前应插入 resolve 动作：$rules", rules.any { it["action"]?.jsonPrimitive?.content == "resolve" })
        assertTrue(singBox.warnings.any { it.code == "FAKEIP_IP_RULE_RESOLVE" })
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            val res = success(request(settings, rules = listOf(rule)), engine)
            assertTrue("$engine 必须显式警告 FakeIP 下 IP 规则：${res.warnings}", res.warnings.any { it.code == "FAKEIP_IP_RULE_NO_RESOLVE" })
        }
    }

    // ------------------------------------------------------------------ 20 FakeIP 语义

    @Test
    fun singBoxFakeIpQueryTypesFollowStrategyAndFinalRejectIsNotShadowed() {
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(
            dns = base.dns.copy(fakeIp = true, strategy = IpStrategy.IPV4_ONLY, finalTarget = DnsTarget.REJECT),
        )
        val root = json(success(request(settings), KernelEngine.SING_BOX).content)
        val rules = root["dns"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val fake = rules.first { it["server"]?.jsonPrimitive?.content == "dns-fakeip" }
        assertEquals(listOf("A"), fake["query_type"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue("HTTPS/SVCB 应返回预定义空应答：$rules", rules.any { r ->
            r["query_type"]?.jsonArray?.map { it.jsonPrimitive.content }?.containsAll(listOf("HTTPS", "SVCB")) == true &&
                r["action"]?.jsonPrimitive?.content == "predefined"
        })
        val rejectIndex = rules.indexOfFirst { it["action"]?.jsonPrimitive?.content == "reject" }
        val fakeIndex = rules.indexOf(fake)
        assertTrue("final=REJECT 不能被 FakeIP 规则架空（reject 必须先于 fakeip）：$rules", rejectIndex in 0 until fakeIndex)
    }

    @Test
    fun mihomoFakeIpRange6AndIpv6Switch() {
        val base = EngineFixtures.baseSettings()
        val on = success(request(base.copy(dns = base.dns.copy(fakeIp = true))), KernelEngine.MIHOMO).content
        assertTrue(on.contains("fake-ip-range6: \"fc00::/18\""))
        val offSettings = base.copy(
            ipv6Mode = Ipv6Mode.DISABLED,
            dns = base.dns.copy(fakeIp = true),
        )
        val off = success(request(offSettings), KernelEngine.MIHOMO).content
        assertFalse(off.contains("fake-ip-range6"))
        assertTrue("IPv6 关闭时 DNS ipv6 应为 false 抑制 AAAA：\n$off", off.contains("dns:") && off.contains("  ipv6: false"))
    }

    @Test
    fun xrayFakeIpUsesAsIsDomainStrategyAndFakeDnsFirstOverride() {
        val base = EngineFixtures.baseSettings()
        val root = json(success(request(base.copy(dns = base.dns.copy(fakeIp = true))), KernelEngine.XRAY).content)
        assertEquals("AsIs", root["routing"]!!.jsonObject["domainStrategy"]!!.jsonPrimitive.content)
        val tun = root["inbounds"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "tun-in" }
        val destOverride = tun["sniffing"]!!.jsonObject["destOverride"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals("fakedns", destOverride.first())
        val servers = root["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
        assertEquals("dns-lan", servers.first()["tag"]!!.jsonPrimitive.content)
        assertEquals("dns-fakeip", servers[1]["tag"]!!.jsonPrimitive.content)
    }

    @Test
    fun xrayPrivateDnsBypassExcludesFakeIpRangesAndFollowsFakeIpBlock() {
        // 1.0.16 追加审计：Xray「私有 IP:53 → direct」DNS 直连旁路不得用 fc00::/7 吞掉 FakeIP fc00::/18，
        // 且必须排在 FakeIP 段 block 之后（漏排时假 IP 的 53 查询先被直连放行）。
        val base = EngineFixtures.baseSettings()
        for (mode in listOf(Ipv6Mode.ENABLED, Ipv6Mode.DISABLED)) {
            val settings = base.copy(ipv6Mode = mode, dns = base.dns.copy(fakeIp = true))
            val rules = json(success(request(settings), KernelEngine.XRAY).content)["routing"]!!
                .jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
            fun ips(rule: JsonObject): List<String> =
                rule["ip"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            val fakeBlockIndex = rules.indexOfFirst {
                "198.18.0.0/15" in ips(it) && it["outboundTag"]?.jsonPrimitive?.content == "block"
            }
            val privateDnsBypassIndex = rules.indexOfFirst {
                it["port"]?.jsonPrimitive?.content == "53" &&
                    it["outboundTag"]?.jsonPrimitive?.content == "direct"
            }
            assertTrue("$mode 缺少 FakeIP 段 block 规则：$rules", fakeBlockIndex >= 0)
            assertTrue("$mode 缺少私有 IP:53 直连旁路：$rules", privateDnsBypassIndex >= 0)
            assertTrue(
                "$mode FakeIP block 必须先于私有 IP:53 直连旁路（fake=$fakeBlockIndex bypass=$privateDnsBypassIndex）",
                fakeBlockIndex < privateDnsBypassIndex,
            )
            val bypassIps = ips(rules[privateDnsBypassIndex])
            for (fake in listOf("198.18.0.0/15", "fc00::/18", "2001:2::/48", "fc00::/7")) {
                assertFalse("$mode 私有 IP:53 旁路不得覆盖/包含 FakeIP 段 $fake：$bypassIps", fake in bypassIps)
            }
            if (mode == Ipv6Mode.DISABLED) {
                assertFalse("$mode 私有 IP:53 旁路不应包含 IPv6 段：$bypassIps", bypassIps.any { it.contains(':') })
            } else {
                assertTrue("$mode 私有 IP:53 旁路应保留挖掉 FakeIP 后的 ULA 补集：$bypassIps", "fc00:4000::/18" in bypassIps)
            }
        }
    }

    @Test
    fun dnsRuleValueNormalizationAndKeywordInjection() {
        // keyword 以 geosite:/regexp: 前缀开头必须拒绝（防止注入其他匹配器）。
        val base = EngineFixtures.baseSettings()
        val badKeyword = base.copy(
            dns = base.dns.copy(
                rules = listOf(DnsRule(id = "k1", type = DnsRuleType.DOMAIN_KEYWORD, value = "regexp:.*", target = DnsTarget.DIRECT)),
            ),
        )
        assertTrue(failure(request(badKeyword), KernelEngine.SING_BOX).any { it.code == "INVALID_RULE" })
        assertTrue(failure(request(badKeyword), KernelEngine.XRAY).any { it.code == "INVALID_RULE" })

        // Mihomo nameserver-policy 的 DOMAIN_SUFFIX 去重复前缀：+.example.cn 不再变成 +..example.cn。
        val suffix = base.copy(
            dns = base.dns.copy(
                rules = listOf(DnsRule(id = "s1", type = DnsRuleType.DOMAIN_SUFFIX, value = "+.Example.CN.", target = DnsTarget.DIRECT)),
            ),
        )
        val mihomo = success(request(suffix), KernelEngine.MIHOMO).content
        assertTrue(mihomo.contains("\"+.example.cn\""))
        assertFalse(mihomo.contains("+..example.cn"))

        // Xray 关键词应输出 keyword: 前缀。
        val keyword = base.copy(
            dns = base.dns.copy(
                rules = listOf(DnsRule(id = "k2", type = DnsRuleType.DOMAIN_KEYWORD, value = "ads", target = DnsTarget.DIRECT)),
            ),
        )
        val xray = success(request(keyword), KernelEngine.XRAY).content
        assertTrue(xray.contains("keyword:ads"))
    }

    // ------------------------------------------------------------------ 21 IPv6 DISABLED / 模式警告

    @Test
    fun ipv6DisabledRejectsIpv6AndStrategyConflictIsError() {
        val base = EngineFixtures.baseSettings()
        // AUTO + 无 IPv6 + IPV6_ONLY 冲突 -> error。
        val conflict = base.copy(
            ipv6Mode = Ipv6Mode.AUTO,
            dns = base.dns.copy(strategy = IpStrategy.IPV6_ONLY),
        )
        val conflictRequest = request(conflict).copy(platform = ConfigPlatform(ipv6Available = false))
        for (engine in KernelEngine.values()) {
            val errors = failure(conflictRequest, engine).map { it.code }
            assertTrue("$engine AUTO+无 v6+IPV6_ONLY 应报错：$errors", errors.any { it.endsWith("IPV6_STRATEGY_CONFLICT") })
        }
        // IPv6 DISABLED：三核都生成 ::/0 拒绝/阻断规则。
        val disabled = base.copy(ipv6Mode = Ipv6Mode.DISABLED, dns = base.dns.copy(strategy = IpStrategy.IPV4_ONLY))
        assertTrue(success(request(disabled), KernelEngine.SING_BOX).content.contains("\"::/0\""))
        assertTrue(success(request(disabled), KernelEngine.MIHOMO).content.contains("IP-CIDR6,::/0,REJECT,no-resolve"))
        assertTrue(success(request(disabled), KernelEngine.XRAY).content.contains("\"::/0\""))
    }

    @Test
    fun sniffOffFakeIpOffStillHijacksDns() {
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(sniffEnabled = false, dns = base.dns.copy(fakeIp = false))
        val rules = json(success(request(settings), KernelEngine.SING_BOX).content)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertEquals("sniff", rules[0]["action"]!!.jsonPrimitive.content)
        val hijack = rules[1]
        assertEquals("hijack-dns", hijack["action"]!!.jsonPrimitive.content)
        assertEquals("dns", hijack["protocol"]!!.jsonPrimitive.content)
        assertEquals("false", hijack["ip_is_private"]!!.jsonPrimitive.content)
    }

    @Test
    fun routeModeDnsWarningsAreExplicit() {
        val base = EngineFixtures.baseSettings()
        val direct = base.copy(
            routeMode = RouteMode.DIRECT,
            dns = base.dns.copy(
                rules = listOf(DnsRule(id = "d1", type = DnsRuleType.DOMAIN_SUFFIX, value = "example.com", target = DnsTarget.DIRECT)),
                finalTarget = DnsTarget.DIRECT,
                resolveProxyDomainsVia = DnsTarget.REMOTE,
            ),
        )
        val directWarnings = EngineCapabilities.validate(request(direct), KernelEngine.MIHOMO)
        assertTrue(directWarnings.any { it.code == "DNS_IGNORED_DIRECT" && it.path == "settings.dns.rules" })
        assertTrue(directWarnings.any { it.code == "DNS_IGNORED_DIRECT" && it.path == "settings.dns.remote" })
        assertTrue(directWarnings.any { it.code == "DNS_IGNORED_DIRECT" && it.path == "settings.dns.finalTarget" })

        val global = base.copy(routeMode = RouteMode.GLOBAL, bypassCn = true)
        assertTrue(EngineCapabilities.validate(request(global), KernelEngine.SING_BOX).any { it.code == "DNS_GLOBAL_IGNORED" })

        val globalFakeIp = global.copy(dns = global.dns.copy(fakeIp = true))
        val globalWarnings = success(request(globalFakeIp), KernelEngine.SING_BOX).warnings.map { it.code }
        assertTrue("GLOBAL + FakeIP 应明确提示 DoT 853 可绕过：$globalWarnings", "DNS_DOT_853_UNMITIGATED" in globalWarnings)

        val proxyOnly = base.copy(serviceMode = ServiceMode.PROXY_ONLY)
        assertTrue(EngineCapabilities.validate(request(proxyOnly), KernelEngine.SING_BOX).any { it.code == "PROXY_ONLY_SYSTEM_DNS" })
    }
}
