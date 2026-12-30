package com.yuybox.core.config

import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.LogLevel
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C 线 1.0.16：Xray 生成器硬 bug 回归（14）。
 * 只做纯 JVM 生成 + JSON 结构断言，不运行 xray 二进制。
 */
class XrayGeneratorHardBugTest {
    private val vless = EngineFixtures.profile(
        id = "node-vless",
        type = Protocols.VLESS,
        port = 443,
        fields = mapOf(
            FieldKeys.UUID to EngineFixtures.FAKE_UUID,
            FieldKeys.TLS to "true",
            FieldKeys.SNI to "edge.example.com",
        ),
        name = "VLESS",
    )

    private fun success(request: ConfigRequest): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, KernelEngine.XRAY)
        assertTrue("Xray 应生成成功：$result", result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    private fun failure(request: ConfigRequest): EngineConfigResult.Failure {
        val result = EngineConfigs.generate(request, KernelEngine.XRAY)
        assertTrue("Xray 应生成失败：$result", result is EngineConfigResult.Failure)
        return result as EngineConfigResult.Failure
    }

    private fun root(success: EngineConfigResult.Success): JsonObject =
        Json.parseToJsonElement(success.content).jsonObject

    private fun rules(root: JsonObject): List<JsonObject> =
        root["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }

    private fun outbounds(root: JsonObject): Map<String, JsonObject> =
        root["outbounds"]!!.jsonArray.map { it.jsonObject }.associateBy { it["tag"]!!.jsonPrimitive.content }

    @Test fun flatClientSettingsKeepCredentialsAndTransportSeparate() {
        val password = mapOf(FieldKeys.PASSWORD to EngineFixtures.FAKE_PASSWORD)
        val auth = password + (FieldKeys.USERNAME to "tester")
        val clients = mapOf(
            Protocols.VLESS to vless.fields,
            Protocols.VMESS to mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, "cipher" to "aes-128-gcm"),
            Protocols.TROJAN to password,
            Protocols.SHADOWSOCKS to password + (FieldKeys.METHOD to "aes-128-gcm"),
            Protocols.SOCKS to auth,
            Protocols.HTTP to auth,
        )
        for ((protocol, fields) in clients) {
            val profile = EngineFixtures.profile("flat", protocol, fields = fields)
            val outbound = outbounds(root(success(EngineFixtures.request(listOf(profile))))).getValue("p_flat")
            val settings = outbound.getValue("settings").jsonObject
            assertTrue(settings.keys.intersect(setOf("vnext", "servers", "users", "alterId")).isEmpty())
            assertFalse("proxySettings" in outbound)
            assertEquals(profile.server, settings.getValue("address").jsonPrimitive.content)
            assertEquals(profile.port.toString(), settings.getValue("port").jsonPrimitive.content)
            if (fields.containsKey(FieldKeys.UUID)) assertEquals(EngineFixtures.FAKE_UUID, settings.getValue("id").jsonPrimitive.content)
            if (fields == auth) assertEquals("tester", settings.getValue("user").jsonPrimitive.content)
            if (fields.containsKey(FieldKeys.PASSWORD)) {
                val key = if (fields == auth) "pass" else "password"
                assertEquals(EngineFixtures.FAKE_PASSWORD, settings.getValue(key).jsonPrimitive.content)
            }
        }
    }

    @Test fun rejectLegacyVmessAndInvalidVlessKeySegmentsBeforeStartup() {
        val valid = EngineFixtures.FAKE_VLESS_ENCRYPTION
        for (invalid in listOf(valid.substringBeforeLast('.') + ".abc", "$valid=", "$valid.abc")) {
            val candidate = vless.copy(fields = vless.fields + (FieldKeys.ENCRYPTION to invalid))
            assertTrue(failure(EngineFixtures.request(listOf(candidate))).errors.any { it.path.endsWith(".encryption") })
        }
        for (extra in listOf(FieldKeys.ALTER_ID to "1", "cipher" to "zero")) {
            val candidate = EngineFixtures.profile("legacy", Protocols.VMESS, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, extra))
            assertTrue(failure(EngineFixtures.request(listOf(candidate))).errors.any { it.code == "INVALID_FIELD" })
        }
    }

    private fun wireGuard(id: String = "wg", extra: Map<String, String> = emptyMap()) = EngineFixtures.profile(
        id = id, type = Protocols.WIREGUARD, server = "198.51.100.50", port = 51820,
        fields = mapOf(FieldKeys.PRIVATE_KEY to "private-key-placeholder", FieldKeys.PEER_PUBLIC_KEY to "peer-key-placeholder",
            FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32") + extra,
    )

    @Test
    fun guardedAppRulesPreserveSortOrderAndRestrictIdentityToTun() {
        val request = EngineFixtures.request(
            profiles = listOf(vless, vless.copy(id = "selected", name = "selected")),
            rules = listOf(
                EngineFixtures.rule("package", RuleType.PACKAGE, "org.example.one, org.example.two", OutboundRefs.profile("selected"), sortOrder = 2),
                EngineFixtures.rule("uid", RuleType.UID, "10125", OutboundRefs.DIRECT, sortOrder = 3),
                EngineFixtures.rule("port", RuleType.PORT, "5333", OutboundRefs.BLOCK, sortOrder = 1),
                EngineFixtures.rule("deny", RuleType.UID, "10126", OutboundRefs.BLOCK, sortOrder = 4),
            ),
        ).copy(packageUidMap = mapOf("org.example.one" to 10123, "org.example.two" to 10124))
        val result = success(request)
        val routes = rules(root(result))
        val apps = routes.filter { "user" in it }
        assertEquals(listOf("yuy-app-PACKAGE-0", "yuy-app-UID-1", "yuy-app-UID-3"), apps.map { it["ruleTag"]!!.jsonPrimitive.content })
        assertEquals(listOf("p_selected", "direct", "block"), apps.map { it["outboundTag"]!!.jsonPrimitive.content })
        assertEquals(listOf("yuy-uid-10123", "yuy-uid-10124", "yuy-uid-10125", "yuy-uid-10126"),
            apps.flatMap { r -> r["user"]!!.jsonArray.map { it.jsonPrimitive.content } })
        assertTrue(apps.all { it["inboundTag"]!!.jsonArray.single().jsonPrimitive.content == "tun-in" })
        assertEquals("5333", routes[routes.indexOf(apps.first()) - 1]["port"]!!.jsonPrimitive.content)
        assertFalse(result.warnings.any { it.code == "XRAY_APP_RULE_TO_VPN" })

        val unresolved = request.copy(packageUidMap = mapOf("org.example.one" to 10123))
        assertTrue(failure(unresolved).errors.any { it.path == "rules[0].value" })
        val missing = request.rules.first().copy(outbound = OutboundRefs.profile("missing"))
        assertTrue(failure(request.copy(rules = listOf(missing))).errors.any { it.path == "rules[0].outbound" })
    }

    @Test
    fun protocolRuleWritesProtocolArrayInsteadOfNetwork() {
        val request = EngineFixtures.request(
            profiles = listOf(vless),
            rules = listOf(EngineFixtures.rule("r-proto", RuleType.PROTOCOL, "tls,quic", OutboundRefs.DIRECT)),
            selected = vless.id,
        )
        val rule = rules(root(success(request))).firstOrNull { r ->
            r["protocol"]?.jsonArray?.any { it.jsonPrimitive.content == "tls" } == true
        }
        assertTrue("PROTOCOL 规则必须写 protocol 数组", rule != null)
        assertEquals(listOf("tls", "quic"), rule!!["protocol"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull("不能再误写 network 字段", rule["network"])
    }

    @Test
    fun inboundRuleValuesAreValidated() {
        val bad = EngineFixtures.request(
            profiles = listOf(vless),
            rules = listOf(EngineFixtures.rule("r-in", RuleType.INBOUND, "bogus-inbound", OutboundRefs.DIRECT)),
            selected = vless.id,
        )
        val errors = failure(bad).errors
        assertTrue("未知 INBOUND 值必须报错：$errors", errors.any { it.code == "ERROR_INVALID_RULE" && it.path == "rules[0].value" })

        val ok = EngineFixtures.request(
            profiles = listOf(vless),
            rules = listOf(EngineFixtures.rule("r-in", RuleType.INBOUND, "tun-in,mixed-in", OutboundRefs.DIRECT)),
            selected = vless.id,
        )
        val rule = rules(root(success(ok))).firstOrNull { r ->
            r["inboundTag"]?.jsonArray?.any { it.jsonPrimitive.content == "tun-in" } == true
        }
        assertEquals(listOf("tun-in", "mixed-in"), rule!!["inboundTag"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun wireGuardEndpointAndDnsIpv6AddressesAreBracketed() {
        val wg = EngineFixtures.profile(
            id = "wg-ipv6",
            type = Protocols.WIREGUARD,
            server = "2400:3200::1",
            port = 51820,
            fields = mapOf(
                FieldKeys.PRIVATE_KEY to "private-key-placeholder",
                FieldKeys.PEER_PUBLIC_KEY to "peer-public-key-placeholder",
                FieldKeys.LOCAL_ADDRESS to "fd00::2/128",
                FieldKeys.RESERVED to "1,2,3",
            ),
        )
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(
            dns = base.dns.copy(
                remote = DnsServerConfig(DnsProtocol.HTTPS, "2400:3200::1", 443, "/dns-query", DnsDetour.PROXY),
                direct = DnsServerConfig(DnsProtocol.TCP, "2400:3200::1", 853, "", DnsDetour.DIRECT),
            ),
        )
        val request = EngineFixtures.request(profiles = listOf(wg), selected = wg.id, settings = settings)
        val root = root(success(request))
        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        val wgOut = outbounds.first { it["tag"]?.jsonPrimitive?.content == "p_wgipv6" }
        val endpoint = wgOut["settings"]!!.jsonObject["peers"]!!.jsonArray[0].jsonObject["endpoint"]!!.jsonPrimitive.content
        assertEquals("[2400:3200::1]:51820", endpoint)
        val servers = root["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
        val addresses = servers.mapNotNull { it["address"]?.jsonPrimitive?.content }
        assertTrue("DoH IPv6 必须加方括号：$addresses", addresses.any { it == "https://[2400:3200::1]:443/dns-query" })
        assertTrue("TCP DNS IPv6 必须加方括号：$addresses", addresses.any { it == "tcp://[2400:3200::1]:853" })
        assertTrue("不能出现未加括号的 IPv6 URL：$addresses", addresses.none { it.contains("//2400:") })
    }

    @Test
    fun wireGuardAllowedIpsFollowsIpv6Mode() {
        fun run(mode: Ipv6Mode): List<String> {
            val wg = EngineFixtures.profile(
                id = "wg-ipv6-mode",
                type = Protocols.WIREGUARD,
                server = "198.51.100.50",
                port = 51820,
                fields = mapOf(
                    FieldKeys.PRIVATE_KEY to "private-key-placeholder",
                    FieldKeys.PEER_PUBLIC_KEY to "peer-public-key-placeholder",
                    FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32",
                ),
            )
            val base = EngineFixtures.baseSettings()
            val request = EngineFixtures.request(
                profiles = listOf(wg), selected = wg.id,
                settings = base.copy(ipv6Mode = mode),
            )
            val out = outbounds(root(success(request))).getValue("p_wgipv6mode")
            return out["settings"]!!.jsonObject["peers"]!!.jsonArray[0].jsonObject["allowedIPs"]!!.jsonArray.map { it.jsonPrimitive.content }
        }
        assertTrue("IPv6 开启应允许 ::/0", "::/0" in run(Ipv6Mode.ENABLED))
        assertFalse("IPv6 关闭不应写 ::/0", "::/0" in run(Ipv6Mode.DISABLED))
    }

    @Test
    fun wireGuardReservedOutOfRangeIsRejected() {
        val wg = EngineFixtures.profile(
            id = "wg-bad-reserved",
            type = Protocols.WIREGUARD,
            server = "198.51.100.50",
            port = 51820,
            fields = mapOf(
                FieldKeys.PRIVATE_KEY to "private-key-placeholder",
                FieldKeys.PEER_PUBLIC_KEY to "peer-public-key-placeholder",
                FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32",
                FieldKeys.RESERVED to "1,2,256",
            ),
        )
        val errors = failure(EngineFixtures.request(profiles = listOf(wg), selected = wg.id)).errors
        assertTrue("reserved 越界必须报错：$errors", errors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.reserved" })
    }

    @Test
    fun vmessInvalidCipherAndAlterIdAreRejectedNotSilentlyRewritten() {
        val badCipher = EngineFixtures.profile(
            id = "vmess-c",
            type = Protocols.VMESS,
            port = 443,
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, "cipher" to "rot13"),
        )
        val cipherErrors = failure(EngineFixtures.request(profiles = listOf(badCipher), selected = badCipher.id)).errors
        assertTrue("非法 cipher 必须报错：$cipherErrors", cipherErrors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.cipher" })

        val badAlter = EngineFixtures.profile(
            id = "vmess-a",
            type = Protocols.VMESS,
            port = 443,
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.ALTER_ID to "abc"),
        )
        val alterErrors = failure(EngineFixtures.request(profiles = listOf(badAlter), selected = badAlter.id)).errors
        assertTrue("非法 alterId 必须报错：$alterErrors", alterErrors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.alterId" })
    }

    @Test
    fun realityPublicKeyRequiredAndFingerprintWhitelisted() {
        val noKey = EngineFixtures.profile(
            id = "reality-no-key",
            type = Protocols.VLESS,
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to EngineFixtures.FAKE_UUID,
                FieldKeys.REALITY to "true",
                FieldKeys.SNI to "www.example.com",
            ),
        )
        val errors = failure(EngineFixtures.request(profiles = listOf(noKey), selected = noKey.id)).errors
        assertTrue("Reality 缺 publicKey 必须报错：$errors", errors.any { it.code == "MISSING_FIELD" && it.path == "profiles[0].fields.publicKey" })

        val badFp = EngineFixtures.profile(
            id = "reality-bad-fp",
            type = Protocols.VLESS,
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to EngineFixtures.FAKE_UUID,
                FieldKeys.REALITY to "true",
                FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
                FieldKeys.SNI to "www.example.com",
                FieldKeys.FINGERPRINT to "netscape",
            ),
        )
        val fpErrors = failure(EngineFixtures.request(profiles = listOf(badFp), selected = badFp.id)).errors
        assertTrue("非法 fingerprint 必须报错：$fpErrors", fpErrors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.fingerprint" })
    }

    @Test
    fun tlsAndRealitySniFallBackToHostUnified() {
        val tlsHost = EngineFixtures.profile(
            id = "tls-host",
            type = Protocols.VLESS,
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to EngineFixtures.FAKE_UUID,
                FieldKeys.TLS to "true",
                FieldKeys.HOST to "cdn.example.com",
            ),
        )
        val tlsOut = outbounds(root(success(EngineFixtures.request(profiles = listOf(tlsHost), selected = tlsHost.id)))).getValue("p_tlshost")
        assertEquals("cdn.example.com", tlsOut["streamSettings"]!!.jsonObject["tlsSettings"]!!.jsonObject["serverName"]!!.jsonPrimitive.content)

        val realityHost = EngineFixtures.profile(
            id = "reality-host",
            type = Protocols.VLESS,
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to EngineFixtures.FAKE_UUID,
                FieldKeys.REALITY to "true",
                FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
                FieldKeys.HOST to "www.example.com",
            ),
        )
        val realityOut = outbounds(root(success(EngineFixtures.request(profiles = listOf(realityHost), selected = realityHost.id)))).getValue("p_realityhost")
        assertEquals(
            "www.example.com",
            realityOut["streamSettings"]!!.jsonObject["realitySettings"]!!.jsonObject["serverName"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun kcpSeedHeaderTcpHttpHeaderGrpcMultiModeAndXhttpExtraAreMapped() {
        fun gen(id: String, fields: Map<String, String>): JsonObject {
            val p = EngineFixtures.profile(
                id = id, type = Protocols.VLESS, port = 443,
                fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true", FieldKeys.SNI to "edge.example.com") + fields,
            )
            val out = outbounds(root(success(EngineFixtures.request(profiles = listOf(p), selected = p.id)))).getValue("p_" + id.filter { it.isLetterOrDigit() || it == '_' })
            return out["streamSettings"]!!.jsonObject
        }
        val kcp = gen("kcp", mapOf(FieldKeys.NETWORK to "kcp", FieldKeys.HEADER_TYPE to "wechat-video", "seed" to "abc123"))
        assertEquals("abc123", kcp["kcpSettings"]!!.jsonObject["seed"]!!.jsonPrimitive.content)
        assertEquals("wechat-video", kcp["kcpSettings"]!!.jsonObject["header"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        val tcpHttp = gen("tcph", mapOf(FieldKeys.NETWORK to "tcp", FieldKeys.HEADER_TYPE to "http", FieldKeys.PATH to "/x", FieldKeys.HOST to "h.example.com"))
        val request = tcpHttp["tcpSettings"]!!.jsonObject["header"]!!.jsonObject["request"]!!.jsonObject
        assertEquals(listOf("/x"), request["path"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("h.example.com"), request["headers"]!!.jsonObject["Host"]!!.jsonArray.map { it.jsonPrimitive.content })

        val grpc = gen("grpc", mapOf(FieldKeys.NETWORK to "grpc", FieldKeys.SERVICE_NAME to "svc", "multiMode" to "true"))
        assertEquals("true", grpc["grpcSettings"]!!.jsonObject["multiMode"]!!.jsonPrimitive.content)

        val xhttp = gen("xhttp", mapOf(
            FieldKeys.NETWORK to "xhttp", FieldKeys.PATH to "/x", "extra" to "{\"xmux\":{\"maxConcurrency\":\"16\"}}",
        ))
        assertEquals("16", xhttp["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject["xmux"]!!.jsonObject["maxConcurrency"]!!.jsonPrimitive.content)

        val badXhttp = EngineFixtures.profile(
            id = "xhttp-bad-extra", type = Protocols.VLESS, port = 443,
            fields = mapOf(
                FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true",
                FieldKeys.NETWORK to "xhttp", "extra" to "not-json",
            ),
        )
        val errors = failure(EngineFixtures.request(profiles = listOf(badXhttp), selected = badXhttp.id)).errors
        assertTrue("非法 xhttp extra 必须报错：$errors", errors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.extra" })
    }

    @Test
    fun shadowsocksMethodAndSocksEmptyUsernameAreValidated() {
        val badSs = EngineFixtures.profile(
            id = "ss-bad", type = Protocols.SHADOWSOCKS, port = 8388,
            fields = mapOf(FieldKeys.METHOD to "rot13", FieldKeys.PASSWORD to "test-password"),
        )
        val ssErrors = failure(EngineFixtures.request(profiles = listOf(badSs), selected = badSs.id)).errors
        assertTrue("非法 SS method 必须报错：$ssErrors", ssErrors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.method" })

        val badSocks = EngineFixtures.profile(
            id = "socks-bad", type = Protocols.SOCKS, port = 1080,
            fields = mapOf(FieldKeys.PASSWORD to "test-password"),
        )
        val socksErrors = failure(EngineFixtures.request(profiles = listOf(badSocks), selected = badSocks.id)).errors
        assertTrue("SOCKS 空用户名必须报错：$socksErrors", socksErrors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.username" })
    }

    @Test
    fun hysteria2RealityConflictIsRejected() {
        val hy2 = EngineFixtures.profile(
            id = "hy2-reality", type = Protocols.HYSTERIA2, port = 443,
            fields = mapOf(
                FieldKeys.PASSWORD to EngineFixtures.FAKE_PASSWORD,
                FieldKeys.REALITY to "true",
                FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
            ),
        )
        val errors = failure(EngineFixtures.request(profiles = listOf(hy2), selected = hy2.id)).errors
        assertTrue("Hy2 reality 冲突必须报错：$errors", errors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.reality" })
    }

    @Test
    fun detourCycleIsRejected() {
        val a = EngineFixtures.profile(
            id = "det-a", type = Protocols.VLESS, port = 443,
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true", FieldKeys.SNI to "a.example.com"),
            detour = "det-b",
        )
        val b = EngineFixtures.profile(
            id = "det-b", type = Protocols.VLESS, port = 443,
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true", FieldKeys.SNI to "b.example.com"),
            detour = "det-a",
        )
        val errors = failure(EngineFixtures.request(profiles = listOf(a, b), selected = a.id)).errors
        assertTrue("detour 环必须报 DETOUR_CYCLE：$errors", errors.any {
            it.code.removePrefix("ERROR_") == "DETOUR_CYCLE" && it.path == "profiles[0].detourProfileId"
        })
    }

    @Test
    fun unreferencedProfilesAreNotEmittedWhenReferenceSetIsNonEmpty() {
        val unreferenced = EngineFixtures.profile(
            id = "unref", type = Protocols.VLESS, port = 443,
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true", FieldKeys.SNI to "u.example.com"),
        )
        val result = success(EngineFixtures.request(profiles = listOf(vless, unreferenced), selected = vless.id))
        assertTrue("只保留被引用节点：${result.profileTags}", result.profileTags.containsKey(vless.id))
        assertFalse("未引用节点不应生成出站：${result.profileTags}", result.profileTags.containsKey(unreferenced.id))
        val tags = outbounds(root(result)).keys
        assertTrue(tags.contains("p_nodevless"))
        assertFalse(tags.contains("p_unref"))
    }

    @Test
    fun directModeNeverEmitsProxyProfilesOrProbeGroups() {
        val base = EngineFixtures.baseSettings(RouteMode.DIRECT)
        val group = ProxyGroup(id = "ut", name = "auto", type = GroupType.URL_TEST)
        val result = success(EngineFixtures.request(profiles = listOf(vless.copy(groupId = group.id)), groups = listOf(group), selected = vless.id, settings = base))
        val json = root(result)
        assertTrue(result.profileTags.isEmpty())
        assertTrue(result.groupTags.isEmpty())
        assertEquals(setOf("direct", "direct-lan", "block", "dns"), outbounds(json).keys)
        assertEquals("ForceIPv4v6", freedomStrategy(outbounds(json).getValue("direct-lan")))
        assertNull(json["observatory"])
        assertNull(json["routing"]!!.jsonObject["balancers"])
        assertEquals("direct", result.finalTag)
    }

    private fun freedomStrategy(outbound: JsonObject) = outbound.getValue("streamSettings").jsonObject
        .getValue("sockopt").jsonObject.getValue("domainStrategy").jsonPrimitive.content

    @Test
    fun freedomResolvesThroughConfiguredDnsAndEnforcesTheEffectiveAddressFamilies() {
        val strategies = listOf(
            Triple(IpStrategy.PREFER_IPV4, "UseIP", "ForceIPv4v6"),
            Triple(IpStrategy.PREFER_IPV6, "UseIP", "ForceIPv6v4"),
            Triple(IpStrategy.IPV4_ONLY, "UseIPv4", "ForceIPv4"),
            Triple(IpStrategy.IPV6_ONLY, "UseIPv6", "ForceIPv6"),
        )
        for (mode in RouteMode.entries) for (fake in listOf(false, true)) {
            val base = EngineFixtures.baseSettings(mode)
            for ((preference, query, dial) in strategies) {
                val settings = base.copy(ipv6Mode = Ipv6Mode.AUTO, dns = base.dns.copy(fakeIp = fake, strategy = preference))
                val request = EngineFixtures.request(profiles = listOf(vless), settings = settings)
                for (dual in listOf(true, false)) {
                    if (!dual && preference == IpStrategy.IPV6_ONLY) continue // rejected by preflight
                    val config = root(success(request.copy(platform = request.platform.copy(ipv6Available = dual))))
                    assertEquals(if (dual) query else "UseIPv4", config.getValue("dns").jsonObject.getValue("queryStrategy").jsonPrimitive.content)
                    for (tag in listOf("direct", "direct-lan")) {
                        val outbound = outbounds(config).getValue(tag)
                        assertEquals("freedom", outbound.getValue("protocol").jsonPrimitive.content)
                        assertEquals(if (dual) dial else "ForceIPv4", freedomStrategy(outbound))
                    }
                }
            }
        }
    }

    @Test
    fun balancerUsesGroupTestUrlIntervalAndFallbackTag() {
        val a = EngineFixtures.profile(
            id = "ut-a", type = Protocols.VLESS, port = 443, groupId = "ut",
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true", FieldKeys.SNI to "a.example.com"),
            sortOrder = 1,
        )
        val b = EngineFixtures.profile(
            id = "ut-b", type = Protocols.VLESS, port = 443, groupId = "ut",
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true", FieldKeys.SNI to "b.example.com"),
            sortOrder = 2,
        )
        val group = ProxyGroup(
            id = "ut", name = "auto", type = GroupType.URL_TEST,
            testUrl = "https://example.com/check", testIntervalSeconds = 120,
        )
        val result = success(EngineFixtures.request(profiles = listOf(a, b), groups = listOf(group), selected = a.id))
        val root = root(result)
        val final = rules(root).last()
        assertEquals("yuy-final-after-ip", final.getValue("ruleTag").jsonPrimitive.content)
        assertEquals(result.finalTag, final.getValue("balancerTag").jsonPrimitive.content)
        assertFalse("outboundTag" in final)
        val balancer = root["routing"]!!.jsonObject["balancers"]!!.jsonArray[0].jsonObject
        assertEquals("leastPing", balancer["strategy"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(result.profileTags.getValue(a.id), balancer["fallbackTag"]!!.jsonPrimitive.content)
        val observatory = root["observatory"]!!.jsonObject
        assertEquals("https://example.com/check", observatory["probeURL"]!!.jsonPrimitive.content)
        assertEquals("120s", observatory["probeInterval"]!!.jsonPrimitive.content)
    }

    @Test
    fun balancerProbesOnlyReferencedMembersAndPrefersSelectedGroupParameters() {
        val chosen = ProxyGroup(id = "chosen", name = "chosen", type = GroupType.URL_TEST,
            testUrl = "https://selected.example/check", testIntervalSeconds = 61)
        val ruleGroup = chosen.copy(id = "rule", testUrl = "https://rule.example/check", testIntervalSeconds = 127)
        val unused = chosen.copy(id = "unused")
        val a = vless.copy(id = "a1", groupId = chosen.id)
        val lookalike = vless.copy(id = "a12", groupId = unused.id)
        val b = vless.copy(id = "b1", groupId = ruleGroup.id)
        val rs = listOf(
            EngineFixtures.rule("group", RuleType.DOMAIN, "grp.example", OutboundRefs.group(ruleGroup.id)),
            EngineFixtures.rule("node", RuleType.DOMAIN, "node.example", OutboundRefs.profile(lookalike.id)),
        )
        val gen = success(EngineFixtures.request(profiles = listOf(a, b, lookalike), groups = listOf(ruleGroup, unused, chosen), rules = rs, selected = chosen.id))
        val json = root(gen)
        val actual = outbounds(json).keys
        val observatory = json["observatory"]!!.jsonObject
        assertEquals("https://selected.example/check", observatory["probeURL"]!!.jsonPrimitive.content)
        assertEquals("61s", observatory["probeInterval"]!!.jsonPrimitive.content)
        val probes = observatory["subjectSelector"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("p_a1$", "p_b1$"), probes)
        assertEquals(setOf("p_a1$", "p_b1$"), actual.filter { tag -> probes.any { tag.startsWith(it) } }.toSet())
        assertFalse(unused.id in gen.groupTags)
        assertTrue(gen.profileTags.getValue(lookalike.id) in actual)
        val balancers = json["routing"]!!.jsonObject["balancers"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("g_chosen", "g_rule"), balancers.map { it["tag"]!!.jsonPrimitive.content })
        for (balancer in balancers) {
            val selectors = balancer["selector"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(setOf(balancer["fallbackTag"]!!.jsonPrimitive.content), actual.filter { tag -> selectors.any { tag.startsWith(it) } }.toSet())
        }
    }

    @Test
    fun detourRejectionPropagatesFromWireGuardHopToSelectedNode() {
        val target = vless.copy(id = "target")
        val mid = wireGuard("middle").copy(detourProfileId = target.id)
        val selected = vless.copy(detourProfileId = mid.id)
        val errors = failure(EngineFixtures.request(profiles = listOf(selected, mid, target), selected = selected.id)).errors
        assertTrue(errors.any { it.code == "UNSUPPORTED_FEATURE" && it.path == "profiles[1].detourProfileId" })
        assertTrue(errors.any { it.code == "MISSING_DETOUR" && it.path == "profiles[0].detourProfileId" })
        val valid = success(EngineFixtures.request(profiles = listOf(selected, mid.copy(detourProfileId = null), target), selected = selected.id))
        val outs = outbounds(root(valid))
        val proxy = outs.getValue(valid.profileTags.getValue(selected.id))["streamSettings"]!!.jsonObject["sockopt"]!!.jsonObject
        assertEquals(valid.profileTags.getValue(mid.id), proxy["dialerProxy"]!!.jsonPrimitive.content)
        assertTrue(proxy["dialerProxy"]!!.jsonPrimitive.content in outs)
    }

    @Test
    fun wireGuardPreservesCustomIpRangesAndValidatesReserved() {
        val wg = wireGuard(extra = mapOf("allowedIPs" to "10.0.1.7, fdff::/64", FieldKeys.RESERVED to "1,2,255"))
        fun config(p: com.yuybox.core.model.ProxyProfile, mode: Ipv6Mode) = EngineFixtures.request(
            profiles = listOf(p), selected = p.id, settings = EngineFixtures.baseSettings().copy(ipv6Mode = mode))
        fun settings(mode: Ipv6Mode) = outbounds(root(success(config(wg, mode)))).getValue("p_wg")["settings"]!!.jsonObject
        fun allowed(mode: Ipv6Mode) = settings(mode)["peers"]!!.jsonArray.single().jsonObject["allowedIPs"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("10.0.1.7/32", "fdff::/64"), allowed(Ipv6Mode.ENABLED))
        assertEquals(listOf("10.0.1.7/32"), allowed(Ipv6Mode.DISABLED))
        assertEquals("AQL/", settings(Ipv6Mode.ENABLED)["reserved"]!!.jsonPrimitive.content)
        for ((field, value) in listOf("allowedIPs" to "10.0.0.0/44", FieldKeys.RESERVED to "1,,2,3")) {
            val bad = wg.copy(fields = wg.fields + (field to value))
            assertTrue(failure(config(bad, Ipv6Mode.ENABLED)).errors.any { it.path == "profiles[0].fields.$field" })
        }
    }

    @Test
    fun realityRequiresExplicitEnableAndRejectsInapplicableProtocols() {
        val leftover = vless.copy(fields = vless.fields + (FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY))
        val stream = outbounds(root(success(EngineFixtures.request(profiles = listOf(leftover), selected = leftover.id))))
            .getValue("p_nodevless")["streamSettings"]!!.jsonObject
        assertEquals("tls", stream["security"]!!.jsonPrimitive.content)
        assertNull(stream["realitySettings"])
        val explicit = mapOf(FieldKeys.SECURITY to " Reality ", FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY)
        val invalid = listOf(
            wireGuard(extra = explicit),
            EngineFixtures.profile(id = "ss", type = Protocols.SHADOWSOCKS, port = 443,
                fields = explicit + mapOf(FieldKeys.METHOD to "aes-128-gcm", FieldKeys.PASSWORD to EngineFixtures.FAKE_PASSWORD)),
            EngineFixtures.profile(id = "socks", type = Protocols.SOCKS, port = 1080, fields = explicit),
            EngineFixtures.profile(id = "http", type = Protocols.HTTP, port = 8080, fields = explicit),
        )
        for (node in invalid) {
            val errors = failure(EngineFixtures.request(profiles = listOf(node), selected = node.id)).errors
            assertTrue("${node.type}: $errors", errors.any { it.path == "profiles[0].fields.reality" })
        }
    }

    @Test
    fun portRangesWildcardsAndNonmatchingRulesUseXraySemantics() {
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(localMixedEnabled = false, sniffEnabled = false, dns = base.dns.copy(fakeIp = false))
        val rs = listOf(
            EngineFixtures.rule("port", RuleType.PORT, "443, 8000 : 9000", OutboundRefs.DIRECT),
            EngineFixtures.rule("domain", RuleType.DOMAIN, "*.Example.COM", OutboundRefs.DIRECT),
            EngineFixtures.rule("proto", RuleType.PROTOCOL, "tls", OutboundRefs.DIRECT),
            EngineFixtures.rule("in", RuleType.INBOUND, "mixed-in", OutboundRefs.DIRECT),
        )
        val gen = success(EngineFixtures.request(profiles = listOf(vless), selected = vless.id, settings = settings, rules = rs))
        val route = rules(root(gen))
        assertTrue(route.any { it["port"]?.jsonPrimitive?.content == "443,8000-9000" })
        val domain = route.flatMap { it["domain"]?.jsonArray.orEmpty() }.map { it.jsonPrimitive.content }
        val wildcard = Regex(domain.single { it.startsWith("regexp:") }.removePrefix("regexp:"))
        assertTrue(wildcard.matches("www.example.com"))
        assertFalse(wildcard.matches("example.com"))
        assertFalse(wildcard.matches("www.example.com.evil"))
        assertEquals(setOf("rules[2].value", "rules[3].value"), gen.warnings.filter { it.code == "XRAY_RULE_NEVER_MATCH" }.map { it.path }.toSet())
    }

    @Test
    fun explicitTrojanNoneAndHy2TlsOffDoNotSilentlyEnableTls() {
        val trojan = EngineFixtures.profile(id = "trojan", type = Protocols.TROJAN, port = 443,
            fields = mapOf(FieldKeys.PASSWORD to EngineFixtures.FAKE_PASSWORD, FieldKeys.SECURITY to "none",
                FieldKeys.EXTRA_HEADERS to "X-Test: one", FieldKeys.PACKET_ENCODING to "xudp"))
        val gen = success(EngineFixtures.request(profiles = listOf(trojan), selected = trojan.id))
        val stream = outbounds(root(gen)).getValue("p_trojan")["streamSettings"]!!.jsonObject
        assertNull(stream["security"])
        assertNull(stream["tlsSettings"])
        assertNull(stream["realitySettings"])
        assertEquals("ForceIP", stream["sockopt"]!!.jsonObject["domainStrategy"]!!.jsonPrimitive.content)
        val warnings = gen.warnings.filter { it.code == EngineCapabilities.CODE_PARTIAL_FEATURE }.map { it.path }
        assertTrue("profiles[0].fields.extraHeaders" in warnings)
        assertTrue("profiles[0].fields.packetEncoding" in warnings)
        val hy2 = EngineFixtures.profile(id = "hy2", type = Protocols.HYSTERIA2, port = 443,
            fields = mapOf(FieldKeys.PASSWORD to EngineFixtures.FAKE_PASSWORD, FieldKeys.TLS to "false"))
        assertTrue(failure(EngineFixtures.request(profiles = listOf(hy2), selected = hy2.id)).errors.any { it.path == "profiles[0].fields.tls" })
    }

    @Test
    fun normalizedBalancerAndChainTagCollisionsFailGeneration() {
        fun run(type: GroupType) {
            val a = vless.copy(id = "a", groupId = if (type == GroupType.URL_TEST) "x-y" else null)
            val b = vless.copy(id = "b", groupId = if (type == GroupType.URL_TEST) "xy" else null)
            val g1 = ProxyGroup(id = "x-y", name = "g1", type = type, members = if (type == GroupType.CHAIN) listOf(a.id, b.id) else emptyList())
            val g2 = g1.copy(id = "xy", name = "g2")
            val rs = listOf(EngineFixtures.rule("r", RuleType.DOMAIN, "grp.example", OutboundRefs.group(g2.id)))
            val errors = failure(EngineFixtures.request(profiles = listOf(a, b), groups = listOf(g1, g2), selected = g1.id, rules = rs)).errors
            assertTrue("$type: $errors", errors.any { it.code == "DUPLICATE_TAG" && it.path.startsWith("groups[1]") })
        }
        run(GroupType.URL_TEST)
        run(GroupType.CHAIN)
    }

    @Test
    fun logOmitsFilePathsWhenWorkingDirBlankAndMapsLevels() {
        val settings = EngineFixtures.baseSettings().copy(logLevel = LogLevel.WARN)
        val request = EngineFixtures.request(profiles = listOf(vless), selected = vless.id, settings = settings)
            .copy(workingDir = "")
        val log = root(success(request))["log"]!!.jsonObject
        assertEquals("warning", log["loglevel"]!!.jsonPrimitive.content)
        assertNull("workingDir 为空时不应写文件日志 access", log["access"])
        assertNull("workingDir 为空时不应写文件日志 error", log["error"])

        val withDir = root(success(EngineFixtures.request(profiles = listOf(vless), selected = vless.id)))["log"]!!.jsonObject
        assertTrue(withDir["access"]!!.jsonPrimitive.content.endsWith("/xray-access.log"))
    }

    @Test
    fun routingDomainStrategyIsExplicit() {
        val rule = root(success(EngineFixtures.request(profiles = listOf(vless), selected = vless.id)))
        assertEquals("IPIfNonMatch", rule["routing"]!!.jsonObject["domainStrategy"]!!.jsonPrimitive.content)
        val direct = root(success(EngineFixtures.request(
            profiles = listOf(vless), selected = null, settings = EngineFixtures.baseSettings(RouteMode.DIRECT),
        )))
        assertEquals("AsIs", direct["routing"]!!.jsonObject["domainStrategy"]!!.jsonPrimitive.content)
    }

    @Test
    fun delayOnlyTheLastFallbackForActiveRuleModeIpConditions() {
        val base = EngineFixtures.baseSettings().copy(bypassLan = false, bypassCn = false)
        val request = EngineFixtures.request(listOf(vless), settings = base)
        val ip = EngineFixtures.rule("ip", RuleType.IP_CIDR, "203.0.113.0/24", OutboundRefs.DIRECT)
        val geo = EngineFixtures.rule("geo", RuleType.GEOIP, "cn", OutboundRefs.DIRECT)
        val tag = "yuy-final-after-ip"
        fun check(candidate: ConfigRequest, delayed: Boolean) {
            val config = success(candidate)
            val routes = rules(root(config))
            assertEquals("tcp,udp", routes.last().getValue("network").jsonPrimitive.content)
            assertEquals(config.finalTag, routes.last().getValue("outboundTag").jsonPrimitive.content)
            assertEquals(if (delayed) listOf(routes.last()) else emptyList(),
                routes.filter { it["ruleTag"]?.jsonPrimitive?.content == tag })
        }
        check(request, false)
        check(request.copy(rules = listOf(ip.copy(enabled = false))), false)
        check(request.copy(rules = listOf(ip)), true)
        check(request.copy(rules = listOf(geo)), true)
        check(request.copy(settings = base.copy(bypassLan = true)), true)
        check(request.copy(settings = base.copy(bypassCn = true)), true)
        check(request.copy(rules = listOf(ip), settings = base.copy(dns = base.dns.copy(fakeIp = true))), false)
        for (mode in listOf(RouteMode.GLOBAL, RouteMode.DIRECT)) {
            check(request.copy(rules = listOf(ip), settings = base.copy(routeMode = mode, bypassLan = true)), false)
        }
    }

    @Test
    fun lanShareWithoutLocalMixedWarnsWithoutBlocking() {
        // 1.0.16 #4：lanShare 开但 localMixed 关 → 无本地监听：三核统一 WARN（不阻断），且不生成 mixed-in 入站。
        val settings = EngineFixtures.baseSettings().copy(
            localMixedEnabled = false,
            lanShareEnabled = true,
            lanUsername = "tester",
            lanPassword = "test-password",
        )
        val result = success(EngineFixtures.request(profiles = listOf(vless), selected = vless.id, settings = settings))
        val warnings = result.warnings.filter { it.code == "LAN_SHARE_NO_INBOUND" }
        assertEquals("LAN_SHARE_NO_INBOUND 不应重复：${result.warnings}", 1, warnings.size)
        assertTrue(
            "统一文案应明确「lanShare 开启但本地入站未启用，无本地监听」：${warnings.first().message}",
            warnings.first().message.contains("lanShare 开启但本地入站未启用，无本地监听"),
        )
        assertEquals("settings.lanShareEnabled", warnings.first().path)
        val inbounds = root(result)["inbounds"]!!.jsonArray.map { it.jsonObject }
        assertTrue(
            "无本地监听时不应生成 mixed-in 入站：$inbounds",
            inbounds.none { it["tag"]?.jsonPrimitive?.content == "mixed-in" },
        )
    }
}
