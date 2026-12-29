package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B 线：不支持规则降级 / 规则校验口径统一 / 规则值规范化与加密兼容。
 * 全部夹具只用 example.com 与假凭据。
 */
class RuleValidationPreflightTest {
    private fun profile(
        id: String,
        type: String = Protocols.SHADOWSOCKS,
        fields: Map<String, String> = mapOf(
            FieldKeys.METHOD to "aes-256-gcm",
            FieldKeys.PASSWORD to "test-password",
        ),
        groupId: String? = null,
    ) = ProxyProfile(
        id = id,
        type = type,
        name = "node-$id",
        server = "example.com",
        port = 443,
        fields = fields,
        groupId = groupId,
        source = ProfileSource.MANUAL,
    )

    private fun group(id: String, type: GroupType, members: List<String> = emptyList()) =
        ProxyGroup(id = id, name = id, type = type, members = members)

    private fun rule(
        id: String,
        type: RuleType,
        value: String,
        outbound: String = OutboundRefs.PROXY,
        invert: Boolean = false,
    ) = RouteRule(id = id, type = type, value = value, outbound = outbound, invert = invert)

    private fun request(
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup> = emptyList(),
        rules: List<RouteRule> = emptyList(),
        selected: String? = profiles.firstOrNull()?.id,
        settings: AppSettings = AppSettings(),
        availableRuleSets: Set<String> = emptySet(),
        geoDataAvailable: Boolean = true,
    ) = ConfigRequest(
        profiles = profiles,
        groups = groups,
        rules = rules,
        selectedProfileId = selected,
        settings = settings,
        availableRuleSets = availableRuleSets,
        geoDataAvailable = geoDataAvailable,
    )

    private fun hasError(issues: List<ConfigMessage>, code: String, path: String): Boolean =
        issues.any { it.code == "ERROR_$code" && it.path == path }

    // ------------------------------------------------------------------ Xray 应用规则翻译 / 三选一降级
    @Test
    fun xrayPackageRuleDirectIsTranslatedToVpnDisallowWithWarning() {
        val pkgRule = rule("r", RuleType.PACKAGE, "com.example.app", OutboundRefs.DIRECT)
        val req = request(listOf(profile("a")), rules = listOf(pkgRule), selected = "a")
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue("direct 出站的 PACKAGE 不应报错：$xr", EngineCapabilities.errorsOf(xr).isEmpty())
        assertTrue(xr.any { it.code == "XRAY_APP_RULE_TO_VPN" && it.path == "rules[0].type" && it.message.contains("不保留规则顺序") })
        // 翻译结果：包名进入 VpnService disallowed 名单
        val translated = XrayAppRuleTranslation.translate(listOf(pkgRule))
        assertEquals(listOf("com.example.app"), translated.disallowedPackages)
        assertTrue(translated.unresolvedUids.isEmpty())
        // 生成器不再把该规则写进 Xray 配置（不报 UNSUPPORTED_RULE）
        val generated = EngineConfigs.generate(req, KernelEngine.XRAY)
        assertTrue("Xray DIRECT 应用规则生成不应失败：$generated", generated is EngineConfigResult.Success)
        assertFalse((generated as EngineConfigResult.Success).content.contains("com.example.app"))
    }

    @Test
    fun xrayPackageRuleProxyOutboundIsBlockedWithExplanation() {
        val proxyRule = rule("r", RuleType.PACKAGE, "com.example.app", OutboundRefs.PROXY)
        val req = request(listOf(profile("a")), rules = listOf(proxyRule), selected = "a")
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue(hasError(xr, "UNSUPPORTED_RULE", "rules[0].type"))
        val msg = EngineCapabilities.errorsOf(xr).first { it.path == "rules[0].type" }.message
        assertTrue("应说明 Xray 无法按应用指定出站：$msg", msg.contains("无法按应用指定出站"))
    }

    @Test
    fun xrayUidRuleDirectUsesUidResolverAndWarnsWhenUnresolved() {
        val uidRule = rule("r", RuleType.UID, "10123", OutboundRefs.DIRECT)
        val req = request(listOf(profile("a")), rules = listOf(uidRule), selected = "a")
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.XRAY)).isEmpty())
        val resolved = XrayAppRuleTranslation.translate(listOf(uidRule)) { listOf("com.example.a", "com.example.b") }
        assertEquals(listOf("com.example.a", "com.example.b"), resolved.disallowedPackages)
        val unresolved = XrayAppRuleTranslation.translate(listOf(uidRule))
        assertEquals(listOf(10123L), unresolved.unresolvedUids)
    }

    @Test
    fun xrayDirectAppRuleConflictsWithAllowlistPerApp() {
        val settings = AppSettings().copy(
            perAppVpnEnabled = true,
            perAppVpnMode = com.yuybox.core.model.PerAppVpnMode.ALLOWLIST,
            perAppVpnPackages = listOf("com.example.allow"),
        )
        val req = request(
            listOf(profile("a")),
            rules = listOf(rule("r", RuleType.PACKAGE, "com.example.app", OutboundRefs.DIRECT)),
            selected = "a",
            settings = settings,
        )
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.XRAY), "UNSUPPORTED_RULE", "rules[0].type"))
    }

    // ------------------------------------------------------------------ 校验器补全
    @Test
    fun dnsOutboundIsBlockedByMatrixOnMihomoAndXray() {
        val dnsRule = rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.DNS)
        val req = request(listOf(profile("a")), rules = listOf(dnsRule), selected = "a")
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.MIHOMO), "UNSUPPORTED_RULE", "rules[0].outbound"))
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.XRAY), "UNSUPPORTED_RULE", "rules[0].outbound"))
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).isEmpty())
        assertEquals(CapabilityStatus.UNSUPPORTED, EngineCapabilities.ruleOutboundDns(KernelEngine.MIHOMO).status)
        assertEquals(CapabilityStatus.UNSUPPORTED, EngineCapabilities.ruleOutboundDns(KernelEngine.XRAY).status)
        assertEquals(CapabilityStatus.SUPPORTED, EngineCapabilities.ruleOutboundDns(KernelEngine.SING_BOX).status)
    }

    @Test
    fun perTypeFormatValidationRejectsBadValues() {
        val base = listOf(profile("a"))
        fun errorsFor(type: RuleType, value: String, engine: KernelEngine = KernelEngine.SING_BOX): List<ConfigMessage> =
            EngineCapabilities.validate(
                request(base, rules = listOf(rule("r", type, value, OutboundRefs.DIRECT)), selected = "a"),
                engine,
            )
        assertTrue(hasError(errorsFor(RuleType.DOMAIN, "bad_domain!"), "INVALID_RULE", "rules[0].value"))
        assertTrue(hasError(errorsFor(RuleType.DOMAIN_SUFFIX, "-bad.example.com"), "INVALID_RULE", "rules[0].value"))
        assertTrue(EngineCapabilities.errorsOf(errorsFor(RuleType.DOMAIN_SUFFIX, "example.com")).isEmpty())
        assertTrue(hasError(errorsFor(RuleType.PACKAGE, "not a package"), "INVALID_RULE", "rules[0].value"))
        assertTrue(EngineCapabilities.errorsOf(errorsFor(RuleType.PACKAGE, "com.example.app")).isEmpty())
        assertTrue(hasError(errorsFor(RuleType.INBOUND, "eth0"), "INVALID_RULE", "rules[0].value"))
        assertTrue(EngineCapabilities.errorsOf(errorsFor(RuleType.INBOUND, "tun-in")).isEmpty())
        assertTrue(EngineCapabilities.errorsOf(errorsFor(RuleType.INBOUND, "mixed-in")).isEmpty())
        // PORT 统一 1..65535
        assertTrue(hasError(errorsFor(RuleType.PORT, "0"), "INVALID_RULE", "rules[0].value"))
        assertTrue(hasError(errorsFor(RuleType.PORT, "65536"), "INVALID_RULE", "rules[0].value"))
        assertTrue(EngineCapabilities.errorsOf(errorsFor(RuleType.PORT, "1-65535")).isEmpty())
    }

    @Test
    fun domainRegexWithCommaIsNotSplitAndRe2SubsetIsEnforced() {
        val commaRegex = rule("r", RuleType.DOMAIN_REGEX, "a{1,3}\\.example\\.com", OutboundRefs.DIRECT)
        val req = request(listOf(profile("a")), rules = listOf(commaRegex), selected = "a")
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).isEmpty())
        assertEquals(listOf("a{1,3}\\.example\\.com"), RuleValues.split(RuleType.DOMAIN_REGEX, commaRegex.value))

        val lookahead = rule("r", RuleType.DOMAIN_REGEX, "(?=example)example", OutboundRefs.DIRECT)
        val lookReq = request(listOf(profile("a")), rules = listOf(lookahead), selected = "a")
        assertTrue(hasError(EngineCapabilities.validate(lookReq, KernelEngine.SING_BOX), "INVALID_RULE", "rules[0].value"))
        val backRef = rule("r", RuleType.DOMAIN_REGEX, "(a)\\1", OutboundRefs.DIRECT)
        val backReq = request(listOf(profile("a")), rules = listOf(backRef), selected = "a")
        assertTrue(hasError(EngineCapabilities.validate(backReq, KernelEngine.SING_BOX), "INVALID_RULE", "rules[0].value"))
    }

    @Test
    fun geoDataMissingIsPreflightedForMihomoAndXray() {
        val geoSite = rule("r", RuleType.GEOSITE, "gfw", OutboundRefs.DIRECT)
        val req = request(listOf(profile("a")), rules = listOf(geoSite), selected = "a", geoDataAvailable = false)
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.MIHOMO), "GEODATA_MISSING", "rules[0].value"))
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.XRAY), "GEODATA_MISSING", "rules[0].value"))
        // sing-box 仍按 .srs 缓存缺失报 RULESET_MISSING
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.SING_BOX), "RULESET_MISSING", "rules[0].value"))
        // geodata 存在时不再报错
        val okReq = request(listOf(profile("a")), rules = listOf(geoSite), selected = "a", geoDataAvailable = true)
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(okReq, KernelEngine.XRAY)).isEmpty())
    }

    @Test
    fun nonRuleModeDowngradesRulePreflightErrorsToWarnings() {
        val settings = AppSettings().copy(routeMode = RouteMode.DIRECT)
        val bad = rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.profile("missing"))
        val req = request(listOf(profile("a")), rules = listOf(bad), selected = null, settings = settings)
        for (engine in KernelEngine.values()) {
            val issues = EngineCapabilities.validate(req, engine)
            assertTrue("$engine 非规则模式不应被规则阻断：$issues", EngineCapabilities.errorsOf(issues).isEmpty())
            assertTrue(issues.any { it.code == "RULE_DEGRADED_INACTIVE" && it.path == "rules[0].outbound" })
        }
    }

    // ------------------------------------------------------------------ 编辑器单规则预检
    @Test
    fun rulePreflightMatchesConnectionTimeValidation() {
        val profile = profile("a")
        val protocolRule = rule("r", RuleType.PROTOCOL, "tls", OutboundRefs.BLOCK)
        val full = EngineCapabilities.validate(
            request(listOf(profile), rules = listOf(protocolRule), selected = "a"),
            KernelEngine.MIHOMO,
        )
        val preflight = EngineCapabilities.rulePreflight(
            engine = KernelEngine.MIHOMO,
            rule = protocolRule,
            profiles = listOf(profile),
            groups = emptyList(),
            settings = AppSettings(),
        )
        assertTrue(hasError(full, "UNSUPPORTED_RULE", "rules[0].type"))
        assertTrue(hasError(preflight, "UNSUPPORTED_RULE", "rules[0].type"))
    }

    // ------------------------------------------------------------------ 口径统一
    @Test
    fun chainMemberGroupPrefixIsResolvedByValidator() {
        val a = profile("a", groupId = "sel")
        val b = profile("b")
        val sel = group("sel", GroupType.SELECTOR)
        val chain = group("chain", GroupType.CHAIN, listOf("group:sel", "b"))
        val req = request(listOf(a, b), groups = listOf(sel, chain), selected = "a")
        val sb = EngineCapabilities.validate(req, KernelEngine.SING_BOX)
        assertTrue("group: 前缀成员应能解析，不应报 CHAIN_NOT_READY：$sb", sb.none { it.code.endsWith("CHAIN_NOT_READY") })
        assertTrue(EngineCapabilities.errorsOf(sb).isEmpty())
        // Xray 链跳不允许引用分组（既有口径）
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.XRAY), "UNSUPPORTED_CHAIN", "groups[1].members[0]"))
    }

    @Test
    fun selectingSelectorGroupDirectlyIsSupportedConsistentlyForAllEngines() {
        val a = profile("a", groupId = "sel")
        val sel = group("sel", GroupType.SELECTOR)
        for (engine in KernelEngine.values()) {
            val issues = EngineCapabilities.validate(request(listOf(a), groups = listOf(sel), selected = "sel"), engine)
            // 口径统一：三内核都支持直接选中 selector / urltest 组作为最终出站。
            assertFalse("$engine 直接选中 selector 组不应报 NO_ACTIVE_PROFILE：$issues", hasError(issues, "NO_ACTIVE_PROFILE", "selectedProfileId"))
            assertTrue("$engine 直接选中 selector 组不应有 error：$issues", EngineCapabilities.errorsOf(issues).isEmpty())
        }
        // 具体节点仍可正常选中
        for (engine in KernelEngine.values()) {
            assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(request(listOf(a), groups = listOf(sel), selected = "a"), engine)).isEmpty())
        }
    }

    @Test
    fun mihomoProtocolRuleIsRejectedByValidatorAndGenerator() {
        val req = request(listOf(profile("a")), rules = listOf(rule("r", RuleType.PROTOCOL, "tls", OutboundRefs.BLOCK)), selected = "a")
        val mh = EngineCapabilities.validate(req, KernelEngine.MIHOMO)
        assertTrue(hasError(mh, "UNSUPPORTED_RULE", "rules[0].type"))
        val generated = EngineConfigs.generate(req, KernelEngine.MIHOMO)
        assertTrue(generated is EngineConfigResult.Failure)
        val errors = (generated as EngineConfigResult.Failure).errors
        val codes = errors.map { it.code }
        assertTrue("Mihomo PROTOCOL 必须以 ERROR_UNSUPPORTED_RULE 失败：$codes", "ERROR_UNSUPPORTED_RULE" in codes)
        // 生成器与校验器错误码统一 ERROR_ 前缀（否则 RuleDegradePolicy 无法弹出三选一）。
        assertTrue("Mihomo PROTOCOL 规则级错误必须全是 ERROR_ 前缀：$errors", errors.all { it.code.startsWith("ERROR_") })
        assertTrue("Mihomo PROTOCOL 错误必须定位到 rules[0]：$errors", errors.all { it.path.startsWith("rules[0]") })
        assertTrue(EngineCapabilities.CODE_UNSUPPORTED_RULE in codes)
    }

    @Test
    fun xrayPackageAndUidProxyRulesUseUnifiedErrorPrefixFromValidatorAndGenerator() {
        for (routeRule in listOf(
            rule("r", RuleType.PACKAGE, "com.example.app", OutboundRefs.PROXY),
            rule("r", RuleType.UID, "10123", OutboundRefs.PROXY),
        )) {
            val req = request(listOf(profile("a")), rules = listOf(routeRule), selected = "a")
            val issues = EngineCapabilities.validate(req, KernelEngine.XRAY)
            assertTrue(hasError(issues, "UNSUPPORTED_RULE", "rules[0].type"))
            val generated = EngineConfigs.generate(req, KernelEngine.XRAY)
            assertTrue("Xray ${routeRule.type} 代理出站必须失败：$generated", generated is EngineConfigResult.Failure)
            val errors = (generated as EngineConfigResult.Failure).errors
            assertTrue("Xray ${routeRule.type} 错误必须全是 ERROR_ 前缀：$errors", errors.all { it.code.startsWith("ERROR_") })
            assertTrue(
                "Xray ${routeRule.type} 必须统一为 ERROR_UNSUPPORTED_RULE：${errors.map { it.code }}",
                errors.all { it.code == EngineCapabilities.CODE_UNSUPPORTED_RULE },
            )
            assertTrue(errors.all { it.path.startsWith("rules[0]") })
        }
    }

    @Test
    fun xrayInvertRuleUsesUnifiedErrorPrefixFromValidatorAndGenerator() {
        val inverted = rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.DIRECT, invert = true)
        val req = request(listOf(profile("a")), rules = listOf(inverted), selected = "a")
        val issues = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue(hasError(issues, "UNSUPPORTED_RULE", "rules[0].invert"))
        val generated = EngineConfigs.generate(req, KernelEngine.XRAY)
        assertTrue("Xray invert 必须失败：$generated", generated is EngineConfigResult.Failure)
        val errors = (generated as EngineConfigResult.Failure).errors
        assertTrue("Xray invert 错误必须全是 ERROR_ 前缀：$errors", errors.all { it.code.startsWith("ERROR_") })
        assertTrue(
            "Xray invert 必须统一为 ERROR_UNSUPPORTED_RULE：${errors.map { it.code }}",
            errors.all { it.code == EngineCapabilities.CODE_UNSUPPORTED_RULE },
        )
        assertTrue(errors.any { it.path == "rules[0].invert" })
    }

    @Test
    fun profileCapabilityAndValidatorShareSamePredicate() {
        val xhttp = profile(
            "x", Protocols.VLESS,
            mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555", FieldKeys.NETWORK to "xhttp", FieldKeys.TLS to "true"),
        )
        assertTrue(EngineCapabilities.profile(KernelEngine.SING_BOX, xhttp).status == CapabilityStatus.UNSUPPORTED)
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(request(listOf(xhttp), selected = "x"), KernelEngine.SING_BOX)).isNotEmpty())

        val pinned = profile(
            "p", Protocols.VLESS,
            mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555", FieldKeys.TLS to "true", FieldKeys.CERT_PIN_SHA256 to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
        )
        assertTrue(EngineCapabilities.profile(KernelEngine.MIHOMO, pinned).status == CapabilityStatus.UNSUPPORTED)
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(request(listOf(pinned), selected = "p"), KernelEngine.MIHOMO)).isNotEmpty())

        val ok = profile("ok")
        assertTrue(EngineCapabilities.profile(KernelEngine.SING_BOX, ok).status == CapabilityStatus.SUPPORTED)
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(request(listOf(ok), selected = "ok"), KernelEngine.SING_BOX)).isEmpty())
    }

    // ------------------------------------------------------------------ 规则值规范化 / 线格式
    @Test
    fun ruleValueNormalizationAndWireFormatAreStable() {
        assertEquals("example.com", RuleValues.normalize(RuleType.DOMAIN, " Example.COM. , example.com "))
        assertEquals("example.com", RuleValues.normalize(RuleType.DOMAIN_SUFFIX, ".example.com."))
        assertEquals("a{1,3}\\.example\\.com", RuleValues.normalize(RuleType.DOMAIN_REGEX, " a{1,3}\\.example\\.com \n a{1,3}\\.example\\.com "))
        assertEquals("80, 443", RuleValues.normalize(RuleType.PORT, "80,443,80"))

        assertNull(RuleValues.regexError("a{1,3}"))
        assertNotNull(RuleValues.regexError("(?=a)"))
        assertNotNull(RuleValues.regexError("a++"))
        assertNotNull(RuleValues.portError("0"))
        assertNull(RuleValues.portError("1-65535"))
        assertTrue(RuleValues.isValidDomain("example.com"))
        assertTrue(RuleValues.isValidDomain("*.example.com"))
        assertFalse(RuleValues.isValidDomain("bad_domain.com"))

        val rule = RouteRule(
            id = "r",
            type = RuleType.DOMAIN_SUFFIX,
            value = "example.com",
            name = "my-rule",
            outbound = OutboundRefs.DIRECT,
        )
        val json = com.yuybox.core.model.AppJson.encodeToString(RouteRule.serializer(), rule)
        assertTrue("RuleType 线格式必须固定为枚举名：$json", json.contains("\"type\":\"DOMAIN_SUFFIX\""))
        assertTrue(json.contains("\"name\":\"my-rule\""))
    }
}
