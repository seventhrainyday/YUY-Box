package com.yuybox.core.config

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
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E 线功能矩阵 / 生成前校验测试。
 * 所有夹具只用 example.com 与假凭据，不包含真实节点。
 */
class EngineCapabilitiesTest {
    private val fakeUuid = "11111111-2222-3333-4444-555555555555"

    // ------------------------------------------------------------------ 夹具
    private fun profile(
        id: String,
        type: String,
        fields: Map<String, String> = emptyMap(),
        groupId: String? = null,
        detour: String? = null,
        enabled: Boolean = true,
        unsupportedReason: String? = null,
    ) = ProxyProfile(
        id = id,
        type = type,
        name = "node-$id",
        server = "example.com",
        port = 443,
        fields = fields,
        groupId = groupId,
        detourProfileId = detour,
        enabled = enabled,
        unsupportedReason = unsupportedReason,
        source = ProfileSource.MANUAL,
    )

    private fun ss(id: String, groupId: String? = null) = profile(
        id, Protocols.SHADOWSOCKS,
        mapOf(FieldKeys.METHOD to "aes-256-gcm", FieldKeys.PASSWORD to "test-password"),
        groupId = groupId,
    )

    private fun vless(
        id: String,
        extra: Map<String, String> = emptyMap(),
        groupId: String? = null,
        unsupportedReason: String? = null,
    ) = profile(
        id, Protocols.VLESS,
        mapOf(FieldKeys.UUID to fakeUuid) + extra,
        groupId = groupId,
        unsupportedReason = unsupportedReason,
    )

    private fun anytls(id: String) = profile(id, Protocols.ANYTLS, mapOf(FieldKeys.PASSWORD to "test-password"))

    private fun rule(
        id: String,
        type: RuleType,
        value: String,
        outbound: String = OutboundRefs.PROXY,
        invert: Boolean = false,
        enabled: Boolean = true,
    ) = RouteRule(id = id, type = type, value = value, outbound = outbound, enabled = enabled, invert = invert)

    private fun group(
        id: String,
        type: GroupType,
        members: List<String> = emptyList(),
    ) = ProxyGroup(id = id, name = id, type = type, members = members)

    private fun request(
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup> = emptyList(),
        rules: List<RouteRule> = emptyList(),
        selected: String? = profiles.firstOrNull()?.id,
        settings: AppSettings = AppSettings(),
        availableRuleSets: Set<String> = emptySet(),
    ) = ConfigRequest(
        profiles = profiles,
        groups = groups,
        rules = rules,
        selectedProfileId = selected,
        settings = settings,
        availableRuleSets = availableRuleSets,
    )

    private fun errors(req: ConfigRequest, engine: KernelEngine): List<ConfigMessage> =
        EngineCapabilities.errorsOf(EngineCapabilities.validate(req, engine))

    private fun warnings(req: ConfigRequest, engine: KernelEngine): List<ConfigMessage> =
        EngineCapabilities.warningsOf(EngineCapabilities.validate(req, engine))

    private fun hasError(issues: List<ConfigMessage>, code: String, path: String): Boolean =
        issues.any { it.code == "ERROR_$code" && it.path == path }

    private fun hasWarning(issues: List<ConfigMessage>, code: String, path: String): Boolean =
        issues.any { it.code == code && it.path == path }

    private fun assertStatus(expected: CapabilityStatus, actual: Capability) {
        assertEquals(expected, actual.status)
    }

    @Test
    fun androidAppRuleEntriesAndRuntimeCapabilitiesStayInSync() {
        for (engine in KernelEngine.entries) {
            for (type in listOf(RuleType.PACKAGE, RuleType.UID)) {
                val key = type.name.lowercase()
                val entry = EngineCapabilities.capability(engine, "rule.$key")
                assertStatus(CapabilityStatus.SUPPORTED, entry)
                assertEquals(entry, EngineCapabilities.capability(engine, "feature.per_app_rule_$key"))
                assertEquals(entry, EngineCapabilities.perAppRule(engine, type))
                assertEquals(entry, EngineCapabilities.ruleType(engine, type))
                assertEquals(entry, EngineCapabilities.rule(engine, rule("probe", type, if (type == RuleType.PACKAGE) "com.example.app" else "10123")))
            }
        }
    }

    // ------------------------------------------------------------------ 协议矩阵
    @Test
    fun protocolMatrixMatchesPinnedUpstreamVersions() {
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.protocol(KernelEngine.SING_BOX, Protocols.NAIVE))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.protocol(KernelEngine.MIHOMO, Protocols.NAIVE))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.protocol(KernelEngine.XRAY, Protocols.NAIVE))

        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.protocol(KernelEngine.SING_BOX, Protocols.ANYTLS))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.protocol(KernelEngine.MIHOMO, Protocols.ANYTLS))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.protocol(KernelEngine.XRAY, Protocols.ANYTLS))

        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.protocol(KernelEngine.MIHOMO, Protocols.SSH))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.protocol(KernelEngine.XRAY, Protocols.SSH))

        // Xray v26.12.22 的 hysteria 出站只接受 version=2（即 Hysteria2）
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.protocol(KernelEngine.XRAY, Protocols.HYSTERIA))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.protocol(KernelEngine.XRAY, Protocols.HYSTERIA2))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.protocol(KernelEngine.MIHOMO, Protocols.HYSTERIA))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.protocol(KernelEngine.MIHOMO, Protocols.TUIC))

        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.protocol(KernelEngine.XRAY, Protocols.TUIC))
        for (engine in KernelEngine.values()) {
            assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.protocol(engine, Protocols.TSUBASA))
        }
    }

    @Test
    fun transportMatrixCoversXhttpAndroidAndRemovedXrayTransports() {
        // XHTTP：sing-box 不支持，Mihomo v1.19.36 不支持，Xray 支持
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.transport(KernelEngine.SING_BOX, Protocols.VLESS, "xhttp"))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.transport(KernelEngine.MIHOMO, Protocols.VLESS, "xhttp"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.transport(KernelEngine.XRAY, Protocols.VLESS, "xhttp"))

        // Xray v26.12.22 移除了 HTTP/2 与 QUIC 传输
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.transport(KernelEngine.XRAY, Protocols.VLESS, "http"))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.transport(KernelEngine.XRAY, Protocols.VLESS, "quic"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.transport(KernelEngine.XRAY, Protocols.VLESS, "kcp"))

        // Mihomo 用 ws-opts.v2ray-http-upgrade 表示 HTTPUpgrade；Trojan 不支持 http/h2
        assertStatus(CapabilityStatus.PARTIAL, EngineCapabilities.transport(KernelEngine.MIHOMO, Protocols.VLESS, "httpupgrade"))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.transport(KernelEngine.MIHOMO, Protocols.TROJAN, "http"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.transport(KernelEngine.MIHOMO, Protocols.VLESS, "http"))
    }

    @Test
    fun featureMatrixCoversTlsAndTelemetry() {
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.capability(KernelEngine.SING_BOX, "feature.vless_encryption"))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.capability(KernelEngine.MIHOMO, "feature.vless_encryption"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.capability(KernelEngine.XRAY, "feature.vless_encryption"))

        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.ech(KernelEngine.SING_BOX))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.ech(KernelEngine.MIHOMO))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.ech(KernelEngine.XRAY))

        assertStatus(CapabilityStatus.PARTIAL, EngineCapabilities.realityMlkem(KernelEngine.SING_BOX))
        assertStatus(CapabilityStatus.PARTIAL, EngineCapabilities.realityMlkem(KernelEngine.MIHOMO))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.realityMlkem(KernelEngine.XRAY))

        assertStatus(CapabilityStatus.PARTIAL, EngineCapabilities.mux(KernelEngine.XRAY))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.udpOverTcp(KernelEngine.XRAY))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.hopInterval(KernelEngine.XRAY))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.hopInterval(KernelEngine.MIHOMO))

        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.tun(KernelEngine.XRAY))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.clashApi(KernelEngine.XRAY))
        assertStatus(CapabilityStatus.PARTIAL, EngineCapabilities.stats(KernelEngine.XRAY))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.connectionList(KernelEngine.XRAY))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.connectionList(KernelEngine.SING_BOX))

        // 未知项绝不能默认 SUPPORTED（不 fail-open）
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.capability(KernelEngine.SING_BOX, "feature.does_not_exist"))
    }

    @Test
    fun matrixMarkdownIsGeneratedFromEntries() {
        val markdown = EngineCapabilities.matrixMarkdown()
        assertTrue(markdown.contains("sing-box 1.14.12"))
        assertTrue(markdown.contains("Mihomo v1.19.36"))
        assertTrue(markdown.contains("Xray v26.12.22"))
        assertTrue(markdown.contains("XHTTP / SplitHTTP"))
        assertTrue(markdown.contains("VLESS Encryption"))
        assertTrue(markdown.contains("REALITY 后量子"))
        assertEquals(
            EngineCapabilities.entries.size + 2,
            markdown.lines().count { it.isNotBlank() },
        )
        assertEquals(EngineCapabilities.entries.size, EngineCapabilities.matrixFor(KernelEngine.XRAY).size)
    }

    // ------------------------------------------------------------------ 节点字段级校验
    @Test
    fun xhttpProfileIsRejectedOnSingBoxAndMihomoButAcceptedOnXray() {
        val xhttp = vless(
            "x", mapOf(
                FieldKeys.NETWORK to "xhttp",
                FieldKeys.PATH to "/x",
                FieldKeys.HOST to "x.example.com",
                FieldKeys.TLS to "true",
            ),
        )
        val req = request(listOf(xhttp), selected = "x")

        val sb = EngineCapabilities.validate(req, KernelEngine.SING_BOX)
        assertTrue(hasError(sb, "UNSUPPORTED_TRANSPORT", "profiles[0].fields.network"))
        val mh = EngineCapabilities.validate(req, KernelEngine.MIHOMO)
        assertTrue(hasError(mh, "UNSUPPORTED_TRANSPORT", "profiles[0].fields.network"))
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue("Xray 支持 XHTTP，不应报错：$xr", EngineCapabilities.errorsOf(xr).isEmpty())
    }

    @Test
    fun xrayRemovedHttpTransportIsRejected() {
        val h2 = vless("h", mapOf(FieldKeys.NETWORK to "http", FieldKeys.TLS to "true"))
        val issues = EngineCapabilities.validate(request(listOf(h2), selected = "h"), KernelEngine.XRAY)
        assertTrue(hasError(issues, "UNSUPPORTED_TRANSPORT", "profiles[0].fields.network"))
    }

    @Test
    fun vlessEncryptionIsOnlySupportedOnXray() {
        val encrypted = vless(
            "e", mapOf(
                FieldKeys.ENCRYPTION to "mlkem768x25519plus.native.0rtt.abc",
                FieldKeys.TLS to "true",
            ),
        )
        val req = request(listOf(encrypted), selected = "e")
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.SING_BOX), "UNSUPPORTED_FEATURE", "profiles[0].fields.encryption"))
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.MIHOMO), "UNSUPPORTED_FEATURE", "profiles[0].fields.encryption"))
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.XRAY)).isEmpty())
    }

    @Test
    fun parserUnsupportedReasonIsSingBoxViewOnly() {
        val flagged = vless(
            "e", mapOf(
                FieldKeys.ENCRYPTION to "mlkem768x25519plus.native.0rtt.abc",
                FieldKeys.TLS to "true",
            ),
            unsupportedReason = "VLESS encryption=mlkem768x25519plus 不受 sing-box 1.14.12 支持，节点已保留但无法连接",
        )
        val req = request(listOf(flagged), selected = "e")
        val sb = EngineCapabilities.validate(req, KernelEngine.SING_BOX)
        assertTrue(hasError(sb, "UNSUPPORTED_FEATURE", "profiles[0].unsupportedReason"))
        // Mihomo/Xray 以字段+能力判定：不能因为解析阶段的 sing-box 视图就误拒 Xray 能连的节点
        val xray = EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.XRAY))
        assertTrue("Xray 不应因 unsupportedReason 误拒：$xray", xray.isEmpty())
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.MIHOMO), "UNSUPPORTED_FEATURE", "profiles[0].fields.encryption"))
    }

    @Test
    fun realityAndMlkemFieldsAreEngineChecked() {
        val reality = vless(
            "r", mapOf(
                FieldKeys.SECURITY to "reality",
                FieldKeys.REALITY to "true",
                FieldKeys.PUBLIC_KEY to "fake-public-key",
                FieldKeys.SNI to "www.example.com",
                FieldKeys.TLS to "true",
            ),
        )
        for (engine in KernelEngine.values()) {
            val issues = EngineCapabilities.errorsOf(EngineCapabilities.validate(request(listOf(reality), selected = "r"), engine))
            assertTrue("$engine 标准 REALITY 不应报错：$issues", issues.isEmpty())
        }

        val mlkem = reality.copy(fields = reality.fields + ("mldsa65Verify" to "fake-mldsa65-public-key"))
        val req = request(listOf(mlkem), selected = "r")
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.SING_BOX), "UNSUPPORTED_FEATURE", "profiles[0].fields.mldsa65Verify"))
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.MIHOMO), "UNSUPPORTED_FEATURE", "profiles[0].fields.mldsa65Verify"))
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.XRAY)).isEmpty())
    }

    @Test
    fun realityTransportRestrictionsAreChecked() {
        val realityWs = vless(
            "r", mapOf(
                FieldKeys.NETWORK to "ws",
                FieldKeys.SECURITY to "reality",
                FieldKeys.REALITY to "true",
                FieldKeys.PUBLIC_KEY to "fake-public-key",
                FieldKeys.SNI to "www.example.com",
                FieldKeys.TLS to "true",
            ),
        )
        val req = request(listOf(realityWs), selected = "r")
        // Xray REALITY 只允许 RAW / XHTTP / gRPC；Mihomo VLESS 的 ws 分支不读取 reality-opts
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.XRAY), "UNSUPPORTED_TRANSPORT", "profiles[0].fields.network"))
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.MIHOMO), "UNSUPPORTED_TRANSPORT", "profiles[0].fields.network"))
    }

    @Test
    fun echIsRejectedOnMihomoOnly() {
        val ech = vless(
            "e", mapOf(
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "example.com",
                FieldKeys.ECH_CONFIG to "fake-ech-config",
            ),
        )
        val req = request(listOf(ech), selected = "e")
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).isEmpty())
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.XRAY)).isEmpty())
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.MIHOMO), "UNSUPPORTED_FEATURE", "profiles[0].fields.echConfig"))
    }

    @Test
    fun certPinIsUnsupportedOnMihomoAndXray() {
        val pinned = vless(
            "p", mapOf(
                FieldKeys.TLS to "true",
                FieldKeys.CERT_PIN_SHA256 to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            ),
        )
        val req = request(listOf(pinned), selected = "p")
        val mh = EngineCapabilities.validate(req, KernelEngine.MIHOMO)
        assertTrue(hasError(mh, "UNSUPPORTED_FEATURE", "profiles[0].fields.certPinSha256"))
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue(hasError(xr, "UNSUPPORTED_FEATURE", "profiles[0].fields.certPinSha256"))
        val sb = EngineCapabilities.validate(req, KernelEngine.SING_BOX)
        assertTrue(EngineCapabilities.errorsOf(sb).isEmpty())
        assertTrue(EngineCapabilities.warningsOf(sb).none { it.path == "profiles[0].fields.certPinSha256" })
    }

    @Test
    fun mihomoChainHopGroupIsUnsupportedToMatchGenerator() {
        assertEquals(CapabilityStatus.UNSUPPORTED, EngineCapabilities.chainHopGroup(KernelEngine.MIHOMO).status)
        assertEquals(CapabilityStatus.SUPPORTED, EngineCapabilities.chainHopGroup(KernelEngine.SING_BOX).status)
    }

    @Test
    fun shadowsocksPluginAndUdpOverTcpAreRejectedOnXray() {
        val ssPlugin = profile(
            "s", Protocols.SHADOWSOCKS,
            mapOf(
                FieldKeys.METHOD to "aes-256-gcm",
                FieldKeys.PASSWORD to "test-password",
                FieldKeys.PLUGIN to "obfs-local",
                FieldKeys.PLUGIN_OPTS to "obfs=http",
                FieldKeys.UDP_OVER_TCP to "true",
            ),
        )
        val req = request(listOf(ssPlugin), selected = "s")
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue(hasError(xr, "UNSUPPORTED_FEATURE", "profiles[0].fields.plugin"))
        assertTrue(hasError(xr, "UNSUPPORTED_FEATURE", "profiles[0].fields.udpOverTcp"))
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).isEmpty())
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.MIHOMO)).isEmpty())
    }

    @Test
    fun hysteria2PortHoppingAndObfsAreRejectedOnXray() {
        val hy2 = profile(
            "h", Protocols.HYSTERIA2,
            mapOf(
                FieldKeys.PASSWORD to "test-password",
                FieldKeys.SERVER_PORTS to "443,20000-30000",
                FieldKeys.HOP_INTERVAL to "30s",
                FieldKeys.OBFS to "salamander",
                FieldKeys.OBFS_PASSWORD to "obfs-password",
            ),
        )
        val req = request(listOf(hy2), selected = "h")
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue(hasError(xr, "UNSUPPORTED_FEATURE", "profiles[0].fields.serverPorts"))
        assertTrue(hasError(xr, "UNSUPPORTED_FEATURE", "profiles[0].fields.obfs"))
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.MIHOMO)).isEmpty())
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).isEmpty())
    }

    // ------------------------------------------------------------------ 节点引用语义
    @Test
    fun referencedUnsupportedProfileIsErrorButUnreferencedIsWarning() {
        val good = ss("good")
        val xhttp = vless(
            "bad", mapOf(
                FieldKeys.NETWORK to "xhttp",
                FieldKeys.TLS to "true",
            ),
        )
        // 未引用：sing-box 跳过并 warning，不阻断，也不静默丢弃（有 PROFILE_SKIPPED）
        val skipReq = request(listOf(good, xhttp), selected = "good")
        val sbSkip = EngineCapabilities.validate(skipReq, KernelEngine.SING_BOX)
        assertTrue(EngineCapabilities.errorsOf(sbSkip).isEmpty())
        assertTrue(hasWarning(sbSkip, EngineCapabilities.CODE_PROFILE_SKIPPED, "profiles[1]"))
        assertTrue(hasWarning(EngineCapabilities.validate(skipReq, KernelEngine.MIHOMO), EngineCapabilities.CODE_PROFILE_SKIPPED, "profiles[1]"))
        // Xray 支持 XHTTP，不应警告/报错
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(skipReq, KernelEngine.XRAY)).isEmpty())
        assertTrue(EngineCapabilities.warningsOf(EngineCapabilities.validate(skipReq, KernelEngine.XRAY)).none { it.path == "profiles[1]" })

        // 被选中：必须 error
        val selectedReq = request(listOf(good, xhttp), selected = "bad")
        assertTrue(hasError(EngineCapabilities.validate(selectedReq, KernelEngine.SING_BOX), "UNSUPPORTED_TRANSPORT", "profiles[1].fields.network"))
    }

    @Test
    fun unknownOrUnsupportedSelectionNeverReturnsEmpty() {
        val cases = listOf(
            KernelEngine.SING_BOX to profile("t", Protocols.TSUBASA),
            KernelEngine.MIHOMO to anytls("a"),
            KernelEngine.XRAY to profile("t", Protocols.TUIC, mapOf(FieldKeys.UUID to fakeUuid, FieldKeys.PASSWORD to "test-password")),
        )
        for ((engine, node) in cases) {
            val errors = errors(request(listOf(node), selected = node.id), engine)
            assertTrue("${engine.wire} 选中的不支持节点不得 fail-open", errors.isNotEmpty())
        }
        for (engine in KernelEngine.values()) {
            val unknown = profile("x", "made-up-protocol")
            val errors = errors(request(listOf(unknown), selected = "x"), engine)
            assertTrue("${engine.wire} 未知协议不得 fail-open", errors.any { it.path == "profiles[0].type" })
        }
    }

    @Test
    fun profileCapabilityMergesProtocolAndFields() {
        val anytls = anytls("a")
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.profile(KernelEngine.SING_BOX, anytls))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.profile(KernelEngine.MIHOMO, anytls))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.profile(KernelEngine.XRAY, anytls))

        val xhttp = vless("x", mapOf(FieldKeys.NETWORK to "xhttp", FieldKeys.TLS to "true"))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.profile(KernelEngine.SING_BOX, xhttp))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.profile(KernelEngine.MIHOMO, xhttp))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.profile(KernelEngine.XRAY, xhttp))
    }

    // ------------------------------------------------------------------ 节点 detour / 链式
    @Test
    fun detourToUnsupportedTargetIsErrorAtBothNodesAndRuleReference() {
        val front = ss("front").copy(detourProfileId = "bad")
        val bad = anytls("bad")
        val req = request(listOf(front, bad), selected = "front")
        val issues = EngineCapabilities.validate(req, KernelEngine.MIHOMO)
        assertTrue(hasError(issues, "UNSUPPORTED_PROTOCOL", "profiles[1].type"))
        assertTrue(hasError(issues, "MISSING_DETOUR", "profiles[0].detourProfileId"))
    }

    @Test
    fun detourCycleIsErrorForReferencedChain() {
        val a = ss("a").copy(detourProfileId = "b")
        val b = ss("b").copy(detourProfileId = "a")
        val issues = EngineCapabilities.validate(request(listOf(a, b), selected = "a"), KernelEngine.SING_BOX)
        assertTrue(hasError(issues, "DETOUR_CYCLE", "profiles[0].detourProfileId"))
        assertTrue(hasError(issues, "DETOUR_CYCLE", "profiles[1].detourProfileId"))
    }

    @Test
    fun chainGroupValidatesEachHopAndDuplicate() {
        val a = ss("a")
        val bad = anytls("bad")
        val chain = group("chain", GroupType.CHAIN, listOf("a", "bad"))
        val issues = EngineCapabilities.validate(request(listOf(a, bad), groups = listOf(chain), selected = chain.id), KernelEngine.XRAY)
        assertTrue(hasError(issues, "UNSUPPORTED_PROTOCOL", "profiles[1].type"))
        assertTrue(hasError(issues, "UNSUPPORTED_PROTOCOL", "groups[0].members[1]"))

        val dup = group("chain", GroupType.CHAIN, listOf("a", "a"))
        val dupIssues = EngineCapabilities.validate(request(listOf(a), groups = listOf(dup), selected = dup.id), KernelEngine.SING_BOX)
        assertTrue(hasError(dupIssues, "CHAIN_DUPLICATE", "groups[0].members[1]"))

        val empty = group("chain", GroupType.CHAIN, emptyList())
        val emptyIssues = EngineCapabilities.validate(request(listOf(a), groups = listOf(empty), selected = empty.id), KernelEngine.SING_BOX)
        assertTrue(hasError(emptyIssues, "EMPTY_GROUP", "groups[0].members"))
    }

    @Test
    fun chainGroupCanBeSelectedDirectly() {
        val a = ss("a")
        val b = ss("b")
        val chain = group("chain", GroupType.CHAIN, listOf("a", "b"))
        val req = request(listOf(a, b), groups = listOf(chain), selected = "chain")
        for (engine in KernelEngine.values()) {
            val errors = errors(req, engine)
            assertTrue("$engine 选中链式分组不应报错：$errors", errors.isEmpty())
        }
    }

    @Test
    fun xrayChainHopCannotReferenceGroup() {
        val a = ss("a", groupId = "sel")
        val sel = group("sel", GroupType.SELECTOR)
        val chain = group("chain", GroupType.CHAIN, listOf("sel", "a"))
        val req = request(listOf(a), groups = listOf(sel, chain), selected = chain.id)
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue(hasError(xr, "UNSUPPORTED_CHAIN", "groups[1].members[0]"))
        // sing-box 的 detour 可以指向代理组；Mihomo 生成器当前只接受节点跳，矩阵与生成器一致报不支持
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.SING_BOX), "UNSUPPORTED_CHAIN", "groups[1].members[0]").not())
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.MIHOMO), "UNSUPPORTED_CHAIN", "groups[1].members[0]"))
    }

    // ------------------------------------------------------------------ 代理组
    @Test
    fun selectorAndUrlTestGroupsAreGovernedByEngineCapabilities() {
        val a = ss("a", groupId = "sel")
        val sel = group("sel", GroupType.SELECTOR)
        val req = request(listOf(a), groups = listOf(sel), selected = "a")
        // Xray 没有 selector 组：最终出站用当前选中节点，选中组给 PARTIAL 警告
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue(EngineCapabilities.errorsOf(xr).isEmpty())
        assertTrue(hasWarning(xr, EngineCapabilities.CODE_PARTIAL_FEATURE, "groups[0].type"))
        assertTrue(EngineCapabilities.warningsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).none { it.path == "groups[0].type" })

        // Xray 规则不能引用 selector 组
        val ruleRef = request(
            listOf(a), groups = listOf(sel),
            rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.group("sel"))),
            selected = "a",
        )
        val ruleXr = EngineCapabilities.validate(ruleRef, KernelEngine.XRAY)
        assertTrue(hasError(ruleXr, "UNSUPPORTED_GROUP", "rules[0].outbound"))
        val ruleSb = EngineCapabilities.validate(ruleRef, KernelEngine.SING_BOX)
        assertTrue(EngineCapabilities.errorsOf(ruleSb).isEmpty())

        // Xray urltest 组：balancer + observatory 近似，warning 而不是 error
        val u = ss("u", groupId = "ut")
        val ut = group("ut", GroupType.URL_TEST)
        val utReq = request(
            listOf(u), groups = listOf(ut),
            rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.group("ut"))),
            selected = "u",
        )
        val utXr = EngineCapabilities.validate(utReq, KernelEngine.XRAY)
        assertTrue(EngineCapabilities.errorsOf(utXr).isEmpty())
        assertTrue(hasWarning(utXr, EngineCapabilities.CODE_PARTIAL_FEATURE, "groups[0].type"))
        assertTrue(hasWarning(utXr, EngineCapabilities.CODE_PARTIAL_FEATURE, "rules[0].outbound"))
    }

    @Test
    fun xraySelectorGroupRuleRefOnlyReportsRuleLevelCapabilityErrors() {
        // 1.0.16 追加审计：Xray 规则引用 SELECTOR 组时，阻断错误必须全部落在 rules[N] 的规则级能力码上
        // （不能有 groups[N] 连带错误或 MISSING_OUTBOUND，否则 RuleDegradePolicy 整体返回 null 不弹窗）。
        val withMember = request(
            listOf(ss("a", groupId = "sel")),
            groups = listOf(group("sel", GroupType.SELECTOR)),
            rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.group("sel"))),
            selected = "a",
        )
        val xr = EngineCapabilities.validate(withMember, KernelEngine.XRAY)
        assertTrue(hasError(xr, "UNSUPPORTED_GROUP", "rules[0].outbound"))
        val errors = EngineCapabilities.errorsOf(xr)
        assertTrue(
            "Xray selector 组引用不得产生 groups[N]/MISSING_OUTBOUND 阻断错误：$errors",
            errors.all { it.path.startsWith("rules[0]") && it.code == EngineCapabilities.CODE_UNSUPPORTED_GROUP },
        )

        // 组为空（没有成员）也不得叠加 groups[N] 的 EMPTY_GROUP / rules[N] 的 MISSING_OUTBOUND。
        val empty = request(
            listOf(ss("a")),
            groups = listOf(group("sel", GroupType.SELECTOR)),
            rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.group("sel"))),
            selected = "a",
        )
        val emptyErrors = EngineCapabilities.errorsOf(EngineCapabilities.validate(empty, KernelEngine.XRAY))
        assertTrue(
            "空 SELECTOR 组被规则引用时只能报规则级 UNSUPPORTED_GROUP：$emptyErrors",
            emptyErrors.all { it.path.startsWith("rules[0]") && it.code == EngineCapabilities.CODE_UNSUPPORTED_GROUP },
        )
        assertTrue(emptyErrors.any { it.code == EngineCapabilities.CODE_UNSUPPORTED_GROUP })
    }

    // ------------------------------------------------------------------ 规则
    @Test
    fun xrayRejectsProtocolRuleValuesOutsideSubsetAndInvert() {
        val profile = ss("a")
        val protocolOk = request(listOf(profile), rules = listOf(rule("r", RuleType.PROTOCOL, "tls")), selected = "a")
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(protocolOk, KernelEngine.XRAY)).isEmpty())

        val protocolBad = request(listOf(profile), rules = listOf(rule("r", RuleType.PROTOCOL, "dns")), selected = "a")
        assertTrue(hasError(EngineCapabilities.validate(protocolBad, KernelEngine.XRAY), "INVALID_RULE", "rules[0].value"))

        val inverted = request(listOf(profile), rules = listOf(rule("r", RuleType.DOMAIN, "example.com", invert = true)), selected = "a")
        assertTrue(hasError(EngineCapabilities.validate(inverted, KernelEngine.XRAY), "UNSUPPORTED_RULE", "rules[0].invert"))
        // Mihomo 用 NOT 规则，支持取反
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(inverted, KernelEngine.MIHOMO)).isEmpty())
    }

    @Test
    fun mihomoRejectsProtocolRuleType() {
        val req = request(listOf(ss("a")), rules = listOf(rule("r", RuleType.PROTOCOL, "tls")), selected = "a")
        val mh = EngineCapabilities.validate(req, KernelEngine.MIHOMO)
        assertTrue(hasError(mh, "UNSUPPORTED_RULE", "rules[0].type"))
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).isEmpty())
    }

    @Test
    fun geoSiteRulesRequireSrsOnlyOnSingBox() {
        val r = rule("r", RuleType.GEOSITE, "gfw", OutboundRefs.DIRECT)
        val base = request(listOf(ss("a")), rules = listOf(r), selected = "a")
        // sing-box 依赖 .srs 缓存，缺失必须 error
        assertTrue(hasError(EngineCapabilities.validate(base, KernelEngine.SING_BOX), "RULESET_MISSING", "rules[0].value"))
        val withCache = request(
            listOf(ss("a")), rules = listOf(r), selected = "a",
            availableRuleSets = setOf("geosite-gfw"),
        )
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(withCache, KernelEngine.SING_BOX)).isEmpty())
        // Mihomo/Xray 使用随 APK 打包的离线 geodata（geosite.dat/geoip.dat），v1.0.7 起矩阵为完整支持。
        val mh = EngineCapabilities.validate(base, KernelEngine.MIHOMO)
        assertTrue(EngineCapabilities.errorsOf(mh).isEmpty())
        assertTrue(EngineCapabilities.warningsOf(mh).none { it.path == "rules[0].type" })
        val xr = EngineCapabilities.validate(base, KernelEngine.XRAY)
        assertTrue(EngineCapabilities.errorsOf(xr).isEmpty())
        assertTrue(EngineCapabilities.warningsOf(xr).none { it.path == "rules[0].type" })
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.capability(KernelEngine.MIHOMO, "rule.geosite"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.capability(KernelEngine.XRAY, "rule.geosite"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.capability(KernelEngine.MIHOMO, "rule.geoip"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.capability(KernelEngine.XRAY, "rule.geoip"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.capability(KernelEngine.MIHOMO, "feature.bypass_cn"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.capability(KernelEngine.XRAY, "feature.bypass_cn"))
    }

    @Test
    fun ruleOutboundReferencesAreValidatedPerEngine() {
        val a = ss("a")
        val bad = anytls("bad")
        // 规则引用当前内核不支持的节点
        val req = request(
            listOf(a, bad),
            rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.profile("bad"))),
            selected = "a",
        )
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue(hasError(xr, "UNSUPPORTED_PROTOCOL", "profiles[1].type"))
        assertTrue(hasError(xr, "MISSING_OUTBOUND", "rules[0].outbound"))
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).isEmpty())

        // 不存在的节点
        val missing = request(
            listOf(a),
            rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.profile("nope"))),
            selected = "a",
        )
        assertTrue(hasError(EngineCapabilities.validate(missing, KernelEngine.SING_BOX), "MISSING_OUTBOUND", "rules[0].outbound"))

        // 文件夹分组不可作为规则出站
        val folder = request(
            listOf(a, ss("b", groupId = "f")),
            groups = listOf(group("f", GroupType.FOLDER)),
            rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.group("f"))),
            selected = "a",
        )
        assertTrue(hasError(EngineCapabilities.validate(folder, KernelEngine.SING_BOX), "GROUP_NOT_OUTBOUND", "rules[0].outbound"))

        // Xray 没有 hijack-dns 动作，dns 出站引用必须报错
        val dnsRef = request(
            listOf(a),
            rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.DNS)),
            selected = "a",
        )
        assertTrue(hasError(EngineCapabilities.validate(dnsRef, KernelEngine.XRAY), "UNSUPPORTED_RULE", "rules[0].outbound"))
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(dnsRef, KernelEngine.SING_BOX)).isEmpty())
    }

    @Test
    fun appRulesRequireOwnerLookupAcrossAllThreeEngines() {
        for (engine in KernelEngine.entries) {
            assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.perApp(engine))
            for ((type, value) in listOf(RuleType.PACKAGE to "com.example.app", RuleType.UID to "10123")) {
                val appRule = rule("r", type, value)
                val missing = request(listOf(ss("a")), rules = listOf(appRule), selected = "a")
                assertTrue(hasError(EngineCapabilities.validate(missing, engine), "ANDROID_PROCESS_LOOKUP_UNAVAILABLE", "rules[0].type"))
                val ready = missing.copy(platform = ConfigPlatform(androidProcessLookupAvailable = true), packageUidMap = mapOf("com.example.app" to 10123))
                assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(ready, engine)).isEmpty())
                assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.ruleType(engine, type))
                val editor = EngineCapabilities.rulePreflight(engine, appRule, ready.profiles, ready.groups, ready.settings,
                    platform = ready.platform, packageUidMap = ready.packageUidMap)
                assertTrue(EngineCapabilities.errorsOf(editor).isEmpty())
            }
        }
    }

    // ------------------------------------------------------------------ DNS
    @Test
    fun allFiveDnsProtocolsAreSupportedOnAllEngines() {
        for (engine in KernelEngine.values()) {
            for (protocol in DnsProtocol.values()) {
                assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.dnsProtocol(engine, protocol))
            }
        }
    }

    @Test
    fun xrayDnsRuleRejectAndInsecureAreErrors() {
        val dns = DnsSettings(
            rules = listOf(
                DnsRule(id = "d1", type = DnsRuleType.DOMAIN_SUFFIX, value = "example.com", target = DnsTarget.REJECT),
            ),
        )
        val rejectReq = request(listOf(ss("a")), settings = AppSettings().copy(dns = dns), selected = "a")
        assertTrue(hasError(EngineCapabilities.validate(rejectReq, KernelEngine.XRAY), "UNSUPPORTED_DNS_RULE", "settings.dns.rules[0].target"))

        val insecureRemote = DnsServerConfig(
            protocol = DnsProtocol.HTTPS,
            host = "1.1.1.1",
            port = 443,
            path = "/dns-query",
            detour = DnsDetour.PROXY,
            insecure = true,
        )
        val insecureReq = request(
            listOf(ss("a")),
            settings = AppSettings().copy(dns = DnsSettings(remote = insecureRemote)),
            selected = "a",
        )
        assertTrue(hasError(EngineCapabilities.validate(insecureReq, KernelEngine.XRAY), "UNSUPPORTED_DNS", "settings.dns.remote.insecure"))
    }

    @Test
    fun mihomoDnsKeywordRuleIsRejected() {
        val dns = DnsSettings(
            rules = listOf(
                DnsRule(id = "d1", type = DnsRuleType.DOMAIN_KEYWORD, value = "google", target = DnsTarget.REMOTE),
            ),
        )
        val req = request(listOf(ss("a")), settings = AppSettings().copy(dns = dns), selected = "a")
        assertTrue(hasError(EngineCapabilities.validate(req, KernelEngine.MIHOMO), "UNSUPPORTED_DNS_RULE", "settings.dns.rules[0].type"))
        // sing-box 支持关键词 DNS 规则
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).isEmpty())
    }

    @Test
    fun singBoxDnsGeositeRuleRequiresCachedRuleSet() {
        val dns = DnsSettings(
            rules = listOf(
                DnsRule(id = "d1", type = DnsRuleType.GEOSITE, value = "cn", target = DnsTarget.DIRECT),
            ),
        )
        val base = request(listOf(ss("a")), settings = AppSettings().copy(dns = dns), selected = "a")
        assertTrue(hasError(EngineCapabilities.validate(base, KernelEngine.SING_BOX), "RULESET_MISSING", "settings.dns.rules[0].value"))
        val withCache = request(
            listOf(ss("a")),
            settings = AppSettings().copy(dns = dns),
            selected = "a",
            availableRuleSets = setOf("geosite-cn"),
        )
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(withCache, KernelEngine.SING_BOX)).isEmpty())
    }

    @Test
    fun dnsStrategyAndCacheCapabilitiesAreExplicit() {
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.capability(KernelEngine.SING_BOX, "dns.strategy.ipv6_only"))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.capability(KernelEngine.MIHOMO, "dns.strategy.ipv6_only"))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.capability(KernelEngine.XRAY, "dns.strategy.ipv6_only"))

        val noCache = AppSettings().copy(dns = DnsSettings(cache = false))
        val noCacheReq = request(listOf(ss("a")), settings = noCache, selected = "a")
        val mh = EngineCapabilities.validate(noCacheReq, KernelEngine.MIHOMO)
        assertTrue(EngineCapabilities.errorsOf(mh).isEmpty())
        assertTrue(hasWarning(mh, EngineCapabilities.CODE_PARTIAL_FEATURE, "settings.dns.cache"))
        assertTrue(EngineCapabilities.errorsOf(EngineCapabilities.validate(noCacheReq, KernelEngine.SING_BOX)).isEmpty())

        assertStatus(CapabilityStatus.PARTIAL, EngineCapabilities.capability(KernelEngine.XRAY, "dns.detour_proxy"))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.capability(KernelEngine.MIHOMO, "dns.insecure"))
    }

    @Test
    fun fakeIpIsSupportedOnAllEnginesIncludingXray() {
        for (engine in KernelEngine.values()) {
            assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.fakeIp(engine))
        }
        val settings = AppSettings().copy(dns = DnsSettings(fakeIp = true))
        val req = request(listOf(ss("a")), settings = settings, selected = "a")
        for (engine in KernelEngine.values()) {
            val errors = errors(req, engine)
            assertTrue("$engine FakeIP 不应报错：$errors", errors.isEmpty())
        }
    }

    @Test
    fun xrayDefaultDnsEmitsNonBlockingWarningsOnly() {
        val req = request(listOf(ss("a")), selected = "a")
        val xr = EngineCapabilities.validate(req, KernelEngine.XRAY)
        assertTrue(EngineCapabilities.errorsOf(xr).isEmpty())
        // 默认 remote detour=PROXY 与 strategy=PREFER_IPV4 在 Xray 是部分支持（DNS 泄漏/偏好提示）
        assertTrue(hasWarning(xr, EngineCapabilities.CODE_PARTIAL_FEATURE, "settings.dns.remote.detour"))
        assertTrue(hasWarning(xr, EngineCapabilities.CODE_PARTIAL_FEATURE, "settings.dns.strategy"))
        // 简单 sing-box 配置不应有 warning
        assertTrue(EngineCapabilities.warningsOf(EngineCapabilities.validate(req, KernelEngine.SING_BOX)).isEmpty())
    }

    // ------------------------------------------------------------------ 其它
    @Test
    fun perAppAndDnsCapabilitiesExposePartialStatuses() {
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.perAppRule(KernelEngine.MIHOMO, RuleType.PACKAGE))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.perAppRule(KernelEngine.MIHOMO, RuleType.UID))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.perAppRule(KernelEngine.XRAY, RuleType.PACKAGE))
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.perAppRule(KernelEngine.XRAY, RuleType.UID))

        val fakeSettings = DnsSettings(strategy = IpStrategy.PREFER_IPV4)
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.dns(KernelEngine.SING_BOX, fakeSettings))
        // Mihomo 双栈（ipv6: true + ipv6-timeout）可近似 PREFER_IPV4；严格 IPv4 优先不保证已在 detail 注明
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.dns(KernelEngine.MIHOMO, fakeSettings))
        assertStatus(CapabilityStatus.PARTIAL, EngineCapabilities.dns(KernelEngine.XRAY, fakeSettings))
    }

    @Test
    fun directModeIgnoresRulesAndSelection() {
        val settings = AppSettings().copy(routeMode = RouteMode.DIRECT)
        val req = request(
            listOf(ss("a")),
            rules = listOf(rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.profile("missing"))),
            selected = null,
            settings = settings,
        )
        for (engine in KernelEngine.values()) {
            val errors = errors(req, engine)
            assertTrue("$engine 直连模式不应因规则/选择失败：$errors", errors.isEmpty())
        }
    }

    @Test
    fun ruleSetSrsCapabilityIsSingBoxOnly() {
        assertStatus(CapabilityStatus.SUPPORTED, EngineCapabilities.ruleSetSrs(KernelEngine.SING_BOX))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.ruleSetSrs(KernelEngine.MIHOMO))
        assertStatus(CapabilityStatus.UNSUPPORTED, EngineCapabilities.ruleSetSrs(KernelEngine.XRAY))
    }

    @Test
    fun lanShareWithoutLocalMixedWarnsOnValidatorForAllThreeEngines() {
        // 1.0.16 #4：lanShare 开但 localMixed 关 → 三核校验器统一 WARN（不阻断、不静默成功）。
        val lanOnly = AppSettings(
            localMixedEnabled = false,
            lanShareEnabled = true,
            lanUsername = "tester",
            lanPassword = "test-password",
        )
        for (engine in KernelEngine.values()) {
            val issues = EngineCapabilities.validate(request(listOf(ss("a")), selected = "a", settings = lanOnly), engine)
            assertTrue(
                "$engine 校验器应给 LAN_SHARE_NO_INBOUND warning：$issues",
                hasWarning(issues, EngineCapabilities.CODE_LAN_SHARE_NO_INBOUND, "settings.lanShareEnabled"),
            )
            assertTrue(
                "$engine 该警告不得阻断：${EngineCapabilities.errorsOf(issues)}",
                EngineCapabilities.errorsOf(issues).isEmpty(),
            )
            assertTrue(
                "统一文案应明确无本地监听：${issues.map { it.message }}",
                issues.any { it.code == EngineCapabilities.CODE_LAN_SHARE_NO_INBOUND && it.message.contains("无本地监听") },
            )
        }
        // 用户显式开启 localMixed 时不得误报。
        val withInbound = AppSettings(localMixedEnabled = true, lanShareEnabled = true, lanUsername = "tester", lanPassword = "test-password")
        for (engine in KernelEngine.values()) {
            val issues = EngineCapabilities.validate(request(listOf(ss("a")), selected = "a", settings = withInbound), engine)
            assertTrue(
                "$engine 本地入站开启时不应报 LAN_SHARE_NO_INBOUND：$issues",
                issues.none { it.code == EngineCapabilities.CODE_LAN_SHARE_NO_INBOUND },
            )
        }
    }
}
