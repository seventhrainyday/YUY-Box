package com.yuybox.core.config

import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.LogLevel
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C 线 1.0.16：Mihomo 生成器硬 bug 回归（15）。纯 JVM 生成 + YAML 文本断言。
 */
class MihomoGeneratorHardBugTest {
    private fun success(request: ConfigRequest): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        assertTrue("Mihomo 应生成成功：$result", result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    private fun failure(request: ConfigRequest): EngineConfigResult.Failure {
        val result = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        assertTrue("Mihomo 应生成失败：$result", result is EngineConfigResult.Failure)
        return result as EngineConfigResult.Failure
    }

    private fun node(id: String = "node-a"): com.yuybox.core.model.ProxyProfile = EngineFixtures.profile(
        id = id,
        type = Protocols.VLESS,
        port = 443,
        fields = mapOf(
            FieldKeys.UUID to EngineFixtures.FAKE_UUID,
            FieldKeys.TLS to "true",
            FieldKeys.SNI to "edge.example.com",
        ),
    )

    private fun request(
        rules: List<com.yuybox.core.model.RouteRule> = emptyList(),
        settings: com.yuybox.core.model.AppSettings = EngineFixtures.baseSettings(),
        profiles: List<com.yuybox.core.model.ProxyProfile> = listOf(node()),
        groups: List<ProxyGroup> = emptyList(),
    ): ConfigRequest = EngineFixtures.request(
        profiles = profiles,
        groups = groups,
        rules = rules,
        selected = profiles.firstOrNull()?.id,
        settings = settings,
    )

    @Test
    fun ipCidrSplitsV4V6NormalizesBareIpAndAddsNoResolve() {
        val rules = listOf(
            EngineFixtures.rule("r-ip", RuleType.IP_CIDR, "10.0.0.0/8, 2001:db8::/32, 192.168.1.1", OutboundRefs.DIRECT),
            EngineFixtures.rule("r-geo", RuleType.GEOIP, "cn", OutboundRefs.DIRECT),
        )
        val yaml = success(request(rules = rules)).content
        assertTrue("IPv4 IP-CIDR 必须带 no-resolve：\n$yaml", yaml.contains("IP-CIDR,10.0.0.0/8,DIRECT,no-resolve"))
        assertTrue("IPv6 必须用 IP-CIDR6：\n$yaml", yaml.contains("IP-CIDR6,2001:db8::/32,DIRECT,no-resolve"))
        assertTrue("裸 IP 必须补 /32：\n$yaml", yaml.contains("IP-CIDR,192.168.1.1/32,DIRECT,no-resolve"))
        assertTrue("用户 GEOIP 默认 no-resolve：\n$yaml", yaml.contains("GEOIP,cn,DIRECT,no-resolve"))
        assertFalse("IPv6 不能被写成 IP-CIDR：\n$yaml", yaml.contains("IP-CIDR,2001:db8::/32"))

        val bad = failure(request(rules = listOf(EngineFixtures.rule("r-bad", RuleType.IP_CIDR, "999.1.2.0/24", OutboundRefs.DIRECT))))
        assertTrue("非法 IP-CIDR 必须报错", bad.errors.any { it.code == "ERROR_INVALID_RULE" && it.path == "rules[0].value" })
    }

    @Test
    fun invertMultiValueIsMergedIntoNotOrSemantics() {
        val rules = listOf(
            EngineFixtures.rule("r-inv", RuleType.IP_CIDR, "1.1.1.1,2.2.2.2", OutboundRefs.DIRECT, invert = true),
        )
        val yaml = success(request(rules = rules)).content
        val expected = "NOT,((OR,((IP-CIDR,1.1.1.1/32,no-resolve),(IP-CIDR,2.2.2.2/32,no-resolve)))),DIRECT"
        assertTrue("多值取反必须合并 NOT(OR(...))：\n$yaml", yaml.contains(expected))
        assertFalse("不能逐值生成多个 NOT（会变成 AND 语义）：\n$yaml", yaml.contains("NOT,((IP-CIDR,1.1.1.1/32,no-resolve)),DIRECT"))
    }

    @Test
    fun inboundTypeValueIsValidatedAndMapped() {
        val bad = failure(request(rules = listOf(EngineFixtures.rule("r-in", RuleType.INBOUND, "bogus-in", OutboundRefs.DIRECT))))
        assertTrue("未知 IN-TYPE 必须报错：${bad.errors}", bad.errors.any { it.code == "ERROR_INVALID_RULE" && it.path == "rules[0].value" })
        val ok = success(request(rules = listOf(EngineFixtures.rule("r-in", RuleType.INBOUND, "tun-in,mixed-in", OutboundRefs.DIRECT)))).content
        assertTrue("tun-in 映射为 tun：\n$ok", ok.contains("IN-TYPE,tun,DIRECT"))
        assertTrue("mixed-in 映射为真实 HTTP/HTTPS/SOCKS 类型：\n$ok", ok.contains("IN-TYPE,HTTP/HTTPS/SOCKS,DIRECT"))
    }

    @Test
    fun domainGeositeGeoipValuesAreNormalizedAndValidated() {
        val rules = listOf(
            EngineFixtures.rule("r-d", RuleType.DOMAIN, " Example.COM ", OutboundRefs.DIRECT),
            EngineFixtures.rule("r-gs", RuleType.GEOSITE, " cn ", OutboundRefs.DIRECT),
            EngineFixtures.rule("r-gi", RuleType.GEOIP, " CN ", OutboundRefs.DIRECT),
        )
        val yaml = success(request(rules = rules)).content
        assertTrue("域名应 trim + 小写：\n$yaml", yaml.contains("DOMAIN,example.com,DIRECT"))
        assertTrue("GEOSITE 值应规范化：\n$yaml", yaml.contains("GEOSITE,cn,DIRECT"))
        assertTrue("GEOIP 值应规范化 + no-resolve：\n$yaml", yaml.contains("GEOIP,cn,DIRECT,no-resolve"))

        val bad = failure(request(rules = listOf(EngineFixtures.rule("r-bad", RuleType.GEOSITE, "../evil", OutboundRefs.DIRECT))))
        assertTrue("非法 GEOSITE 名称必须报错", bad.errors.any { it.code == "ERROR_INVALID_RULE" && it.path == "rules[0].value" })
    }

    @Test
    fun userDnsPolicyWinsOverBypassCnAndConflictWarns() {
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(
            bypassCn = true,
            dns = base.dns.copy(
                rules = listOf(
                    DnsRule(id = "d-cn", type = DnsRuleType.GEOSITE, value = "cn", target = DnsTarget.REMOTE),
                ),
            ),
        )
        val result = success(request(settings = settings))
        assertTrue(
            "用户 DNS 规则优先于 bypassCn 的 geosite:cn：${result.warnings}",
            result.warnings.any { it.code == "DNS_POLICY_USER_PRIORITY" },
        )
        val yaml = result.content
        val idx = yaml.indexOf("\"geosite:cn\":")
        assertTrue("nameserver-policy 应有 geosite:cn：\n$yaml", idx >= 0)
        val block = yaml.substring(idx, minOf(yaml.length, idx + 160))
        assertTrue("用户 geosite:cn 应指向 remote DNS：$block", block.contains("1.1.1.1"))
        val nextPolicy = yaml.indexOf("\"+.", idx + 1).takeIf { it >= 0 } ?: yaml.length
        val cnBlock = yaml.substring(idx, nextPolicy)
        assertFalse("bypassCn 不得覆盖用户 geosite:cn 设置：$cnBlock", cnBlock.contains("223.5.5.5"))
    }

    @Test
    fun lanDnsDomainsBypassFakeIpAndUseDirectNameserverPolicy() {
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(
            dns = base.dns.copy(fakeIp = true, finalTarget = DnsTarget.REMOTE),
        )
        val yaml = success(request(settings = settings)).content
        assertTrue("FakeIP filter 必须排除 LAN suffix：\n$yaml", yaml.contains("fake-ip-filter:") && yaml.contains("+.lan") && yaml.contains("+.home.arpa"))
        for (suffix in listOf("+.lan", "+.local", "+.home.arpa", "+.internal", "+.localhost")) {
            val index = yaml.indexOf("\"$suffix\":")
            assertTrue("LAN suffix $suffix 应进入 nameserver-policy：\n$yaml", index >= 0)
            val block = yaml.substring(index, minOf(yaml.length, index + 120))
            assertTrue("LAN suffix $suffix 应使用直连 DNS：$block", block.contains("192.168.1.1:53#DIRECT"))
        }
    }

    @Test
    fun mihomoRemoteProxyResolverKeepsDirectBootstrapAndRemoteTargetSeparate() {
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(
            dns = base.dns.copy(
                remote = base.dns.remote.copy(host = "remote-dns.example.com"),
                resolveProxyDomainsVia = DnsTarget.REMOTE,
            ),
        )
        val errors = failure(request(settings = settings)).errors
        assertTrue(errors.any { it.code == "DNS_BOOTSTRAP_INVALID" && it.path == "settings.dns.remote.host" })
        assertTrue(errors.any { it.code == "DNS_BOOTSTRAP_INVALID" && it.path == "profiles[0].server" })
        val ipNode = node().copy(server = "203.0.113.10")
        val valid = settings.copy(dns = settings.dns.copy(remote = settings.dns.remote.copy(host = "1.1.1.1")))
        val yaml = success(request(settings = valid, profiles = listOf(ipNode))).content
        assertTrue(yaml.contains("proxy-server-nameserver:") && yaml.contains("1.1.1.1"))
    }

    @Test
    fun realitySecurityAliasAndExplicitSwitchGenerateReality() {
        for (switch in listOf(mapOf(FieldKeys.SECURITY to " ReAlItY "), mapOf(FieldKeys.REALITY to "true"))) {
            val profile = node().copy(fields = node().fields + switch + mapOf(
                FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
                FieldKeys.SHORT_ID to "0123abcd",
            ))
            val yaml = success(request(profiles = listOf(profile))).content
            assertTrue(yaml.contains("reality-opts:"))
            assertTrue(yaml.contains("support-x25519mlkem768: true"))
            assertTrue(yaml.contains("client-fingerprint: \"chrome\""))
            assertTrue(yaml.contains(EngineFixtures.FAKE_REALITY_PUBLIC_KEY))
        }
    }

    @Test
    fun realityCanonicalizesPublicKeyWithoutChangingShortIdOrExplicitFingerprint() {
        val key = ByteArray(32) { (it * 31).toByte() }
        val canonical = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(key)
        for (encoded in listOf(canonical, java.util.Base64.getEncoder().encodeToString(key))) {
            val profile = node().copy(fields = node().fields + mapOf(
                FieldKeys.REALITY to "true", FieldKeys.PUBLIC_KEY to encoded, FieldKeys.SHORT_ID to "0023Ab",
                FieldKeys.SNI to " example.org ", FieldKeys.FINGERPRINT to " Firefox ", FieldKeys.SPIDER_X to "/check",
            ))
            val result = success(request(profiles = listOf(profile)))
            assertTrue(result.content.contains("public-key: \"$canonical\""))
            assertTrue(result.content.contains("short-id: \"0023Ab\""))
            assertTrue(result.content.contains("servername: \"example.org\""))
            assertTrue(result.content.contains("client-fingerprint: \"firefox\""))
            assertFalse(result.content.contains("/check"))
            assertTrue(result.warnings.any { it.code == "REALITY_FINGERPRINT_COMPATIBILITY" })
            assertTrue(result.warnings.any { it.code == "REALITY_SPIDER_X_UNUSED" })
        }
    }

    @Test
    fun realityParametersWithoutExplicitEnablementFailInsteadOfGeneratingOrdinaryTls() {
        for (type in listOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)) {
            for (switch in listOf(
                emptyMap(),
                mapOf(FieldKeys.REALITY to "false"),
                mapOf(FieldKeys.SECURITY to "tls"),
            )) {
                for ((field, value) in listOf(
                    FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
                    FieldKeys.SHORT_ID to "0123abcd",
                )) {
                    val profile = node().copy(type = type, fields = node().fields +
                        (FieldKeys.PASSWORD to "test-password") + switch + (field to value))
                    val errors = failure(request(profiles = listOf(profile))).errors
                    assertTrue("$type $switch $field: $errors", errors.any {
                        it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.$field" &&
                            it.message.contains("不能降级") && it.hint.contains("security=reality")
                    })
                }
            }
        }
    }

    @Test
    fun ordinaryTlsWithEmptyRealityParametersRemainsValid() {
        val profile = node().copy(fields = node().fields + mapOf(
            FieldKeys.REALITY to "false", FieldKeys.SECURITY to "tls",
            FieldKeys.PUBLIC_KEY to " ", FieldKeys.SHORT_ID to "",
        ))
        val yaml = success(request(profiles = listOf(profile))).content
        assertTrue(yaml.contains("tls: true"))
        assertFalse(yaml.contains("reality-opts:"))
        assertFalse(yaml.contains("support-x25519mlkem768"))
    }

    @Test
    fun realityRequiresValidKeySniAndTlsWithoutSilentFallback() {
        val profile = node().copy(fields = node().fields + mapOf(
            FieldKeys.SECURITY to "reality", FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
        ))
        for ((field, value) in listOf(
            FieldKeys.PUBLIC_KEY to "", FieldKeys.PUBLIC_KEY to "short-key",
            FieldKeys.SHORT_ID to "abc", FieldKeys.SHORT_ID to "zz", FieldKeys.SHORT_ID to "012345678901234567",
            FieldKeys.SNI to "", FieldKeys.TLS to "false",
        )) {
            val errors = failure(request(profiles = listOf(profile.copy(fields = profile.fields + (field to value))))).errors
            assertTrue(errors.toString(), errors.any { it.path == "profiles[0].fields.$field" })
        }
        for (type in listOf(Protocols.SHADOWSOCKS, Protocols.WIREGUARD, Protocols.SOCKS, Protocols.HTTP)) {
            val errors = failure(request(profiles = listOf(profile.copy(type = type)))).errors
            assertTrue(errors.toString(), errors.any { it.path == "profiles[0].fields.reality" && it.code.contains("UNSUPPORTED_FEATURE") })
        }
    }

    @Test
    fun androidMihomoAppRulesRequireRealOwnerLookupCapability() {
        val req = request(rules = listOf(EngineFixtures.rule("app", RuleType.PACKAGE, "com.example.app", OutboundRefs.PROXY)))
        val unsupported = req.copy(platform = ConfigPlatform(
            lanDnsServers = listOf("192.168.1.1"), androidProcessLookupAvailable = false,
        ))
        assertTrue(failure(unsupported).errors.any { it.code.contains("ANDROID_PROCESS_LOOKUP_UNAVAILABLE") })
        val desktop = success(req.copy(platform = unsupported.platform.copy(isAndroid = false), packageUidMap = mapOf("com.example.app" to 10123)))
        assertTrue(desktop.content.contains("UID,10123,"))
        val inactive = success(unsupported.copy(settings = unsupported.settings.copy(routeMode = RouteMode.GLOBAL)))
        assertTrue(inactive.warnings.any { it.code == "RULE_DEGRADED_INACTIVE" })
    }

    @Test
    fun androidPackageRoutesRequireExactUidAndPreserveRequestedTarget() {
        fun route(target: String) = request(
            profiles = listOf(node("default"), node("selected")),
            rules = listOf(EngineFixtures.rule("app", RuleType.PACKAGE, "com.example.app", target)),
        ).copy(packageUidMap = mapOf("com.example.app" to 10123))
        for ((target, tag) in mapOf(
            OutboundRefs.profile("selected") to "p_selected",
            OutboundRefs.DIRECT to "DIRECT",
            OutboundRefs.BLOCK to "REJECT",
        )) {
            val yaml = success(route(target)).content
            assertTrue(yaml.contains("UID,10123,$tag"))
            assertFalse(yaml.contains("PROCESS-NAME"))
        }
        assertTrue(failure(route(OutboundRefs.profile("missing"))).errors.any { it.path.endsWith(".outbound") })
        for (mapping in listOf(emptyMap(), mapOf("com.example.app" to 0))) {
            assertTrue(failure(route(OutboundRefs.PROXY).copy(packageUidMap = mapping)).errors.any { it.path == "rules[0].value" })
        }
    }

    @Test
    fun androidPackageProxyPrecedesCnBypassAndSniffsRealAddresses() {
        val base = EngineFixtures.baseSettings()
        val req = request(
            settings = base.copy(bypassCn = true, dns = base.dns.copy(fakeIp = true)),
            rules = listOf(EngineFixtures.rule("app", RuleType.PACKAGE, "com.example.app", OutboundRefs.profile("exit"))),
            profiles = listOf(node("default"), node("exit")),
        ).copy(availableRuleSets = setOf("geosite-cn", "geoip-cn"))
        val yaml = success(req).content
        assertTrue(yaml.contains("fake-ip-filter:") && yaml.contains("geosite:cn"))
        assertTrue(yaml.contains("override-destination: true") && yaml.contains("TLS:"))
        val app = yaml.indexOf("UID,10123,p_exit")
        assertTrue(app >= 0 && app < yaml.indexOf("GEOSITE,cn,DIRECT"))
    }

    @Test
    fun snifferFollowsSniffEnabled() {
        val on = success(request()).content
        assertTrue("sniffEnabled=true 必须生成 sniffer 配置：\n$on", on.contains("sniffer:") && on.contains("override-destination: true"))
        val base = EngineFixtures.baseSettings()
        val off = success(request(settings = base.copy(sniffEnabled = false))).content
        assertFalse("sniffEnabled=false 不应生成 sniffer：\n$off", off.contains("sniffer:"))
    }

    @Test
    fun dnsStrategyAndCacheMapOrWarn() {
        val base = EngineFixtures.baseSettings()
        val ipv4Only = success(request(settings = base.copy(dns = base.dns.copy(strategy = IpStrategy.IPV4_ONLY)))).content
        assertTrue("IPV4_ONLY 应映射为 dns.ipv6:false：\n$ipv4Only", ipv4Only.contains("ipv6: false"))
        val preferV6 = success(request(settings = base.copy(dns = base.dns.copy(strategy = IpStrategy.PREFER_IPV6))))
        assertTrue("PREFER_IPV6 应给出 PARTIAL 警告：${preferV6.warnings}", preferV6.warnings.any { it.code == "DNS_STRATEGY_APPROX" })
        // IPV6_ONLY 在矩阵里是 Mihomo 不支持（ipv6:false 会同时屏蔽 AAAA）：生成前校验报错，不静默近似。
        val v6Only = failure(request(settings = base.copy(dns = base.dns.copy(strategy = IpStrategy.IPV6_ONLY))))
        assertTrue(
            "IPV6_ONLY 应报 UNSUPPORTED_DNS：${v6Only.errors}",
            v6Only.errors.any { it.code.endsWith("UNSUPPORTED_DNS") && it.path == "settings.dns.strategy" },
        )
        val noCache = success(request(settings = base.copy(dns = base.dns.copy(cache = false))))
        assertTrue("cache=false 应给出 PARTIAL 警告：${noCache.warnings}", noCache.warnings.any { it.code == "DNS_CACHE_ALWAYS_ON" })
    }

    @Test
    fun duplicateSanitizedTagIsRejectedWhenBothProfilesAreRequired() {
        val a = node("ab")
        val b = node("a-b")
        val rule = EngineFixtures.rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.profile(b.id))
        val chain = ProxyGroup("chain", "Chain", GroupType.CHAIN, members = listOf(a.id, b.id))
        val req = request(profiles = listOf(a, b))
        for (required in listOf(
            req.copy(rules = listOf(rule)),
            req.copy(selectedProfileId = chain.id, groups = listOf(chain)),
            req.copy(profiles = listOf(a, b.copy(id = a.id))),
        )) {
            assertTrue(failure(required).errors.any { it.code.endsWith("DUPLICATE_TAG") })
        }
    }

    @Test
    fun dormantTagCollisionRemovesDependentGlobalChoicesWithoutRedirectingDialers() {
        val live = node("front").copy(server = "live.example.com")
        val shadow = node("fr-ont").copy(server = "shadow.example.com")
        val mid = node("middle").copy(detourProfileId = shadow.id)
        val exit = node("exit").copy(detourProfileId = mid.id)
        val profiles = listOf(shadow, live, mid, exit)
        for (ordered in listOf(profiles, profiles.reversed())) {
            val req = EngineFixtures.request(ordered, selected = live.id, settings = EngineFixtures.baseSettings(RouteMode.GLOBAL))
            val result = success(req)
            assertEquals(mapOf(live.id to "p_front"), result.profileTags)
            assertTrue(live.server in result.content)
            assertFalse(shadow.server in result.content || "p_middle" in result.content || "p_exit" in result.content)
            assertFalse("dialer-proxy:" in result.content)
            assertEquals(1, result.content.lineSequence().count { it.trim() == "- name: \"p_front\"" })
            for ((index, profile) in ordered.withIndex()) if (profile != live) {
                assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[$index]" })
            }

            val group = ProxyGroup("pool", "Pool", GroupType.URL_TEST)
            val grouped = ordered.map { if (it == exit) it.copy(groupId = group.id) else it }
            val viaPool = success(req.copy(profiles = grouped, selectedProfileId = group.id, groups = listOf(group)))
            assertEquals(setOf(exit.id, mid.id, shadow.id), viaPool.profileTags.keys)
            assertTrue(shadow.server in viaPool.content && live.server !in viaPool.content)
            assertTrue("dialer-proxy: \"p_front\"" in viaPool.content && "dialer-proxy: \"p_middle\"" in viaPool.content)
        }
    }

    @Test
    fun brokenLanResolverSkipsOnlyOptionalMembersAndRechecksAfterTagPruning() {
        val pool = ProxyGroup("pool", "Pool", GroupType.SELECTOR)
        val live = node("front").copy(groupId = pool.id, server = "198.51.100.5")
        val lan = node("other").copy(groupId = pool.id, server = "other.lan")
        val req = EngineFixtures.request(listOf(lan, live), listOf(pool), selected = pool.id)
        val noDns = req.copy(platform = req.platform.copy(lanDnsServers = emptyList()))
        val result = success(noDns)
        assertEquals(setOf(live.id), result.profileTags.keys)
        assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[0]" })
        assertFalse(lan.server in result.content)
        assertTrue(failure(noDns.copy(selectedProfileId = lan.id)).errors.any { it.code == "DNS_LAN_UNAVAILABLE" })
        assertTrue(failure(noDns.copy(profiles = listOf(lan))).errors.any { it.code == "EMPTY_GROUP" })

        val remote = req.settings.copy(dns = req.settings.dns.copy(resolveProxyDomainsVia = DnsTarget.REMOTE))
        val domain = node("domain").copy(groupId = pool.id, server = "proxy.example.com")
        val afterCollision = success(req.copy(
            profiles = listOf(lan.copy(id = "fr-ont", groupId = null), domain, live), settings = remote,
        ))
        assertEquals(setOf(live.id), afterCollision.profileTags.keys)
        assertTrue(afterCollision.warnings.none { it.code == "DNS_LAN_BOOTSTRAP_FORCED_PRIVATE" })
        assertFalse(domain.server in afterCollision.content || lan.server in afterCollision.content)
    }

    @Test
    fun detourCycleIsRejected() {
        val a = node("cyc-a").copy(detourProfileId = "cyc-b")
        val b = node("cyc-b").copy(detourProfileId = "cyc-a")
        val result = EngineConfigs.generate(
            EngineFixtures.request(profiles = listOf(a, b), selected = a.id, settings = EngineFixtures.baseSettings()),
            KernelEngine.MIHOMO,
        )
        assertTrue("detour 环必须失败：$result", result is EngineConfigResult.Failure)
        assertTrue((result as EngineConfigResult.Failure).errors.any { it.code == "DETOUR_CYCLE" })
    }

    @Test
    fun tunMtuIsValidated() {
        val base = EngineFixtures.baseSettings()
        val result = EngineConfigs.generate(
            EngineFixtures.request(profiles = listOf(node()), selected = "node-a", settings = base.copy(tunMtu = 500)),
            KernelEngine.MIHOMO,
        )
        assertTrue("tunMtu 越界必须失败：$result", result is EngineConfigResult.Failure)
        assertTrue((result as EngineConfigResult.Failure).errors.any { it.code == "INVALID_MTU" && it.path == "settings.tunMtu" })
    }

    @Test
    fun lanShareWithoutLocalMixedWarns() {
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(
            localMixedEnabled = false,
            lanShareEnabled = true,
            lanUsername = "tester",
            lanPassword = "test-password",
        )
        val result = success(request(settings = settings))
        assertTrue("localMixed 关闭时 lanShare 应警告：${result.warnings}", result.warnings.any { it.code == "LAN_SHARE_NO_INBOUND" })
        // 1.0.16 #4：三核统一文案（明确无本地监听）、不阻断生成、不重复两条，且配置里确实没有本地监听。
        val warn = result.warnings.first { it.code == "LAN_SHARE_NO_INBOUND" }
        assertTrue(
            "统一文案应明确「lanShare 开启但本地入站未启用，无本地监听」：${warn.message}",
            warn.message.contains("lanShare 开启但本地入站未启用，无本地监听"),
        )
        assertEquals("LAN_SHARE_NO_INBOUND 不应重复：${result.warnings}", 1, result.warnings.count { it.code == "LAN_SHARE_NO_INBOUND" })
        assertFalse("无本地监听时不应写 mixed-port：\n${result.content}", result.content.contains("mixed-port:"))
        assertFalse("无本地监听时不应写 allow-lan：\n${result.content}", result.content.contains("allow-lan:"))
    }

    @Test
    fun lanCredentialWithColonIsHandled() {
        val base = EngineFixtures.baseSettings()
        val badUser = base.copy(lanShareEnabled = true, lanUsername = "a:b", lanPassword = "pw")
        val errors = failure(request(settings = badUser)).errors
        assertTrue("用户名含冒号必须报错：$errors", errors.any { it.code == "INVALID_FIELD" && it.path == "settings.lanUsername" })

        val colonPass = success(request(settings = base.copy(lanShareEnabled = true, lanUsername = "tester", lanPassword = "p:ss")))
        assertTrue("密码含冒号应警告并原样保留：${colonPass.warnings}", colonPass.warnings.any { it.code == "LAN_PASSWORD_COLON" })
        assertTrue("authentication 应保留完整 user:pass：\n${colonPass.content}", colonPass.content.contains("tester:p:ss"))
    }

    @Test
    fun logLevelReusesWireMappingIncludingSilentAndTrace() {
        val base = EngineFixtures.baseSettings()
        val warn = success(request(settings = base.copy(logLevel = LogLevel.WARN))).content
        assertTrue("warn 应映射为 warning：\n$warn", warn.contains("log-level: \"warning\""))
        assertEquals("silent", MihomoFormats.logLevelWire("silent"))
        assertEquals("trace", MihomoFormats.logLevelWire("trace"))
    }

    @Test
    fun urlTestGroupWritesLazyAndWarns() {
        val a = node("lazy-a").copy(groupId = "ut")
        val group = ProxyGroup(id = "ut", name = "auto", type = GroupType.URL_TEST, testIntervalSeconds = 60)
        val result = success(EngineFixtures.request(
            profiles = listOf(a), groups = listOf(group), selected = a.id,
            settings = EngineFixtures.baseSettings(),
        ))
        assertTrue("url-test 必须写 lazy: true：\n${result.content}", result.content.contains("lazy: true"))
        assertTrue("url-test lazy 应明示警告：${result.warnings}", result.warnings.any { it.code == "ENGINE_PARTIAL_FEATURE" && it.message.contains("lazy") })
    }

    @Test
    fun dnsPortAndPathAreValidated() {
        val base = EngineFixtures.baseSettings()
        val badPort = base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(port = 70000)))
        assertTrue(
            "DNS 端口越界必须报错",
            failure(request(settings = badPort)).errors.any { it.code == "INVALID_PORT" && it.path == "settings.dns.remote.port" },
        )
        val badPath = base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(path = "/dns query")))
        assertTrue(
            "DoH path 不得包含空白/控制字符/查询串",
            failure(request(settings = badPath)).errors.any { it.code == "INVALID_FIELD" && it.path == "settings.dns.remote.path" },
        )
        // 缺少前导 / 的合法 path 会被规范化为 /dns-query（不报错）。
        val normalized = success(request(settings = base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(path = "dns-query"))))).content
        assertTrue("DoH path 应补前导 /：\n$normalized", normalized.contains("https://1.1.1.1:443/dns-query"))
    }

    @Test
    fun globalGroupExcludesChainIntermediateHops() {
        val base = EngineFixtures.chainScenario()
        val request = base.copy(settings = base.settings.copy(routeMode = RouteMode.GLOBAL))
        val yaml = success(request).content
        val hopTags = ChainTags.hopTags("chain-main", 2)
        val idx = yaml.indexOf("name: \"GLOBAL\"")
        assertTrue("GLOBAL 模式应生成 GLOBAL 组：\n$yaml", idx >= 0)
        val block = yaml.substring(idx, minOf(yaml.length, idx + 300))
        assertTrue("GLOBAL 组应包含链末跳 $hopTags：\n$block", block.contains(hopTags.last()))
        assertFalse("GLOBAL 组不得包含链中间跳 ${hopTags.first()}：\n$block", block.contains(hopTags.first()))
    }

    @Test
    fun bypassLanIsNarrowedToRfc1918AndLinkLocal() {
        val yaml = success(request()).content
        assertTrue(yaml.contains("IP-CIDR,10.0.0.0/8,DIRECT,no-resolve"))
        assertTrue(yaml.contains("IP-CIDR,172.16.0.0/12,DIRECT,no-resolve"))
        assertTrue(yaml.contains("IP-CIDR,192.168.0.0/16,DIRECT,no-resolve"))
        assertTrue(yaml.contains("IP-CIDR,169.254.0.0/16,DIRECT,no-resolve"))
        assertFalse("不得再把 CGNAT 直连：\n$yaml", yaml.contains("100.64.0.0/10,DIRECT"))
        assertFalse("不得再把 127/8 直连：\n$yaml", yaml.contains("127.0.0.0/8,DIRECT"))
    }
}
