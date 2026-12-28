package com.yuybox.core.config

import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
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
        assertTrue("detour 环必须报 DETOUR_CYCLE：$errors", errors.any { it.code == "DETOUR_CYCLE" })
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
    fun directModeWithoutReferencesKeepsAllProfilesForBackwardCompatibility() {
        val base = EngineFixtures.baseSettings(RouteMode.DIRECT)
        val result = success(EngineFixtures.request(profiles = listOf(vless), selected = null, settings = base))
        assertTrue("直连模式无引用时应保留既有全量出站行为：${result.profileTags}", result.profileTags.containsKey(vless.id))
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
        val balancer = root["routing"]!!.jsonObject["balancers"]!!.jsonArray[0].jsonObject
        assertEquals("leastPing", balancer["strategy"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue("balancer 必须写 fallbackTag", balancer["fallbackTag"] != null)
        val observatory = root["observatory"]!!.jsonObject
        assertEquals("https://example.com/check", observatory["probeURL"]!!.jsonPrimitive.content)
        assertEquals("120s", observatory["probeInterval"]!!.jsonPrimitive.content)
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
