package com.yuybox.core.config

import com.yuybox.core.link.SubscriptionParser
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.SubscriptionIds
import com.yuybox.core.model.TunStack
import java.util.Base64

/**
 * 三内核 golden 测试的共享夹具。
 *
 * 约定：
 * - 只使用保留域名（example.com / *.example.com）与文档地址（198.51.100.0/24、203.0.113.0/24）；
 * - 凭据全部为假值（固定 UUID、test-password、固定 base64 密钥），不得替换为真实凭据；
 * - `legacyRealityRuleScenario()` 必须与 `ConfigGeneratorTest.scenarioRealityRule()` 逐字段一致，
 *   这样 `EngineConfigs.generate(..., SING_BOX)` 可以直接复用既有 `golden/vless-reality-rule.json`，
 *   保证旧入口与新入口输出完全相同。修改任一侧夹具时请同步并重新生成 golden。
 */
internal object EngineFixtures {
    const val FAKE_UUID = "11111111-2222-3333-4444-555555555555"
    const val FAKE_PASSWORD = "test-password"

    /** 32 字节 raw URL-safe base64（43 字符、无填充），与 Reality 公钥要求一致。 */
    val FAKE_REALITY_PUBLIC_KEY: String =
        Base64.getUrlEncoder().withoutPadding().encodeToString("0123456789abcdef0123456789abcdef".toByteArray())

    /** 测试用 VLESS Encryption 参数（与 core-link 测试里的 mlkem768x25519plus 一致）。 */
    const val FAKE_VLESS_ENCRYPTION = "mlkem768x25519plus.native.0rtt.AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

    const val RULE_SET_DIR = "/data/user/0/com.yuybox.app/files/rulesets"
    const val WORKING_DIR = "/data/user/0/com.yuybox.app/files"

    fun profile(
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
        engineOverride: KernelEngine? = null,
        source: ProfileSource = ProfileSource.MANUAL,
        subscriptionId: String? = null,
    ): ProxyProfile = ProxyProfile(
        id = id,
        type = type,
        name = name,
        server = server,
        port = port,
        fields = fields,
        groupId = groupId,
        subscriptionId = subscriptionId,
        source = source,
        detourProfileId = detour,
        enabled = enabled,
        sortOrder = sortOrder,
        engineOverride = engineOverride,
    )

    fun rule(
        id: String,
        type: RuleType,
        value: String,
        outbound: String = OutboundRefs.PROXY,
        sortOrder: Int = 0,
        enabled: Boolean = true,
        invert: Boolean = false,
    ): RouteRule = RouteRule(
        id = id,
        type = type,
        value = value,
        outbound = outbound,
        enabled = enabled,
        sortOrder = sortOrder,
        invert = invert,
    )

    fun baseSettings(routeMode: RouteMode = RouteMode.RULE): AppSettings = AppSettings(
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
            remote = DnsServerConfig(
                protocol = DnsProtocol.HTTPS,
                host = "1.1.1.1",
                port = 443,
                path = "/dns-query",
                detour = DnsDetour.PROXY,
            ),
            direct = DnsServerConfig(
                protocol = DnsProtocol.UDP,
                host = "223.5.5.5",
                port = 53,
                path = "",
                detour = DnsDetour.DIRECT,
            ),
        ),
    )

    fun request(
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup> = emptyList(),
        rules: List<RouteRule> = emptyList(),
        selected: String? = profiles.firstOrNull()?.id,
        settings: AppSettings = baseSettings(),
        availableRuleSets: Set<String> = emptySet(),
    ): ConfigRequest = ConfigRequest(
        profiles = profiles,
        groups = groups,
        rules = rules,
        selectedProfileId = selected,
        settings = settings,
        ruleSetDir = RULE_SET_DIR,
        availableRuleSets = availableRuleSets,
        workingDir = WORKING_DIR,
        // 仅模拟宿主能力，真实匹配必须另外验证。
        platform = ConfigPlatform(lanDnsServers = listOf("192.168.1.1"), androidProcessLookupAvailable = true),
        packageUidMap = mapOf("com.example.app" to 10123),
    )

    // ------------------------------------------------------------ sing-box 旧 golden 夹具（逐字段对齐 ConfigGeneratorTest）

    private fun vlessReality(id: String = "vless-1", groupId: String? = "grp-select", sortOrder: Int = 1) = profile(
        id = id,
        type = Protocols.VLESS,
        port = 443,
        fields = mapOf(
            FieldKeys.UUID to FAKE_UUID,
            FieldKeys.SNI to "www.example.com",
            FieldKeys.FINGERPRINT to "chrome",
            FieldKeys.REALITY to "true",
            FieldKeys.PUBLIC_KEY to FAKE_REALITY_PUBLIC_KEY,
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

    private fun ss(id: String = "ss-1", groupId: String? = "grp-select", sortOrder: Int = 2) = profile(
        id = id,
        type = Protocols.SHADOWSOCKS,
        port = 8388,
        fields = mapOf(
            FieldKeys.METHOD to "2022-blake3-aes-128-gcm",
            // 2022 系列要求 base64 编码的 16/32 字节预共享密钥；这是测试用假密钥。
            FieldKeys.PASSWORD to Base64.getEncoder().encodeToString("0123456789abcdef".toByteArray()),
            FieldKeys.MUX to "smux",
        ),
        name = "SS2022",
        groupId = groupId,
        sortOrder = sortOrder,
    )

    private fun trojan(id: String = "trojan-1") = profile(
        id = id,
        type = Protocols.TROJAN,
        port = 443,
        fields = mapOf(
            FieldKeys.PASSWORD to FAKE_PASSWORD,
            FieldKeys.SNI to "trojan.example.com",
            FieldKeys.NETWORK to "grpc",
            FieldKeys.SERVICE_NAME to "svc",
            FieldKeys.TLS to "true",
        ),
        name = "Trojan gRPC",
    )

    /**
     * 与既有 `ConfigGeneratorTest.scenarioRealityRule()` 完全相同的请求。
     * 用于验证 `EngineConfigs.generate(..., SING_BOX)` 与旧 `ConfigGenerator.generate()` 输出一致，
     * 并直接复用既有 `golden/vless-reality-rule.json`（不新增 sing-box 基础 golden）。
     */
    fun legacyRealityRuleScenario(): ConfigRequest {
        val profiles = listOf(
            vlessReality(),
            ss(),
            trojan(),
            profile(
                id = "vmess-1",
                type = Protocols.VMESS,
                port = 443,
                fields = mapOf(
                    FieldKeys.UUID to FAKE_UUID,
                    FieldKeys.TLS to "true",
                    FieldKeys.SNI to "vm.example.com",
                ),
                name = "VMess TLS",
            ),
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
        return request(
            profiles = profiles,
            groups = groups,
            rules = rules,
            selected = "vless-1",
            settings = baseSettings().copy(bypassLan = true, bypassCn = true),
            availableRuleSets = setOf("geosite-cn", "geoip-cn"),
        )
    }

    // ------------------------------------------------------------ 两跳链式：节点 A -> 节点 B，CHAIN 组 + 规则引用 group:chain

    fun chainScenario(): ConfigRequest {
        val first = profile(
            id = "chain-first",
            type = Protocols.VLESS,
            server = "198.51.100.10",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to FAKE_UUID,
                FieldKeys.FLOW to "xtls-rprx-vision",
                FieldKeys.SECURITY to "reality",
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "www.example.com",
                FieldKeys.FINGERPRINT to "chrome",
                FieldKeys.REALITY to "true",
                FieldKeys.PUBLIC_KEY to FAKE_REALITY_PUBLIC_KEY,
                FieldKeys.SHORT_ID to "0123abcd",
            ),
            name = "链首 Reality Vision",
            sortOrder = 1,
        )
        val exit = profile(
            id = "chain-exit",
            type = Protocols.TROJAN,
            server = "198.51.100.11",
            port = 443,
            fields = mapOf(
                FieldKeys.PASSWORD to FAKE_PASSWORD,
                FieldKeys.SNI to "exit.example.com",
                FieldKeys.TLS to "true",
            ),
            name = "链尾 Trojan",
            sortOrder = 2,
        )
        val chain = ProxyGroup(
            id = "chain-main",
            name = "两跳链式",
            type = GroupType.CHAIN,
            members = listOf("chain-first", "chain-exit"),
            sortOrder = 0,
        )
        val rules = listOf(
            rule("r-chain", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.group("chain-main"), sortOrder = 1),
            rule("r-direct", RuleType.IP_CIDR, "203.0.113.0/24", OutboundRefs.DIRECT, sortOrder = 2),
        )
        return request(
            profiles = listOf(first, exit),
            groups = listOf(chain),
            rules = rules,
            selected = "chain-main",
            settings = baseSettings(),
            availableRuleSets = emptySet(),
        )
    }

    // ------------------------------------------------------------ Xray 专有：XHTTP + VLESS Encryption + REALITY/Vision(MLKEM)

    fun xrayAdvancedScenario(): ConfigRequest {
        val xhttp = profile(
            id = "xhttp-1",
            type = Protocols.VLESS,
            server = "198.51.100.30",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to FAKE_UUID,
                FieldKeys.NETWORK to "xhttp",
                FieldKeys.PATH to "/xhttp",
                FieldKeys.HOST to "xhttp.example.com",
                FieldKeys.MODE to "auto",
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "xhttp.example.com",
                FieldKeys.ALPN to "h2,http/1.1",
                FieldKeys.FINGERPRINT to "chrome",
                FieldKeys.ENCRYPTION to FAKE_VLESS_ENCRYPTION,
            ),
            name = "XHTTP VLESS Encryption",
            sortOrder = 1,
        )
        val realityVision = profile(
            id = "reality-vision-1",
            type = Protocols.VLESS,
            server = "198.51.100.31",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to FAKE_UUID,
                FieldKeys.FLOW to "xtls-rprx-vision",
                FieldKeys.SECURITY to "reality",
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "www.example.com",
                FieldKeys.FINGERPRINT to "chrome",
                FieldKeys.REALITY to "true",
                FieldKeys.PUBLIC_KEY to FAKE_REALITY_PUBLIC_KEY,
                FieldKeys.SHORT_ID to "0123abcd",
                FieldKeys.ENCRYPTION to FAKE_VLESS_ENCRYPTION,
            ),
            name = "Reality MLKEM Vision",
            sortOrder = 2,
        )
        return request(
            profiles = listOf(xhttp, realityVision),
            groups = emptyList(),
            // 1.0.16：Xray 生成器只写被引用节点的出站；用规则显式引用 Reality/Vision 节点，
            // 保证该 golden 场景同时覆盖 XHTTP 与 Reality+Vision 两种出站。
            rules = listOf(
                EngineFixtures.rule("r-reality", RuleType.DOMAIN_SUFFIX, "vision.example.com", OutboundRefs.profile("reality-vision-1")),
            ),
            selected = "xhttp-1",
            settings = baseSettings(),
        )
    }

    // ------------------------------------------------------------ Mihomo：Clash 订阅导入（proxies 全部保留）+ 规则集分流

    private fun clashSubscriptionSample(): String =
        EngineFixtures::class.java.getResourceAsStream("/fixtures/clash-subscription.example.yaml")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: error("缺少测试夹具 /fixtures/clash-subscription.example.yaml")

    fun mihomoClashImportScenario(): ConfigRequest {
        val parsed = SubscriptionParser.parseClashYaml(clashSubscriptionSample())
        check(parsed.errors.isEmpty()) {
            "Clash 夹具应无解析错误：" + parsed.errors.joinToString { "${it.field}: ${it.message}" }
        }
        val grouped = parsed.profiles.mapIndexed { index, profile ->
            profile.copy(groupId = "clash-select", sortOrder = index)
        }
        // 落库路径：订阅节点会经 SubscriptionIds 重映射为确定性 id；测试里同样先重映射，
        // 再清零时间戳，保证 golden 多次运行完全一致。
        val imported = SubscriptionIds.remapForSubscription("sub-clash-1", grouped)
            .map { it.copy(createdAt = 0L, updatedAt = 0L) }
        val selected = imported.firstOrNull { it.name == "Clash VLESS Reality" }?.id
            ?: error("Clash 夹具缺少 Clash VLESS Reality")
        val group = ProxyGroup(
            id = "clash-select",
            name = "Clash 代理组",
            type = GroupType.SELECTOR,
            sortOrder = 0,
        )
        val rules = listOf(
            rule("c-domain", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.group("clash-select"), sortOrder = 10),
            rule("c-geosite", RuleType.GEOSITE, "cn", OutboundRefs.DIRECT, sortOrder = 20),
            rule("c-geoip", RuleType.GEOIP, "cn", OutboundRefs.DIRECT, sortOrder = 30),
            rule("c-ads", RuleType.DOMAIN_KEYWORD, "ads", OutboundRefs.BLOCK, sortOrder = 40),
            rule("c-ip", RuleType.IP_CIDR, "198.51.100.0/24", OutboundRefs.DIRECT, sortOrder = 50),
        )
        return request(
            profiles = imported,
            groups = listOf(group),
            rules = rules,
            selected = selected,
            settings = baseSettings().copy(bypassLan = true, bypassCn = false),
            availableRuleSets = setOf("geosite-cn", "geoip-cn"),
        )
    }
    // ------------------------------------------------------------ 三内核「绕过大陆」：规则/DNS/默认出站语义

    fun bypassCnScenario(bypassCn: Boolean = true, fakeIp: Boolean = false): ConfigRequest {
        val node = profile(
            id = "bypass-node",
            type = Protocols.VLESS,
            server = "example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to FAKE_UUID,
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "edge.example.com",
            ),
            name = "Bypass Node",
        )
        val base = baseSettings()
        return request(
            profiles = listOf(node),
            groups = emptyList(),
            rules = emptyList(),
            selected = node.id,
            settings = base.copy(
                routeMode = RouteMode.RULE,
                bypassLan = true,
                bypassCn = bypassCn,
                dns = base.dns.copy(fakeIp = fakeIp),
            ),
            availableRuleSets = setOf("geosite-cn", "geoip-cn"),
        )
    }

    fun globalRouteScenario(): ConfigRequest {
        val node = profile(
            id = "global-node",
            type = Protocols.VLESS,
            server = "example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to FAKE_UUID,
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "edge.example.com",
            ),
            name = "Global Node",
        )
        return request(
            profiles = listOf(node),
            selected = node.id,
            settings = baseSettings().copy(routeMode = RouteMode.GLOBAL),
        )
    }

}
