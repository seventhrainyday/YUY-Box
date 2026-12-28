package com.yuybox.core.config

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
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
import java.util.Base64

/**
 * C 线 1.0.16：sing-box 生成器硬 bug 回归（16）。纯 JVM 生成 + JSON 结构断言。
 */
class SingBoxGeneratorHardBugTest {
    private val fakeUuid = EngineFixtures.FAKE_UUID
    private val fakePassword = EngineFixtures.FAKE_PASSWORD
    private val wgKey = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".toByteArray())
    private val validPin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="

    private fun vless(id: String = "vless-1", fields: Map<String, String> = emptyMap()): ProxyProfile =
        EngineFixtures.profile(
            id = id,
            type = Protocols.VLESS,
            port = 443,
            fields = mapOf(FieldKeys.UUID to fakeUuid) + fields,
        )

    private fun success(request: ConfigRequest): ConfigResult.Success {
        val result = ConfigGenerator.generate(request)
        assertTrue("sing-box 应生成成功：$result", result is ConfigResult.Success)
        return result as ConfigResult.Success
    }

    private fun failure(request: ConfigRequest): ConfigResult.Failure {
        val result = ConfigGenerator.generate(request)
        assertTrue("sing-box 应生成失败：$result", result is ConfigResult.Failure)
        return result as ConfigResult.Failure
    }

    private fun parse(result: ConfigResult.Success): JsonObject = Json.parseToJsonElement(result.json).jsonObject

    private fun outbounds(result: ConfigResult.Success): Map<String, JsonObject> =
        parse(result)["outbounds"]!!.jsonArray.map { it.jsonObject }.associateBy { it["tag"]!!.jsonPrimitive.content }

    private fun endpoints(result: ConfigResult.Success): List<JsonObject> =
        parse(result)["endpoints"]?.jsonArray?.map { it.jsonObject }.orEmpty()

    private fun req(
        profiles: List<ProxyProfile>,
        rules: List<com.yuybox.core.model.RouteRule> = emptyList(),
        groups: List<ProxyGroup> = emptyList(),
        settings: com.yuybox.core.model.AppSettings = EngineFixtures.baseSettings(),
        selected: String? = profiles.firstOrNull()?.id,
    ): ConfigRequest = EngineFixtures.request(
        profiles = profiles, groups = groups, rules = rules, selected = selected, settings = settings,
    )

    @Test
    fun realityIsOnlyEnabledByExplicitFlagNotLeftoverPublicKey() {
        val leftover = vless(
            fields = mapOf(
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "www.example.com",
                FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
            ),
        )
        val leftoverOut = outbounds(success(req(listOf(leftover)))).getValue("p_vless1")
        val tls1 = leftoverOut["tls"]!!.jsonObject
        assertTrue("TLS 仍启用", tls1["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertNull("publicKey 残留不得强制开启 reality", tls1["reality"])

        val explicit = vless(
            fields = mapOf(
                FieldKeys.REALITY to "true",
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "www.example.com",
                FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
            ),
        )
        val explicitOut = outbounds(success(req(listOf(explicit)))).getValue("p_vless1")
        assertTrue("显式 reality=true 才生成 reality", explicitOut["tls"]!!.jsonObject["reality"] != null)
    }

    @Test
    fun realityRejectsNonTcpRequiresSniAndConflictsWithEch() {
        val ws = vless(fields = mapOf(
            FieldKeys.REALITY to "true", FieldKeys.SNI to "www.example.com",
            FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY, FieldKeys.NETWORK to "ws",
        ))
        val wsErrors = failure(req(listOf(ws))).errors
        assertTrue("Reality 不得配 ws：$wsErrors", wsErrors.any { it.code == "UNSUPPORTED_TRANSPORT" && it.path.endsWith("fields.network") })

        val noSni = vless(fields = mapOf(
            FieldKeys.REALITY to "true", FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
        ))
        val sniErrors = failure(req(listOf(noSni))).errors
        assertTrue("Reality 必须填 SNI：$sniErrors", sniErrors.any { it.code == "MISSING_FIELD" && it.path.endsWith("fields.sni") })

        val ech = Base64.getEncoder().encodeToString("fake-ech-config-material-for-test-only".toByteArray())
        val withEch = vless(fields = mapOf(
            FieldKeys.REALITY to "true", FieldKeys.SNI to "www.example.com",
            FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY, FieldKeys.ECH_CONFIG to ech,
        ))
        val echErrors = failure(req(listOf(withEch))).errors
        assertTrue("Reality 与 ECH 冲突：$echErrors", echErrors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.echConfig") })
    }

    @Test
    fun quicTransportRejectsRealityAndUtls() {
        val quicReality = vless(fields = mapOf(
            FieldKeys.REALITY to "true", FieldKeys.SNI to "www.example.com",
            FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY, FieldKeys.NETWORK to "quic",
        ))
        val rErrors = failure(req(listOf(quicReality))).errors
        assertTrue("QUIC 禁 Reality：$rErrors", rErrors.any { it.code == "UNSUPPORTED_TRANSPORT" && it.message.contains("QUIC") || it.message.contains("REALITY") })

        val quicUtls = vless(fields = mapOf(
            FieldKeys.TLS to "true", FieldKeys.SNI to "www.example.com",
            FieldKeys.NETWORK to "quic", FieldKeys.FINGERPRINT to "chrome",
        ))
        val uErrors = failure(req(listOf(quicUtls))).errors
        assertTrue("QUIC 禁 uTLS 指纹：$uErrors", uErrors.any { it.code == "UNSUPPORTED_FEATURE" && it.path.endsWith("fields.fingerprint") })
    }

    @Test
    fun trojanTlsFlagUnifiedWithSecurityNoneAndTlsFalseRealityConflict() {
        fun trojan(id: String, fields: Map<String, String>): ProxyProfile =
            EngineFixtures.profile(id = id, type = Protocols.TROJAN, port = 443, fields = mapOf(FieldKeys.PASSWORD to fakePassword) + fields)

        val off = outbounds(success(req(listOf(trojan("t-off", mapOf(FieldKeys.TLS to "false")))))).getValue("p_toff")
        assertNull("tls=false 必须关闭 Trojan TLS", off["tls"])
        val none = outbounds(success(req(listOf(trojan("t-none", mapOf(FieldKeys.SECURITY to "none")))))).getValue("p_tnone")
        assertNull("security=none 必须尊重并关闭 TLS", none["tls"])
        val defaultOn = outbounds(success(req(listOf(trojan("t-on", mapOf(FieldKeys.SNI to "t.example.com")))))).getValue("p_ton")
        assertTrue("Trojan 默认启用 TLS", defaultOn["tls"] != null)

        val conflict = trojan("t-conflict", mapOf(
            FieldKeys.TLS to "false",
            FieldKeys.REALITY to "true",
            FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
            FieldKeys.SNI to "www.example.com",
        ))
        val errors = failure(req(listOf(conflict))).errors
        assertTrue("tls=false + reality=true 冲突必须报错：$errors", errors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.tls") })
    }

    @Test
    fun vlessEncryptionIsRejectedNotSilentlyDropped() {
        val p = vless(fields = mapOf(
            FieldKeys.TLS to "true", FieldKeys.SNI to "www.example.com",
            FieldKeys.ENCRYPTION to EngineFixtures.FAKE_VLESS_ENCRYPTION,
        ))
        val errors = failure(req(listOf(p))).errors
        assertTrue("sing-box 不支持 VLESS Encryption 必须报错：$errors", errors.any { it.code == "UNSUPPORTED_FEATURE" && it.path.endsWith("fields.encryption") })
    }

    @Test
    fun hysteriaObfsTypeAndPasswordAreEnumeratedAndDistinguished() {
        val badHy1 = EngineFixtures.profile(
            id = "hy1", type = Protocols.HYSTERIA, port = 443,
            fields = mapOf(FieldKeys.PASSWORD to fakePassword, FieldKeys.OBFS to "salamander"),
        )
        val hy1Errors = failure(req(listOf(badHy1))).errors
        assertTrue("Hysteria1 仅支持 xplus obfs：$hy1Errors", hy1Errors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.obfs") })

        val badHy2 = EngineFixtures.profile(
            id = "hy2", type = Protocols.HYSTERIA2, port = 443,
            fields = mapOf(FieldKeys.PASSWORD to fakePassword, FieldKeys.OBFS to "xplus", FieldKeys.OBFS_PASSWORD to "pw"),
        )
        val hy2Errors = failure(req(listOf(badHy2))).errors
        assertTrue("Hysteria2 仅支持 salamander：$hy2Errors", hy2Errors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.obfs") })

        val okHy2 = EngineFixtures.profile(
            id = "hy2-ok", type = Protocols.HYSTERIA2, port = 443,
            fields = mapOf(
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.OBFS to "salamander",
                FieldKeys.OBFS_PASSWORD to "obfs-secret",
            ),
        )
        val obfs = outbounds(success(req(listOf(okHy2)))).getValue("p_hy2ok")["obfs"]!!.jsonObject
        assertEquals("salamander", obfs["type"]!!.jsonPrimitive.content)
        assertEquals("obfs-secret", obfs["password"]!!.jsonPrimitive.content)
    }

    @Test
    fun sshHostKeyIsSplitByLinePrivateKeyPemCheckedAndOrphanPassphraseRejected() {
        val ssh = EngineFixtures.profile(
            id = "ssh-1", type = Protocols.SSH, port = 22,
            fields = mapOf(
                FieldKeys.USERNAME to "tester",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.HOST_KEY to "ssh-ed25519 AAAA\nssh-rsa BBBB",
            ),
        )
        val hostKey = outbounds(success(req(listOf(ssh)))).getValue("p_ssh1")["host_key"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("ssh-ed25519 AAAA", "ssh-rsa BBBB"), hostKey)

        val notPem = EngineFixtures.profile(
            id = "ssh-bad", type = Protocols.SSH, port = 22,
            fields = mapOf(
                FieldKeys.USERNAME to "tester",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.SSH_PRIVATE_KEY to "OPENSSH PRIVATE KEY",
            ),
        )
        val pemErrors = failure(req(listOf(notPem))).errors
        assertTrue("SSH 私钥必须校验 PEM：$pemErrors", pemErrors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.sshPrivateKey") })

        val orphan = EngineFixtures.profile(
            id = "ssh-orphan", type = Protocols.SSH, port = 22,
            fields = mapOf(
                FieldKeys.USERNAME to "tester",
                FieldKeys.PASSWORD to fakePassword,
                FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE to "passphrase-only",
            ),
        )
        val orphanErrors = failure(req(listOf(orphan))).errors
        assertTrue("孤立 passphrase 必须报错：$orphanErrors", orphanErrors.any { it.code == "MISSING_FIELD" && it.path.endsWith("fields.sshPrivateKey") })
    }

    @Test
    fun vlessVisionRequiresTlsAndTcpAndDisablesMux() {
        val noTls = vless(fields = mapOf(FieldKeys.FLOW to "xtls-rprx-vision"))
        assertTrue("Vision 必须要求 TLS/Reality", failure(req(listOf(noTls))).errors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.flow") })

        val ws = vless(fields = mapOf(
            FieldKeys.FLOW to "xtls-rprx-vision",
            FieldKeys.TLS to "true",
            FieldKeys.SNI to "www.example.com",
            FieldKeys.NETWORK to "ws",
        ))
        assertTrue("Vision 仅支持 TCP", failure(req(listOf(ws))).errors.any { it.code == "UNSUPPORTED_TRANSPORT" && it.path.endsWith("fields.network") })

        val mux = vless(fields = mapOf(
            FieldKeys.FLOW to "xtls-rprx-vision",
            FieldKeys.TLS to "true",
            FieldKeys.SNI to "www.example.com",
            FieldKeys.MUX to "smux",
        ))
        val result = success(req(listOf(mux)))
        val out = outbounds(result).getValue("p_vless1")
        assertNull("Vision 必须关闭 mux（不写 multiplex）", out["multiplex"])
        assertTrue("应警告 Vision 忽略 mux：${result.warnings}", result.warnings.any { it.code == "VLESS_VISION_MUX_IGNORED" })
    }

    @Test
    fun passThroughFieldsAreValidatedForEnumDurationAndDomain() {
        val badPacket = vless(fields = mapOf(FieldKeys.TLS to "true", FieldKeys.SNI to "www.example.com", FieldKeys.PACKET_ENCODING to "legacy"))
        assertTrue(
            "packetEncoding 枚举校验",
            failure(req(listOf(badPacket))).errors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.packetEncoding") },
        )

        val badDuration = EngineFixtures.profile(
            id = "anytls", type = Protocols.ANYTLS, port = 443,
            fields = mapOf(FieldKeys.PASSWORD to fakePassword, FieldKeys.IDLE_SESSION_TIMEOUT to "abc"),
        )
        assertTrue(
            "ANYTLS duration 校验",
            failure(req(listOf(badDuration))).errors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.idleSessionTimeout") },
        )

        val badServer = EngineFixtures.profile(
            id = "bad-server", type = Protocols.VLESS, port = 443, server = "bad host",
            fields = mapOf(FieldKeys.UUID to fakeUuid),
        )
        assertTrue(
            "服务器域名校验",
            failure(req(listOf(badServer))).errors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].server" },
        )

        val badSni = vless(fields = mapOf(FieldKeys.TLS to "true", FieldKeys.SNI to "bad host"))
        assertTrue(
            "SNI 域名校验",
            failure(req(listOf(badSni))).errors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.sni") },
        )
    }

    @Test
    fun tlsResidualFieldsWarnAndDisableSniConflictsAndInsecurePinWarns() {
        val residual = vless(fields = mapOf(FieldKeys.SNI to "www.example.com"))
        val residualResult = success(req(listOf(residual)))
        assertTrue("TLS 未启用时的残留字段应警告：${residualResult.warnings}", residualResult.warnings.any { it.code == "TLS_FIELDS_IGNORED" })

        val disableSni = vless(fields = mapOf(
            FieldKeys.TLS to "true", FieldKeys.SNI to "www.example.com", "disableSni" to "true",
        ))
        assertTrue(
            "disable_sni 与 SNI 互斥",
            failure(req(listOf(disableSni))).errors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.disableSni") },
        )

        val insecurePin = vless(fields = mapOf(
            FieldKeys.TLS to "true", FieldKeys.SNI to "www.example.com",
            FieldKeys.INSECURE to "true", FieldKeys.CERT_PIN_SHA256 to validPin,
        ))
        val pinResult = success(req(listOf(insecurePin)))
        assertTrue("insecure + pin 应警告：${pinResult.warnings}", pinResult.warnings.any { it.code == "TLS_INSECURE_PIN_IGNORED" })
    }

    @Test
    fun wireGuardAllowedIpsRespectsConfigAndIpv6Mode() {
        val wg = EngineFixtures.profile(
            id = "wg-1", type = Protocols.WIREGUARD, server = "198.51.100.50", port = 51820,
            fields = mapOf(
                FieldKeys.PRIVATE_KEY to wgKey,
                FieldKeys.PEER_PUBLIC_KEY to wgKey,
                FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32",
            ),
        )
        val base = EngineFixtures.baseSettings()
        val on = endpoints(success(req(listOf(wg), settings = base.copy(ipv6Mode = Ipv6Mode.ENABLED)))).first()
        val defaultAllowed = on["peers"]!!.jsonArray[0].jsonObject["allowed_ips"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("0.0.0.0/0", "::/0"), defaultAllowed)

        val off = endpoints(success(req(listOf(wg), settings = base.copy(ipv6Mode = Ipv6Mode.DISABLED)))).first()
        val offAllowed = off["peers"]!!.jsonArray[0].jsonObject["allowed_ips"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("0.0.0.0/0"), offAllowed)

        val custom = wg.copy(fields = wg.fields + mapOf("allowedIPs" to "10.0.0.0/24, fd00::/8"))
        val customOn = endpoints(success(req(listOf(custom), settings = base.copy(ipv6Mode = Ipv6Mode.ENABLED)))).first()
        assertEquals(
            listOf("10.0.0.0/24", "fd00::/8"),
            customOn["peers"]!!.jsonArray[0].jsonObject["allowed_ips"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val customOff = endpoints(success(req(listOf(custom), settings = base.copy(ipv6Mode = Ipv6Mode.DISABLED)))).first()
        assertEquals(
            listOf("10.0.0.0/24"),
            customOff["peers"]!!.jsonArray[0].jsonObject["allowed_ips"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun selectorWritesInterruptAndUrltestWritesIdleTimeoutAndDefaultMember() {
        val a = vless("a", mapOf(FieldKeys.TLS to "true", FieldKeys.SNI to "a.example.com")).copy(groupId = "sel", sortOrder = 1)
        val b = vless("b", mapOf(FieldKeys.TLS to "true", FieldKeys.SNI to "b.example.com")).copy(groupId = "sel", sortOrder = 2)
        val sel = ProxyGroup(id = "sel", name = "sel", type = GroupType.SELECTOR)
        val selOut = outbounds(success(req(listOf(a, b), groups = listOf(sel), selected = "a"))).getValue("g_sel")
        assertEquals("p_a", selOut["default"]!!.jsonPrimitive.content)
        assertEquals("true", selOut["interrupt_exist_connections"]!!.jsonPrimitive.content)

        val u1 = vless("u1", mapOf(FieldKeys.TLS to "true", FieldKeys.SNI to "u.example.com")).copy(groupId = "ut", sortOrder = 1)
        val ut = ProxyGroup(id = "ut", name = "ut", type = GroupType.URL_TEST, testIntervalSeconds = 60)
        val utOut = outbounds(success(req(listOf(u1), groups = listOf(ut), selected = "u1"))).getValue("g_ut")
        assertEquals("60s", utOut["idle_timeout"]!!.jsonPrimitive.content)
    }

    @Test
    fun detourTargetMissingIsErrorNotFailOpen() {
        val a = vless("det", mapOf(FieldKeys.TLS to "true", FieldKeys.SNI to "a.example.com")).copy(detourProfileId = "ghost")
        val errors = failure(req(listOf(a))).errors
        assertTrue("detour 目标缺失必须报 MISSING_DETOUR：$errors", errors.any { it.code == "MISSING_DETOUR" })
    }

    @Test
    fun credentialsAreTrimmedInOutput() {
        val p = vless("trim", mapOf(FieldKeys.TLS to "true", FieldKeys.SNI to "www.example.com"))
            .copy(fields = mapOf(
                FieldKeys.UUID to "  $fakeUuid  ",
                FieldKeys.PASSWORD to "  $fakePassword  ",
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "www.example.com",
            ))
        val out = outbounds(success(req(listOf(p)))).getValue("p_trim")
        assertEquals(fakeUuid, out["uuid"]!!.jsonPrimitive.content)
    }

    @Test
    fun shadowsocks2022MultiUserIpskUpskIsAccepted() {
        val key16 = Base64.getEncoder().encodeToString("0123456789abcdef".toByteArray())
        val multi = EngineFixtures.profile(
            id = "ss2022-multi", type = Protocols.SHADOWSOCKS, port = 8388,
            fields = mapOf(FieldKeys.METHOD to "2022-blake3-aes-128-gcm", FieldKeys.PASSWORD to "$key16:$key16"),
        )
        val out = outbounds(success(req(listOf(multi)))).getValue("p_ss2022multi")
        assertEquals("$key16:$key16", out["password"]!!.jsonPrimitive.content)

        val bad = multi.copy(id = "ss2022-bad", fields = multi.fields + (FieldKeys.PASSWORD to "test-password"))
        assertTrue(
            "非法 2022 密码仍须报错",
            failure(req(listOf(bad))).errors.any { it.code == "INVALID_FIELD" && it.path.endsWith("fields.password") },
        )
    }

    @Test
    fun tcpHttpHeaderDisguiseIsRejectedExplicitly() {
        val p = vless(fields = mapOf(
            FieldKeys.TLS to "true", FieldKeys.SNI to "www.example.com",
            FieldKeys.NETWORK to "tcp", FieldKeys.HEADER_TYPE to "http",
        ))
        val errors = failure(req(listOf(p))).errors
        assertTrue("TCP headerType=http 必须明确报不支持：$errors", errors.any { it.code == "UNSUPPORTED_TRANSPORT" && it.path.endsWith("fields.headerType") })
    }

    @Test
    fun unreferencedDuplicateTagIsDowngradedToWarning() {
        val a = vless("ab")
        val b = vless("a-b")
        val result = success(req(listOf(a, b), selected = "ab"))
        assertTrue("未引用重复 tag 应降级为 warning：${result.warnings}", result.warnings.any { it.code == "PROFILE_SKIPPED" })
        assertEquals(setOf("ab"), result.profileTags.keys)
    }

    @Test
    fun blockOutboundIsPresentAndVerified() {
        val root = parse(success(req(listOf(vless()))))
        val tags = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        val block = tags.firstOrNull { it["tag"]?.jsonPrimitive?.content == "block" }
        assertTrue("sing-box 1.14.11 legacy block 出站仍保留", block != null)
        assertEquals("block", block!!["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun yuyAutoOnlyContainsTestableNodes() {
        val ss = EngineFixtures.profile(
            id = "ss", type = Protocols.SHADOWSOCKS, port = 8388,
            fields = mapOf(FieldKeys.METHOD to "aes-256-gcm", FieldKeys.PASSWORD to fakePassword),
        )
        val wg = EngineFixtures.profile(
            id = "wg", type = Protocols.WIREGUARD, server = "198.51.100.50", port = 51820,
            fields = mapOf(
                FieldKeys.PRIVATE_KEY to wgKey,
                FieldKeys.PEER_PUBLIC_KEY to wgKey,
                FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32",
            ),
        )
        val root = parse(success(req(listOf(ss, wg), selected = "ss")))
        val auto = root["outbounds"]!!.jsonArray.map { it.jsonObject }.firstOrNull { it["tag"]?.jsonPrimitive?.content == "yuy_auto" }
        assertTrue("应生成 yuy_auto", auto != null)
        val tags = auto!!["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("可测节点应在 yuy_auto：$tags", "p_ss" in tags)
        assertFalse("endpoint 不可测，不应进 yuy_auto：$tags", "p_wg" in tags)
    }

    @Test
    fun cacheFalseAndStoreFakeIpSemanticsAlign() {
        val base = EngineFixtures.baseSettings()
        val cacheOffFakeIpOn = success(req(
            listOf(vless()),
            settings = base.copy(dns = base.dns.copy(cache = false, fakeIp = true)),
        ))
        val cache1 = parse(cacheOffFakeIpOn)["experimental"]!!.jsonObject["cache_file"]!!.jsonObject
        assertEquals("true", cache1["enabled"]!!.jsonPrimitive.content)
        assertEquals("true", cache1["store_fakeip"]!!.jsonPrimitive.content)
        assertEquals("false", cache1["store_dns"]!!.jsonPrimitive.content)

        val cacheOnFakeIpOff = success(req(
            listOf(vless()),
            settings = base.copy(dns = base.dns.copy(cache = true, fakeIp = false)),
        ))
        val cache2 = parse(cacheOnFakeIpOff)["experimental"]!!.jsonObject["cache_file"]!!.jsonObject
        assertEquals("false", cache2["store_fakeip"]!!.jsonPrimitive.content)
        assertEquals("true", cache2["store_dns"]!!.jsonPrimitive.content)
    }

    @Test
    fun shadowTlsPluginIsExplicitlyUnsupported() {
        val p = EngineFixtures.profile(
            id = "ss-shadow", type = Protocols.SHADOWSOCKS, port = 8388,
            fields = mapOf(FieldKeys.METHOD to "aes-256-gcm", FieldKeys.PASSWORD to fakePassword, FieldKeys.PLUGIN to "shadow-tls"),
        )
        val errors = failure(req(listOf(p))).errors
        assertTrue("ShadowTLS 必须明确报不支持：$errors", errors.any { it.code == "UNSUPPORTED_FEATURE" && it.path.endsWith("fields.plugin") && it.message.contains("ShadowTLS") })
    }
}
