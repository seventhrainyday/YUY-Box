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
import kotlinx.serialization.json.Json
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
        platform = ConfigPlatform(androidProcessLookupAvailable = true),
        packageUidMap = mapOf("com.example.app" to 10123),
    )

    private fun hasError(issues: List<ConfigMessage>, code: String, path: String): Boolean =
        issues.any { it.code == "ERROR_$code" && it.path == path }

    private fun editor(req: ConfigRequest, engine: KernelEngine) = EngineCapabilities.rulePreflight(
        engine, req.rules.single(), req.profiles, req.groups, req.settings.copy(selectedProfileId = req.selectedProfileId),
        platform = req.platform, packageUidMap = req.packageUidMap,
    )

    @Test
    fun appSocksVersionsMatchFromEditorToGeneratedOutbound() {
        for (version in listOf("4", "4a", "5")) for (engine in KernelEngine.entries) {
            val socks = profile("exit", Protocols.SOCKS, mapOf(FieldKeys.SOCKS_VERSION to version))
            val appRule = rule("r", RuleType.PACKAGE, "com.example.app", OutboundRefs.profile(socks.id))
            val req = request(listOf(profile("default"), socks), rules = listOf(appRule))
            val issues = editor(req, engine)
            val result = EngineConfigs.generate(req, engine)
            if (engine != KernelEngine.SING_BOX && version != "5") {
                assertTrue("$engine SOCKS$version: $issues", issues.any {
                    it.code == "ERROR_MISSING_OUTBOUND" && it.path == "rules[0].outbound" && "SOCKS5" in it.message
                })
                assertTrue(result is EngineConfigResult.Failure && result.errors.any {
                    it.path == "profiles[1].fields.socksVersion" && "SOCKS5" in it.message
                })
            } else {
                assertTrue("$engine SOCKS$version: $issues", EngineCapabilities.errorsOf(issues).isEmpty())
                assertTrue("$engine SOCKS$version: $result", result is EngineConfigResult.Success)
                if (engine == KernelEngine.SING_BOX) {
                    // The native SOCKS4 guard depends on the exact version reaching the selected exit.
                    result as EngineConfigResult.Success
                    val tag = result.profileTags.getValue(socks.id)
                    val exit = Json.parseToJsonElement(result.content).jsonObject.getValue("outbounds").jsonArray
                        .map { it.jsonObject }.single { it["tag"]?.jsonPrimitive?.content == tag }
                    assertEquals(version, exit.getValue("version").jsonPrimitive.content)
                }
            }
        }
    }

    @Test
    fun singBoxRejectsUdpOverTcpOnlyForSocks4WithoutDomainSupport() {
        for (version in listOf("4", "4a", "4A", "5")) {
            val socks = profile("exit", Protocols.SOCKS, mapOf(FieldKeys.SOCKS_VERSION to version, FieldKeys.UDP_OVER_TCP to "true"))
            val req = request(listOf(socks), rules = listOf(rule("app", RuleType.UID, "10123")))
            val issues = editor(req, KernelEngine.SING_BOX)
            val result = EngineConfigs.generate(req, KernelEngine.SING_BOX)
            if (version == "4") {
                assertTrue(issues.any { it.path == "rules[0].outbound" && "SOCKS4" in it.message && EngineCapabilities.isError(it) })
                assertTrue(result is EngineConfigResult.Failure && result.errors.any { it.path == "profiles[0].fields.udpOverTcp" })
            } else {
                assertTrue("$version $issues", EngineCapabilities.errorsOf(issues).isEmpty())
                assertTrue("$version $result", result is EngineConfigResult.Success)
            }
        }
    }

    @Test
    fun editorChecksReferencedGroupAndDetourOnly() {
        val socks = profile("legacy", Protocols.SOCKS, mapOf(FieldKeys.SOCKS_VERSION to "4"), groupId = "auto")
        val detoured = profile("exit").copy(detourProfileId = socks.id)
        val auto = group("auto", GroupType.URL_TEST)
        val appRule = rule("r", RuleType.UID, "10123", OutboundRefs.group(auto.id))
        val req = request(listOf(profile("default"), socks, detoured), listOf(auto), listOf(appRule))
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            assertTrue(hasError(editor(req, engine), "MISSING_OUTBOUND", "rules[0].outbound"))
            assertTrue(EngineConfigs.generate(req, engine) is EngineConfigResult.Failure)
            val viaDetour = req.copy(rules = listOf(appRule.copy(outbound = OutboundRefs.profile(detoured.id))))
            assertTrue(hasError(editor(viaDetour, engine), "MISSING_OUTBOUND", "rules[0].outbound"))
            assertTrue(EngineConfigs.generate(viaDetour, engine) is EngineConfigResult.Failure)
            val chain = group("chain", GroupType.CHAIN, listOf("default", socks.id))
            val chained = req.copy(
                groups = req.groups + chain,
                rules = listOf(appRule.copy(outbound = OutboundRefs.group(chain.id))),
            )
            assertTrue(hasError(editor(chained, engine), "CHAIN_NOT_READY", "rules[0].outbound"))
            assertTrue(EngineConfigs.generate(chained, engine) is EngineConfigResult.Failure)
            val mixed = req.copy(profiles = req.profiles + profile("compatible", groupId = auto.id))
            assertTrue(EngineCapabilities.errorsOf(editor(mixed, engine)).isEmpty())
            val generated = EngineConfigs.generate(mixed, engine)
            assertTrue("$engine: $generated", generated is EngineConfigResult.Success)
            generated as EngineConfigResult.Success
            assertTrue("compatible" in generated.profileTags && socks.id !in generated.profileTags)
            assertTrue(generated.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[1]" })
            val direct = req.copy(rules = listOf(appRule.copy(outbound = OutboundRefs.DIRECT)))
            assertTrue(EngineCapabilities.errorsOf(editor(direct, engine)).isEmpty())
            assertTrue(EngineConfigs.generate(direct, engine) is EngineConfigResult.Success)
        }
    }

    @Test
    fun proxyPreflightUsesTheCurrentSelectionWithoutCheckingUnrelatedNodes() {
        val legacy = profile("legacy", Protocols.SOCKS, mapOf(FieldKeys.SOCKS_VERSION to "4a"), groupId = "auto")
        val detour = profile("exit").copy(detourProfileId = legacy.id)
        val auto = group("auto", GroupType.URL_TEST)
        val chain = group("via", GroupType.CHAIN, listOf("first", "profile:legacy"))
        val selector = group("select", GroupType.SELECTOR)
        val profiles = listOf(profile("first", groupId = selector.id), legacy, detour)
        val base = request(profiles, listOf(auto, selector), listOf(rule("app", RuleType.PACKAGE, "com.example.app")))
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            for (id in listOf(legacy.id, detour.id, auto.id, chain.id, "deleted")) {
                val req = base.copy(selectedProfileId = id, groups = if (id == chain.id) base.groups + chain else base.groups)
                val issues = editor(req, engine)
                val code = if (id == chain.id) "CHAIN_NOT_READY" else "MISSING_OUTBOUND"
                assertTrue("$engine $id: $issues", hasError(issues, code, "rules[0].outbound"))
                assertTrue(EngineConfigs.generate(req, engine) is EngineConfigResult.Failure)
            }
            // Selecting a group is different from a rule directly referencing an Xray selector.
            for (id in listOf("first", selector.id, null)) {
                val issues = editor(base.copy(selectedProfileId = id), engine)
                assertTrue("$engine $id: $issues", EngineCapabilities.errorsOf(issues).isEmpty())
            }
            val mixed = base.copy(profiles = profiles + profile("v5", groupId = auto.id))
            assertTrue(EngineCapabilities.errorsOf(editor(mixed.copy(selectedProfileId = auto.id), engine)).isEmpty())
            assertTrue(hasError(editor(mixed.copy(selectedProfileId = legacy.id), engine), "MISSING_OUTBOUND", "rules[0].outbound"))
            val direct = base.copy(selectedProfileId = legacy.id, rules = listOf(base.rules.single().copy(outbound = OutboundRefs.DIRECT)))
            assertTrue(EngineCapabilities.errorsOf(editor(direct, engine)).isEmpty())
        }
        assertTrue(EngineCapabilities.errorsOf(editor(base.copy(selectedProfileId = legacy.id), KernelEngine.SING_BOX)).isEmpty())
    }

    @Test
    fun editorFollowsNestedChainsAndOnlyAcceptsSupportedFirstHops() {
        val socks = profile("legacy", Protocols.SOCKS, mapOf(FieldKeys.SOCKS_VERSION to "4"))
        val inner = group("inner", GroupType.CHAIN, listOf("first", "profile:legacy"))
        val outer = group("outer", GroupType.CHAIN, listOf("group:inner", "last"))
        val base = request(listOf(profile("first"), socks, profile("last")), listOf(outer, inner),
            listOf(rule("app", RuleType.UID, "10123", OutboundRefs.group(outer.id))))
        for (nested in listOf("group:inner", "inner")) {
            val req = base.copy(groups = listOf(outer.copy(members = listOf(nested, "last")), inner))
            for (engine in KernelEngine.entries) {
                val issues = editor(req, engine)
                val supported = engine == KernelEngine.SING_BOX
                assertEquals("$engine $nested: $issues", supported, EngineCapabilities.errorsOf(issues).isEmpty())
                assertEquals(supported, EngineConfigs.generate(req, engine) is EngineConfigResult.Success)
            }
        }
        val invalid = listOf(
            listOf(outer, inner.copy(members = listOf("first", "missing"))),
            listOf(outer, inner.copy(members = listOf("outer", "first"))),
            listOf(outer, inner.copy(members = listOf("first"))),
            listOf(outer.copy(members = listOf("last", "group:inner")), inner),
        )
        for (groups in invalid) for (ref in listOf(OutboundRefs.group(outer.id), OutboundRefs.PROXY)) {
            val req = base.copy(groups = groups, selectedProfileId = outer.id, rules = listOf(base.rules.single().copy(outbound = ref)))
            val issues = editor(req, KernelEngine.SING_BOX)
            assertTrue("$groups $ref: $issues", hasError(issues, "CHAIN_NOT_READY", "rules[0].outbound"))
            assertTrue(EngineConfigs.generate(req, KernelEngine.SING_BOX) is EngineConfigResult.Failure)
        }
    }

    @Test
    fun allEnginesAcceptTheSameAppAndUidRulesForEveryCommonOutbound() {
        for (engine in KernelEngine.entries) for ((type, value) in listOf(
            RuleType.PACKAGE to "com.example.app", RuleType.UID to "10123",
        )) for (outbound in listOf(OutboundRefs.profile("b"), OutboundRefs.DIRECT, OutboundRefs.BLOCK, OutboundRefs.PROXY)) {
            val req = request(listOf(profile("a"), profile("b")), rules = listOf(rule("r", type, value, outbound)))
            val generated = EngineConfigs.generate(req, engine)
            assertTrue("$engine $type $outbound: $generated", generated is EngineConfigResult.Success)
            val output = (generated as EngineConfigResult.Success).content
            when (engine) {
                KernelEngine.SING_BOX -> assertTrue(output.contains(if (type == RuleType.PACKAGE) value else "10123"))
                KernelEngine.MIHOMO -> assertTrue(output.contains("UID,10123,"))
                KernelEngine.XRAY -> assertTrue(output.contains("yuy-uid-10123"))
            }
        }
    }

    @Test
    fun directInAnAllowedAppStillUsesTheTun() {
        val base = request(listOf(profile("a")), rules = listOf(rule("r", RuleType.PACKAGE, "com.example.app", OutboundRefs.DIRECT)),
            settings = AppSettings(perAppVpnEnabled = true, perAppVpnMode = com.yuybox.core.model.PerAppVpnMode.ALLOWLIST,
                perAppVpnPackages = listOf("com.example.app")))
        for (engine in KernelEngine.entries) {
            assertTrue(EngineConfigs.generate(base, engine) is EngineConfigResult.Success)
            val excluded = base.copy(platform = base.platform.copy(excludedAppUids = setOf(10123)))
            assertTrue(hasError(EngineCapabilities.validate(excluded, engine), "APP_RULE_OUTSIDE_VPN", "rules[0].value"))
        }
    }

    @Test
    fun appRulesRejectAnAbsentTunAndInvalidUidInsteadOfUsingTheDefault() {
        val base = request(listOf(profile("a")), rules = listOf(rule("r", RuleType.UID, "10123")))
        for (engine in KernelEngine.entries) {
            val noTun = base.copy(settings = base.settings.copy(serviceMode = com.yuybox.core.model.ServiceMode.PROXY_ONLY, localMixedEnabled = true))
            assertTrue(hasError(EngineCapabilities.validate(noTun, engine), "APP_RULE_NEEDS_TUN", "rules[0].type"))
            assertTrue(EngineConfigs.generate(noTun, engine) is EngineConfigResult.Failure)
            for (uid in listOf("0", "-1", "2147483648", "10123,bad")) {
                val invalid = base.copy(rules = listOf(rule("r", RuleType.UID, uid)))
                assertTrue(EngineConfigs.generate(invalid, engine) is EngineConfigResult.Failure)
            }
        }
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
        val req = request(listOf(a, b), groups = listOf(sel, chain), selected = chain.id)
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
    fun missingAppOutboundAlwaysFailsBeforeStarting() {
        for (engine in KernelEngine.entries) for (routeRule in listOf(
            rule("r", RuleType.PACKAGE, "com.example.app", OutboundRefs.profile("gone")),
            rule("r", RuleType.UID, "10123", OutboundRefs.profile("gone")),
        )) {
            val req = request(listOf(profile("a")), rules = listOf(routeRule))
            assertTrue(hasError(EngineCapabilities.validate(req, engine), "MISSING_OUTBOUND", "rules[0].outbound"))
            val generated = EngineConfigs.generate(req, engine)
            assertTrue("$engine: $generated", generated is EngineConfigResult.Failure)
            assertTrue((generated as EngineConfigResult.Failure).errors.any { it.path == "rules[0].outbound" })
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
