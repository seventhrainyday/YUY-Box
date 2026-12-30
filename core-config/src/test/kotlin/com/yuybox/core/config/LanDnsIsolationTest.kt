package com.yuybox.core.config

import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RouteMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** 仅验证生产配置生成，不将配置结构断言称为真机 DNS/抓包验收。 */
class LanDnsIsolationTest {
    private fun request(mode: RouteMode, fakeIp: Boolean, resolvers: List<String>): ConfigRequest {
        val node = EngineFixtures.profile("node", Protocols.VLESS, server = "203.0.113.10", fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
        val base = EngineFixtures.request(listOf(node))
        return base.copy(
            platform = base.platform.copy(lanDnsServers = resolvers),
            settings = base.settings.copy(routeMode = mode, dns = base.settings.dns.copy(fakeIp = fakeIp)),
        )
    }

    private fun success(request: ConfigRequest, engine: KernelEngine): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, engine)
        assertTrue(result.toString(), result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    @Test
    fun lanResolversMustBePrivateLiteralAndOutsideFakeIpPools() {
        val platform = ConfigPlatform(lanDnsServers = listOf(
            "192.168.1.1", "10.0.0.53", "172.20.0.53", "fd12::53", "192.168.1.1",
            "223.5.5.5", "1.1.1.1", "127.0.0.1", "fc00::53", "198.18.0.1", "2001:2::53",
            "router.lan", "192.168.1.1/24", "192.168.1.1#PROXY", "fe80::53%wlan0",
        ))
        assertEquals(listOf("192.168.1.1", "10.0.0.53", "172.20.0.53", "fd12::53"), DnsServerRules.lanServers(platform, true))
        assertEquals(listOf("192.168.1.1", "10.0.0.53", "172.20.0.53"), DnsServerRules.lanServers(platform, false))
    }

    @Test
    fun allModesAndFakeIpStatesUseOnlyUnderlyingPrivateDnsForLan() {
        for (mode in RouteMode.values()) for (fakeIp in listOf(false, true)) for (engine in KernelEngine.values()) {
            val generated = success(request(mode, fakeIp, listOf("192.168.1.53")), engine)
            assertFalse(generated.warnings.any { it.code == "DNS_LAN_UNAVAILABLE" })
            if (engine == KernelEngine.MIHOMO) {
                val policy = generated.content.substringAfter("nameserver-policy:")
                for (suffix in DnsServerRules.LAN_DOMAIN_SUFFIXES) {
                    assertTrue(policy.contains("+.$suffix"))
                }
                assertTrue(policy.contains("udp://192.168.1.53:53#DIRECT"))
                assertFalse(policy.contains("223.5.5.5"))
                continue
            }
            val root = Json.parseToJsonElement(generated.content).jsonObject
            val dns = root.getValue("dns").jsonObject
            val lan = dns.getValue("servers").jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "dns-lan" }
            if (engine == KernelEngine.SING_BOX) {
                assertEquals("192.168.1.53", lan["server"]?.jsonPrimitive?.content)
                assertEquals("direct", lan["detour"]?.jsonPrimitive?.content)
                val rule = dns.getValue("rules").jsonArray.first().jsonObject
                assertEquals("dns-lan", rule["server"]?.jsonPrimitive?.content)
                val directLan = root.getValue("outbounds").jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "direct-lan" }
                assertEquals("dns-lan", directLan["domain_resolver"]?.jsonPrimitive?.content)
            } else {
                assertEquals("192.168.1.53", lan["address"]?.jsonPrimitive?.content)
                assertEquals("true", lan["finalQuery"]?.jsonPrimitive?.content)
                assertEquals("true", lan["skipFallback"]?.jsonPrimitive?.content)
                assertEquals("true", dns["disableFallbackIfMatch"]?.jsonPrimitive?.content)
                assertEquals("false", dns["disableFallback"]?.jsonPrimitive?.content)
                val directLan = root.getValue("outbounds").jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "direct-lan" }
                assertEquals("ForceIPv4v6", directLan.getValue("streamSettings").jsonObject
                    .getValue("sockopt").jsonObject.getValue("domainStrategy").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun xrayUnmatchedQueriesHaveExactlyOneRealResolverAndKeepTheCacheSetting() {
        for (mode in RouteMode.entries) for (target in listOf(DnsTarget.REMOTE, DnsTarget.DIRECT)) {
            for (fakeIp in listOf(false, true)) for (cache in listOf(false, true)) {
                val base = request(mode, fakeIp, emptyList())
                val request = base.copy(settings = base.settings.copy(
                    dns = base.settings.dns.copy(finalTarget = target, cache = cache),
                ))
                val root = Json.parseToJsonElement(success(request, KernelEngine.XRAY).content).jsonObject
                val dns = root.getValue("dns").jsonObject
                assertEquals("false", dns.getValue("disableFallback").jsonPrimitive.content)
                assertEquals("true", dns.getValue("disableFallbackIfMatch").jsonPrimitive.content)
                assertEquals(!cache, dns["disableCache"]?.jsonPrimitive?.content == "true")
                val candidates = dns.getValue("servers").jsonArray.map { it.jsonObject }
                    .filterNot { it["skipFallback"]?.jsonPrimitive?.content == "true" }
                val expected = buildList {
                    if (fakeIp) add("dns-fakeip")
                    add(if (mode == RouteMode.DIRECT || target == DnsTarget.DIRECT) "dns-direct" else "dns-remote")
                }
                assertEquals(expected, candidates.map { it.getValue("tag").jsonPrimitive.content })
                assertEquals("true", candidates.last().getValue("finalQuery").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun unavailablePrivateDnsRefusesLanWithoutSendingToPublicUpstream() {
        for (engine in KernelEngine.values()) {
            val generated = success(request(RouteMode.GLOBAL, false, listOf("1.1.1.1", "fc00::53")), engine)
            assertTrue(generated.warnings.any { it.code == "DNS_LAN_UNAVAILABLE" })
            if (engine == KernelEngine.MIHOMO) {
                assertTrue(generated.content.contains("rcode://refused"))
                assertTrue(generated.content.contains("DOMAIN-SUFFIX,lan,REJECT"))
            } else {
                val root = Json.parseToJsonElement(generated.content).jsonObject
                val rulesKey = if (engine == KernelEngine.SING_BOX) "route" else "routing"
                val rules = root.getValue(rulesKey).jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
                if (engine == KernelEngine.SING_BOX) {
                    val rule = root.getValue("dns").jsonObject.getValue("rules").jsonArray.first().jsonObject
                    assertEquals("reject", rule["action"]?.jsonPrimitive?.content)
                    assertTrue(rules.any { it["domain_suffix"] != null && it["action"]?.jsonPrimitive?.content == "reject" })
                } else {
                    val tagRoute = rules.first { it["inboundTag"]?.jsonArray?.any { tag -> tag.jsonPrimitive.content == "dns-lan" } == true }
                    assertEquals("block", tagRoute["outboundTag"]?.jsonPrimitive?.content)
                    val lan = root.getValue("dns").jsonObject.getValue("servers").jsonArray.first().jsonObject
                    assertEquals("dns-lan", lan["tag"]?.jsonPrimitive?.content)
                    assertEquals("true", lan["finalQuery"]?.jsonPrimitive?.content)
                }
            }
        }
    }

    @Test
    fun explicitUserRemoteLanDomainCannotEscapeLanPolicy() {
        for (engine in KernelEngine.values()) {
            val base = request(RouteMode.RULE, false, listOf("192.168.1.53"))
            val req = base.copy(settings = base.settings.copy(dns = base.settings.dns.copy(
                rules = listOf(DnsRule("lan-user", DnsRuleType.DOMAIN, "router.home.arpa", DnsTarget.REMOTE)),
            )))
            val generated = success(req, engine)
            if (engine == KernelEngine.MIHOMO) {
                val block = generated.content.substringAfter("\"router.home.arpa\":").substringBefore("\n    \"")
                assertTrue(block.contains("192.168.1.53"))
                assertFalse(block.contains("1.1.1.1"))
            } else if (engine == KernelEngine.XRAY) {
                val dns = Json.parseToJsonElement(generated.content).jsonObject.getValue("dns").jsonObject
                val remote = dns.getValue("servers").jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "dns-remote" }
                assertFalse(remote["domains"]?.jsonArray?.any { it.jsonPrimitive.content.contains("router.home.arpa") } == true)
            } else {
                val dns = Json.parseToJsonElement(generated.content).jsonObject.getValue("dns").jsonObject
                assertEquals("dns-lan", dns.getValue("rules").jsonArray.first().jsonObject["server"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test
    fun lanProxyBootstrapCannotBypassPrivateResolverPolicy() {
        for (engine in KernelEngine.entries) {
            val base = request(RouteMode.RULE, false, listOf("192.168.1.53"))
            val req = base.copy(profiles = base.profiles.map { it.copy(server = "proxy.home.arpa") })
            val generated = success(req, engine)
            when (engine) {
                KernelEngine.SING_BOX -> {
                    val outbounds = Json.parseToJsonElement(generated.content).jsonObject.getValue("outbounds").jsonArray
                    val node = outbounds.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_node" }
                    assertEquals("dns-lan", node["domain_resolver"]?.jsonPrimitive?.content)
                }
                KernelEngine.MIHOMO -> {
                    val bootstrap = generated.content.substringAfter("proxy-server-nameserver:")
                        .lineSequence().drop(1).takeWhile { it.startsWith("    ") }.joinToString("\n")
                    assertTrue(bootstrap.contains("udp://192.168.1.53:53#DIRECT"))
                    assertFalse(bootstrap.contains("223.5.5.5"))
                    assertTrue(generated.warnings.any { it.code == "DNS_LAN_BOOTSTRAP_FORCED_PRIVATE" })
                }
                KernelEngine.XRAY -> {
                    val dns = Json.parseToJsonElement(generated.content).jsonObject.getValue("dns").jsonObject
                    val servers = dns.getValue("servers").jsonArray.map { it.jsonObject }
                    assertEquals("dns-lan", servers.first()["tag"]?.jsonPrimitive?.content)
                    assertFalse(servers.filter { it["tag"]?.jsonPrimitive?.content != "dns-lan" }
                        .any { it["domains"]?.jsonArray?.any { domain -> domain.jsonPrimitive.content.contains("proxy.home.arpa") } == true })
                }
            }
        }
    }

    @Test
    fun lanProxyWithoutPrivateDnsFailsBeforeConnecting() {
        for (engine in KernelEngine.entries) {
            val base = request(RouteMode.RULE, false, emptyList())
            val req = base.copy(profiles = base.profiles.map { it.copy(server = "proxy.lan") })
            val result = EngineConfigs.generate(req, engine)
            assertTrue("$engine: $result", result is EngineConfigResult.Failure)
            assertTrue((result as EngineConfigResult.Failure).errors.any { it.code.endsWith("DNS_LAN_UNAVAILABLE") })
        }
    }

    @Test
    fun mihomoLanBootstrapOverridesRemoteResolverWithVisibleWarning() {
        val base = request(RouteMode.GLOBAL, false, listOf("192.168.1.53"))
        val req = base.copy(
            profiles = base.profiles.map { it.copy(server = "proxy.lan") },
            settings = base.settings.copy(dns = base.settings.dns.copy(resolveProxyDomainsVia = DnsTarget.REMOTE)),
        )
        val generated = success(req, KernelEngine.MIHOMO)
        val bootstrap = generated.content.substringAfter("proxy-server-nameserver:")
            .lineSequence().drop(1).takeWhile { it.startsWith("    ") }.joinToString("\n")
        assertTrue(bootstrap.contains("udp://192.168.1.53:53#DIRECT"))
        assertFalse(bootstrap.contains("1.1.1.1"))
        assertTrue(generated.warnings.any { it.code == "DNS_LAN_BOOTSTRAP_FORCED_PRIVATE" })
    }

    @Test
    fun singBoxWireGuardLanPeerUsesPrivateBootstrapResolver() {
        val profile = EngineFixtures.profile("wg", Protocols.WIREGUARD, server = "wg.lan", port = 51820, fields = mapOf(
            FieldKeys.PRIVATE_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY + "=",
            FieldKeys.PEER_PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY + "=",
            FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32",
        ))
        val base = EngineFixtures.request(listOf(profile))
        val generated = success(base.copy(platform = base.platform.copy(lanDnsServers = listOf("192.168.1.53"))), KernelEngine.SING_BOX)
        val endpoint = Json.parseToJsonElement(generated.content).jsonObject.getValue("endpoints").jsonArray.single().jsonObject
        assertEquals("dns-lan", endpoint["domain_resolver"]?.jsonPrimitive?.content)
    }

    @Test
    fun lanDnsEndpointCannotLeakThroughPublicBootstrap() {
        for (engine in KernelEngine.entries) for (resolvers in listOf(emptyList(), listOf("192.168.1.53"))) {
            val base = request(RouteMode.RULE, false, resolvers)
            for (protocol in DnsProtocol.entries) for (host in listOf("resolver.lan", "RESOLVER.HOME.ARPA")) {
                val req = base.copy(settings = base.settings.copy(dns = base.settings.dns.copy(
                    remote = base.settings.dns.remote.copy(host = host, protocol = protocol),
                )))
                val result = EngineConfigs.generate(req, engine)
                assertTrue("$engine/$protocol/$host/$resolvers: $result", result is EngineConfigResult.Failure)
                assertTrue((result as EngineConfigResult.Failure).errors.any { it.code.endsWith("DNS_BOOTSTRAP_INVALID") })
            }
            success(base.copy(settings = base.settings.copy(dns = base.settings.dns.copy(
                remote = base.settings.dns.remote.copy(host = "192.168.1.54", protocol = DnsProtocol.UDP),
            ))), engine)
        }
    }
}
