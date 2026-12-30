package com.yuybox.core.config

import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class GeneratorSafetyRegressionTest {
    private fun node() = EngineFixtures.profile("node", Protocols.VLESS, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
    private fun request() = EngineFixtures.request(listOf(node()))
    private fun success(request: ConfigRequest, engine: KernelEngine): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, engine)
        assertTrue(result.toString(), result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    @Test
    fun mandatoryTlsProtocolsRejectExplicitDisableInsteadOfIgnoringIt() {
        val mandatory = mapOf(
            KernelEngine.SING_BOX to listOf(Protocols.HYSTERIA, Protocols.HYSTERIA2, Protocols.TUIC, Protocols.ANYTLS),
            KernelEngine.MIHOMO to listOf(Protocols.TROJAN, Protocols.HYSTERIA, Protocols.HYSTERIA2, Protocols.TUIC),
            KernelEngine.XRAY to listOf(Protocols.HYSTERIA2),
        )
        for ((engine, types) in mandatory) for (type in types) {
            val profile = EngineFixtures.profile("node", type, fields = mapOf(
                FieldKeys.UUID to EngineFixtures.FAKE_UUID,
                FieldKeys.PASSWORD to EngineFixtures.FAKE_PASSWORD,
                FieldKeys.SNI to "edge.example.com",
            ))
            val baseline = EngineFixtures.request(listOf(profile))
            success(baseline, engine)
            for (disabled in listOf("false", "0", "no", "off", " OFF ")) {
                val result = EngineConfigs.generate(baseline.copy(profiles = listOf(
                    profile.copy(fields = profile.fields + (FieldKeys.TLS to disabled)),
                )), engine)
                assertTrue("$engine/$type/$disabled: $result", result is EngineConfigResult.Failure)
                assertTrue((result as EngineConfigResult.Failure).errors.any { it.path == "profiles[0].fields.${FieldKeys.TLS}" })
            }
            val none = EngineConfigs.generate(baseline.copy(profiles = listOf(
                profile.copy(fields = profile.fields + (FieldKeys.SECURITY to " NoNe ")),
            )), engine)
            assertTrue("$engine/$type/security=none: $none", none is EngineConfigResult.Failure)
            assertTrue((none as EngineConfigResult.Failure).errors.any { it.path == "profiles[0].fields.${FieldKeys.TLS}" })
        }
    }

    @Test
    fun mihomoOptionalTlsUsesModelBooleanAliases() {
        for (type in listOf(Protocols.VMESS, Protocols.VLESS, Protocols.HTTP, Protocols.SOCKS)) {
            val profile = EngineFixtures.profile("node", type, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
            for (enabled in listOf("true", "1", "yes", "on", " ON ")) {
                val generated = success(EngineFixtures.request(listOf(
                    profile.copy(fields = profile.fields + (FieldKeys.TLS to enabled)),
                )), KernelEngine.MIHOMO)
                assertTrue("$type/$enabled", generated.content.contains("tls: true"))
            }
            for (disabled in listOf("false", "0", "no", "off", " OFF ")) {
                val generated = success(EngineFixtures.request(listOf(
                    profile.copy(fields = profile.fields + mapOf(FieldKeys.TLS to disabled, FieldKeys.SECURITY to "tls")),
                )), KernelEngine.MIHOMO)
                assertFalse("$type/$disabled", generated.content.contains("tls: true"))
            }
        }
    }

    @Test
    fun paddedRealityAliasCannotBypassRequiredKeyValidation() {
        val profile = node().copy(fields = node().fields + mapOf(
            FieldKeys.SECURITY to " ReAlItY ",
            FieldKeys.SNI to "example.com",
        ))
        for (engine in KernelEngine.entries) {
            val result = EngineConfigs.generate(EngineFixtures.request(listOf(profile)), engine)
            assertTrue("$engine must reject Reality without a key: $result", result is EngineConfigResult.Failure)
            assertTrue((result as EngineConfigResult.Failure).errors.any { it.path.endsWith("fields.${FieldKeys.PUBLIC_KEY}") })
        }
    }

    @Test
    fun mihomoRejectsCommaRegexInsteadOfWritingBrokenCsv() {
        val base = request()
        val req = base.copy(rules = listOf(EngineFixtures.rule("regex", RuleType.DOMAIN_REGEX, "a{1,3}.*", OutboundRefs.DIRECT)))
        val result = EngineConfigs.generate(req, KernelEngine.MIHOMO)
        assertTrue(result is EngineConfigResult.Failure)
        assertTrue((result as EngineConfigResult.Failure).errors.any { it.path == "rules[0].value" && it.message.contains("逗号") })
        success(req, KernelEngine.SING_BOX)
        success(req, KernelEngine.XRAY)
    }

    @Test
    fun selectedMemberGroupOverrideIsExplicitOnEveryEngine() {
        val base = request()
        val group = ProxyGroup("select", "selector", GroupType.SELECTOR)
        val req = base.copy(profiles = listOf(node().copy(groupId = group.id)), groups = listOf(group))
        for (engine in KernelEngine.values()) {
            assertTrue(success(req, engine).warnings.any { it.code == "SELECTED_MEMBER_USES_GROUP" })
        }
    }

    @Test
    fun unsupportedDirectDnsProxyDetourAndSafetyPriorityAreVisible() {
        val base = request()
        val req = base.copy(settings = base.settings.copy(dns = base.settings.dns.copy(direct = base.settings.dns.direct.copy(detour = DnsDetour.PROXY))))
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            val warnings = success(req, engine).warnings
            assertTrue(warnings.any { it.code == "DNS_DIRECT_DETOUR_UNSUPPORTED" })
            assertTrue(warnings.any { it.code == "BUILTIN_SAFETY_RULE_PRIORITY" })
        }
    }

    @Test
    fun singBoxResolvesOnlyAfterPriorDomainAndPackageRulesAndCnGeosite() {
        val base = request()
        val req = base.copy(
            rules = listOf(
                EngineFixtures.rule("domain", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.PROXY),
                EngineFixtures.rule("package", RuleType.PACKAGE, "com.example.app", OutboundRefs.PROXY, sortOrder = 1),
            ),
            settings = base.settings.copy(bypassCn = true, dns = base.settings.dns.copy(fakeIp = true)),
            availableRuleSets = setOf("geosite-cn", "geoip-cn"),
        )
        val root = Json.parseToJsonElement(success(req, KernelEngine.SING_BOX).content).jsonObject
        val rules = root.getValue("route").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val resolve = rules.indexOfFirst { it["action"]?.jsonPrimitive?.content == "resolve" }
        val domain = rules.indexOfFirst { it["domain_suffix"]?.jsonArray?.any { value -> value.jsonPrimitive.content == "example.com" } == true }
        val app = rules.indexOfFirst { it["package_name"] != null }
        val cnDomain = rules.indexOfFirst { it["rule_set"]?.jsonArray?.any { value -> value.jsonPrimitive.content == "geosite-cn" } == true }
        val cnIp = rules.indexOfFirst { it["rule_set"]?.jsonArray?.any { value -> value.jsonPrimitive.content == "geoip-cn" } == true }
        assertTrue(domain >= 0 && app > domain && cnDomain > app && resolve > cnDomain && cnIp > resolve)
        assertEquals(1, rules.count { it["action"]?.jsonPrimitive?.content == "resolve" })
    }

    @Test
    fun xrayNodeDomainsUseExplicitDirectDnsAndCannotFallbackToSystem() {
        val base = request()
        val root = Json.parseToJsonElement(success(base, KernelEngine.XRAY).content).jsonObject
        val outbound = root.getValue("outbounds").jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_node" }
        assertEquals("ForceIP", outbound.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject["domainStrategy"]?.jsonPrimitive?.content)
        val directDns = root.getValue("dns").jsonObject.getValue("servers").jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "dns-direct" }
        assertTrue(directDns.getValue("domains").jsonArray.any { it.jsonPrimitive.content == "full:example.com" })
        val invalid = base.copy(settings = base.settings.copy(dns = base.settings.dns.copy(remote = base.settings.dns.remote.copy(host = "dns.example.com"))))
        val result = EngineConfigs.generate(invalid, KernelEngine.XRAY)
        assertTrue(result is EngineConfigResult.Failure)
        assertTrue((result as EngineConfigResult.Failure).errors.any { it.code == "DNS_BOOTSTRAP_INVALID" })
    }

    @Test
    fun globalPrivateDnsNeverFallsIntoSingBoxProxyFinal() {
        val base = request()
        val req = base.copy(settings = base.settings.copy(routeMode = com.yuybox.core.model.RouteMode.GLOBAL))
        val root = Json.parseToJsonElement(success(req, KernelEngine.SING_BOX).content).jsonObject
        val rules = root.getValue("route").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        val privateDns = rules.first { it["port"]?.jsonArray?.any { port -> port.jsonPrimitive.content == "53" } == true }
        assertEquals("direct", privateDns["outbound"]?.jsonPrimitive?.content)
        assertFalse(privateDns.getValue("ip_cidr").jsonArray.any { it.jsonPrimitive.content == "fc00::/7" })
    }
}
