package com.yuybox.core.config

import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Mihomo DNS / 模式回归（1.0.7 真机「无网」+ 1.0.11 FakeIP 段快速拒绝）：
 * - FakeIP 段不能进入 bypassLan 直连规则；
 * - direct 模式保留 FakeIP 映射但不落到远程 DoH；
 * - 1.0.11：direct/global 也写 mode: rule，只用安全规则 + MATCH 保持全直连/显式 GLOBAL 组语义；
 * - default-nameserver / proxy-server-nameserver 必须是纯 IP 的 UDP/TCP bootstrap；
 * - bypassCn 的 DNS policy / fake-ip-filter 只在 rule 模式生效；
 * - geo-auto-update 始终关闭。
 *
 * 只使用 EngineFixtures / EngineConfigs.generate 的纯 JVM 路径，不依赖官方内核二进制。
 */
class A0MihomoDnsTest {
    private fun scenario(
        mode: RouteMode,
        bypassCn: Boolean,
        fakeIp: Boolean,
        rules: List<RouteRule> = emptyList(),
        dnsRules: List<DnsRule> = emptyList(),
    ): ConfigRequest {
        val base = EngineFixtures.bypassCnScenario(bypassCn = bypassCn, fakeIp = fakeIp)
        return base.copy(
            rules = rules,
            settings = base.settings.copy(
                routeMode = mode,
                bypassLan = true,
                dns = base.settings.dns.copy(rules = dnsRules),
            ),
        )
    }

    private fun success(request: ConfigRequest): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        if (result is EngineConfigResult.Failure) {
            fail("Mihomo 配置生成失败：" + result.errors.joinToString { "${it.code}@${it.path}: ${it.message}" })
        }
        return result as EngineConfigResult.Success
    }

    private fun block(yaml: String, key: String): String {
        val lines = yaml.lines()
        val start = lines.indexOfFirst { it.startsWith("$key:") }
        assertTrue("缺少 $key 段:\n$yaml", start >= 0)
        var end = lines.size
        for (i in start + 1 until lines.size) {
            val line = lines[i]
            if (line.isNotEmpty() && !line.startsWith(" ")) {
                end = i
                break
            }
        }
        return lines.subList(start, end).joinToString("\n")
    }

    private fun ruleValues(yaml: String): List<String> =
        block(yaml, "rules").lines()
            .map { it.trim() }
            .filter { it.startsWith("- ") }
            .map { it.removePrefix("- ").trim().trim('"') }

    private val lanRules = listOf(
        "DOMAIN-SUFFIX,lan,DIRECT",
        "DOMAIN-SUFFIX,local,DIRECT",
        "DOMAIN-SUFFIX,home.arpa,DIRECT",
        "DOMAIN-SUFFIX,internal,DIRECT",
        "DOMAIN-SUFFIX,localhost,DIRECT",
    )

    @Test
    fun allRouteModesAndBypassCnAndFakeIpMatrixIsSafe() {
        val directBootstrap = "default-nameserver:\n    - \"udp://223.5.5.5:53\""
        val proxyBootstrap = "proxy-server-nameserver:\n    - \"udp://223.5.5.5:53\""
        for (mode in RouteMode.values()) {
            for (bypassCn in listOf(false, true)) {
                for (fakeIp in listOf(false, true)) {
                    val label = "$mode bypassCn=$bypassCn fakeIp=$fakeIp"
                    val yaml = success(scenario(mode, bypassCn, fakeIp)).content
                    val dns = block(yaml, "dns")
                    val rules = block(yaml, "rules")
                    // 1.0.11：Mihomo 的 direct/global 模式会忽略 rules；三种路由模式统一写 mode: rule，
                    // direct 用 MATCH,DIRECT、global 用 MATCH,GLOBAL，保证 FakeIP 段 REJECT 始终生效。
                    assertTrue("$label 顶层 mode 必须为 rule:\n$yaml", yaml.contains("mode: \"rule\""))
                    assertTrue(
                        "$label 不得再写内核忽略 rules 的 direct/global 顶层模式:\n$yaml",
                        !yaml.contains("mode: \"global\"") && !yaml.contains("mode: \"direct\""),
                    )
                    assertTrue("$label 必须关闭 geo 自动更新", yaml.contains("geo-auto-update: false"))
                    assertTrue("$label 缺少 default-nameserver 直连 bootstrap:\n$dns", dns.contains(directBootstrap))
                    assertTrue("$label 缺少 proxy-server-nameserver 直连 bootstrap:\n$dns", dns.contains(proxyBootstrap))
                    assertTrue(
                        "$label 三种模式、FakeIP 开/关都必须有 FakeIP 段快速 REJECT:\n$rules",
                        rules.contains("IP-CIDR,198.18.0.0/15,REJECT,no-resolve"),
                    )
                    assertTrue(
                        "$label 不得把 FakeIP 段直连（允许 REJECT 兜底）:\n$rules",
                        !rules.contains("198.18.0.0/15,DIRECT") && !rules.contains("198.18.0.0/15, final"),
                    )

                    if (mode == RouteMode.RULE) {
                        assertTrue("$label CN policy 应只由 bypassCn 自动生成:\n$dns", dns.contains("\"geosite:cn\":") == bypassCn)
                        assertTrue("$label bypassCn 路由应与开关一致:\n$rules", rules.contains("GEOSITE,cn,DIRECT") == bypassCn)
                        assertTrue("$label bypassCn 路由应与开关一致:\n$rules", rules.contains("GEOIP,cn,DIRECT,no-resolve") == bypassCn)
                        assertTrue("$label 规则模式仍以选中节点 MATCH:\n$rules", rules.contains("MATCH,p_bypassnode"))
                        assertTrue("$label 规则模式不得生成 MATCH,GLOBAL:\n$rules", !rules.contains("MATCH,GLOBAL"))
                    } else {
                        assertTrue("$label 非规则模式不得生成 bypassCn 路由:\n$rules", !rules.contains("GEOSITE,cn,DIRECT") && !rules.contains("GEOIP,cn,DIRECT"))
                        assertTrue("$label 非规则模式不得生成 bypassCn DNS policy:\n$dns", !dns.contains("\"geosite:cn\":"))
                    }

                    if (mode == RouteMode.DIRECT) {
                        // 1.0.10：直连模式也保留 FakeIP 映射/持久化，切模式后旧假 IP 连接可继续直连；
                        // 无 FakeIP 时才使用 redir-host 并保留快速 REJECT 兜底。
                        if (fakeIp) {
                            assertTrue("$label direct 启用 FakeIP:\n$dns", dns.contains("enhanced-mode: \"fake-ip\"") && dns.contains("fake-ip-range: \"198.18.0.0/15\""))
                            assertTrue("$label direct FakeIP 应持久化", yaml.contains("store-fake-ip: true"))
                        } else {
                            assertTrue("$label direct 关闭 FakeIP 应为 redir-host:\n$dns", dns.contains("enhanced-mode: \"redir-host\""))
                            assertTrue("$label direct 关闭 FakeIP 不得持久化", yaml.contains("store-fake-ip: false"))
                            assertTrue("$label direct 关闭 FakeIP 应有快速 REJECT 兜底:\n$rules", rules.contains("IP-CIDR,198.18.0.0/15,REJECT,no-resolve"))
                        }
                        assertTrue("$label direct 不得引用远程 DoH:\n$yaml", !yaml.contains("https://1.1.1.1") && !yaml.contains("/dns-query"))
                        assertTrue("$label direct 不得生成 LAN/bypassCn 直连规则:\n$rules", !rules.contains("IP-CIDR,192.168") && !rules.contains("GEOSITE,cn") && !rules.contains("GEOIP,cn"))
                        assertTrue("$label direct 必须用 MATCH,DIRECT 保持全直连语义:\n$rules", rules.contains("MATCH,DIRECT"))
                        assertTrue("$label direct 不得生成 MATCH,GLOBAL:\n$rules", !rules.contains("MATCH,GLOBAL"))
                        assertTrue(
                            "$label direct nameserver 应只含直连 DNS:\n$dns",
                            dns.contains("\n  nameserver:\n    - \"udp://223.5.5.5:53\""),
                        )
                    } else if (mode == RouteMode.GLOBAL) {
                        assertTrue("$label global 必须用 MATCH,GLOBAL 保持显式 GLOBAL 组/选中语义:\n$rules", rules.contains("MATCH,GLOBAL"))
                        assertTrue(
                            "$label global 不得生成 LAN/bypassCn 直连规则（此前 mode: global 时被忽略）:\n$rules",
                            !rules.contains("IP-CIDR,192.168") && !rules.contains("GEOSITE,cn") && !rules.contains("GEOIP,cn") &&
                                !rules.lines().any { it.trim().removePrefix("- ").contains(",DIRECT") && !it.contains("DOMAIN-SUFFIX,") },
                        )
                    }
                    if (mode != RouteMode.DIRECT && fakeIp) {
                        assertTrue("$label FakeIP 应启用:\n$dns", dns.contains("enhanced-mode: \"fake-ip\"") && dns.contains("fake-ip-range: \"198.18.0.0/15\""))
                        assertTrue("$label FakeIP 应持久化", yaml.contains("store-fake-ip: true"))
                         assertTrue("$label fake-ip-filter 应含 LAN suffix；CN filter 只在 rule+bypassCn 出现:\n$dns", dns.contains("fake-ip-filter:") == fakeIp && dns.contains("geosite:cn") == (mode == RouteMode.RULE && bypassCn && fakeIp))
                    } else if (mode != RouteMode.DIRECT) {
                        assertTrue("$label 关闭 FakeIP 应为 redir-host:\n$dns", dns.contains("enhanced-mode: \"redir-host\""))
                        assertTrue("$label 关闭 FakeIP 不得持久化", yaml.contains("store-fake-ip: false"))
                    }
                }
            }
        }
    }

    @Test
    fun globalModeDoesNotEmitUserOrBypassCnRules() {
        val userRules = listOf(
            EngineFixtures.rule("g-domain", RuleType.DOMAIN_SUFFIX, "user-rule.example", OutboundRefs.DIRECT),
            EngineFixtures.rule("g-fakeip", RuleType.IP_CIDR, "198.18.0.0/15", OutboundRefs.DIRECT),
        )
        for (bypassCn in listOf(false, true)) {
            for (fakeIp in listOf(false, true)) {
                val label = "GLOBAL bypassCn=$bypassCn fakeIp=$fakeIp"
                val yaml = success(
                    scenario(RouteMode.GLOBAL, bypassCn, fakeIp, rules = userRules),
                ).content
                val rules = block(yaml, "rules")
                val dns = block(yaml, "dns")
                assertTrue("$label 全局模式顶层也必须是 mode: rule:\n$yaml", yaml.contains("mode: \"rule\""))
                assertTrue("$label 必须生成 GLOBAL 组:\n$yaml", yaml.contains("name: \"GLOBAL\""))
                assertTrue("$label 全局模式必须用 MATCH,GLOBAL 进入显式 GLOBAL 组:\n$rules", rules.contains("MATCH,GLOBAL"))
                assertTrue(
                    "$label FakeIP 段 REJECT 必须排在 MATCH,GLOBAL 之前:\n$rules",
                    rules.indexOf("IP-CIDR,198.18.0.0/15,REJECT,no-resolve") >= 0 &&
                        rules.indexOf("IP-CIDR,198.18.0.0/15,REJECT,no-resolve") < rules.indexOf("MATCH,GLOBAL"),
                )
                assertTrue("$label 全局模式不得生成用户规则:\n$rules", !rules.contains("user-rule.example"))
                assertTrue(
                    "$label 全局模式不得把 FakeIP 段直连或发往节点:\n$rules",
                    !rules.contains("198.18.0.0/15,DIRECT") && !rules.contains("198.18.0.0/15, final"),
                )
                assertTrue("$label 全局模式不得生成 bypassCn 路由:\n$rules", !rules.contains("GEOSITE,cn,DIRECT") && !rules.contains("GEOIP,cn,DIRECT"))
                assertTrue("$label 全局模式不得生成 LAN IP/其它 DIRECT 规则:\n$rules", !rules.contains("IP-CIDR,192.168") && !rules.lines().any { it.trim().removePrefix("- ").contains(",DIRECT") && !it.contains("DOMAIN-SUFFIX,") })
                assertTrue("$label 全局模式不得生成 bypassCn DNS policy:\n$dns", !dns.contains("\"geosite:cn\":"))
                assertTrue("$label 全局模式仍应仅含 LAN fake-ip-filter，不得含 geosite:cn:\n$dns", !dns.contains("geosite:cn"))
                val globalIdx = yaml.indexOf("name: \"GLOBAL\"")
                val selectedIdx = yaml.indexOf("- \"p_bypassnode\"", globalIdx)
                assertTrue("$label GLOBAL 组首项应为选中节点:\n$yaml", globalIdx >= 0 && selectedIdx > globalIdx)
            }
        }
    }

    @Test
    fun directAndGlobalUseRuleModeWithOnlySafetyRulesAndFinalMatch() {
        val userRules = listOf(
            EngineFixtures.rule("u-domain", RuleType.DOMAIN_SUFFIX, "user-rule.example", OutboundRefs.PROXY),
            EngineFixtures.rule("u-ip", RuleType.IP_CIDR, "10.1.2.0/24", OutboundRefs.PROXY),
        )
        val safety = listOf(
            "IP-CIDR,198.18.0.0/15,REJECT,no-resolve",
            "IP-CIDR6,fc00::/18,REJECT,no-resolve",
            "IP-CIDR6,2001:2::/48,REJECT,no-resolve",
        )
        for (fakeIp in listOf(false, true)) {
            val label = "fakeIp=$fakeIp"
            val directYaml = success(scenario(RouteMode.DIRECT, bypassCn = true, fakeIp = fakeIp, rules = userRules)).content
            assertTrue("$label direct 顶层必须为 mode: rule:\n$directYaml", directYaml.contains("mode: \"rule\""))
            assertEquals(
                "$label direct 只能有 FakeIP 安全规则 + 局域网域名常驻直连 + MATCH,DIRECT（全直连语义，不继承用户/绕过大陆/局域网 IP 规则）",
                safety + lanRules + "MATCH,DIRECT",
                ruleValues(directYaml),
            )
            val global = success(scenario(RouteMode.GLOBAL, bypassCn = true, fakeIp = fakeIp, rules = userRules))
            val globalYaml = global.content
            assertTrue("$label global 顶层必须为 mode: rule:\n$globalYaml", globalYaml.contains("mode: \"rule\""))
            assertEquals(
                "$label global 只能有 FakeIP 安全规则 + 局域网域名常驻直连 + MATCH,GLOBAL（显式 GLOBAL 组选中语义）",
                safety + "IN-TYPE,HTTP/HTTPS/SOCKS,${global.finalTag}" + lanRules + "MATCH,GLOBAL",
                ruleValues(globalYaml),
            )
            assertTrue("$label global 必须保留显式 GLOBAL 组:\n$globalYaml", globalYaml.contains("name: \"GLOBAL\""))
        }
    }

    @Test
    fun bootstrapDnsMustBePureIpUdpOrTcpInEveryRouteMode() {
        val invalidServers = listOf(
            DnsServerConfig(
                protocol = DnsProtocol.HTTPS,
                host = "dns.example.com",
                port = 443,
                path = "/dns-query",
                detour = DnsDetour.DIRECT,
            ),
            DnsServerConfig(
                protocol = DnsProtocol.UDP,
                host = "dns.example.com",
                port = 53,
                path = "",
                detour = DnsDetour.DIRECT,
            ),
        )
        for (mode in RouteMode.values()) {
            for (server in invalidServers) {
                val base = scenario(mode, bypassCn = true, fakeIp = false)
                val request = base.copy(
                    settings = base.settings.copy(dns = base.settings.dns.copy(direct = server)),
                )
                val result = EngineConfigs.generate(request, KernelEngine.MIHOMO)
                val label = "$mode ${server.protocol} ${server.host}"
                if (result !is EngineConfigResult.Failure) {
                    fail("$label 应被拒绝，实际成功:\n${(result as EngineConfigResult.Success).content}")
                }
                val failure = result as EngineConfigResult.Failure
                assertTrue(
                    "$label 应返回 DNS_BOOTSTRAP_INVALID，实际=${failure.errors.joinToString { it.code }}",
                    failure.errors.any { it.code == "DNS_BOOTSTRAP_INVALID" },
                )
            }
        }
    }

    @Test
    fun directInitialDnsMayBeDohOrDotWithIpLiteralBootstrap() {
        // 1.0.16：允许 DoH/DoT 直连（不强制明文 53），只要求 host 是 IP 字面量作为 default-nameserver bootstrap。
        val directServers = listOf(
            DnsServerConfig(
                protocol = DnsProtocol.HTTPS,
                host = "223.5.5.5",
                port = 443,
                path = "/dns-query",
                detour = DnsDetour.DIRECT,
            ),
            DnsServerConfig(
                protocol = DnsProtocol.TLS,
                host = "223.5.5.5",
                port = 853,
                path = "",
                detour = DnsDetour.DIRECT,
            ),
        )
        for (server in directServers) {
            val base = scenario(RouteMode.RULE, bypassCn = false, fakeIp = false)
            val request = base.copy(
                settings = base.settings.copy(dns = base.settings.dns.copy(direct = server)),
            )
            val result = EngineConfigs.generate(request, KernelEngine.MIHOMO)
            assertTrue("${server.protocol} IP bootstrap 应允许：$result", result is EngineConfigResult.Success)
            val dns = block((result as EngineConfigResult.Success).content, "dns")
            assertTrue("缺少 direct-nameserver: $dns", dns.contains("direct-nameserver:"))
            assertTrue("缺少 default-nameserver: $dns", dns.contains("default-nameserver:"))
        }
    }

    @Test
    fun ipv6UdpBootstrapIsBracketedInDnsUrlsForEveryRouteMode() {
        val server = DnsServerConfig(
            protocol = DnsProtocol.UDP,
            host = "2400:3200::1",
            port = 53,
            path = "",
            detour = DnsDetour.DIRECT,
        )
        for (mode in RouteMode.values()) {
            val base = scenario(mode, bypassCn = true, fakeIp = true)
            val request = base.copy(
                settings = base.settings.copy(dns = base.settings.dns.copy(direct = server)),
            )
            val dns = block(success(request).content, "dns")
            assertTrue("$mode IPv6 bootstrap 应带方括号:\n$dns", dns.contains("udp://[2400:3200::1]:53"))
            assertTrue("$mode 不应生成非法无方括号 IPv6 URL:\n$dns", !dns.contains("udp://2400:3200::1:53"))
        }
    }

    @Test
    fun directModeNeverUsesRemoteDohEvenForRemoteDnsRules() {
        val dnsRule = DnsRule(
            id = "dns-remote",
            type = DnsRuleType.DOMAIN_SUFFIX,
            value = "remote.example",
            target = DnsTarget.REMOTE,
        )
        val result = success(
            scenario(RouteMode.DIRECT, bypassCn = true, fakeIp = true, dnsRules = listOf(dnsRule)),
        )
        val dns = block(result.content, "dns")
        assertTrue("direct 模式不得出现远程 DoH:\n${result.content}", !result.content.contains("https://1.1.1.1") && !result.content.contains("/dns-query"))
        assertTrue("direct 模式 nameserver-policy 必须落到直连 DNS:\n$dns", dns.contains("nameserver-policy:") && dns.contains("+.remote.example"))
        // 1.0.10：direct 保留 FakeIP 映射，不再给出禁用告警。
        assertTrue(
            "direct 模式启用 fakeIp 不应再告警禁用",
            result.warnings.none { it.code == "FAKEIP_DISABLED_DIRECT" },
        )
    }

    @Test
    fun ruleBypassCnFakeIpKeepsFakeIpRangeOutOfDirectRules() {
        val yaml = success(scenario(RouteMode.RULE, bypassCn = true, fakeIp = true)).content
        val rules = block(yaml, "rules")
        val dns = block(yaml, "dns")
        assertTrue("FakeIP 段不得出现在直连规则中:\n$rules", !rules.contains("198.18.0.0/15,DIRECT"))
        assertTrue("FakeIP 段不得被 bypassLan 直连:\n$rules", !rules.contains("IP-CIDR,198.18.0.0/15,DIRECT"))
        // 1.0.11：FakeIP 开启时也保留 FakeIP 段 REJECT 兜底；映射存在的连接在路由前已被内核还原为域名并清空
        // DstIP，不会命中该 IP 规则（内核语义，见 MihomoConfigGenerator 注释）。
        assertTrue("FakeIP 开启仍应保留 FakeIP 段快速 REJECT 兜底:\n$rules", rules.contains("IP-CIDR,198.18.0.0/15,REJECT,no-resolve"))
        assertTrue(
            "FakeIP 段 REJECT 必须在 MATCH 之前:\n$rules",
            rules.indexOf("IP-CIDR,198.18.0.0/15,REJECT,no-resolve") < rules.indexOf("MATCH,"),
        )
        assertTrue("rule+bypassCn 应保留国内直连路由:\n$rules", rules.contains("GEOSITE,cn,DIRECT") && rules.contains("GEOIP,cn,DIRECT,no-resolve"))
        assertTrue("FakeIP 国内域名应豁免并走直连 DNS:\n$dns", dns.contains("fake-ip-range: \"198.18.0.0/15\"") && dns.contains("fake-ip-filter:") && dns.contains("geosite:cn") && dns.contains("\"+.lan\":"))
        assertTrue("FakeIP 应持久化映射", yaml.contains("store-fake-ip: true"))
    }

    @Test
    fun ruleFakeIpWithoutBypassCnDoesNotAddCnDirectOrFilter() {
        val result = success(scenario(RouteMode.RULE, bypassCn = false, fakeIp = true))
        assertTrue(result.warnings.any { it.code == "DNS_HTTPS_SVCB_FILTER_EXEMPT" })
        assertTrue(result.warnings.none { it.code == "DNS_HTTPS_SVCB_UNSUPPORTED" })
        val yaml = result.content
        val rules = block(yaml, "rules")
        val dns = block(yaml, "dns")
        assertTrue("bypassCn 关闭不得生成国内直连路由:\n$rules", !rules.contains("GEOSITE,cn,DIRECT") && !rules.contains("GEOIP,cn,DIRECT"))
        assertTrue("bypassCn 关闭不得生成 geosite:cn nameserver-policy:\n$dns", !dns.contains("\"geosite:cn\":"))
        assertTrue("bypassCn 关闭仍应排除 LAN 后缀，但不得含 geosite:cn:\n$dns", dns.contains("fake-ip-filter:") && !dns.contains("geosite:cn"))
        assertTrue("FakeIP 仍应启用:\n$dns", dns.contains("enhanced-mode: \"fake-ip\""))
        assertTrue("FakeIP 应持久化映射", yaml.contains("store-fake-ip: true"))
    }
}
