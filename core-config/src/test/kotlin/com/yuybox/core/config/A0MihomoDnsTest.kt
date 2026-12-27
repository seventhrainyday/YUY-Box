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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Mihomo 1.0.7 真机「无网」回归：
 * - FakeIP 段不能进入 bypassLan 直连规则；
 * - direct 模式禁用 FakeIP、DNS 不得落到远程 DoH；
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
                    val modeWire = when (mode) {
                        RouteMode.GLOBAL -> "global"
                        RouteMode.RULE -> "rule"
                        RouteMode.DIRECT -> "direct"
                    }
                    assertTrue("$label mode 不符:\n$yaml", yaml.contains("mode: \"$modeWire\""))
                    assertTrue("$label 必须关闭 geo 自动更新", yaml.contains("geo-auto-update: false"))
                    assertTrue("$label 缺少 default-nameserver 直连 bootstrap:\n$dns", dns.contains(directBootstrap))
                    assertTrue("$label 缺少 proxy-server-nameserver 直连 bootstrap:\n$dns", dns.contains(proxyBootstrap))
                    assertTrue(
                        "$label 不得把 FakeIP 段直连（允许 REJECT 兜底）:\n$rules",
                        !rules.contains("198.18.0.0/15,DIRECT") && !rules.contains("198.18.0.0/15, final"),
                    )

                    if (mode == RouteMode.RULE) {
                        assertTrue("$label nameserver-policy 只应由 bypassCn 自动生成:\n$dns", dns.contains("nameserver-policy:") == bypassCn)
                        assertTrue("$label bypassCn 路由应与开关一致:\n$rules", rules.contains("GEOSITE,cn,DIRECT") == bypassCn)
                        assertTrue("$label bypassCn 路由应与开关一致:\n$rules", rules.contains("GEOIP,cn,DIRECT,no-resolve") == bypassCn)
                    } else {
                        assertTrue("$label 非规则模式不得生成 bypassCn 路由:\n$rules", !rules.contains("GEOSITE,cn,DIRECT") && !rules.contains("GEOIP,cn,DIRECT"))
                        assertTrue("$label 非规则模式不得生成 bypassCn DNS policy:\n$dns", !dns.contains("nameserver-policy:"))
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
                        assertTrue(
                            "$label direct nameserver 应只含直连 DNS:\n$dns",
                            dns.contains("\n  nameserver:\n    - \"udp://223.5.5.5:53\""),
                        )
                    } else if (fakeIp) {
                        assertTrue("$label FakeIP 应启用:\n$dns", dns.contains("enhanced-mode: \"fake-ip\"") && dns.contains("fake-ip-range: \"198.18.0.0/15\""))
                        assertTrue("$label FakeIP 应持久化", yaml.contains("store-fake-ip: true"))
                        assertTrue("$label fake-ip-filter 只应在 rule+bypassCn 出现:\n$dns", dns.contains("fake-ip-filter:") == (mode == RouteMode.RULE && bypassCn))
                    } else {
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
                assertTrue("$label 必须生成 GLOBAL 组:\n$yaml", yaml.contains("name: \"GLOBAL\""))
                assertTrue("$label 全局模式不得生成用户规则:\n$rules", !rules.contains("user-rule.example"))
                assertTrue(
                    "$label 全局模式不得把 FakeIP 段直连或发往节点:\n$rules",
                    !rules.contains("198.18.0.0/15,DIRECT") && !rules.contains("198.18.0.0/15, final"),
                )
                assertTrue("$label 全局模式不得生成 bypassCn 路由:\n$rules", !rules.contains("GEOSITE,cn,DIRECT") && !rules.contains("GEOIP,cn,DIRECT"))
                assertTrue("$label 全局模式不得生成 bypassCn DNS policy:\n$dns", !dns.contains("nameserver-policy:"))
                assertTrue("$label 全局模式不得生成 fake-ip-filter:\n$dns", !dns.contains("fake-ip-filter:"))
                val globalIdx = yaml.indexOf("name: \"GLOBAL\"")
                val selectedIdx = yaml.indexOf("- \"p_bypassnode\"", globalIdx)
                assertTrue("$label GLOBAL 组首项应为选中节点:\n$yaml", globalIdx >= 0 && selectedIdx > globalIdx)
            }
        }
    }

    @Test
    fun bootstrapDnsMustBePureIpUdpOrTcpInEveryRouteMode() {
        val invalidServers = listOf(
            DnsServerConfig(
                protocol = DnsProtocol.HTTPS,
                host = "223.5.5.5",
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
        assertTrue("FakeIP 段不得出现在直连规则中:\n$rules", !rules.contains("198.18.0.0/15"))
        assertTrue("FakeIP 段不得被 bypassLan 直连:\n$rules", !rules.contains("IP-CIDR,198.18.0.0/15,DIRECT"))
        assertTrue("rule+bypassCn 应保留国内直连路由:\n$rules", rules.contains("GEOSITE,cn,DIRECT") && rules.contains("GEOIP,cn,DIRECT,no-resolve"))
        assertTrue("FakeIP 国内域名应豁免并走直连 DNS:\n$dns", dns.contains("fake-ip-range: \"198.18.0.0/15\"") && dns.contains("fake-ip-filter:") && dns.contains("\"geosite:cn\":"))
        assertTrue("FakeIP 应持久化映射", yaml.contains("store-fake-ip: true"))
    }

    @Test
    fun ruleFakeIpWithoutBypassCnDoesNotAddCnDirectOrFilter() {
        val yaml = success(scenario(RouteMode.RULE, bypassCn = false, fakeIp = true)).content
        val rules = block(yaml, "rules")
        val dns = block(yaml, "dns")
        assertTrue("bypassCn 关闭不得生成国内直连路由:\n$rules", !rules.contains("GEOSITE,cn,DIRECT") && !rules.contains("GEOIP,cn,DIRECT"))
        assertTrue("bypassCn 关闭不得生成 nameserver-policy:\n$dns", !dns.contains("nameserver-policy:"))
        assertTrue("bypassCn 关闭不得生成 fake-ip-filter:\n$dns", !dns.contains("fake-ip-filter:"))
        assertTrue("FakeIP 仍应启用:\n$dns", dns.contains("enhanced-mode: \"fake-ip\""))
        assertTrue("FakeIP 应持久化映射", yaml.contains("store-fake-ip: true"))
    }
}
