package com.yuybox.core.config

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.TunStack
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/**
 * 所有夹具只使用保留域名（example.com / *.example.com）与假凭据，不包含任何真实节点。
 */
class ConfigGeneratorTest {
    private val fakeUuid = "11111111-2222-3333-4444-555555555555"
    private val fakePassword = "test-password"
    private val fakeKey1 = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".toByteArray())
    private val fakeKey2 = Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".toByteArray())
    /** X25519 公钥：32 字节的 raw URL-safe base64（43 字符、无填充），与 sing-box Reality 要求一致。 */
    private val fakeRealityKey = Base64.getUrlEncoder().withoutPadding().encodeToString("0123456789abcdef0123456789abcdef".toByteArray())

    private fun p(
        id: String,
        type: String,
        server: String = "example.com",
        port: Int = 443,
        fields: Map<String, String> = emptyMap(),
        name: String = "node-$id",
        groupId: String? = null,
        detour: String? = null,
        enabled: Boolean = true,
        sortOrder: Int = 0,
    ) = ProxyProfile(
        id = id,
        type = type,
        name = name,
        server = server,
        port = port,
        fields = fields,
        groupId = groupId,
        detourProfileId = detour,
        enabled = enabled,
        sortOrder = sortOrder,
        source = ProfileSource.MANUAL,
    )

    private fun vlessReality(id: String = "vless-1", groupId: String? = "grp-select", sortOrder: Int = 1) = p(
        id = id,
        type = Protocols.VLESS,
        port = 443,
        fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            FieldKeys.SNI to "www.example.com",
            FieldKeys.FINGERPRINT to "chrome",
            FieldKeys.REALITY to "true",
            FieldKeys.PUBLIC_KEY to fakeRealityKey,
            FieldKeys.SHORT_ID to "0123abcd",
            FieldKeys.SECURITY to "reality",
            FieldKeys.TLS to "true",
            FieldKeys.MUX to "h2mux",
            FieldKeys.MUX_MAX_STREAMS to "8",
        ),
        name = "Reality WS",
        groupId = groupId,
        sortOrder = sortOrder,
    )

    private fun ss(id: String = "ss-1", groupId: String? = "grp-select", sortOrder: Int = 2) = p(
        id = id,
        type = Protocols.SHADOWSOCKS,
        port = 8388,
        fields = mapOf(
            FieldKeys.METHOD to "2022-blake3-aes-128-gcm",
            // 2022 系列要求 base64 编码的 16/32 字节预共享密钥；这是测试用假密钥
            FieldKeys.PASSWORD to Base64.getEncoder().encodeToString("0123456789abcdef".toByteArray()),
            FieldKeys.MUX to "smux",
        ),
        name = "SS2022",
        groupId = groupId,
        sortOrder = sortOrder,
    )

    private fun trojan(id: String = "trojan-1") = p(
        id = id,
        type = Protocols.TROJAN,
        port = 443,
        fields = mapOf(
            FieldKeys.PASSWORD to fakePassword,
            FieldKeys.SNI to "trojan.example.com",
            FieldKeys.NETWORK to "grpc",
            FieldKeys.SERVICE_NAME to "svc",
            FieldKeys.TLS to "true",
        ),
        name = "Trojan gRPC",
    )

    private fun rule(
        id: String,
        type: RuleType,
        value: String,
        outbound: String = OutboundRefs.PROXY,
        sortOrder: Int = 0,
        enabled: Boolean = true,
        invert: Boolean = false,
    ) = RouteRule(id = id, type = type, value = value, outbound = outbound, enabled = enabled, sortOrder = sortOrder, invert = invert)

    private fun baseSettings(routeMode: RouteMode = RouteMode.RULE) = AppSettings(
        routeMode = routeMode,
        bypassLan = true,
        bypassCn = false,
        serviceMode = ServiceMode.VPN,
        ipv6Mode = Ipv6Mode.ENABLED,
        sniffEnabled = true,
        localMixedEnabled = true,
        localSocksPort = 2080,
        tunMtu = 9000,
        tunStack = TunStack.MIXED,
        dns = DnsSettings(
            remote = DnsServerConfig(protocol = DnsProtocol.HTTPS, host = "1.1.1.1", port = 443, path = "/dns-query", detour = DnsDetour.PROXY),
            direct = DnsServerConfig(protocol = DnsProtocol.UDP, host = "223.5.5.5", port = 53, path = "", detour = DnsDetour.DIRECT),
        ),
    )

    private fun req(
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup> = emptyList(),
        rules: List<RouteRule> = emptyList(),
        selected: String? = profiles.firstOrNull()?.id,
        settings: AppSettings = baseSettings(),
        availableRuleSets: Set<String> = emptySet(),
    ) = ConfigRequest(
        platform = ConfigPlatform(lanDnsServers = listOf("192.168.1.1"), androidProcessLookupAvailable = true),
        packageUidMap = mapOf("com.example.app" to 10123),
        profiles = profiles,
        groups = groups,
        rules = rules,
        selectedProfileId = selected,
        settings = settings,
        ruleSetDir = "/data/user/0/com.yuybox.app/files/rulesets",
        availableRuleSets = availableRuleSets,
        workingDir = "/data/user/0/com.yuybox.app/files",
    )

    private fun success(request: ConfigRequest): ConfigResult.Success =
        when (val result = ConfigGenerator.generate(request)) {
            is ConfigResult.Success -> result
            is ConfigResult.Failure -> fail("expected success, got: ${result.errors.joinToString { "${it.code}@${it.path}: ${it.message}" }}") as Nothing
        }

    private fun failure(request: ConfigRequest): List<ConfigMessage> =
        when (val result = ConfigGenerator.generate(request)) {
            is ConfigResult.Failure -> result.errors
            is ConfigResult.Success -> fail("expected failure, but got success") as Nothing
        }

    private fun parse(result: ConfigResult.Success): JsonObject = AppJson.parseToJsonElement(result.json).jsonObject

    private fun codes(errors: List<ConfigMessage>): List<String> = errors.map { it.code }

    @Test
    fun androidAppRoutingRequiresVerifiedOwnerAndUniquePackage() {
        val request = req(
            profiles = listOf(trojan()),
            rules = listOf(rule("app", RuleType.PACKAGE, "com.example.app", OutboundRefs.DIRECT)),
        )
        val missingLookup = request.platform.copy(androidProcessLookupAvailable = false)
        assertTrue("ANDROID_PROCESS_LOOKUP_UNAVAILABLE" in codes(failure(request.copy(platform = missingLookup))))
        assertTrue("PACKAGE_UID_UNRESOLVED" in codes(failure(request.copy(packageUidMap = emptyMap()))))
    }

    @Test
    fun androidUidRoutingUsesFullUserScopedUid() {
        val result = success(req(
            profiles = listOf(trojan()),
            rules = listOf(rule("work", RuleType.UID, "1010123", OutboundRefs.BLOCK)),
        ))
        val route = parse(result).getValue("route").jsonObject
        assertTrue(route.getValue("find_process").jsonPrimitive.boolean)
        val appRule = route.getValue("rules").jsonArray.single { "user_id" in it.jsonObject }.jsonObject
        assertEquals(JsonPrimitive(1010123), appRule.getValue("user_id").jsonArray.single())
        assertEquals("reject", appRule.getValue("action").jsonPrimitive.content)
        assertFalse(result.warnings.any { it.code == "UID_RULE_ANDROID_APPROX" })
    }

    // ------------------------------------------------------------ golden 场景
    private fun scenarioRealityRule(): ConfigRequest {
        val profiles = listOf(
            vlessReality(),
            ss(),
            trojan(),
            p("vmess-1", Protocols.VMESS, port = 443, fields = mapOf(FieldKeys.UUID to fakeUuid, FieldKeys.TLS to "true", FieldKeys.SNI to "vm.example.com"), name = "VMess TLS"),
        )
        val groups = listOf(
            ProxyGroup(id = "grp-select", name = "主力选择组", type = GroupType.SELECTOR, sortOrder = 0),
            ProxyGroup(id = "grp-folder", name = "备用文件夹", type = GroupType.FOLDER, sortOrder = 1),
        )
        val rules = listOf(
            rule("r-port", RuleType.PORT, "80,443,8000-9000", OutboundRefs.BLOCK, sortOrder = 40),
            rule("r-domain", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.PROXY, sortOrder = 10),
            rule("r-ip", RuleType.IP_CIDR, "198.51.100.0/24, 203.0.113.0/24", OutboundRefs.DIRECT, sortOrder = 20),
            rule("r-pkg", RuleType.PACKAGE, "com.example.app", OutboundRefs.profile("trojan-1"), sortOrder = 30),
            rule("r-geo", RuleType.GEOSITE, "cn", OutboundRefs.DIRECT, sortOrder = 50),
            rule("r-kw", RuleType.DOMAIN_KEYWORD, "ads", OutboundRefs.profile("ss-1"), sortOrder = 60),
            rule("r-proto", RuleType.PROTOCOL, "quic", OutboundRefs.BLOCK, sortOrder = 70),
            rule("r-disabled", RuleType.UID, "10123", OutboundRefs.DIRECT, sortOrder = 80, enabled = false),
        )
        return req(
            profiles = profiles,
            groups = groups,
            rules = rules,
            selected = "vless-1",
            settings = baseSettings().copy(bypassLan = true, bypassCn = true),
            availableRuleSets = setOf("geosite-cn", "geoip-cn"),
        )
    }

    private fun scenarioMultiProtocol(): ConfigRequest {
        val profiles = listOf(
            p("ss", Protocols.SHADOWSOCKS, port = 8388, fields = mapOf(
                FieldKeys.METHOD to "aes-256-gcm",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.PLUGIN to "obfs-local",
                FieldKeys.PLUGIN_OPTS to "obfs=http;obfs-host=example.com",
                FieldKeys.UDP_OVER_TCP to "true",
                FieldKeys.UDP_OVER_TCP_VERSION to "2",
            ), name = "SS", groupId = "grp-folder", sortOrder = 1),
            p("vmess", Protocols.VMESS, port = 443, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.ALTER_ID to "0",
                FieldKeys.SECURITY to "auto",
                FieldKeys.NETWORK to "ws",
                FieldKeys.PATH to "/vmess",
                FieldKeys.HOST to "vm.example.com",
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "vm.example.com",
                FieldKeys.FINGERPRINT to "firefox",
                FieldKeys.MUX to "smux",
                FieldKeys.PACKET_ENCODING to "xudp",
            ), name = "VMess WS", groupId = "grp-auto", sortOrder = 2),
            p("vless", Protocols.VLESS, port = 443, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.FLOW to "xtls-rprx-vision",
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "vless.example.com",
                FieldKeys.ALPN to "h2,http/1.1",
                FieldKeys.FINGERPRINT to "safari",
            ), name = "VLESS Vision", sortOrder = 3),
            p("trojan", Protocols.TROJAN, port = 443, fields = mapOf(
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.SNI to "trojan.example.com",
                FieldKeys.TLS to "true",
                FieldKeys.NETWORK to "httpupgrade",
                FieldKeys.PATH to "/tj",
                FieldKeys.HOST to "tj.example.com",
            ), name = "Trojan HTTPUpgrade", groupId = "grp-select2", sortOrder = 4),
            p("hy1", Protocols.HYSTERIA, port = 443, fields = mapOf(
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.UP_MBPS to "100",
                FieldKeys.DOWN_MBPS to "200",
                FieldKeys.OBFS to "xplus",
                FieldKeys.SNI to "hy.example.com",
            ), name = "Hysteria1", sortOrder = 5),
            p("hy2", Protocols.HYSTERIA2, port = 443, fields = mapOf(
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.OBFS to "salamander",
                FieldKeys.OBFS_PASSWORD to fakePassword,
                FieldKeys.UP_MBPS to "50",
                FieldKeys.DOWN_MBPS to "100",
                FieldKeys.SNI to "hy2.example.com",
                FieldKeys.SERVER_PORTS to "443,20000-30000",
                FieldKeys.HOP_INTERVAL to "30s",
                FieldKeys.ALPN to "h3",
            ), name = "Hysteria2", sortOrder = 6),
            p("tuic", Protocols.TUIC, port = 443, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.CONGESTION_CONTROL to "bbr",
                FieldKeys.UDP_RELAY_MODE to "native",
                FieldKeys.ZERO_RTT to "true",
                FieldKeys.SNI to "tuic.example.com",
                FieldKeys.ALPN to "h3",
            ), name = "TUIC", sortOrder = 7),
            p("anytls", Protocols.ANYTLS, port = 443, fields = mapOf(
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.SNI to "any.example.com",
                FieldKeys.FINGERPRINT to "chrome",
                FieldKeys.ALPN to "h2,http/1.1",
            ), name = "AnyTLS", groupId = "grp-select2", sortOrder = 8),
            p("naive", Protocols.NAIVE, port = 443, fields = mapOf(
                FieldKeys.USERNAME to "tester",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.QUIC to "true",
                FieldKeys.SNI to "naive.example.com",
            ), name = "Naive", sortOrder = 9),
            p("ssh", Protocols.SSH, port = 22, fields = mapOf(
                FieldKeys.USERNAME to "tester",
                FieldKeys.PASSWORD to fakePassword,
            ), name = "SSH", sortOrder = 10),
            p("socks", Protocols.SOCKS, port = 1080, fields = mapOf(
                FieldKeys.SOCKS_VERSION to "5",
                FieldKeys.USERNAME to "tester",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.UDP_OVER_TCP to "true",
            ), name = "SOCKS5", sortOrder = 11),
            p("http", Protocols.HTTP, port = 8443, fields = mapOf(
                FieldKeys.USERNAME to "tester",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "http.example.com",
                FieldKeys.PATH to "/proxy",
                FieldKeys.EXTRA_HEADERS to "X-Test: 1",
            ), name = "HTTP", sortOrder = 12),
            p("wg", Protocols.WIREGUARD, server = "203.0.113.9", port = 51820, fields = mapOf(
                FieldKeys.PRIVATE_KEY to fakeKey1,
                FieldKeys.PEER_PUBLIC_KEY to fakeKey2,
                FieldKeys.LOCAL_ADDRESS to "172.16.0.2/32, fd00::2/128",
                FieldKeys.MTU to "1420",
                FieldKeys.RESERVED to "1,2,3",
                FieldKeys.PERSISTENT_KEEPALIVE to "25",
            ), name = "WireGuard", sortOrder = 13),
        ).map { if (it.type == Protocols.WIREGUARD) it else it.copy(server = "203.0.113.10") }
        // 1.0.16：resolveProxyDomainsVia=REMOTE 时节点服务器必须是 IP 字面量（域名会经代理远程 DNS 形成解析环）。
        val groups = listOf(
            ProxyGroup(id = "grp-auto", name = "自动测速", type = GroupType.URL_TEST, sortOrder = 0, testUrl = "https://example.com/generate_204", testIntervalSeconds = 120, toleranceMs = 30),
            ProxyGroup(id = "grp-select2", name = "手动选择", type = GroupType.SELECTOR, sortOrder = 1),
            ProxyGroup(id = "grp-folder", name = "文件夹", type = GroupType.FOLDER, sortOrder = 2),
        )
        val rules = listOf(
            rule("r-group", RuleType.DOMAIN_SUFFIX, "example.org", OutboundRefs.group("grp-select2"), sortOrder = 1),
            rule("r-node", RuleType.DOMAIN, "only.example.com", OutboundRefs.profile("hy2"), sortOrder = 2),
            rule("r-dns", RuleType.DOMAIN_KEYWORD, "dns-only", OutboundRefs.DNS, sortOrder = 3),
            rule("r-invert", RuleType.IP_CIDR, "192.0.2.0/24", OutboundRefs.DIRECT, sortOrder = 4, invert = true),
        )
        val settings = baseSettings().copy(
            bypassLan = false,
            bypassCn = false,
            ipv6Mode = Ipv6Mode.DISABLED,
            dns = DnsSettings(
                remote = DnsServerConfig(DnsProtocol.HTTPS, "1.1.1.1", 443, "/dns-query", DnsDetour.PROXY),
                direct = DnsServerConfig(DnsProtocol.UDP, "223.5.5.5", 53, "", DnsDetour.DIRECT),
                fakeIp = true,
                cache = true,
                strategy = IpStrategy.IPV4_ONLY,
                finalTarget = DnsTarget.REMOTE,
                resolveProxyDomainsVia = DnsTarget.REMOTE,
            ),
        )
        return req(profiles = profiles, groups = groups, rules = rules, selected = "vmess", settings = settings)
    }

    private fun scenarioGlobalWireguard(): ConfigRequest {
        val wg = p("wg-global", Protocols.WIREGUARD, server = "203.0.113.9", port = 51820, fields = mapOf(
            FieldKeys.PRIVATE_KEY to fakeKey1,
            FieldKeys.PEER_PUBLIC_KEY to fakeKey2,
            FieldKeys.LOCAL_ADDRESS to "172.16.0.2/32",
        ), name = "WG Global")
        val disabled = p("ss-off", Protocols.SHADOWSOCKS, fields = mapOf(FieldKeys.METHOD to "aes-256-gcm", FieldKeys.PASSWORD to fakePassword), name = "Disabled", enabled = false)
        val settings = baseSettings(RouteMode.GLOBAL).copy(
            bypassLan = true,
            bypassCn = true,
            dns = baseSettings().dns.copy(fakeIp = true),
        )
        val rules = listOf(
            rule("g1", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.PROXY, sortOrder = 1),
            rule("g2", RuleType.PACKAGE, "com.example.app", OutboundRefs.DIRECT, sortOrder = 2),
        )
        return req(profiles = listOf(wg, disabled), rules = rules, selected = "wg-global", settings = settings)
    }

    private fun scenarioDirectProxyOnly(): ConfigRequest {
        val settings = baseSettings(RouteMode.DIRECT).copy(
            serviceMode = ServiceMode.PROXY_ONLY,
            localMixedEnabled = true,
            localSocksPort = 1080,
            lanShareEnabled = true,
            lanUsername = "tester",
            lanPassword = fakePassword,
            ipv6Mode = Ipv6Mode.DISABLED,
            dns = baseSettings().dns.copy(fakeIp = true),
        )
        return req(profiles = emptyList(), rules = emptyList(), selected = null, settings = settings)
    }

    private fun assertGolden(name: String, result: ConfigResult.Success) {
        val path = Path.of("src/test/resources/golden/$name.json")
        if (System.getenv("YUYBOX_UPDATE_GOLDEN") == "1") {
            Files.createDirectories(path.parent)
            Files.writeString(path, result.json)
        }
        val expected = Files.readString(path)
        assertEquals("golden mismatch for $name (run with YUYBOX_UPDATE_GOLDEN=1 only after reviewing schema)", expected, result.json)
    }

    @Test
    fun goldenRealityRuleMode() {
        assertGolden("vless-reality-rule", success(scenarioRealityRule()))
    }

    @Test
    fun goldenMultiProtocol() {
        assertGolden("multi-protocol", success(scenarioMultiProtocol()))
    }

    @Test
    fun goldenGlobalWireguard() {
        assertGolden("global-wireguard", success(scenarioGlobalWireguard()))
    }

    @Test
    fun goldenDirectProxyOnly() {
        assertGolden("direct-proxy-only", success(scenarioDirectProxyOnly()))
    }

    // ------------------------------------------------------------ 语义测试
    @Test
    fun realityRuleModeStructure() {
        val result = success(scenarioRealityRule())
        assertEquals("g_grpselect", result.finalTag)
        assertEquals("p_vless1", result.profileTags["vless-1"])
        assertEquals("g_grpselect", result.groupTags["grp-select"])
        assertFalse(result.groupTags.containsKey("grp-folder"))
        assertEquals(listOf("geoip-cn", "geosite-cn"), result.ruleSetFiles.map { it.tag })
        val root = parse(result)
        val outbounds = root["outbounds"]!!.jsonArray
        assertEquals("direct", outbounds[0].jsonObject["tag"]!!.jsonPrimitive.content)
        assertEquals("block", outbounds[2].jsonObject["tag"]!!.jsonPrimitive.content)
        val selector = outbounds.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "g_grpselect" }.jsonObject
        assertEquals("selector", selector["type"]!!.jsonPrimitive.content)
        assertEquals("p_vless1", selector["default"]!!.jsonPrimitive.content)
        assertEquals(listOf("p_vless1", "p_ss1"), selector["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content })
        val vless = outbounds.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "p_vless1" }.jsonObject
        val tls = vless["tls"]!!.jsonObject
        assertTrue(tls["enabled"]!!.jsonPrimitive.boolean)
        assertEquals("chrome", tls["utls"]!!.jsonObject["fingerprint"]!!.jsonPrimitive.content)
        assertEquals(fakeRealityKey, tls["reality"]!!.jsonObject["public_key"]!!.jsonPrimitive.content)
        // 1.0.16：REALITY 仅支持 TCP 传输，Reality 节点不再用 ws（否则生成期报 UNSUPPORTED_TRANSPORT）。
        assertNull(vless["transport"])
        assertEquals("h2mux", vless["multiplex"]!!.jsonObject["protocol"]!!.jsonPrimitive.content)
        val route = root["route"]!!.jsonObject
        assertEquals("g_grpselect", route["final"]!!.jsonPrimitive.content)
        assertTrue(route["find_process"]!!.jsonPrimitive.boolean)
        assertEquals("dns-direct", route["default_domain_resolver"]!!.jsonPrimitive.content)
        val rules = route["rules"]!!.jsonArray
        // 顺序：sniff（非终结动作）→ hijack-dns → FakeIP 段 REJECT（无条件，必须在用户规则之前）
        // → 局域网域名常驻直连 → r-domain(10) r-ip(20) r-pkg(30) r-port(40) r-geo(50) r-kw(60) r-proto(70)
        // → bypassLan → bypassCn×2
        assertEquals(16, rules.size)
        assertEquals("sniff", rules[0].jsonObject["action"]!!.jsonPrimitive.content)
        // 审计要求：三种模式都必须无条件插入 hijack-dns（sniff 之后、用户规则之前），
        // 且必须带 protocol=dns 条件（否则会劫持所有 UDP 导致无网）。
        assertEquals("hijack-dns", rules[1].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("dns", rules[1].jsonObject["protocol"]!!.jsonPrimitive.content)
        // FakeIP 开启/关闭、三种模式都在用户规则之前兜底 REJECT 假 IP 段，绝不直连或发给节点。
        assertEquals("reject", rules[2].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("198.18.0.0/15", "fc00::/18", "2001:2::/48"),
            rules[2].jsonObject["ip_cidr"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertNull("FakeIP 段兜底规则不能带 outbound", rules[2].jsonObject["outbound"])
        assertEquals(listOf("mixed-in"), rules[3].jsonObject["inbound"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("g_grpselect", rules[3].jsonObject["outbound"]!!.jsonPrimitive.content)
        // 局域网域名常驻直连（三内核一致）
        assertEquals(listOf("lan", "local", "home.arpa", "internal", "localhost"), rules[4].jsonObject["domain_suffix"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("direct-lan", rules[4].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertEquals("example.com", rules[6].jsonObject["domain_suffix"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("g_grpselect", rules[6].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertEquals("direct", rules[7].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertEquals(listOf("com.example.app"), rules[8].jsonObject["package_name"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("p_trojan1", rules[8].jsonObject["outbound"]!!.jsonPrimitive.content)
        // 混合端口 -> logical or
        assertEquals("logical", rules[9].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("reject", rules[9].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals(listOf("geosite-cn"), rules[10].jsonObject["rule_set"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("reject", rules[12].jsonObject["action"]!!.jsonPrimitive.content)
        // 1.0.16 #8：bypassLan 统一为显式 ip_cidr（RFC1918 + 链路本地；三核同一 [LanBypassRules]），
        // 不再用 sing-box 内置 ip_is_private（其集合还含 0/8、127/8、CGNAT、198.18/15 FakeIP 等）。
        assertNull(rules[13].jsonObject["ip_is_private"])
        assertEquals(
            listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "fc00::/7", "fe80::/10"),
            rules[13].jsonObject["ip_cidr"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("direct", rules[13].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertEquals("geosite-cn", rules[14].jsonObject["rule_set"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("geoip-cn", rules[15].jsonObject["rule_set"]!!.jsonArray[0].jsonPrimitive.content)
        val ruleSets = route["rule_set"]!!.jsonArray
        assertEquals(2, ruleSets.size)
        assertEquals("local", ruleSets[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("binary", ruleSets[0].jsonObject["format"]!!.jsonPrimitive.content)
        assertTrue(ruleSets[0].jsonObject["path"]!!.jsonPrimitive.content.endsWith("/rulesets/geoip-cn.srs"))
        val dns = root["dns"]!!.jsonObject
        assertEquals("https", dns["servers"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "dns-remote" }.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("g_grpselect", dns["servers"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "dns-remote" }.jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("dns-remote", dns["final"]!!.jsonPrimitive.content)
        val tun = root["inbounds"]!!.jsonArray.first { it.jsonObject["type"]!!.jsonPrimitive.content == "tun" }.jsonObject
        assertEquals("172.19.0.1/30", tun["address"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("fdfe:dcba:9876::1/126", tun["address"]!!.jsonArray[1].jsonPrimitive.content)
        assertEquals("mixed", tun["stack"]!!.jsonPrimitive.content)
        assertEquals(9000, tun["mtu"]!!.jsonPrimitive.content.toInt())
        assertEquals(2080, root["inbounds"]!!.jsonArray.first { it.jsonObject["type"]!!.jsonPrimitive.content == "mixed" }.jsonObject["listen_port"]!!.jsonPrimitive.content.toInt())
        val mixed = root["inbounds"]!!.jsonArray.first { it.jsonObject["type"]!!.jsonPrimitive.content == "mixed" }.jsonObject
        assertEquals("127.0.0.1", mixed["listen"]!!.jsonPrimitive.content)
    }

    @Test
    fun multiProtocolStructure() {
        val result = success(scenarioMultiProtocol())
        assertEquals("g_grpauto", result.finalTag)
        assertTrue("选择具体成员但实际使用组出站必须提示", result.warnings.any { it.code == "SELECTED_MEMBER_USES_GROUP" })
        val root = parse(result)
        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        val endpoints = root["endpoints"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, endpoints.size)
        assertEquals("wireguard", endpoints[0]["type"]!!.jsonPrimitive.content)
        assertEquals("p_wg", endpoints[0]["tag"]!!.jsonPrimitive.content)
        assertTrue(outbounds.none { it["type"]?.jsonPrimitive?.content == "wireguard" })
        assertEquals(1420, endpoints[0]["mtu"]!!.jsonPrimitive.content.toInt())
        assertEquals(listOf("172.16.0.2/32", "fd00::2/128"), endpoints[0]["address"]!!.jsonArray.map { it.jsonPrimitive.content })
        val peer = endpoints[0]["peers"]!!.jsonArray[0].jsonObject
        assertEquals("203.0.113.9", peer["address"]!!.jsonPrimitive.content)
        assertEquals(51820, peer["port"]!!.jsonPrimitive.content.toInt())
        assertEquals(listOf(1, 2, 3), peer["reserved"]!!.jsonArray.map { it.jsonPrimitive.content.toInt() })
        val byTag = outbounds.associateBy { it["tag"]!!.jsonPrimitive.content }
        val ss = byTag.getValue("p_ss")
        assertEquals("obfs-local", ss["plugin"]!!.jsonPrimitive.content)
        assertEquals("obfs=http;obfs-host=example.com", ss["plugin_opts"]!!.jsonPrimitive.content)
        assertEquals(2, ss["udp_over_tcp"]!!.jsonObject["version"]!!.jsonPrimitive.content.toInt())
        val vmess = byTag.getValue("p_vmess")
        assertEquals("xudp", vmess["packet_encoding"]!!.jsonPrimitive.content)
        assertEquals("ws", vmess["transport"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("vm.example.com", vmess["transport"]!!.jsonObject["headers"]!!.jsonObject["Host"]!!.jsonPrimitive.content)
        assertEquals("smux", vmess["multiplex"]!!.jsonObject["protocol"]!!.jsonPrimitive.content)
        val vless = byTag.getValue("p_vless")
        assertEquals("xtls-rprx-vision", vless["flow"]!!.jsonPrimitive.content)
        assertEquals(listOf("h2", "http/1.1"), vless["tls"]!!.jsonObject["alpn"]!!.jsonArray.map { it.jsonPrimitive.content })
        val trojan = byTag.getValue("p_trojan")
        assertEquals("httpupgrade", trojan["transport"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("tj.example.com", trojan["transport"]!!.jsonObject["host"]!!.jsonPrimitive.content)
        val hy2 = byTag.getValue("p_hy2")
        assertEquals(listOf("443:443", "20000:30000"), hy2["server_ports"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(hy2["server_port"])
        assertEquals("salamander", hy2["obfs"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("30s", hy2["hop_interval"]!!.jsonPrimitive.content)
        val naive = byTag.getValue("p_naive")
        assertTrue(naive["quic"]!!.jsonPrimitive.boolean)
        assertEquals("naive.example.com", naive["tls"]!!.jsonObject["server_name"]!!.jsonPrimitive.content)
        val http = byTag.getValue("p_http")
        assertEquals("X-Test", http["headers"]!!.jsonObject.keys.first())
        val soc = byTag.getValue("p_socks")
        assertEquals("5", soc["version"]!!.jsonPrimitive.content)
        assertTrue(soc["udp_over_tcp"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
        val selector = byTag.getValue("g_grpselect2")
        assertEquals("selector", selector["type"]!!.jsonPrimitive.content)
        assertEquals("p_trojan", selector["default"]!!.jsonPrimitive.content)
        val auto = byTag.getValue("g_grpauto")
        assertEquals("urltest", auto["type"]!!.jsonPrimitive.content)
        assertEquals("https://example.com/generate_204", auto["url"]!!.jsonPrimitive.content)
        assertEquals("120s", auto["interval"]!!.jsonPrimitive.content)
        assertEquals(30, auto["tolerance"]!!.jsonPrimitive.content.toInt())
        assertEquals(listOf("p_vmess"), auto["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content })
        // 路由
        val route = root["route"]!!.jsonObject
        assertEquals("g_grpauto", route["final"]!!.jsonPrimitive.content)
        assertEquals("dns-remote", route["default_domain_resolver"]!!.jsonPrimitive.content)
        val rules = route["rules"]!!.jsonArray
        // sniff + hijack-dns + FakeIP 段 REJECT + 局域网域名直连 + IPv6 DISABLED ::/0 reject
        // + FakeIP resolve 动作 + DoT 853 reject + 4 条用户规则 = 11
        assertEquals(13, rules.size)
        assertEquals("sniff", rules[0].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("hijack-dns", rules[1].jsonObject["action"]!!.jsonPrimitive.content)
        val fakeRule = rules[2].jsonObject
        assertEquals("198.18.0.0/15", fakeRule["ip_cidr"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("reject", fakeRule["action"]!!.jsonPrimitive.content)
        assertNull("FakeIP 段兜底规则不能带 outbound", fakeRule["outbound"])
        assertEquals(listOf("lan", "local", "home.arpa", "internal", "localhost"), rules[5].jsonObject["domain_suffix"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("::/0", rules[3].jsonObject["ip_cidr"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("reject", rules[3].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("853", rules[7].jsonObject["port"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("reject", rules[7].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("g_grpselect2", rules[8].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertEquals("hijack-dns", rules[10].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("resolve", rules[11].jsonObject["action"]!!.jsonPrimitive.content)
        assertTrue(rules[12].jsonObject["invert"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("mixed-in"), rules[4].jsonObject["inbound"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("g_grpauto", rules[4].jsonObject["outbound"]!!.jsonPrimitive.content)
        // DNS：IPv6 关闭 -> AAAA 屏蔽 + ipv4_only + 无 inet6_range
        val dns = root["dns"]!!.jsonObject
        assertEquals("ipv4_only", dns["strategy"]!!.jsonPrimitive.content)
        assertEquals("dns-remote", dns["final"]!!.jsonPrimitive.content)
        val dnsRules = dns["rules"]!!.jsonArray
        assertEquals("AAAA", dnsRules[1].jsonObject["query_type"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("predefined", dnsRules[1].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("NOERROR", dnsRules[1].jsonObject["rcode"]!!.jsonPrimitive.content)
        val fake = dns["servers"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "dns-fakeip" }.jsonObject
        assertEquals("fakeip", fake["type"]!!.jsonPrimitive.content)
        assertEquals("198.18.0.0/15", fake["inet4_range"]!!.jsonPrimitive.content)
        assertNull(fake["inet6_range"])
        assertEquals("dns-fakeip", dnsRules.last().jsonObject["server"]!!.jsonPrimitive.content)
        val tun = root["inbounds"]!!.jsonArray.first { it.jsonObject["type"]!!.jsonPrimitive.content == "tun" }.jsonObject
        assertEquals(listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126"), tun["address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse("无消费者的 yuy_auto 不应常驻探测", byTag.containsKey("yuy_auto"))
        assertTrue(root.containsKey("experimental"))
    }

    @Test
    fun globalModeOmitsRulesAndUsesEndpointAsFinal() {
        val result = success(scenarioGlobalWireguard())
        assertEquals("p_wgglobal", result.finalTag)
        val root = parse(result)
        val route = root["route"]!!.jsonObject
        // GLOBAL：用户规则与 bypassLan 不生效（三核统一），保留 sniff、hijack-dns、FakeIP 段 REJECT 与局域网域名常驻直连。
        val globalRules = route["rules"]!!.jsonArray
        assertEquals(6, globalRules.size)
        assertEquals("sniff", globalRules[0].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("hijack-dns", globalRules[1].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals("198.18.0.0/15", globalRules[2].jsonObject["ip_cidr"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("reject", globalRules[2].jsonObject["action"]!!.jsonPrimitive.content)
        assertNull("FakeIP 段兜底规则不能带 outbound", globalRules[2].jsonObject["outbound"])
        assertEquals(listOf("lan", "local", "home.arpa", "internal", "localhost"), globalRules[4].jsonObject["domain_suffix"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("direct-lan", globalRules[4].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertTrue(
            "全局模式不生成 bypassLan（三核统一，全部流量走当前节点）",
            globalRules.none { r ->
                r.jsonObject["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "10.0.0.0/8" } == true &&
                    r.jsonObject["outbound"]?.jsonPrimitive?.content == "direct" && r.jsonObject["port"] == null
            },
        )
        assertEquals(listOf("mixed-in"), globalRules[3].jsonObject["inbound"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(result.finalTag, globalRules[3].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertNull(route["rule_set"])
        assertEquals("p_wgglobal", route["final"]!!.jsonPrimitive.content)
        assertEquals(1, root["endpoints"]!!.jsonArray.size)
        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        assertTrue(outbounds.none { it["tag"]?.jsonPrimitive?.content == "p_ssoff" })
        // 唯一节点是 WireGuard endpoint（不可 URL 测速），不再生成 yuy_auto 自动测速组。
        assertNull(outbounds.firstOrNull { it["tag"]?.jsonPrimitive?.content == "yuy_auto" })
        // GLOBAL 仍使用 DNS fakeip（非 DIRECT）
        assertTrue(root["dns"]!!.jsonObject["servers"]!!.jsonArray.any { it.jsonObject["type"]?.jsonPrimitive?.content == "fakeip" })
    }

    @Test
    fun directProxyOnlyOmitsRulesAndProxyDns() {
        val result = success(scenarioDirectProxyOnly())
        assertEquals("direct", result.finalTag)
        assertTrue(result.profileTags.isEmpty())
        assertTrue(result.groupTags.isEmpty())
        val root = parse(result)
        assertEquals(1, root["inbounds"]!!.jsonArray.size)
        val mixed = root["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals("mixed", mixed["type"]!!.jsonPrimitive.content)
        assertEquals("0.0.0.0", mixed["listen"]!!.jsonPrimitive.content)
        assertEquals(1080, mixed["listen_port"]!!.jsonPrimitive.content.toInt())
        assertEquals("tester", mixed["users"]!!.jsonArray[0].jsonObject["username"]!!.jsonPrimitive.content)
        assertNull(root["outbounds"]!!.jsonArray.firstOrNull { it.jsonObject["tag"]?.jsonPrimitive?.content == "yuy_auto" })
        val route = root["route"]!!.jsonObject
        assertEquals("direct", route["final"]!!.jsonPrimitive.content)
        // 直连模式：FakeIP 开启时保留 sniff + hijack-dns + FakeIP 段 REJECT 兜底；
        // 映射存在的旧假 IP 由 FakeIP store 还原成域名后走 final=direct，无映射假 IP 快速拒绝而非直连拨号。
        val actions = route["rules"]!!.jsonArray.map { it.jsonObject["action"]?.jsonPrimitive?.content }
        // IPv6 拒绝必须先于 LAN 直连，防止局域网域名把禁用的 IPv6 连接送出。
        assertEquals(listOf("sniff", "hijack-dns", "reject", "reject", "route", "route"), actions)
        assertEquals("::/0", route["rules"]!!.jsonArray[3].jsonObject["ip_cidr"]!!.jsonArray.single().jsonPrimitive.content)
        assertNull("FakeIP 段兜底规则不能带 outbound", route["rules"]!!.jsonArray[2].jsonObject["outbound"])
        val dns = root["dns"]!!.jsonObject
        assertEquals(3, dns["servers"]!!.jsonArray.size)
        assertTrue(dns["servers"]!!.jsonArray.any { it.jsonObject["type"]?.jsonPrimitive?.content == "fakeip" })
        assertEquals("dns-direct", dns["final"]!!.jsonPrimitive.content)
        assertEquals("ipv4_only", dns["strategy"]!!.jsonPrimitive.content)
        assertEquals("AAAA", dns["rules"]!!.jsonArray[1].jsonObject["query_type"]!!.jsonArray[0].jsonPrimitive.content)
    }

    // ------------------------------------------------------------ 校验/错误
    @Test
    fun missingSelectedProfile() {
        val errs = failure(req(profiles = listOf(ss(groupId = null)), selected = null))
        assertTrue(codes(errs).contains("NO_ACTIVE_PROFILE"))
    }

    @Test
    fun selectedProfileMissingOrDisabled() {
        val missing = failure(req(profiles = listOf(ss()), selected = "nope"))
        assertTrue(codes(missing).contains("NO_ACTIVE_PROFILE"))
        val disabled = failure(req(profiles = listOf(ss().copy(enabled = false)), selected = "ss-1"))
        assertTrue(codes(disabled).contains("NO_ACTIVE_PROFILE"))
    }

    @Test
    fun ruleReferencingMissingOutboundIsRejected() {
        val errs = failure(
            req(
                profiles = listOf(ss(groupId = null)),
                rules = listOf(rule("r1", RuleType.DOMAIN, "example.com", OutboundRefs.profile("missing-id"))),
            ),
        )
        assertTrue(codes(errs).contains("ERROR_MISSING_OUTBOUND"))
        val msg = errs.first { it.code == "ERROR_MISSING_OUTBOUND" }
        assertEquals("rules[0].outbound", msg.path)
        assertTrue(msg.message.contains("不存在"))
    }

    @Test
    fun ruleReferencingDisabledProfileIsRejected() {
        val off = ss(id = "ss-off")
        val on = ss(id = "ss-on", groupId = null)
        val errs = failure(req(profiles = listOf(on, off.copy(enabled = false)), selected = "ss-on", rules = listOf(rule("r1", RuleType.DOMAIN, "example.com", OutboundRefs.profile("ss-off")))))
        assertTrue(codes(errs).contains("ERROR_MISSING_OUTBOUND"))
        assertTrue(errs.any { it.message.contains("禁用") })
    }

    @Test
    fun folderGroupCannotBeRuleOutbound() {
        val folder = ProxyGroup(id = "grp-f", name = "Folder", type = GroupType.FOLDER)
        val errs = failure(
            req(
                profiles = listOf(ss(groupId = null)),
                groups = listOf(folder),
                rules = listOf(rule("r1", RuleType.DOMAIN, "example.com", OutboundRefs.group("grp-f"))),
            ),
        )
        assertTrue(codes(errs).contains("ERROR_GROUP_NOT_OUTBOUND"))
    }

    @Test
    fun duplicateProfileIdRejected() {
        val a = ss(id = "dup", groupId = null)
        val errs = failure(req(profiles = listOf(a, a.copy(name = "dup2")), selected = "dup"))
        assertTrue(codes(errs).contains("DUPLICATE_TAG"))
    }

    @Test
    fun detourCycleRejected() {
        val a = ss(id = "a", groupId = null).copy(detourProfileId = "b")
        val b = ss(id = "b", groupId = null).copy(detourProfileId = "a")
        val errs = failure(req(profiles = listOf(a, b), selected = "a"))
        assertTrue(codes(errs).contains("DETOUR_CYCLE"))
    }

    @Test
    fun missingDetourTargetRejected() {
        val a = ss(id = "a", groupId = null).copy(detourProfileId = "ghost")
        val errs = failure(req(profiles = listOf(a), selected = "a"))
        assertTrue(codes(errs).contains("MISSING_DETOUR"))
    }

    @Test
    fun validDetourIsEmittedAsOutboundDetour() {
        val exit = trojan()
        val front = ss(id = "front", groupId = null).copy(detourProfileId = "trojan-1")
        val result = success(req(profiles = listOf(exit, front), selected = "front"))
        val outbounds = parse(result)["outbounds"]!!.jsonArray.map { it.jsonObject }
        val frontOut = outbounds.first { it["tag"]?.jsonPrimitive?.content == "p_front" }
        assertEquals("p_trojan1", frontOut["detour"]!!.jsonPrimitive.content)
    }

    @Test
    fun unsupportedXhttpIsRejectedOnlyWhenUsed() {
        val xhttp = p("xhttp-1", Protocols.VLESS, fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            FieldKeys.NETWORK to "xhttp",
            FieldKeys.PATH to "/x",
            FieldKeys.HOST to "x.example.com",
            FieldKeys.TLS to "true",
        ), name = "XHTTP", groupId = null)
        val errs = failure(req(profiles = listOf(xhttp), selected = "xhttp-1"))
        assertTrue(codes(errs).contains("UNSUPPORTED_TRANSPORT"))
        assertTrue(errs.any { it.message.contains("XHTTP") })
        // 未选中的 XHTTP 节点不拖垮其他节点：跳过并产生警告
        val good = ss(id = "good", groupId = null)
        val result = success(req(profiles = listOf(good, xhttp), selected = "good"))
        assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" })
        assertFalse(result.profileTags.containsKey("xhttp-1"))
    }

    @Test
    fun tsubasaReservedIsRejected() {
        val t = p("tsubasa-1", Protocols.TSUBASA, fields = emptyMap(), groupId = null)
        val errs = failure(req(profiles = listOf(t), selected = "tsubasa-1"))
        assertTrue(codes(errs).contains("UNSUPPORTED_PROTOCOL"))
        assertTrue(errs.any { it.message.contains("tsubasa") })
    }

    @Test
    fun missingRequiredFieldsAreReportedWithoutLeakingSecrets() {
        val noUuid = vlessReality(groupId = null).copy(fields = mapOf(FieldKeys.PASSWORD to "super-secret-value-123"))
        val errs = failure(req(profiles = listOf(noUuid), selected = "vless-1"))
        assertTrue(codes(errs).contains("MISSING_FIELD"))
        assertTrue(errs.any { it.path.endsWith("fields.uuid") })
        // 任何错误信息/路径都不得出现凭据原值
        assertTrue(errs.none { it.message.contains("super-secret-value-123") || it.path.contains("super-secret-value-123") || it.hint.contains("super-secret-value-123") })
    }

    @Test
    fun invalidPortAndMtu() {
        val badPort = ss(groupId = null).copy(port = 70000)
        assertTrue(codes(failure(req(profiles = listOf(badPort), selected = "ss-1"))).contains("INVALID_PORT"))
        val badMtu = baseSettings().copy(tunMtu = 500)
        assertTrue(codes(failure(req(profiles = listOf(ss(groupId = null)), settings = badMtu))).contains("INVALID_MTU"))
    }

    @Test
    fun invalidRuleValues() {
        val cidr = failure(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.IP_CIDR, "999.1.2.0/24"))))
        assertTrue(codes(cidr).contains("ERROR_INVALID_RULE"))
        val port = failure(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.PORT, "1-70000"))))
        assertTrue(codes(port).contains("ERROR_INVALID_RULE"))
        val uid = failure(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.UID, "not-a-number"))))
        assertTrue(codes(uid).contains("ERROR_INVALID_RULE"))
        val proto = failure(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.PROTOCOL, "made-up"))))
        assertTrue(codes(proto).contains("ERROR_INVALID_RULE"))
        val regex = failure(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.DOMAIN_REGEX, "(unclosed"))))
        assertTrue(codes(regex).contains("ERROR_INVALID_RULE"))
        val empty = failure(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.DOMAIN, "  "))))
        assertTrue(codes(empty).contains("ERROR_INVALID_RULE"))
        val badGeosite = failure(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.GEOSITE, "../evil"))))
        assertTrue(codes(badGeosite).contains("ERROR_INVALID_RULE"))
    }

    @Test
    fun missingRuleSetIsErrorNotSilentSkip() {
        // 审计要求：规则集未缓存必须报错（不能静默跳过导致分流悄悄失效）。
        val errs = failure(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.GEOSITE, "gfw", OutboundRefs.DIRECT)), availableRuleSets = emptySet()))
        assertTrue(codes(errs).contains("ERROR_RULESET_MISSING"))
        assertTrue(errs.any { it.path == "rules[0].value" })
        // 当规则集存在时正常生成
        val ok = success(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.GEOSITE, "gfw", OutboundRefs.DIRECT)), availableRuleSets = setOf("geosite-gfw")))
        assertTrue(ok.warnings.none { it.code == "RULESET_MISSING" })
    }

    @Test
    fun nonSelectedInvalidProfileIsSkippedWithWarning() {
        val good = ss(id = "good", groupId = null)
        val bad = vlessReality(id = "bad", groupId = null).copy(port = 0)
        val result = success(req(profiles = listOf(good, bad), selected = "good"))
        assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" })
        assertEquals(setOf("good"), result.profileTags.keys)
    }

    @Test
    fun policyOnlyInProxyModeRequiresInbound() {
        val settings = baseSettings().copy(serviceMode = ServiceMode.PROXY_ONLY, localMixedEnabled = false)
        val errs = failure(req(profiles = listOf(ss(groupId = null)), settings = settings))
        assertTrue(codes(errs).contains("NO_INBOUND"))
    }

    @Test
    fun emptyReferencedGroupIsRejectedButUnusedEmptyGroupSkipped() {
        val empty = ProxyGroup(id = "g-empty", name = "Empty", type = GroupType.SELECTOR)
        val unused = success(req(profiles = listOf(ss(groupId = null)), groups = listOf(empty)))
        assertTrue(unused.warnings.any { it.code == "EMPTY_GROUP_SKIPPED" })
        val referenced = failure(req(profiles = listOf(ss(groupId = null)), groups = listOf(empty), rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.group("g-empty")))))
        assertTrue(codes(referenced).contains("ERROR_MISSING_OUTBOUND") || codes(referenced).contains("EMPTY_GROUP"))
    }

    @Test
    fun selectorGroupAndUrlTestSemantics() {
        val a = ss(id = "a", groupId = "sel", sortOrder = 2)
        val b = trojan().copy(id = "b", groupId = "sel", sortOrder = 1)
        val sel = ProxyGroup(id = "sel", name = "Sel", type = GroupType.SELECTOR)
        val result = success(req(profiles = listOf(a, b), groups = listOf(sel), selected = "a"))
        assertEquals("g_sel", result.finalTag)
        val selector = parse(result)["outbounds"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "g_sel" }
        assertEquals(listOf("p_b", "p_a"), selector["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("p_a", selector["default"]!!.jsonPrimitive.content)
        // URLTest 组作为 final，default 不输出
        val ut = ProxyGroup(id = "ut", name = "UT", type = GroupType.URL_TEST, testIntervalSeconds = 60, toleranceMs = 10)
        val a2 = ss(id = "a2", groupId = "ut", sortOrder = 1)
        val b2 = trojan().copy(id = "b2", groupId = "ut", sortOrder = 2)
        val r2 = success(req(profiles = listOf(a2, b2), groups = listOf(ut), selected = "a2"))
        assertEquals("g_ut", r2.finalTag)
        val utOut = parse(r2)["outbounds"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "g_ut" }
        assertEquals("urltest", utOut["type"]!!.jsonPrimitive.content)
        assertNull(utOut["default"])
    }

    @Test
    fun echConfigIsWrappedAsPemLines() {
        val echBase64 = Base64.getEncoder().encodeToString("fake-ech-config-material-for-test-only".toByteArray())
        val vless = p("ech-1", Protocols.VLESS, fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            FieldKeys.TLS to "true",
            FieldKeys.SNI to "example.com",
            FieldKeys.ECH_CONFIG to echBase64,
            FieldKeys.ECH_QUERY_SERVER_NAME to "cloudflare-ech.com",
        ), groupId = null)
        val result = success(req(profiles = listOf(vless), selected = "ech-1"))
        val outbound = parse(result)["outbounds"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_ech1" }
        val ech = outbound["tls"]!!.jsonObject["ech"]!!.jsonObject
        assertTrue(ech["enabled"]!!.jsonPrimitive.boolean)
        val lines = ech["config"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals("-----BEGIN ECH CONFIGS-----", lines.first())
        assertEquals("-----END ECH CONFIGS-----", lines.last())
        assertEquals(echBase64.take(64), lines[1])
        assertEquals("cloudflare-ech.com", ech["query_server_name"]!!.jsonPrimitive.content)
        // 已经是 PEM 则原样按行输出
        val pem = vless.copy(fields = vless.fields + (FieldKeys.ECH_CONFIG to "-----BEGIN ECH CONFIGS-----\nAAAA\n-----END ECH CONFIGS-----"))
        val out2 = parse(success(req(profiles = listOf(pem), selected = "ech-1")))["outbounds"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_ech1" }
        assertEquals(listOf("-----BEGIN ECH CONFIGS-----", "AAAA", "-----END ECH CONFIGS-----"), out2["tls"]!!.jsonObject["ech"]!!.jsonObject["config"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun dnsRulesOrderAndTargets() {
        val settings = baseSettings().copy(
            dns = baseSettings().dns.copy(
                rules = listOf(
                    DnsRule(id = "d2", type = DnsRuleType.DOMAIN_SUFFIX, value = "example.cn", target = DnsTarget.DIRECT, sortOrder = 2),
                    DnsRule(id = "d1", type = DnsRuleType.DOMAIN, value = "only.example.com", target = DnsTarget.REMOTE, sortOrder = 1),
                    DnsRule(id = "d3", type = DnsRuleType.DOMAIN_KEYWORD, value = "blocked", target = DnsTarget.REJECT, sortOrder = 3),
                    DnsRule(id = "d4", type = DnsRuleType.GEOSITE, value = "cn", target = DnsTarget.DIRECT, sortOrder = 4),
                    DnsRule(id = "d5", type = DnsRuleType.DOMAIN_SUFFIX, value = "off.example.com", target = DnsTarget.REJECT, sortOrder = 0, enabled = false),
                ),
                finalTarget = DnsTarget.REJECT,
            ),
        )
        val result = success(req(profiles = listOf(ss(groupId = null)), settings = settings, availableRuleSets = setOf("geosite-cn")))
        val dns = parse(result)["dns"]!!.jsonObject
        val rules = dns["rules"]!!.jsonArray.map { it.jsonObject }.filterNot { it["domain_suffix"]?.jsonArray?.any { suffix -> suffix.jsonPrimitive.content == "lan" } == true }
        assertEquals("only.example.com", rules[0]["domain"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("dns-remote", rules[0]["server"]!!.jsonPrimitive.content)
        assertEquals("example.cn", rules[1]["domain_suffix"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("dns-direct", rules[1]["server"]!!.jsonPrimitive.content)
        assertEquals("reject", rules[2]["action"]!!.jsonPrimitive.content)
        assertEquals("geosite-cn", rules[3]["rule_set"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("reject", rules[4]["action"]!!.jsonPrimitive.content)
        assertEquals("dns-direct", dns["final"]!!.jsonPrimitive.content)
        assertEquals(listOf("geosite-cn"), result.ruleSetFiles.map { it.tag })
    }

    @Test
    fun ipv6ProxyOnlyExcludesLocalV6AndAllowsV6Dns() {
        val settings = baseSettings().copy(ipv6Mode = Ipv6Mode.PROXY_ONLY)
        val root = parse(success(req(profiles = listOf(ss(groupId = null)), settings = settings)))
        val tun = root["inbounds"]!!.jsonArray.first { it.jsonObject["type"]?.jsonPrimitive?.content == "tun" }.jsonObject
        assertEquals(listOf("fc00::/7", "fe80::/10"), tun["route_exclude_address"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(tun["address"]!!.jsonArray.any { it.jsonPrimitive.content == "fdfe:dcba:9876::1/126" })
        assertTrue(root["dns"]!!.jsonObject["rules"]!!.jsonArray.none { it.jsonObject["query_type"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content == "AAAA" })
    }

    @Test
    fun ipv6DisabledTunCapturesThenRejectsUlaAndAllIpv6Routes() {
        val settings = baseSettings().copy(ipv6Mode = Ipv6Mode.DISABLED)
        val root = parse(success(req(profiles = listOf(ss(groupId = null)), settings = settings)))
        val tun = root["inbounds"]!!.jsonArray.first { it.jsonObject["type"]?.jsonPrimitive?.content == "tun" }.jsonObject
        assertTrue("IPv6 disabled still assigns a ULA TUN address", tun["address"]!!.jsonArray.any { it.jsonPrimitive.content.startsWith("fdfe:") })
        assertTrue("IPv6 disabled must reject captured v6 inside TUN", root["route"]!!.jsonObject["rules"]!!.jsonArray.any { rule -> rule.jsonObject["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "::/0" } == true && rule.jsonObject["action"]?.jsonPrimitive?.content == "reject" })
        assertFalse("IPv6 must not be excluded to system direct", tun["route_exclude_address"]?.jsonArray?.any { it.jsonPrimitive.content == "::/0" } == true)
    }

    @Test
    fun hysteriaV1AndHysteria2BandwidthAndAuth() {
        val hy1 = p("hy1", Protocols.HYSTERIA, fields = mapOf(FieldKeys.PASSWORD to fakePassword, FieldKeys.OBFS to "xplus", FieldKeys.SNI to "hy.example.com"), groupId = null)
        val root = parse(success(req(profiles = listOf(hy1), selected = "hy1")))
        val ob = root["outbounds"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_hy1" }
        assertEquals(fakePassword, ob["auth_str"]!!.jsonPrimitive.content)
        assertEquals(100, ob["up_mbps"]!!.jsonPrimitive.content.toInt())
        assertEquals(100, ob["down_mbps"]!!.jsonPrimitive.content.toInt())
        assertEquals("xplus", ob["obfs"]!!.jsonPrimitive.content)
        assertTrue(ob["tls"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun wireguardAcceptsDetour() {
        val front = ss(id = "front", groupId = null)
        val wg = p("wg", Protocols.WIREGUARD, server = "203.0.113.9", port = 51820, fields = mapOf(
            FieldKeys.PRIVATE_KEY to fakeKey1,
            FieldKeys.PEER_PUBLIC_KEY to fakeKey2,
            FieldKeys.LOCAL_ADDRESS to "172.16.0.2/32",
        ), groupId = null, detour = "front")
        val result = success(req(profiles = listOf(front, wg), selected = "wg"))
        val endpoint = parse(result)["endpoints"]!!.jsonArray[0].jsonObject
        assertEquals("p_front", endpoint["detour"]!!.jsonPrimitive.content)
    }

    @Test
    fun directModeSkipsNoActiveProfileAndIgnoresRules() {
        val settings = baseSettings(RouteMode.DIRECT).copy(selectedProfileId = null)
        val result = success(req(profiles = emptyList(), rules = listOf(rule("bad", RuleType.DOMAIN, "example.com", OutboundRefs.profile("missing"))), selected = null, settings = settings))
        assertEquals("direct", result.finalTag)
        val rules = parse(result)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val actions = rules.map { it["action"]?.jsonPrimitive?.content }
        val hijackIndex = actions.indexOf("hijack-dns")
        assertTrue("直连模式必须保留 hijack-dns: $actions", hijackIndex >= 0)
        assertTrue("hijack-dns 前只允许 sniff（FakeIP/嗅探启用）: $actions", actions.take(hijackIndex).all { it == "sniff" })
        assertTrue("直连模式下用户规则被忽略（无 domain 规则）: $rules", rules.none { it.containsKey("domain") })
    }

    @Test
    fun profileTagsAreDeterministicAndUnique() {
        val list = listOf(
            ss(id = "abc-123", groupId = null),
            trojan().copy(id = "def_456", groupId = null, detourProfileId = null),
        )
        val result = success(req(profiles = list, selected = "abc-123"))
        assertEquals(mapOf("abc-123" to "p_abc123", "def_456" to "p_def_456"), result.profileTags)
        assertEquals(2, result.profileTags.values.toSet().size)
    }

    @Test
    fun validateReturnsErrors() {
        val errors = ConfigGenerator.validate(req(profiles = listOf(ss(groupId = null)), rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.profile("nope")))))
        assertTrue(errors.any { it.code == "ERROR_MISSING_OUTBOUND" })
        assertTrue(ConfigGenerator.validate(req(profiles = listOf(ss(groupId = null)))).isEmpty())
    }

    // ------------------------------------------------------------ 性能目标
    @Test
    fun thousandProfilesAndRulesUnder500Ms() {
        val profiles = (0 until 1000).map { i ->
            p("p-$i", Protocols.SHADOWSOCKS, server = "node$i.example.com", port = 8000 + (i % 1000), fields = mapOf(
                FieldKeys.METHOD to "aes-256-gcm",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.MUX to "smux",
            ), name = "Node $i", sortOrder = i)
        }
        val groups = (0 until 10).map { g -> ProxyGroup(id = "g-$g", name = "Group $g", type = if (g % 2 == 0) GroupType.SELECTOR else GroupType.URL_TEST, sortOrder = g) }
        val profilesWithGroups = profiles.mapIndexed { i, prof -> prof.copy(groupId = "g-${i % 10}") }
        val rules = (0 until 200).map { i ->
            rule("r-$i", if (i % 3 == 0) RuleType.DOMAIN_SUFFIX else if (i % 3 == 1) RuleType.IP_CIDR else RuleType.PORT,
                when (i % 3) {
                    0 -> "domain$i.example.com"
                    1 -> "198.51.${i % 256}.0/24"
                    else -> "${1000 + i}"
                },
                OutboundRefs.profile("p-${i % 1000}"),
                sortOrder = i,
            )
        }
        val request = req(profiles = profilesWithGroups, groups = groups, rules = rules, selected = "p-0")
        // 预热（JIT）
        val warm = ConfigGenerator.generate(request)
        assertTrue(warm is ConfigResult.Success)
        var best = Long.MAX_VALUE
        repeat(4) {
            val start = System.nanoTime()
            val result = ConfigGenerator.generate(request)
            val elapsed = (System.nanoTime() - start) / 1_000_000
            assertTrue(result is ConfigResult.Success)
            if (elapsed < best) best = elapsed
        }
        println("[perf] generate 1000 profiles + 200 rules + 10 groups: best=${best}ms")
        assertTrue("config generation took ${best}ms, target < 500ms", best < 500)
        val success = success(request)
        assertEquals(207, parse(success)["route"]!!.jsonObject["rules"]!!.jsonArray.size) // 200 user rules + sniff + hijack-dns + 局域网域名直连 + bypassLan + FakeIP 段兜底 reject
    }

    // ------------------------------------------------------------ 审计回归（2026-12 全仓审计）
    @Test
    fun auditHijackDnsUnconditionalInAllModes() {
        val profile = ss(groupId = null)
        val ruleRes = success(req(profiles = listOf(profile), rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.DIRECT))))
        val ruleRules = parse(ruleRes)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val hijack = ruleRules.first { it["action"]?.jsonPrimitive?.content == "hijack-dns" }
        assertEquals("dns", hijack["protocol"]?.jsonPrimitive?.content)
        assertEquals("hijack-dns", ruleRules[1]["action"]?.jsonPrimitive?.content)
        assertEquals("dns", ruleRules[1]["protocol"]?.jsonPrimitive?.content)
        assertEquals("reject", ruleRules[2]["action"]?.jsonPrimitive?.content)
        assertTrue("mixed 后应为局域网域名常驻直连", ruleRules[4].containsKey("domain_suffix"))
        assertTrue("用户规则应排在局域网常驻规则之后", ruleRules[6].containsKey("domain"))

        val globalRes = success(req(profiles = listOf(profile), settings = baseSettings(RouteMode.GLOBAL)))
        val globalRules = parse(globalRes)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertEquals("sniff", globalRules[0]["action"]!!.jsonPrimitive.content)
        assertEquals("hijack-dns", globalRules[1]["action"]!!.jsonPrimitive.content)

        val directRes = success(req(profiles = emptyList(), selected = null, settings = baseSettings(RouteMode.DIRECT)))
        val directRules = parse(directRes)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val directHijack = directRules.firstOrNull { it["action"]?.jsonPrimitive?.content == "hijack-dns" }
        assertNotNull("direct 模式必须无条件 hijack-dns", directHijack)
        assertEquals("dns", directHijack!!["protocol"]?.jsonPrimitive?.content)
        assertTrue(
            "direct 模式 hijack-dns 前只允许 sniff: ${directRules.map { it["action"]?.jsonPrimitive?.content }}",
            directRules.takeWhile { it["action"]?.jsonPrimitive?.content != "hijack-dns" }.all { it["action"]?.jsonPrimitive?.content == "sniff" },
        )
    }

    @Test
    fun auditFakeIpRangeRejectedBeforeBypassLanAndCarvedOutOfRouteExclude() {
        val settings = baseSettings().copy(
            dns = baseSettings().dns.copy(fakeIp = true),
            ipv6Mode = Ipv6Mode.PROXY_ONLY,
        )
        val res = success(req(profiles = listOf(ss(groupId = null)), settings = settings))
        val root = parse(res)
        val rules = root["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val fakeIndex = rules.indexOfFirst { r ->
            r["ip_cidr"]?.jsonArray?.map { it.jsonPrimitive.content }?.containsAll(listOf("198.18.0.0/15", "fc00::/18")) == true
        }
        val privateIndex = rules.indexOfFirst { r ->
            r["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "10.0.0.0/8" } == true &&
                r["outbound"]?.jsonPrimitive?.content == "direct" && r["port"] == null
        }
        assertTrue("FakeIP 段 REJECT 规则必须在 bypassLan 之前", fakeIndex >= 0 && privateIndex > fakeIndex)
        assertEquals("reject", rules[fakeIndex]["action"]!!.jsonPrimitive.content)
        assertNull("FakeIP 段兜底规则不能带 outbound", rules[fakeIndex]["outbound"])

        val globalSettings = settings.copy(routeMode = RouteMode.GLOBAL)
        val globalRules = parse(success(req(profiles = listOf(ss(groupId = null)), settings = globalSettings)))["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val gFake = globalRules.indexOfFirst { it["ip_cidr"] != null }
        assertEquals("全局模式也要 FakeIP 段 REJECT", 2, gFake)
        assertTrue(
            "全局模式统一不生成 bypassLan 直连规则",
            globalRules.none { r ->
                r["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "10.0.0.0/8" } == true &&
                    r["outbound"]?.jsonPrimitive?.content == "direct" && r["port"] == null
            },
        )
        val globalPrivateDns = globalRules.single { it["port"]?.jsonArray?.map { port -> port.jsonPrimitive.content } == listOf("53") }
        assertEquals("私网 DNS 53 保护仍常驻全局模式", "direct", globalPrivateDns["outbound"]!!.jsonPrimitive.content)
        assertEquals("reject", globalRules[gFake]["action"]!!.jsonPrimitive.content)

        val tun = root["inbounds"]!!.jsonArray.map { it.jsonObject }.first { it["type"]!!.jsonPrimitive.content == "tun" }
        val exclude = tun["route_exclude_address"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertFalse("FakeIP 段不能被排除出 TUN", exclude.contains("fc00::/18"))
        assertFalse("不能整段排除 fc00::/7 把 FakeIP 也排除", exclude.contains("fc00::/7"))
        assertTrue(exclude.contains("fd00::/8"))
        assertTrue(exclude.contains("fe80::/10"))
    }

    @Test
    fun fakeIpRangeRejectedBeforeUserRulesInEveryRouteModeAndFakeIpState() {
        for (mode in RouteMode.values()) {
            for (fakeIp in listOf(false, true)) {
                val label = "sing-box $mode fakeIp=$fakeIp"
                val base = baseSettings(mode)
                val settings = base.copy(
                    bypassLan = true,
                    bypassCn = false,
                    dns = base.dns.copy(fakeIp = fakeIp),
                )
                val userRule = rule("r-fake-proxy", RuleType.IP_CIDR, "198.18.0.0/15", OutboundRefs.PROXY)
                val result = success(req(profiles = listOf(ss(groupId = null)), rules = listOf(userRule), settings = settings))
                val rules = parse(result)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
                val actions = rules.map { it["action"]?.jsonPrimitive?.content }
                assertEquals("$label 规则顺序应为 sniff→hijack-dns→reject：$actions", listOf("sniff", "hijack-dns", "reject"), actions.take(3))
                val rejectRule = rules[2]
                assertTrue(
                    "$label FakeIP 兜底必须覆盖三内核假 IP 段：$rejectRule",
                    rejectRule["ip_cidr"]!!.jsonArray.map { it.jsonPrimitive.content }
                        .containsAll(listOf("198.18.0.0/15", "fc00::/18", "2001:2::/48")),
                )
                assertNull("$label FakeIP 兜底规则不能带 outbound", rejectRule["outbound"])
                val firstFakeMatch = rules.indexOfFirst { r ->
                    r["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "198.18.0.0/15" } == true
                }
                assertEquals("$label 第一条命中 198.18.0.0/15 的规则必须是兜底 REJECT", 2, firstFakeMatch)
                if (mode == RouteMode.RULE) {
                    // 用户 IP-CIDR 假 IP 段规则即使在后面，也不能抢在兜底 REJECT 前把假 IP 发给节点。
                    assertTrue(
                        "$label 用户规则应在兜底 REJECT 之后：$actions",
                        rules.drop(3).any { r ->
                            r["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "198.18.0.0/15" } == true
                        },
                    )
                } else {
                    assertTrue(
                        "$label 直连/全局模式不得生成用户假 IP 规则",
                        rules.none { r ->
                            r["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "198.18.0.0/15" } == true &&
                                r["outbound"] != null
                        },
                    )
                }
                if (fakeIp) {
                    val dns = parse(result)["dns"]!!.jsonObject
                    assertTrue(
                        "$label FakeIP 开启时必须保留 fakeip DNS 服务（映射还原在规则匹配前完成，映射连接不会被 REJECT 误伤）",
                        dns["servers"]!!.jsonArray.any { it.jsonObject["type"]?.jsonPrimitive?.content == "fakeip" },
                    )
                }
            }
        }
    }

    @Test
    fun auditGlobalModeOmitsBypassLanAndDirectModeHasNoUrlTest() {
        val global = success(req(profiles = listOf(ss(groupId = null)), settings = baseSettings(RouteMode.GLOBAL)))
        val grules = parse(global)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        // 三核统一：全局模式不生成 bypassLan（此前 sing-box 生成、Mihomo 不生成，语义不一致）。
        assertTrue(grules.none { r ->
            r["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "10.0.0.0/8" } == true &&
                r["outbound"]?.jsonPrimitive?.content == "direct" && r["port"] == null
        })
        val ruleMode = success(req(profiles = listOf(ss(groupId = null)), settings = baseSettings(RouteMode.RULE)))
        val rrules = parse(ruleMode)["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(rrules.any { r ->
            r["ip_cidr"]?.jsonArray?.any { it.jsonPrimitive.content == "10.0.0.0/8" } == true &&
                r["outbound"]?.jsonPrimitive?.content == "direct"
        })

        val direct = success(req(profiles = listOf(ss(groupId = null)), settings = baseSettings(RouteMode.DIRECT)))
        assertTrue(parse(direct)["outbounds"]!!.jsonArray.none { it.jsonObject["tag"]?.jsonPrimitive?.content == "yuy_auto" })
        val rule = success(req(profiles = listOf(ss(groupId = null))))
        assertTrue(parse(rule)["outbounds"]!!.jsonArray.none { it.jsonObject["tag"]?.jsonPrimitive?.content == "yuy_auto" })
    }

    @Test
    fun auditDirectDnsStrategyFollowsIpv6Mode() {
        val enabled = success(req(profiles = emptyList(), selected = null, settings = baseSettings(RouteMode.DIRECT).copy(ipv6Mode = Ipv6Mode.ENABLED)))
        assertEquals("prefer_ipv4", parse(enabled)["dns"]!!.jsonObject["strategy"]!!.jsonPrimitive.content)
        val disabled = success(req(profiles = emptyList(), selected = null, settings = baseSettings(RouteMode.DIRECT).copy(ipv6Mode = Ipv6Mode.DISABLED)))
        assertEquals("ipv4_only", parse(disabled)["dns"]!!.jsonObject["strategy"]!!.jsonPrimitive.content)
    }

    @Test
    fun auditDoTAndDoQDefaultPortsAre853() {
        val base = baseSettings()
        val tlsSettings = base.copy(dns = base.dns.copy(remote = DnsServerConfig(protocol = DnsProtocol.TLS, host = "dns.example.com", port = 0, detour = DnsDetour.PROXY)))
        val tlsRes = success(req(profiles = listOf(ss(groupId = null)), settings = tlsSettings))
        val tlsRemote = parse(tlsRes)["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]!!.jsonPrimitive.content == "dns-remote" }
        assertEquals("tls", tlsRemote["type"]!!.jsonPrimitive.content)
        assertEquals(853, tlsRemote["server_port"]!!.jsonPrimitive.content.toInt())

        val quicSettings = base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(protocol = DnsProtocol.QUIC, port = 0)))
        val quicRes = success(req(profiles = listOf(ss(groupId = null)), settings = quicSettings))
        val quicRemote = parse(quicRes)["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]!!.jsonPrimitive.content == "dns-remote" }
        assertEquals("quic", quicRemote["type"]!!.jsonPrimitive.content)
        assertEquals(853, quicRemote["server_port"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun auditUnsupportedReasonProfileIsRejectedAtGeneration() {
        val p = ss(groupId = null).copy(unsupportedReason = "XHTTP 传输不受 sing-box 1.14.11 支持")
        val errs = failure(req(profiles = listOf(p), selected = p.id))
        assertTrue(codes(errs).contains("UNSUPPORTED_FEATURE"))
    }

    @Test
    fun auditTransitiveDetourFailurePropagatesNotFallbackToDirect() {
        val a = ss(id = "a", groupId = null).copy(detourProfileId = "ghost")
        val b = ss(id = "b", groupId = null).copy(detourProfileId = "a")
        val c = ss(id = "c", groupId = null).copy(detourProfileId = "b")
        val errs = failure(req(profiles = listOf(a, b, c), selected = "c"))
        assertTrue(codes(errs).contains("MISSING_DETOUR"))
        assertTrue(errs.none { it.message.contains("direct") || it.message.contains("直连") })
    }

    @Test
    fun auditLanShareWithoutAuthIsError() {
        val settings = baseSettings().copy(lanShareEnabled = true, lanUsername = "", lanPassword = "")
        val errs = failure(req(profiles = listOf(ss(groupId = null)), settings = settings))
        assertTrue(codes(errs).contains("LAN_NO_AUTH"))
    }

    @Test
    fun auditLanShareWithoutLocalMixedWarnsWithoutBlocking() {
        // 1.0.16 #4：lanShare 开但 localMixed 关（无本地监听）→ 三核统一 WARN，不阻断；
        // 也不能因为「没有账号密码」把整份配置拦成 error（此时根本没有本地入站）。
        val settings = baseSettings().copy(
            localMixedEnabled = false,
            lanShareEnabled = true,
            lanUsername = "",
            lanPassword = "",
        )
        val res = success(req(profiles = listOf(ss(groupId = null)), settings = settings))
        assertTrue(
            "应给 LAN_SHARE_NO_INBOUND warning：${res.warnings}",
            res.warnings.any {
                it.code == "LAN_SHARE_NO_INBOUND" &&
                    it.path == "settings.lanShareEnabled" &&
                    it.message.contains("lanShare 开启但本地入站未启用，无本地监听")
            },
        )
        assertTrue("无本地监听时不应报 LAN_NO_AUTH：${res.warnings}", res.warnings.none { it.code == "LAN_NO_AUTH" })
        val inbounds = parse(res)["inbounds"]!!.jsonArray.map { it.jsonObject }
        assertTrue(
            "无本地监听时不应生成 mixed-in 入站：$inbounds",
            inbounds.none { it["tag"]?.jsonPrimitive?.content == "mixed-in" },
        )
    }

    @Test
    fun auditLocalMixedWarningVmessCipherCertPinAndWgBareIp() {
        val local = success(req(profiles = listOf(ss(groupId = null))))
        assertTrue(local.warnings.any { it.code == "LOCAL_MIXED_OPEN" })

        val vmess = p("v", Protocols.VMESS, port = 443, fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            "cipher" to "aes-128-gcm",
            FieldKeys.SECURITY to "tls",
            FieldKeys.TLS to "true",
            FieldKeys.SNI to "v.example.com",
        ), groupId = null)
        val vres = success(req(profiles = listOf(vmess), selected = "v"))
        val vout = parse(vres)["outbounds"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_v" }
        assertEquals("aes-128-gcm", vout["security"]!!.jsonPrimitive.content)

        val baseReality = vlessReality(groupId = null)
        val pinned = baseReality.copy(fields = baseReality.fields + (FieldKeys.CERT_PIN_SHA256 to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        val pres = success(req(profiles = listOf(pinned), selected = pinned.id))
        val pout = parse(pres)["outbounds"]!!.jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_vless1" }
        val tls = pout["tls"]!!.jsonObject
        assertEquals(listOf("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="), tls["certificate_public_key_sha256"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("chrome", tls["utls"]!!.jsonObject["fingerprint"]!!.jsonPrimitive.content)

        val wg = p("wg", Protocols.WIREGUARD, server = "203.0.113.9", port = 51820, fields = mapOf(
            FieldKeys.PRIVATE_KEY to fakeKey1,
            FieldKeys.PEER_PUBLIC_KEY to fakeKey2,
            FieldKeys.LOCAL_ADDRESS to "172.16.0.2,fd00::2",
        ), groupId = null)
        val wres = success(req(profiles = listOf(wg), selected = "wg"))
        val ep = parse(wres)["endpoints"]!!.jsonArray[0].jsonObject
        assertEquals(listOf("172.16.0.2/32", "fd00::2/128"), ep["address"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun auditTuicAndAnyTlsCertPinIsWrittenToSingBoxTls() {
        val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val tuic = p("tuic", Protocols.TUIC, port = 443, fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            FieldKeys.PASSWORD to fakePassword,
            FieldKeys.SNI to "tuic.example.com",
            FieldKeys.FINGERPRINT to "chrome",
            FieldKeys.CERT_PIN_SHA256 to pin,
        ), groupId = null)
        val anytls = p("anytls", Protocols.ANYTLS, port = 443, fields = mapOf(
            FieldKeys.PASSWORD to fakePassword,
            FieldKeys.SNI to "any.example.com",
            FieldKeys.FINGERPRINT to "firefox",
            FieldKeys.CERT_PIN_SHA256 to pin,
        ), groupId = null)

        val result = success(req(profiles = listOf(tuic, anytls), selected = "tuic"))
        val outbounds = parse(result)["outbounds"]!!.jsonArray.map { it.jsonObject }
        for (id in listOf("p_tuic", "p_anytls")) {
            val tls = outbounds.first { it["tag"]?.jsonPrimitive?.content == id }["tls"]!!.jsonObject
            assertEquals(
                "certificate_public_key_sha256 must list the pin for $id",
                listOf(pin),
                tls["certificate_public_key_sha256"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
        }
        val tuicTls = outbounds.first { it["tag"]?.jsonPrimitive?.content == "p_tuic" }["tls"]!!.jsonObject
        assertEquals("chrome", tuicTls["utls"]!!.jsonObject["fingerprint"]!!.jsonPrimitive.content)
        val anyTlsTls = outbounds.first { it["tag"]?.jsonPrimitive?.content == "p_anytls" }["tls"]!!.jsonObject
        assertEquals("firefox", anyTlsTls["utls"]!!.jsonObject["fingerprint"]!!.jsonPrimitive.content)
    }

    @Test
    fun hopIntervalIsNormalizedBeforeOutputAndRequiresServerPorts() {
        val hy2 = p("hy2", Protocols.HYSTERIA2, fields = mapOf(
            FieldKeys.PASSWORD to fakePassword,
            FieldKeys.SERVER_PORTS to "443,20000-30000",
            FieldKeys.HOP_INTERVAL to "30",
        ), groupId = null)
        val out = parse(success(req(profiles = listOf(hy2), selected = "hy2")))["outbounds"]!!
            .jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_hy2" }
        assertEquals("30s", out["hop_interval"]!!.jsonPrimitive.content)
        assertEquals(listOf("443:443", "20000:30000"), out["server_ports"]!!.jsonArray.map { it.jsonPrimitive.content })

        val hy1 = p("hy1", Protocols.HYSTERIA, fields = mapOf(
            FieldKeys.PASSWORD to fakePassword,
            FieldKeys.SERVER_PORTS to "443",
            FieldKeys.HOP_INTERVAL to " 30 S ",
        ), groupId = null)
        val out1 = parse(success(req(profiles = listOf(hy1), selected = "hy1")))["outbounds"]!!
            .jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_hy1" }
        assertEquals("30s", out1["hop_interval"]!!.jsonPrimitive.content)

        val hopWithoutPorts = p("hop", Protocols.HYSTERIA2, fields = mapOf(
            FieldKeys.PASSWORD to fakePassword,
            FieldKeys.HOP_INTERVAL to "30s",
        ), groupId = null)
        val missingPorts = failure(req(profiles = listOf(hopWithoutPorts), selected = "hop"))
        assertTrue(missingPorts.any { it.code == "MISSING_FIELD" && it.path == "profiles[0].fields.serverPorts" })

        val badHop = p("badhop", Protocols.HYSTERIA2, fields = mapOf(
            FieldKeys.PASSWORD to fakePassword,
            FieldKeys.SERVER_PORTS to "443",
            FieldKeys.HOP_INTERVAL to "abc",
        ), groupId = null)
        val badErrors = failure(req(profiles = listOf(badHop), selected = "badhop"))
        assertTrue(badErrors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.hopInterval" })
    }

    @Test
    fun tuicEnumsAndHeartbeatAreValidatedAndNormalized() {
        val tuic = p("tuic", Protocols.TUIC, fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            FieldKeys.PASSWORD to fakePassword,
            FieldKeys.HEARTBEAT to "10",
            FieldKeys.CONGESTION_CONTROL to "BBR",
            FieldKeys.UDP_RELAY_MODE to "Native",
        ), groupId = null)
        val out = parse(success(req(profiles = listOf(tuic), selected = "tuic")))["outbounds"]!!
            .jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_tuic" }
        assertEquals("10s", out["heartbeat"]!!.jsonPrimitive.content)
        assertEquals("bbr", out["congestion_control"]!!.jsonPrimitive.content)
        assertEquals("native", out["udp_relay_mode"]!!.jsonPrimitive.content)
    }

    @Test
    fun invalidProfileFieldValuesAreRejectedWithPrecisePaths() {
        val cases: List<Pair<ProxyProfile, String>> = listOf(
            p("bad-vless-uuid", Protocols.VLESS, fields = mapOf(
                FieldKeys.UUID to "not-a-uuid",
            ), groupId = null) to "profiles[0].fields.uuid",
            p("bad-vmess-uuid", Protocols.VMESS, fields = mapOf(
                FieldKeys.UUID to "1234",
            ), groupId = null) to "profiles[0].fields.uuid",
            p("bad-tuic-uuid", Protocols.TUIC, fields = mapOf(
                FieldKeys.UUID to "not-a-uuid",
                FieldKeys.PASSWORD to fakePassword,
            ), groupId = null) to "profiles[0].fields.uuid",
            p("bad-alterid", Protocols.VMESS, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.ALTER_ID to "abc",
            ), groupId = null) to "profiles[0].fields.alterId",
            p("bad-ss-method", Protocols.SHADOWSOCKS, fields = mapOf(
                FieldKeys.METHOD to "rot13",
                FieldKeys.PASSWORD to fakePassword,
            ), groupId = null) to "profiles[0].fields.method",
            p("bad-ss2022-key", Protocols.SHADOWSOCKS, fields = mapOf(
                FieldKeys.METHOD to "2022-blake3-aes-128-gcm",
                FieldKeys.PASSWORD to "test-password",
            ), groupId = null) to "profiles[0].fields.password",
            p("bad-hy-up", Protocols.HYSTERIA, fields = mapOf(
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.UP_MBPS to "fast",
            ), groupId = null) to "profiles[0].fields.upMbps",
            p("bad-hy2-down", Protocols.HYSTERIA2, fields = mapOf(
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.DOWN_MBPS to "0",
            ), groupId = null) to "profiles[0].fields.downMbps",
            p("bad-tls-bool", Protocols.VLESS, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.TLS to "maybe",
            ), groupId = null) to "profiles[0].fields.tls",
            p("bad-fingerprint", Protocols.VLESS, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.TLS to "true",
                FieldKeys.FINGERPRINT to "netscape",
            ), groupId = null) to "profiles[0].fields.fingerprint",
            p("bad-reality-key", Protocols.VLESS, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.TLS to "true",
                FieldKeys.REALITY to "true",
                FieldKeys.SECURITY to "reality",
                FieldKeys.PUBLIC_KEY to "short",
            ), groupId = null) to "profiles[0].fields.publicKey",
            p("bad-reality-sid", Protocols.VLESS, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.TLS to "true",
                FieldKeys.REALITY to "true",
                FieldKeys.SECURITY to "reality",
                FieldKeys.PUBLIC_KEY to fakeRealityKey,
                FieldKeys.SHORT_ID to "zz",
            ), groupId = null) to "profiles[0].fields.shortId",
            p("bad-cert-pin", Protocols.VLESS, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.TLS to "true",
                FieldKeys.CERT_PIN_SHA256 to "not-base64!!",
            ), groupId = null) to "profiles[0].fields.certPinSha256",
            p("bad-cert-pin-without-tls", Protocols.VLESS, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.CERT_PIN_SHA256 to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            ), groupId = null) to "profiles[0].fields.certPinSha256",
            p("bad-ech", Protocols.VLESS, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.TLS to "true",
                FieldKeys.ECH_CONFIG to "not base64!!",
            ), groupId = null) to "profiles[0].fields.echConfig",
            p("bad-wg-key", Protocols.WIREGUARD, fields = mapOf(
                FieldKeys.PRIVATE_KEY to "short",
                FieldKeys.PEER_PUBLIC_KEY to fakeKey2,
                FieldKeys.LOCAL_ADDRESS to "172.16.0.2/32",
            ), groupId = null) to "profiles[0].fields.privateKey",
            p("bad-wg-reserved-count", Protocols.WIREGUARD, fields = mapOf(
                FieldKeys.PRIVATE_KEY to fakeKey1,
                FieldKeys.PEER_PUBLIC_KEY to fakeKey2,
                FieldKeys.LOCAL_ADDRESS to "172.16.0.2/32",
                FieldKeys.RESERVED to "1,2",
            ), groupId = null) to "profiles[0].fields.reserved",
            p("bad-wg-reserved-range", Protocols.WIREGUARD, fields = mapOf(
                FieldKeys.PRIVATE_KEY to fakeKey1,
                FieldKeys.PEER_PUBLIC_KEY to fakeKey2,
                FieldKeys.LOCAL_ADDRESS to "172.16.0.2/32",
                FieldKeys.RESERVED to "1,2,256",
            ), groupId = null) to "profiles[0].fields.reserved",
            p("bad-wg-keepalive", Protocols.WIREGUARD, fields = mapOf(
                FieldKeys.PRIVATE_KEY to fakeKey1,
                FieldKeys.PEER_PUBLIC_KEY to fakeKey2,
                FieldKeys.LOCAL_ADDRESS to "172.16.0.2/32",
                FieldKeys.PERSISTENT_KEEPALIVE to "always",
            ), groupId = null) to "profiles[0].fields.persistentKeepalive",
            p("bad-ssh-hostkey", Protocols.SSH, fields = mapOf(
                FieldKeys.USERNAME to "tester",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.HOST_KEY to "not-a-key",
            ), groupId = null) to "profiles[0].fields.hostKey",
            p("bad-ssh-version", Protocols.SSH, fields = mapOf(
                FieldKeys.USERNAME to "tester",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.CLIENT_VERSION to "SSH 2.0 with spaces",
            ), groupId = null) to "profiles[0].fields.clientVersion",
            p("bad-tuic-congestion", Protocols.TUIC, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.CONGESTION_CONTROL to "cubic2",
            ), groupId = null) to "profiles[0].fields.congestionControl",
            p("bad-tuic-relay", Protocols.TUIC, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.UDP_RELAY_MODE to "raw",
            ), groupId = null) to "profiles[0].fields.udpRelayMode",
            p("bad-tuic-heartbeat", Protocols.TUIC, fields = mapOf(
                FieldKeys.UUID to fakeUuid,
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.HEARTBEAT to "abc",
            ), groupId = null) to "profiles[0].fields.heartbeat",
            p("bad-http-header", Protocols.HTTP, fields = mapOf(
                FieldKeys.EXTRA_HEADERS to "Bad Header: value",
            ), groupId = null) to "profiles[0].fields.extraHeaders",
            p("bad-socks-version", Protocols.SOCKS, fields = mapOf(
                FieldKeys.SOCKS_VERSION to "6",
            ), groupId = null) to "profiles[0].fields.socksVersion",
        )
        for ((profile, expectedPath) in cases) {
            val errors = failure(req(profiles = listOf(profile), selected = profile.id))
            assertTrue(
                "expected INVALID_FIELD at $expectedPath for ${profile.id}, got " +
                    errors.joinToString { "${it.code}@${it.path}: ${it.message}" },
                errors.any { it.code == "INVALID_FIELD" && it.path == expectedPath },
            )
        }
    }

    @Test
    fun invalidGroupAndSettingsTestFieldsAreRejected() {
        val good = ss(groupId = null)
        val badGroup = ProxyGroup(
            id = "g",
            name = "G",
            type = GroupType.URL_TEST,
            testUrl = "ftp://example.com/204",
            testIntervalSeconds = 5,
            toleranceMs = -1,
        )
        // 被规则引用：参数错误（testUrl 格式 / 间隔下限 / 容差负数）是 error，阻断生成。
        val referenced = req(
            profiles = listOf(good),
            groups = listOf(badGroup),
            rules = listOf(
                RouteRule(
                    id = "r-g",
                    type = RuleType.DOMAIN_SUFFIX,
                    value = "example.com",
                    outbound = OutboundRefs.group("g"),
                ),
            ),
            selected = good.id,
        )
        val groupErrors = failure(referenced)
        assertTrue(groupErrors.any { it.code == "INVALID_FIELD" && it.path == "groups[0].testUrl" })
        assertTrue(groupErrors.any { it.code == "INVALID_FIELD" && it.path == "groups[0].testIntervalSeconds" })
        assertTrue(groupErrors.any { it.code == "INVALID_FIELD" && it.path == "groups[0].toleranceMs" })

        // 1.0.16 F 线 30：未被规则/选中项引用的组参数错误只 warning（不阻断生成，该组被跳过不写出站）。
        val unreferenced = success(req(profiles = listOf(good), groups = listOf(badGroup), selected = good.id))
        assertTrue(
            unreferenced.warnings.any { it.code == "GROUP_PARAM_INVALID" && it.path == "groups[0].testUrl" },
        )

        val badSettings = baseSettings().copy(testUrl = "ftp://example.com/204")
        val settingsErrors = failure(req(profiles = listOf(good), selected = good.id, settings = badSettings))
        assertTrue(settingsErrors.any { it.code == "INVALID_FIELD" && it.path == "settings.testUrl" })
    }

    @Test
    fun vmessSecurityTlsWithoutCipherFallsBackToAutoAndKeepsTls() {
        // Clash 解析把 transport security 存进 fields.security=tls，且没有 cipher 字段。
        val vmess = p("vmess-tls", Protocols.VMESS, port = 443, fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            FieldKeys.SECURITY to "tls",
            FieldKeys.SNI to "vm.example.com",
        ), groupId = null)
        val out = parse(success(req(profiles = listOf(vmess), selected = "vmess-tls")))["outbounds"]!!
            .jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_vmesstls" }
        assertEquals("auto", out["security"]!!.jsonPrimitive.content)
        assertEquals("vm.example.com", out["tls"]!!.jsonObject["server_name"]!!.jsonPrimitive.content)
        assertTrue(out["tls"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)

        // security=reality 同样不是 cipher，按 auto 处理且不因 cipher 校验失败。
        val reality = p("vmess-reality", Protocols.VMESS, port = 443, fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            FieldKeys.SECURITY to "reality",
            FieldKeys.TLS to "true",
            FieldKeys.REALITY to "true",
            FieldKeys.PUBLIC_KEY to fakeRealityKey,
            FieldKeys.SNI to "www.example.com",
        ), groupId = null)
        val rOut = parse(success(req(profiles = listOf(reality), selected = "vmess-reality")))["outbounds"]!!
            .jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_vmessreality" }
        assertEquals("auto", rOut["security"]!!.jsonPrimitive.content)
        assertTrue(rOut["tls"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)

        // 合法 cipher 字段仍然生效；显式 cipher 非法值仍必须报 INVALID_FIELD。
        val withCipher = p("vmess-cipher", Protocols.VMESS, port = 443, fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            "cipher" to "aes-128-gcm",
            FieldKeys.SECURITY to "tls",
        ), groupId = null)
        val cOut = parse(success(req(profiles = listOf(withCipher), selected = "vmess-cipher")))["outbounds"]!!
            .jsonArray.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "p_vmesscipher" }
        assertEquals("aes-128-gcm", cOut["security"]!!.jsonPrimitive.content)

        val badCipher = p("vmess-bad-cipher", Protocols.VMESS, port = 443, fields = mapOf(
            FieldKeys.UUID to fakeUuid,
            "cipher" to "rot13",
        ), groupId = null)
        val badErrors = failure(req(profiles = listOf(badCipher), selected = "vmess-bad-cipher"))
        assertTrue(badErrors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.cipher" })
    }

    @Test
    fun selectedProfileBelongingToChainGroupIsRejectedInsteadOfDanglingFinalTag() {
        val chain = ProxyGroup(
            id = "chain-1",
            name = "链式组",
            type = GroupType.CHAIN,
            members = listOf("a", "b"),
        )
        val a = ss(id = "a", groupId = "chain-1")
        val b = trojan().copy(id = "b", groupId = "chain-1")
        val errors = failure(req(profiles = listOf(a, b), groups = listOf(chain), selected = "a"))
        assertTrue(
            "expected CHAIN_SELECTED_BY_MEMBER, got " + errors.joinToString { "${it.code}@${it.path}" },
            errors.any {
                it.code == "CHAIN_SELECTED_BY_MEMBER" &&
                    it.path == "profiles[0].groupId" &&
                    it.message.contains("链式分组")
            },
        )
        // 不能静默成功，也不能把 final 落到节点自身出站。
        assertTrue(
            ConfigGenerator.generate(req(profiles = listOf(a, b), groups = listOf(chain), selected = "a"))
                is ConfigResult.Failure,
        )
    }

}
