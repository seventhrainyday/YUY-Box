package com.yuybox.core.config

import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupDefaults
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.TunStack
import java.util.Base64

/**
 * Mihomo v1.19.36 YAML 配置生成器（Clash Meta 配置格式）。
 *
 * 生成前运行 [EngineCapabilities.validate]；矩阵 error 或本生成器字段级错误一律 Failure，
 * 不静默丢弃节点/规则。遥测通过运行时注入的 127.0.0.1 随机端口 + 随机 secret 的 Clash API，
 * 生成配置不包含 external-controller / secret。
 */
object MihomoConfigGenerator : EngineConfigGenerator {
    override val engine: KernelEngine = KernelEngine.MIHOMO
    override val format: ConfigFormat = ConfigFormat.MIHOMO_YAML

    private val SUPPORTED = setOf(
        Protocols.SHADOWSOCKS, Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN,
        Protocols.HYSTERIA, Protocols.HYSTERIA2, Protocols.TUIC, Protocols.WIREGUARD,
        Protocols.SSH, Protocols.SOCKS, Protocols.HTTP,
    )
    private val VMESS_CIPHERS = setOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305", "aes-128-cfb")
    // 1.0.16：bypassLan 收窄为 RFC1918 + 链路本地（169.254/16），不再把 0/8、127/8、CGNAT、
    // 文档/组播等整段直连；FakeIP 段 198.18.0.0/15 单独由安全 REJECT 规则处理（绝不 DIRECT）。
    // 1.0.16 #8：私网段定义与 sing-box / Xray 共用 [LanBypassRules] 同一常量（RFC1918 + 链路本地）。
    // 1.0.16 追加审计：IPv6 ULA fc00::/7 覆盖 Mihomo FakeIP 池 fc00::/18，但 FakeIP 段 REJECT 规则
    // 恒排在 bypassLan 之前（见 buildRouteRules），假 IP 先被拒，不会落入这里的 DIRECT；
    // Xray 排在 FakeIP 之前的私有 IP:53 直连旁路改用 [LanBypassRules.dnsBypassRanges] 排除 FakeIP 段。
    private val BYPASS_LAN_IPV4: List<String> get() = LanBypassRules.IPV4
    // IPv6 对应 ULA + 链路本地；不直连 ::1/ff00::/8 等其余段。
    private val BYPASS_LAN_IPV6: List<String> get() = LanBypassRules.IPV6
    private val RESERVED_PROXY_NAMES = setOf(
        "DIRECT", "REJECT", "REJECT-DROP", "PASS", "GLOBAL", "COMPATIBLE",
    )

    private fun safe(id: String) = MihomoFormats.sanitizeTagId(id)
    private fun pTag(id: String) = "p_" + safe(id)
    private fun gTag(id: String) = "g_" + safe(id)
    private fun split(raw: String) = MihomoFormats.splitValues(raw)

    private fun isIp(value: String) = MihomoFormats.isIpLiteral(value)

    // The native decoder accepts unpadded base64url only. Validate and emit the same bytes.
    private fun realityPublicKey(value: String): String? {
        val raw = value.trim()
        val bytes = runCatching { Base64.getUrlDecoder().decode(raw) }.getOrNull()
            ?: runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
        return bytes?.takeIf { it.size == 32 }?.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    }

    private fun realityEnabled(profile: ProxyProfile): Boolean =
        profile.fieldBool(FieldKeys.REALITY) ||
            profile.field(FieldKeys.SECURITY).trim().equals("reality", ignoreCase = true)

    private fun normalizeDomain(value: String): String? {
        val v = value.trim().lowercase().removeSuffix(".")
        if (v.isEmpty() || v.any { it.isWhitespace() } || v.contains('/') || v.contains(',')) return null
        return v
    }

    private fun normalizeDnsPolicyDomain(value: String): String? {
        val v = value.trim().lowercase().removeSuffix(".")
        if (v.isEmpty() || v.any { it.isWhitespace() } || v.contains('/') || v.contains(':')) return null
        return v
    }

    /** nameserver-policy 的 DOMAIN_SUFFIX 值：去掉已有 `+.`/`.`/`*.` 前缀与尾点，返回裸域。 */
    private fun normalizeDnsPolicySuffix(value: String): String? {
        var v = value.trim().lowercase()
        if (v.startsWith("+.")) v = v.substring(2)
        if (v.startsWith("*.")) v = v.substring(2)
        v = v.trimStart('.').trimEnd('.')
        if (v.isEmpty() || v.any { it.isWhitespace() } || v.contains('/') || v.contains(':')) return null
        return v
    }

    override fun generate(request: ConfigRequest): EngineConfigResult {
        val issues = EngineCapabilities.validate(request, KernelEngine.MIHOMO)
        val errors = EngineCapabilities.errorsOf(issues).toMutableList()
        val warnings = EngineCapabilities.warningsOf(issues).toMutableList()
        fun err(code: String, path: String, message: String, hint: String = "") {
            errors += ConfigMessage(code, path, message, hint)
        }
        fun warn(code: String, path: String, message: String, hint: String = "") {
            warnings += ConfigMessage(code, path, message, hint)
        }

        val settings = request.settings.resolvedIpv6(request.platform.ipv6Available)
        val lanServers = DnsServerRules.lanServers(request.platform, settings.ipv6Mode != Ipv6Mode.DISABLED)
        val lanDnsList = if (lanServers.isEmpty()) listOf("rcode://refused") else
            lanServers.map { "udp://${DnsServerRules.bracketIfIpv6(it)}:53#DIRECT" }
        if (lanServers.isEmpty()) {
            warn("DNS_LAN_UNAVAILABLE", "platform.lanDnsServers", "当前底层网络未提供可用的私网 DNS：局域网域名解析和连接会明确拒绝，不会转发到公网 DNS", "连接提供私网 DNS 的局域网后重连")
        }
        val profiles = request.profiles
        val groups = request.groups
        val rules = request.rules
        val profileById = LinkedHashMap<String, ProxyProfile>()
        val profileIndex = LinkedHashMap<String, Int>()
        for ((i, p) in profiles.withIndex()) if (!profileById.containsKey(p.id)) { profileById[p.id] = p; profileIndex[p.id] = i }
        val groupById = LinkedHashMap<String, ProxyGroup>()
        val groupIndex = LinkedHashMap<String, Int>()
        for ((i, g) in groups.withIndex()) if (!groupById.containsKey(g.id)) { groupById[g.id] = g; groupIndex[g.id] = i }

        val skippedIds = warnings.filter { it.code == EngineCapabilities.CODE_PROFILE_SKIPPED }
            .mapNotNull { w -> Regex("^profiles\\[(\\d+)]$").find(w.path)?.groupValues?.get(1)?.toIntOrNull() }
            .mapNotNull { profiles.getOrNull(it)?.id }.toSet()

        fun effectiveEngine(p: ProxyProfile): KernelEngine = p.engineOverride ?: KernelEngine.MIHOMO
        fun usable(p: ProxyProfile, index: Int): Boolean =
            p.enabled && p.id !in skippedIds && index !in profiles.indices.filter { profiles[it].id in skippedIds } &&
                effectiveEngine(p) == KernelEngine.MIHOMO && p.type.lowercase() in SUPPORTED

        val isDirect = settings.routeMode == RouteMode.DIRECT
        val isRule = settings.routeMode == RouteMode.RULE
        val probe = request.routeProbeListener { errors += it }
        val fakeIpActive = settings.dns.fakeIp
        warn("BUILTIN_SAFETY_RULE_PRIORITY", "rules", "假 IP 拒绝与 LAN 名称保护先于用户规则；规则模式 FakeIP 开启时还会优先拒绝 DoT 853，TUN DNS 劫持覆盖 53")
        val selectedId = request.selectedProfileId?.trim().orEmpty()
        if (settings.tunMtu !in 1280..65535) {
            err(
                "INVALID_MTU", "settings.tunMtu",
                "MTU 必须在 1280 到 65535 之间（当前 ${settings.tunMtu}）",
                "在 TUN 设置里改回常用值 9000 或 1500",
            )
        }
        // 1.0.16 #4：lanShare 开启但 localMixed 关闭 → 不会写 mixed-port/allow-lan（无本地监听），
        // 三核统一 WARN、不阻断。EngineCapabilities.validate 已给同一份，按 code 去重后再补。
        EngineCapabilities.lanShareNoInboundWarning(settings)?.let { msg ->
            if (warnings.none { it.code == msg.code }) warn(msg.code, msg.path, msg.message, msg.hint)
        }
        var selectedProfile: ProxyProfile? = null
        var selectedGroup: ProxyGroup? = null
        var selectedChain: ProxyGroup? = null
        if (!isDirect) {
            if (selectedId.isEmpty()) {
                err("NO_ACTIVE_PROFILE", "selectedProfileId", "尚未选择节点", "在节点列表选择一个节点，或把路由模式切换为「直连」")
            } else {
                val p = profileById[selectedId]
                if (p != null) {
                    selectedProfile = p
                    if (!p.enabled) err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点「${p.name}」已被禁用", "启用该节点或选择其他节点")
                    val g = p.groupId?.let { groupById[it] }
                    if (g != null && g.type == GroupType.CHAIN) {
                        err("CHAIN_SELECTED_BY_MEMBER", "profiles[${profileIndex[p.id]}].groupId", "选中节点「${p.name}」的所属分组指向链式分组「${g.name}」，链式组不能通过成员节点选中", "直接选中链组 id 激活链路，或把节点移出链式分组")
                    } else if (g != null && g.type != GroupType.FOLDER) {
                        selectedGroup = g
                    }
                } else {
                    val g = groupById[selectedId]
                    when {
                        g == null -> err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点不存在（可能已被删除）", "重新选择一个节点")
                        g.type == GroupType.CHAIN -> selectedChain = g
                        // 直接选中 selector / url-test 组（三内核一致支持）：最终出站就是该组出站。
                        g.type == GroupType.SELECTOR || g.type == GroupType.URL_TEST -> selectedGroup = g
                        else -> err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的分组「${g.name}」是普通文件夹，不能作为出站", "选择具体节点、选择/自动测速组或链式组")
                    }
                }
            }
        }

        // 硬引用 / 内核一致性
        val hardProfileIds = LinkedHashSet<String>()
        val referencedChainIds = LinkedHashSet<String>()
        selectedProfile?.let { hardProfileIds += it.id }
        selectedGroup?.let { g -> profiles.filter { it.enabled && it.groupId == g.id }.forEach { hardProfileIds += it.id } }
        selectedChain?.let { referencedChainIds += it.id }
        fun addGroupRefs(group: ProxyGroup) {
            when (group.type) {
                GroupType.CHAIN -> group.members.forEach { raw ->
                    val m = raw.trim()
                    val pid = when {
                        m.startsWith("profile:") -> m.removePrefix("profile:")
                        m.startsWith("group:") -> null
                        else -> if (profileById.containsKey(m)) m else null
                    }
                    if (pid != null) hardProfileIds += pid
                    else groupById[m.removePrefix("group:")]?.let { nested ->
                        if (nested.type == GroupType.CHAIN) referencedChainIds += nested.id
                    }
                }
                GroupType.FOLDER -> Unit
                else -> profiles.filter { it.enabled && it.groupId == group.id }.forEach { hardProfileIds += it.id }
            }
        }
        if (isRule) {
            for (rule in rules) if (rule.enabled) {
                val ref = rule.outbound.trim()
                when {
                    OutboundRefs.isProfile(ref) -> hardProfileIds += OutboundRefs.profileId(ref)
                    OutboundRefs.isGroup(ref) -> groupById[OutboundRefs.groupId(ref)]?.let { g ->
                        if (g.type == GroupType.CHAIN) referencedChainIds += g.id
                        addGroupRefs(g)
                    }
                }
            }
        }
        selectedGroup?.let { addGroupRefs(it) }
        for (id in hardProfileIds) {
            val p = profileById[id] ?: continue
            if (effectiveEngine(p) != KernelEngine.MIHOMO) {
                err("ENGINE_MISMATCH", "profiles[${profileIndex[id]}].engineOverride", "节点「${p.name}」使用 ${effectiveEngine(p).wire} 内核，不能写入 Mihomo 配置", "把 engineOverride 改为 Mihomo 或跟随全局默认内核")
            }
        }

        // 字段级兜底（矩阵未覆盖的组合在这里显式报错/跳过）
        val invalidIds = LinkedHashSet<String>()
        fun fieldProblem(p: ProxyProfile, code: String, field: String, message: String, hint: String = "") {
            val idx = profileIndex[p.id] ?: return
            val path = "profiles[$idx].fields.$field"
            invalidIds += p.id
            if (p.id in hardProfileIds) err(code, path, message, hint)
            else {
                warn("PROFILE_SKIPPED", "profiles[$idx]", "节点「${p.name}」已跳过：$message", hint)
            }
        }
        for ((index, p) in profiles.withIndex()) {
            if (!p.enabled || p.id in skippedIds || effectiveEngine(p) != KernelEngine.MIHOMO) continue
            val type = p.type.lowercase()
            if (type !in SUPPORTED) continue
            if (p.server.isBlank()) fieldProblem(p, "MISSING_FIELD", "server", "节点缺少服务器地址")
            if (p.port !in 1..65535) fieldProblem(p, "INVALID_FIELD", "port", "端口必须在 1..65535")
            fun need(key: String, label: String) {
                if (p.field(key).isBlank()) fieldProblem(p, "MISSING_FIELD", key, "缺少$label")
            }
            if (type in setOf(Protocols.TROJAN, Protocols.HYSTERIA, Protocols.HYSTERIA2, Protocols.TUIC) &&
                (!p.fieldBool(FieldKeys.TLS, default = true) || p.field(FieldKeys.SECURITY).trim().equals("none", true))) {
                fieldProblem(p, "INVALID_FIELD", FieldKeys.TLS, "Mihomo 的 $type 出站不能关闭 TLS", "启用 TLS 或移除显式关闭选项")
            }
            when (type) {
                Protocols.SHADOWSOCKS -> { need(FieldKeys.METHOD, "加密方式"); need(FieldKeys.PASSWORD, "密码") }
                Protocols.VMESS, Protocols.VLESS -> need(FieldKeys.UUID, "UUID")
                Protocols.TROJAN, Protocols.HYSTERIA, Protocols.HYSTERIA2 -> need(FieldKeys.PASSWORD, "密码")
                Protocols.TUIC -> { need(FieldKeys.UUID, "UUID"); need(FieldKeys.PASSWORD, "密码") }
                Protocols.WIREGUARD -> {
                    need(FieldKeys.PRIVATE_KEY, "私钥"); need(FieldKeys.PEER_PUBLIC_KEY, "对端公钥"); need(FieldKeys.LOCAL_ADDRESS, "本地地址")
                    val addrs = split(p.field(FieldKeys.LOCAL_ADDRESS))
                    val v4 = addrs.filter { !it.contains(':') }
                    val v6 = addrs.filter { it.contains(':') }
                    if (v4.size > 1 || v6.size > 1) {
                        fieldProblem(p, "INVALID_FIELD", FieldKeys.LOCAL_ADDRESS, "Mihomo WireGuard 只支持一个 IPv4 和一个 IPv6 本地地址，当前配置会留下悬空引用")
                    }
                    val allowedRaw = p.fields["allowedIPs"] ?: p.fields["allowedIps"]
                    if (allowedRaw != null) {
                        val allowed = split(allowedRaw)
                        if (allowed.isEmpty() || allowed.any { !MihomoFormats.isValidCidrOrIp(it) } ||
                            (settings.ipv6Mode == Ipv6Mode.DISABLED && allowed.all { ':' in it })) {
                            fieldProblem(p, "INVALID_FIELD", "allowedIPs", "WireGuard allowedIPs 必须全部是合法 IP/CIDR；不会自动替换为默认全隧道范围")
                        }
                    }
                    val reservedRaw = p.field(FieldKeys.RESERVED)
                    if (reservedRaw.isNotBlank()) {
                        val reserved = split(reservedRaw).mapNotNull(String::toIntOrNull)
                        if (reserved.size != 3 || reserved.any { it !in 0..255 }) {
                            fieldProblem(p, "INVALID_FIELD", FieldKeys.RESERVED, "WireGuard reserved 必须恰好包含 3 个 0..255 整数")
                        }
                    }
                }
                Protocols.SOCKS -> {
                    val ver = p.field(FieldKeys.SOCKS_VERSION).trim()
                    if (ver.isNotBlank() && ver.lowercase() != "5") fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.SOCKS_VERSION, "Mihomo 只支持 SOCKS5")
                }
                Protocols.SSH -> {
                    if (p.field(FieldKeys.CLIENT_VERSION).isNotBlank()) fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.CLIENT_VERSION, "Mihomo SSH 出站不支持 client_version")
                }
            }
            if (p.field(FieldKeys.CERT_PIN_SHA256).isNotBlank()) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.CERT_PIN_SHA256, "Mihomo 的 certificate pin 是证书 DER SHA-256，当前 SPKI pin 无法安全转换")
            }
            if (p.field(FieldKeys.ECH_CONFIG).isNotBlank()) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.ECH_CONFIG, "YUY-Box 暂未接入 Mihomo 的 ECH 配置")
            }
            val reality = realityEnabled(p)
            if (!reality) {
                // Never discard imported Reality parameters by emitting ordinary TLS.
                // Require an explicit choice so an old switch value cannot change the protocol.
                for (field in listOf(FieldKeys.PUBLIC_KEY, FieldKeys.SHORT_ID)) {
                    if (p.field(field).isNotBlank()) {
                        fieldProblem(
                            p, "INVALID_FIELD", field,
                            "存在 Reality 参数但未启用 Reality，不能降级为普通 TLS",
                            "启用 REALITY 或设置 security=reality；若要使用普通 TLS，请清空 publicKey 和 shortId",
                        )
                    }
                }
            }
            if (reality) {
                if (type !in setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)) {
                    fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.REALITY, "Mihomo Reality 仅支持 VMess/VLESS/Trojan")
                }
                val publicKey = p.field(FieldKeys.PUBLIC_KEY).trim()
                if (publicKey.isEmpty()) {
                    fieldProblem(p, "MISSING_FIELD", FieldKeys.PUBLIC_KEY, "Reality 需要 X25519 公钥，不能降级为普通 TLS")
                } else if (realityPublicKey(publicKey) == null) {
                    fieldProblem(p, "INVALID_FIELD", FieldKeys.PUBLIC_KEY, "Reality 公钥必须是 base64 或 base64url 编码的 32 字节 X25519 公钥")
                }
                val fingerprint = p.field(FieldKeys.FINGERPRINT).trim().lowercase()
                if (fingerprint.isNotEmpty() && fingerprint != "chrome") {
                    warn("REALITY_FINGERPRINT_COMPATIBILITY", "profiles[$index].fields.fingerprint",
                        "已保留指定指纹。要求 X25519MLKEM768 的 REALITY 服务端可能拒绝该指纹", "可使用 chrome 指纹")
                }
                if (p.field(FieldKeys.SPIDER_X).isNotBlank()) {
                    warn("REALITY_SPIDER_X_UNUSED", "profiles[$index].fields.spiderX",
                        "spiderX 仅供 Xray 在认证失败后使用。Mihomo 认证失败时关闭连接，不发送额外请求")
                }
                val shortId = p.field(FieldKeys.SHORT_ID).trim()
                if (shortId.isNotEmpty() && (shortId.length > 16 || shortId.length % 2 != 0 || !shortId.matches(Regex("[0-9a-fA-F]+")))) {
                    fieldProblem(p, "INVALID_FIELD", FieldKeys.SHORT_ID, "Reality shortId 必须是偶数长度、不超过 16 位的十六进制字符串")
                }
                if (p.field(FieldKeys.TLS).trim().lowercase() in setOf("false", "0", "no", "off")) {
                    fieldProblem(p, "INVALID_FIELD", FieldKeys.TLS, "关闭 TLS 与启用 Reality 冲突")
                }
                if (p.field(FieldKeys.SNI).isBlank()) {
                    fieldProblem(p, "MISSING_FIELD", FieldKeys.SNI, "Reality 必须填写 SNI")
                }
            }
            if (p.field("mldsa65Verify").isNotBlank()) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", "mldsa65Verify", "Mihomo Android 版支持混合密钥交换，不支持 ML-DSA-65 证书验证")
            }
            val muxRaw = p.field(FieldKeys.MUX).trim().lowercase()
            if (muxRaw.isNotBlank() && muxRaw !in setOf("none", "off", "false", "0", "true", "on", "1", "smux", "h2mux", "yamux")) {
                fieldProblem(p, "INVALID_FIELD", FieldKeys.MUX, "Mihomo smux 协议值不受支持")
            }
            if (muxRaw in setOf("true", "on", "1", "smux", "h2mux", "yamux")) {
                if (type == Protocols.TUIC) {
                    fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.MUX, "Mihomo TUIC 不支持 smux，已拒绝启用多路复用")
                } else if (type !in setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)) {
                    fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.MUX, "该 Mihomo 协议不支持 smux")
                }
            }
            if (type == Protocols.VLESS && p.field(FieldKeys.ENCRYPTION).isNotBlank() && !p.field(FieldKeys.ENCRYPTION).equals("none", true)) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.ENCRYPTION, "YUY-Box 暂未接入 Mihomo 的 VLESS Encryption")
            }
            if (type != Protocols.HYSTERIA && type != Protocols.HYSTERIA2 && p.field(FieldKeys.HOP_INTERVAL).isNotBlank()) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.HOP_INTERVAL, "只有 Hysteria/Hysteria2 支持 hop interval")
            }
            // udpOverTcp 可能是全局字段/解析默认值；只有明确启用（true/1/yes/on）且协议不支持时才报错，
            // 避免把非 SS 节点上默认写入的 "false" 当作启用。
            val udpOverTcpOn = p.field(FieldKeys.UDP_OVER_TCP).trim().lowercase().let { it == "true" || it == "1" || it == "yes" || it == "on" }
            if (udpOverTcpOn && type != Protocols.SHADOWSOCKS) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.UDP_OVER_TCP, "Mihomo 仅 Shadowsocks 出站支持 UDP over TCP")
            }
            if (type == Protocols.HYSTERIA || type == Protocols.HYSTERIA2) {
                val ports = p.field(FieldKeys.SERVER_PORTS)
                if (ports.isNotBlank() && MihomoFormats.normalizePortSpec(ports) == null) {
                    fieldProblem(p, "INVALID_FIELD", FieldKeys.SERVER_PORTS, "端口跳跃格式不合法")
                }
                val hi = p.field(FieldKeys.HOP_INTERVAL)
                if (hi.isNotBlank() && MihomoFormats.parseDurationSeconds(hi) == null) {
                    fieldProblem(p, "INVALID_FIELD", FieldKeys.HOP_INTERVAL, "hop_interval 格式不合法")
                }
            }
            if (p.field(FieldKeys.SERVER_PORTS).isNotBlank() && type != Protocols.HYSTERIA && type != Protocols.HYSTERIA2) {
                fieldProblem(p, "UNSUPPORTED_FEATURE", FieldKeys.SERVER_PORTS, "只有 Hysteria/Hysteria2 支持 serverPorts")
            }
        }

        // 链式解析（Mihomo 支持 dialer-proxy；这里只接受节点跳，组跳在 Mihomo 虽可指向组，但统一按显式节点链处理）
        val chainHops = LinkedHashMap<String, List<ProxyProfile>>()
        val chainHopTags = LinkedHashMap<String, List<String>>()
        fun resolveChain(group: ProxyGroup): List<ProxyProfile>? {
            val gIdx = groupIndex[group.id] ?: -1
            val path = if (gIdx >= 0) "groups[$gIdx].members" else "groups[id=${group.id}].members"
            if (group.members.isEmpty()) { err("CHAIN_EMPTY", path, "链式分组「${group.name}」没有任何跳", "至少添加两个节点跳"); return null }
            val hops = ArrayList<ProxyProfile>()
            val seen = LinkedHashSet<String>()
            var ok = true
            for ((j, raw) in group.members.withIndex()) {
                val m = raw.trim(); val mpath = "$path[$j]"
                if (m.isEmpty()) { err("CHAIN_HOP_MISSING", mpath, "链式分组第 ${j + 1} 跳为空", "删除空项或选择一个节点"); ok = false; continue }
                if (m.startsWith("group:")) { err("CHAIN_HOP_UNSUPPORTED", mpath, "Mihomo 链式组生成器暂不支持把分组作为跳", "把该跳改成具体节点"); ok = false; continue }
                val id = if (m.startsWith("profile:")) m.removePrefix("profile:") else m
                val p = profileById[id]
                if (p == null) { err("CHAIN_HOP_MISSING", mpath, "链式分组第 ${j + 1} 跳引用的节点不存在", "重新选择该跳"); ok = false; continue }
                if (!p.enabled) { err("CHAIN_HOP_DISABLED", mpath, "链式分组第 ${j + 1} 跳节点「${p.name}」已被禁用", "启用该节点或从链中移除"); ok = false; continue }
                if (effectiveEngine(p) != KernelEngine.MIHOMO) { err("CHAIN_HOP_UNSUPPORTED", mpath, "链跳节点「${p.name}」不是 Mihomo 内核节点", "选择 Mihomo 节点或调整 engineOverride"); ok = false; continue }
                if (p.type.lowercase() !in SUPPORTED) { err("CHAIN_HOP_UNSUPPORTED", mpath, "链跳节点「${p.name}」的协议不被 Mihomo 支持", "更换链跳节点"); ok = false; continue }
                if (!seen.add(p.id)) { err("CHAIN_DUPLICATE_HOP", mpath, "链式分组出现重复跳「${p.name}」", "移除重复的跳"); ok = false; continue }
                if (p.detourProfileId?.isNotBlank() == true) { err("CHAIN_HOP_DETOUR_CONFLICT", mpath, "链跳节点「${p.name}」自身设置了链式代理 detour，不能在链式组中重复挂接", "移除该节点的 detour 或从链中移除"); ok = false; continue }
                hops += p
            }
            if (hops.size < 2) { err("CHAIN_TOO_SHORT", path, "链式分组至少需要 2 跳", "添加至少两个节点跳"); ok = false }
            return if (ok) hops else null
        }
        for (chainId in referencedChainIds.toList()) {
            val g = groupById[chainId] ?: continue
            if (g.type == GroupType.CHAIN) resolveChain(g)?.let { chainHops[g.id] = it; chainHopTags[g.id] = ChainTags.hopTags(g.id, it.size) }
        }

        val validIds = if (isDirect) emptySet() else profiles.withIndex()
            .filter { (i, p) -> usable(p, i) && p.id !in invalidIds }.map { it.value.id }.toSet()

        // 构建 proxies
        val proxies = ArrayList<Map<String, Any?>>()
        val proxyTags = LinkedHashMap<String, String>()
        val groupTags = LinkedHashMap<String, String>()
        val proxyGroups = ArrayList<Map<String, Any?>>()

        fun tlsEnabled(p: ProxyProfile, type: String): Boolean {
            val security = p.field(FieldKeys.SECURITY).trim().lowercase()
            val reality = realityEnabled(p)
            val defaultTls = type == Protocols.TROJAN || type == Protocols.HYSTERIA2 || type == Protocols.TUIC || type == Protocols.HYSTERIA
            return reality || p.fieldBool(FieldKeys.TLS, default = security == "tls" || defaultTls)
        }

        fun applyStream(m: MutableMap<String, Any?>, p: ProxyProfile, type: String) {
            val reality = realityEnabled(p)
            val tls = tlsEnabled(p, type)
            if (tls && type in setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)) m["tls"] = true
            val sni = p.field(FieldKeys.SNI).trim().ifBlank { if (isIp(p.server)) "" else p.server.trim() }
            if (sni.isNotBlank()) m[if (type == Protocols.TROJAN || type == Protocols.HYSTERIA || type == Protocols.HYSTERIA2 || type == Protocols.TUIC || type == Protocols.SOCKS || type == Protocols.HTTP) "sni" else "servername"] = sni
            if (p.fieldBool(FieldKeys.INSECURE) || p.fieldBool(FieldKeys.ALLOW_INSECURE)) m["skip-cert-verify"] = true
            val alpn = split(p.field(FieldKeys.ALPN))
            if (alpn.isNotEmpty()) m["alpn"] = alpn
            val fp = p.field(FieldKeys.FINGERPRINT).trim().lowercase().ifBlank { if (reality) "chrome" else "" }
            if (fp.isNotBlank()) m["client-fingerprint"] = fp
            if (reality) {
                if (type == Protocols.TROJAN || type == Protocols.VMESS || type == Protocols.VLESS) {
                    m["reality-opts"] = linkedMapOf(
                        "public-key" to checkNotNull(realityPublicKey(p.field(FieldKeys.PUBLIC_KEY))),
                        "short-id" to p.field(FieldKeys.SHORT_ID).trim(),
                        // v1.19.36 strips the hybrid key share unless this option is set.
                        "support-x25519mlkem768" to true,
                    )
                }
            }
            if (type !in setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)) return
            val networkRaw = p.field(FieldKeys.NETWORK).trim()
            var network = MihomoFormats.normalizeNetwork(networkRaw)
            if (network == "httpupgrade") network = "ws"
            if (network.isEmpty()) return
            if (network == "tcp") {
                if (p.field(FieldKeys.HEADER_TYPE).equals("http", true)) m["network"] = "http"
                return
            }
            if (network == "xhttp" || network == "kcp") {
                // 矩阵会报不支持；这里兜底，不让它静默变成 tcp
                return
            }
            m["network"] = network
            val path = p.field(FieldKeys.PATH).ifBlank { "/" }
            val host = p.field(FieldKeys.HOST)
            when (network) {
                "ws" -> {
                    val ws = LinkedHashMap<String, Any?>()
                    ws["path"] = path
                    if (host.isNotBlank()) ws["headers"] = linkedMapOf("Host" to host)
                    if (networkRaw.equals("httpupgrade", true)) ws["v2ray-http-upgrade"] = true
                    m["ws-opts"] = ws
                }
                "grpc" -> m["grpc-opts"] = linkedMapOf("grpc-service-name" to p.field(FieldKeys.SERVICE_NAME))
                "http" -> {
                    val http = LinkedHashMap<String, Any?>()
                    http["path"] = listOf(path)
                    if (host.isNotBlank()) http["headers"] = linkedMapOf("Host" to listOf(host))
                    m["http-opts"] = http
                }
                "h2" -> {
                    val h2 = LinkedHashMap<String, Any?>()
                    if (host.isNotBlank()) h2["host"] = listOf(host)
                    h2["path"] = path
                    m["h2-opts"] = h2
                }
            }
        }

        fun smuxMap(p: ProxyProfile): Map<String, Any?>? {
            val rawField = p.field(FieldKeys.MUX).trim().lowercase()
            val raw = if (rawField in setOf("true", "on", "1")) "smux" else rawField
            if (raw.isEmpty() || raw in setOf("none", "off", "false", "0")) return null
            val m = LinkedHashMap<String, Any?>()
            m["enabled"] = true
            m["protocol"] = raw
            p.field(FieldKeys.MUX_MAX_STREAMS).toIntOrNull()?.takeIf { it > 0 }?.let { m["max-streams"] = it }
            p.field(FieldKeys.MUX_MIN_STREAMS).toIntOrNull()?.takeIf { it > 0 }?.let { m["min-streams"] = it }
            if (p.fieldBool(FieldKeys.MUX_PADDING)) m["padding"] = true
            return m
        }

        fun addProxy(p: ProxyProfile, tag: String, dialerProxy: String?): Map<String, Any?>? {
            // Keep collecting validation errors without serializing a failed profile, including chain hops.
            if (p.id in invalidIds) return null
            val type = p.type.lowercase()
            val server = p.server.trim().removePrefix("[").removeSuffix("]")
            val port = p.port
            fun f(key: String) = p.field(key)
            val m = LinkedHashMap<String, Any?>()
            m["name"] = tag
            m["server"] = server
            if (type == Protocols.HYSTERIA || type == Protocols.HYSTERIA2) {
                val ports = f(FieldKeys.SERVER_PORTS).takeIf { it.isNotBlank() }
                val portsNorm = ports?.let { MihomoFormats.normalizePortSpec(it) }
                if (portsNorm != null) m["ports"] = portsNorm else m["port"] = port
            } else {
                m["port"] = port
            }
            if (dialerProxy != null) m["dialer-proxy"] = dialerProxy
            when (type) {
                Protocols.SHADOWSOCKS -> {
                    m["type"] = "ss"
                    m["cipher"] = f(FieldKeys.METHOD).trim().lowercase()
                    m["password"] = f(FieldKeys.PASSWORD)
                    m["udp"] = true
                    if (f(FieldKeys.PLUGIN).isNotBlank()) {
                        m["plugin"] = f(FieldKeys.PLUGIN)
                        val opts = LinkedHashMap<String, Any?>()
                        MihomoFormats.optionPairs(f(FieldKeys.PLUGIN_OPTS)).forEach { (k, v) ->
                            opts[k] = when (v.lowercase()) {
                                "true" -> true; "false" -> false
                                else -> v
                            }
                        }
                        if (opts.isNotEmpty()) m["plugin-opts"] = opts
                    }
                    val udpOverTcpOn = f(FieldKeys.UDP_OVER_TCP).trim().lowercase().let { it == "true" || it == "1" || it == "yes" || it == "on" }
                    if (udpOverTcpOn) {
                        m["udp-over-tcp"] = true
                        f(FieldKeys.UDP_OVER_TCP_VERSION).toIntOrNull()?.let { m["udp-over-tcp-version"] = it }
                    }
                }
                Protocols.VMESS -> {
                    m["type"] = "vmess"
                    m["uuid"] = f(FieldKeys.UUID)
                    m["alterId"] = f(FieldKeys.ALTER_ID).toIntOrNull() ?: 0
                    val explicitCipher = f("cipher").trim().lowercase()
                    val security = f(FieldKeys.SECURITY).trim().lowercase()
                    m["cipher"] = when {
                        explicitCipher.isNotEmpty() -> explicitCipher.takeIf { it in VMESS_CIPHERS } ?: "auto"
                        security in VMESS_CIPHERS -> security
                        else -> "auto"
                    }
                    m["udp"] = true
                    applyStream(m, p, type)
                    smuxMap(p)?.let { m["smux"] = it }
                }
                Protocols.VLESS -> {
                    m["type"] = "vless"
                    m["uuid"] = f(FieldKeys.UUID)
                    if (f(FieldKeys.FLOW).isNotBlank()) m["flow"] = f(FieldKeys.FLOW)
                    m["udp"] = true
                    applyStream(m, p, type)
                    smuxMap(p)?.let { m["smux"] = it }
                }
                Protocols.TROJAN -> {
                    m["type"] = "trojan"
                    m["password"] = f(FieldKeys.PASSWORD)
                    m["udp"] = true
                    applyStream(m, p, type)
                    smuxMap(p)?.let { m["smux"] = it }
                }
                Protocols.HYSTERIA -> {
                    m["type"] = "hysteria"
                    m["auth-str"] = f(FieldKeys.PASSWORD).ifBlank { f(FieldKeys.AUTH) }
                    m["up"] = (f(FieldKeys.UP_MBPS).toIntOrNull()?.takeIf { it > 0 } ?: 100).toString() + " Mbps"
                    m["down"] = (f(FieldKeys.DOWN_MBPS).toIntOrNull()?.takeIf { it > 0 } ?: 100).toString() + " Mbps"
                    if (f(FieldKeys.OBFS).isNotBlank()) m["obfs"] = f(FieldKeys.OBFS)
                    f(FieldKeys.HOP_INTERVAL).takeIf { it.isNotBlank() }?.let { hi ->
                        MihomoFormats.parseDurationSeconds(hi)?.let { m["hop-interval"] = it }
                    }
                    applyStream(m, p, type)
                }
                Protocols.HYSTERIA2 -> {
                    m["type"] = "hysteria2"
                    m["password"] = f(FieldKeys.PASSWORD)
                    if (f(FieldKeys.OBFS).isNotBlank()) {
                        m["obfs"] = f(FieldKeys.OBFS)
                        if (f(FieldKeys.OBFS_PASSWORD).isNotBlank()) m["obfs-password"] = f(FieldKeys.OBFS_PASSWORD)
                    }
                    f(FieldKeys.UP_MBPS).toIntOrNull()?.takeIf { it > 0 }?.let { m["up"] = "$it Mbps" }
                    f(FieldKeys.DOWN_MBPS).toIntOrNull()?.takeIf { it > 0 }?.let { m["down"] = "$it Mbps" }
                    f(FieldKeys.HOP_INTERVAL).takeIf { it.isNotBlank() }?.let { hi ->
                        MihomoFormats.parseDurationSeconds(hi)?.let { m["hop-interval"] = it }
                    }
                    applyStream(m, p, type)
                }
                Protocols.TUIC -> {
                    m["type"] = "tuic"
                    m["uuid"] = f(FieldKeys.UUID)
                    m["password"] = f(FieldKeys.PASSWORD)
                    f(FieldKeys.CONGESTION_CONTROL).takeIf { it.isNotBlank() }?.let { m["congestion-controller"] = it.trim().lowercase() }
                    f(FieldKeys.UDP_RELAY_MODE).takeIf { it.isNotBlank() }?.let { m["udp-relay-mode"] = it.trim().lowercase() }
                    if (p.fieldBool(FieldKeys.ZERO_RTT)) m["reduce-rtt"] = true
                    f(FieldKeys.HEARTBEAT).takeIf { it.isNotBlank() }?.let { hb ->
                        MihomoFormats.parseDurationSeconds(hb)?.let { m["heartbeat-interval"] = it }
                    }
                    applyStream(m, p, type)
                }
                Protocols.WIREGUARD -> {
                    m["type"] = "wireguard"
                    val addrs = split(f(FieldKeys.LOCAL_ADDRESS))
                    val v4 = addrs.filter { !it.contains(':') }.map { if (it.contains('/')) it else "$it/32" }
                    val v6 = addrs.filter { it.contains(':') }.map { if (it.contains('/')) it else "$it/128" }
                    if (v4.size > 1 || v6.size > 1) return null
                    if (v4.size == 1) m["ip"] = v4.first()
                    if (v6.size == 1) m["ipv6"] = v6.first()
                    m["private-key"] = f(FieldKeys.PRIVATE_KEY)
                    m["public-key"] = f(FieldKeys.PEER_PUBLIC_KEY)
                    if (f(FieldKeys.PRE_SHARED_KEY).isNotBlank()) m["pre-shared-key"] = f(FieldKeys.PRE_SHARED_KEY)
                    val reserved = split(f(FieldKeys.RESERVED)).mapNotNull { it.toIntOrNull()?.takeIf { v -> v in 0..255 } }
                    if (reserved.isNotEmpty()) m["reserved"] = reserved
                    f(FieldKeys.MTU).toIntOrNull()?.takeIf { it > 0 }?.let { m["mtu"] = it }
                    // v1.19.36 honors custom ranges only through peers[].allowed-ips.
                    val allowedRaw = p.fields["allowedIPs"] ?: p.fields["allowedIps"]
                    if (allowedRaw != null) {
                        val peer = LinkedHashMap<String, Any?>()
                        for (key in listOf("server", "port", "public-key", "pre-shared-key")) {
                            if (m.containsKey(key)) peer[key] = m.remove(key)
                        }
                        // The pinned kernel reads global reserved for its UDP binding.
                        m["reserved"]?.let { peer["reserved"] = it }
                        peer["allowed-ips"] = split(allowedRaw).filter { settings.ipv6Mode != Ipv6Mode.DISABLED || ':' !in it }
                            .map(MihomoFormats::normalizeCidr).distinct()
                        m["peers"] = listOf(peer)
                    }
                    m["udp"] = true
                    f(FieldKeys.PERSISTENT_KEEPALIVE).toIntOrNull()?.takeIf { it > 0 }?.let { m["persistent-keepalive"] = it }
                }
                Protocols.SSH -> {
                    m["type"] = "ssh"
                    m["username"] = f(FieldKeys.USERNAME)
                    if (f(FieldKeys.PASSWORD).isNotBlank()) m["password"] = f(FieldKeys.PASSWORD)
                    if (f(FieldKeys.SSH_PRIVATE_KEY).isNotBlank()) {
                        m["private-key"] = f(FieldKeys.SSH_PRIVATE_KEY)
                        if (f(FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE).isNotBlank()) m["private-key-passphrase"] = f(FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE)
                    }
                    if (f(FieldKeys.HOST_KEY).isNotBlank()) m["host-key"] = split(f(FieldKeys.HOST_KEY))
                }
                Protocols.SOCKS -> {
                    m["type"] = "socks5"
                    if (f(FieldKeys.USERNAME).isNotBlank()) m["username"] = f(FieldKeys.USERNAME)
                    if (f(FieldKeys.PASSWORD).isNotBlank()) m["password"] = f(FieldKeys.PASSWORD)
                    m["udp"] = true
                    if (tlsEnabled(p, type)) {
                        m["tls"] = true
                        val sni = f(FieldKeys.SNI).ifBlank { if (isIp(server)) "" else server }
                        if (sni.isNotBlank()) m["sni"] = sni
                        if (p.fieldBool(FieldKeys.INSECURE) || p.fieldBool(FieldKeys.ALLOW_INSECURE)) m["skip-cert-verify"] = true
                        f(FieldKeys.FINGERPRINT).trim().lowercase().takeIf { it.isNotBlank() }?.let { m["fingerprint"] = it }
                    }
                }
                Protocols.HTTP -> {
                    m["type"] = "http"
                    if (f(FieldKeys.USERNAME).isNotBlank()) m["username"] = f(FieldKeys.USERNAME)
                    if (f(FieldKeys.PASSWORD).isNotBlank()) m["password"] = f(FieldKeys.PASSWORD)
                    if (tlsEnabled(p, type)) {
                        m["tls"] = true
                        val sni = f(FieldKeys.SNI).ifBlank { if (isIp(server)) "" else server }
                        if (sni.isNotBlank()) m["sni"] = sni
                        if (p.fieldBool(FieldKeys.INSECURE) || p.fieldBool(FieldKeys.ALLOW_INSECURE)) m["skip-cert-verify"] = true
                        f(FieldKeys.FINGERPRINT).trim().lowercase().takeIf { it.isNotBlank() }?.let { m["fingerprint"] = it }
                    }
                    val headers = parseHeaders(f(FieldKeys.EXTRA_HEADERS))
                    if (headers.isNotEmpty()) m["headers"] = headers
                }
                else -> return null
            }
            return m
        }

        // detour 环检测（Mihomo dialer-proxy 成环会让内核启动失败）
        val detourCycleIds = HashSet<String>()
        for (p in profiles) {
            if (!p.enabled) continue
            val seen = LinkedHashSet<String>()
            var cur: String? = p.id
            while (cur != null) {
                if (!seen.add(cur)) { detourCycleIds += seen; break }
                val next = profileById[cur]?.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }
                if (next == null) break
                if (next == cur) { detourCycleIds += cur; break }
                cur = next
            }
        }
        val seenProxyTags = HashMap<String, String>()
        for ((i, p) in profiles.withIndex()) {
            if (p.id !in validIds) continue
            if (p.id in detourCycleIds) {
                val cyclePath = "profiles[${profileIndex[p.id] ?: i}].detourProfileId"
                if (p.id in hardProfileIds) {
                    if (errors.none { it.code == "DETOUR_CYCLE" && it.path == cyclePath }) {
                        err("DETOUR_CYCLE", cyclePath, "节点「${p.name}」的链式代理形成环", "修正或移除该节点的链式代理设置")
                    }
                } else {
                    warn("PROFILE_SKIPPED", "profiles[${profileIndex[p.id] ?: i}]", "节点「${p.name}」已跳过：链式代理形成环", "修正或移除该节点的链式代理设置")
                }
                continue
            }
            val tag = pTag(p.id)
            if (tag in RESERVED_PROXY_NAMES || seenProxyTags.put(tag, p.id) != null) {
                err(
                    "DUPLICATE_TAG", "profiles[${profileIndex[p.id] ?: i}]",
                    "节点「${p.name}」规范化后的出站 tag「$tag」与其它节点/内置名冲突",
                    "重新创建或修改节点 id",
                )
                continue
            }
            val detour = p.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }?.let { profileById[it] }
            var dialer: String? = null
            if (detour != null) {
                if (detour.id !in validIds || effectiveEngine(detour) != KernelEngine.MIHOMO) {
                    val idx = profileIndex[p.id] ?: i
                    if (p.id in hardProfileIds) err("MISSING_DETOUR", "profiles[$idx].detourProfileId", "链式代理目标「${detour.name}」不可用", "修正或移除该节点的链式代理设置")
                    else warn("PROFILE_SKIPPED", "profiles[$idx]", "节点「${p.name}」的链式代理目标不可用，已跳过")
                    continue
                }
                dialer = pTag(detour.id)
            }
            val proxy = addProxy(p, tag, dialer) ?: continue
            proxies += proxy
            proxyTags[p.id] = tag
        }

        // 组
        fun groupMembers(g: ProxyGroup): List<ProxyProfile> =
            profiles.withIndex().filter { (i, p) -> p.enabled && p.groupId == g.id && usable(p, i) && p.id !in invalidIds }
                .map { it.value }.sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))

        val referencedGroupIds = HashSet<String>()
        if (isRule) rules.filter { it.enabled }.forEach { r -> if (OutboundRefs.isGroup(r.outbound)) referencedGroupIds += OutboundRefs.groupId(r.outbound) }
        selectedGroup?.let { referencedGroupIds += it.id }
        for (g in groups) {
            if (isDirect) continue
            if (g.type == GroupType.FOLDER || g.type == GroupType.CHAIN) continue
            val members = groupMembers(g)
            val memberIds = members.map { it.id }
            val tags = members.mapNotNull { proxyTags[it.id] }.distinct()
            val referenced = g.id in referencedGroupIds
            if (tags.isEmpty()) {
                if (referenced) err("EMPTY_GROUP", "groups[${groupIndex[g.id]}].members", "分组「${g.name}」没有可用的 Mihomo 节点", "向分组添加可用节点或修改规则/选中项")
                else warn("EMPTY_GROUP_SKIPPED", "groups[${groupIndex[g.id]}]", "分组「${g.name}」没有可用节点，已跳过")
                continue
            }
            val paramProblems = GroupParamRules.validate(g)
            if (paramProblems.isNotEmpty()) {
                // 参数问题全量报告（与 sing-box / Xray 同文案）：被引用是 error，未引用是 warning 并跳过该组。
                for (problem in paramProblems) {
                    val at = "groups[${groupIndex[g.id]}].${problem.field}"
                    if (referenced) {
                        err("INVALID_FIELD", at, problem.message, problem.hint)
                    } else {
                        warn("GROUP_PARAM_INVALID", at, problem.message + GroupParamRules.UNREFERENCED_NOTE, problem.hint)
                    }
                }
                continue
            }
            val name = gTag(g.id)
            groupTags[g.id] = name
            val defaultMemberId = GroupDefaults.resolveDefaultMemberId(
                group = g,
                memberIds = memberIds,
                selectedMemberId = selectedProfile?.takeIf { it.groupId == g.id }?.id,
            )
            val defaultTag = defaultMemberId?.let { proxyTags[it] }
            // Mihomo store-selected=false：reload/重启后组内选择回到 proxies 首项。把默认成员（组上
            // defaultMemberId → 当前选中成员 → 原首项）排到首位，保证 reload 后选中不漂移。
            val orderedTags = if (g.type == GroupType.SELECTOR) {
                GroupDefaults.orderDefaultFirst(tags, defaultTag) { it }
            } else {
                tags
            }
            val m = LinkedHashMap<String, Any?>()
            m["name"] = name
            // 直连模式不生成 urltest 探活：URL_TEST 组降级为 select（不写 url/interval/tolerance，不发探测）。
            val directNoProbe = isDirect && g.type == GroupType.URL_TEST
            m["type"] = when {
                directNoProbe -> "select"
                g.type == GroupType.URL_TEST -> "url-test"
                else -> "select"
            }
            m["proxies"] = orderedTags
            if (g.type == GroupType.URL_TEST && !directNoProbe) {
                m["url"] = GroupParamRules.effectiveUrl(g, settings.testUrl)
                m["interval"] = g.testIntervalSeconds.coerceAtLeast(GroupParamRules.MIN_INTERVAL_SECONDS)
                m["tolerance"] = g.toleranceMs.coerceAtLeast(0)
                // Mihomo url-test 默认 lazy=false（启动即测速）；显式写 lazy: true 表示按需测速，并明示这一近似。
                m["lazy"] = true
                warn(
                    "ENGINE_PARTIAL_FEATURE", "groups[${groupIndex[g.id]}]",
                    "url-test 组已写 lazy: true（按需测速；首次选择或手动测速时才发起探测）",
                )
            }
            proxyGroups += m
        }

        // 链式 proxies
        for ((chainId, hops) in chainHops) {
            val tags = ChainTags.hopTags(chainId, hops.size)
            for ((i, hop) in hops.withIndex()) {
                if (hop.id !in validIds) {
                    err("CHAIN_HOP_INVALID", "groups[${groupIndex[chainId]}]", "链跳节点「${hop.name}」字段无效", "修正该节点字段或更换链跳")
                    continue
                }
                val dialer = if (i == 0) null else tags[i - 1]
                val proxy = addProxy(hop, tags[i], dialer)
                if (proxy != null) proxies += proxy
            }
            chainHopTags[chainId] = tags
            groupTags[chainId] = tags.last()
        }

        // 最终出站
        var finalTag = ""
        if (isDirect) {
            finalTag = "DIRECT"
        } else if (selectedChain != null) {
            val g = selectedChain
            val tag = groupTags[g.id]
            if (tag == null) {
                if (errors.none { it.path.startsWith("groups[${groupIndex[g.id]}]") }) {
                    err("CHAIN_NOT_READY", "groups[${groupIndex[g.id]}]", "链式分组「${g.name}」无法展开为出站链", "修正链跳后重试")
                }
            } else finalTag = tag
        } else if (selectedGroup != null) {
            val g = selectedGroup
            val tag = groupTags[g.id]
            if (tag == null) err("EMPTY_GROUP", "groups[${groupIndex[g.id]}].members", "选中的分组「${g.name}」没有可用节点", "向分组添加可用节点")
            else finalTag = tag
        } else if (selectedProfile != null) {
            val p = selectedProfile
            val tag = proxyTags[p.id]
            if (tag == null) {
                if (errors.none { it.code == "NO_ACTIVE_PROFILE" }) {
                    err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点「${p.name}」无法用于 Mihomo", "修正该节点或选择其他节点")
                }
            } else finalTag = tag
        }

        if (selectedProfile != null && selectedGroup != null && !isDirect) {
            warn("SELECTED_MEMBER_USES_GROUP", "selectedProfileId", "当前默认出站由所属分组决定，不保证固定走选中的成员节点", "如需固定节点，请移到普通文件夹或取消分组")
        }
        // GLOBAL 模式：显式生成 GLOBAL 选择组并把 finalTag 放首位，保证流量进来前就选中目标节点，
        // 不依赖引擎启动后通过 Clash API 第二次切换（避免先落到默认节点再切换的窗口）。
        // 1.0.11 起 GLOBAL 也写 mode: rule，流量通过 "MATCH,GLOBAL" 进入该组（组首项仍是 finalTag，
        // 默认选中即选中节点；组本身保留，兼容 Clash API 选择语义）。
        var globalGroupAdded = false
        if (settings.routeMode == RouteMode.GLOBAL && finalTag.isNotBlank() && finalTag != "DIRECT") {
            val names = LinkedHashSet<String>()
            names += finalTag
            // 链中间跳（非末跳）不能作为 GLOBAL 组可选项，否则用户误切会把链路拆成半截。
            val chainIntermediateTags = chainHopTags.values.flatMap { tags -> tags.dropLast(1) }.toSet()
            for (proxy in proxies) {
                val name = (proxy["name"] as? String)?.takeIf { it.isNotBlank() } ?: continue
                if (name == finalTag || name in chainIntermediateTags) continue
                names += name
            }
            proxyGroups.add(0, linkedMapOf(
                "name" to "GLOBAL",
                "type" to "select",
                "proxies" to names.toList(),
            ))
            globalGroupAdded = true
        }

        // 规则
        val ruleLines = ArrayList<String>()
        fun resolveTarget(ref: String, path: String): String? {
            val r = ref.trim()
            return when {
                r == OutboundRefs.DIRECT -> "DIRECT"
                r == OutboundRefs.BLOCK -> "REJECT"
                r == OutboundRefs.DNS -> { err(EngineCapabilities.CODE_UNSUPPORTED_RULE, "$path.outbound", "Mihomo 规则不能直接指向 DNS 出站", "改用 DNS 设置或其他出站"); null }
                r == OutboundRefs.PROXY -> {
                    if (finalTag.isBlank()) {
                        err("NO_ACTIVE_PROFILE", "$path.outbound", "规则默认出站 proxy 没有可用的选中节点", "先选择可用节点或切到直连")
                        null
                    } else finalTag
                }
                OutboundRefs.isProfile(r) -> {
                    val id = OutboundRefs.profileId(r)
                    proxyTags[id] ?: run {
                        err("ERROR_MISSING_OUTBOUND", "$path.outbound", "规则引用的节点不存在、已禁用或不可用于 Mihomo", "重新选择规则出站")
                        null
                    }
                }
                OutboundRefs.isGroup(r) -> {
                    val id = OutboundRefs.groupId(r)
                    val g = groupById[id]
                    if (g == null) {
                        err("ERROR_MISSING_OUTBOUND", "$path.outbound", "规则引用的分组不存在", "重新选择规则出站"); null
                    } else if (g.type == GroupType.FOLDER) {
                        err("ERROR_GROUP_NOT_OUTBOUND", "$path.outbound", "分组「${g.name}」是普通文件夹，不能作为规则出站", "改为选择组/自动测速组或具体节点"); null
                    } else {
                        groupTags[id] ?: run {
                            err("ERROR_MISSING_OUTBOUND", "$path.outbound", "规则引用的分组「${g.name}」没有可用 Mihomo 出站", "修正分组或选择其他出站"); null
                        }
                    }
                }
                else -> { err("ERROR_MISSING_OUTBOUND", "$path.outbound", "不支持的规则出站「$ref」", "重新选择规则出站"); null }
            }
        }
        // FakeIP 段快速拒绝（规则/全局/直连三种模式、FakeIP 开/关都生效，永远排在第一条）。
        // 1.0.11：Mihomo 的 direct/global 模式会忽略 rules，所以 direct/global 也生成 mode: rule +
        // 仅安全规则 + MATCH（见下方 mode 与 MATCH 生成），否则 FakeIP 关闭/映射缺失时旧 198.18/15 缓存
        // 在 direct 下会被当真实 IP 直连拨号 5 秒超时、在 global 下会被交给 GLOBAL/节点。
        // FakeIP 开启时映射存在的连接在 Mihomo preHandleMetadata（tunnel/tunnel.go）里已还原成域名并清空
        // DstIP，本 IP 规则不会命中；映射缺失时内核直接返回 "fake DNS record missing" 快速失败
        // （未开启 sniffer，嗅探恢复失败后放弃连接），也不会走到本规则；FakeIP 关闭（redir-host）或
        // 跨内核残留的假 IP 则由本规则快速 REJECT，浏览器可重查 DNS。
        ruleLines += "IP-CIDR,198.18.0.0/15,REJECT,no-resolve"
        if (settings.ipv6Mode != Ipv6Mode.DISABLED) {
            ruleLines += "IP-CIDR6,fc00::/18,REJECT,no-resolve"
            ruleLines += "IP-CIDR6,2001:2::/48,REJECT,no-resolve"
        }
        // IPv6 DISABLED 真阻断：TUN 捕获到 IPv6（::/0）直接 REJECT，不只靠 ipv6:false + AAAA 空应答。
        if (settings.ipv6Mode == Ipv6Mode.DISABLED) ruleLines += "IP-CIDR6,::/0,REJECT,no-resolve"
        // An explicit local proxy client must not fall through to user DIRECT/bypass rules.
        if (settings.localMixedEnabled && !isDirect && finalTag.isNotBlank()) {
            if (probe == null) {
                ruleLines += "IN-TYPE,HTTP/HTTPS/SOCKS,$finalTag"
            } else {
                // Mihomo's HTTPS type means HTTP CONNECT, not payload inspection. Require
                // that tunnel on TCP/443 here. The probe client enforces TLS inside it.
                val diagnostic = "IN-NAME,${RouteProbeListener.TAG}"
                val connect = "AND,((IN-TYPE,HTTPS),(NETWORK,tcp),(DST-PORT,443))"
                ruleLines += "AND,(($diagnostic),(NOT,(($connect)))),REJECT"
                ruleLines += "AND,((IN-TYPE,HTTP/HTTPS/SOCKS),(NOT,(($diagnostic)))),$finalTag"
            }
        }
        // TUN LAN traffic keeps its independent local DNS/direct path.
        for (suffix in DnsServerRules.LAN_DOMAIN_SUFFIXES) ruleLines += "DOMAIN-SUFFIX,$suffix,${if (lanServers.isEmpty()) "REJECT" else "DIRECT"}"
        if (fakeIpActive) {
            // FakeIP 下 GEOIP/IP-CIDR 规则（含 bypassCn 的 geoip 半边）没有 resolve 动作可用，
            // 生成期明确警告，绝不静默不命中。
            val hasIpBasedRule = rules.any { it.enabled && (it.type == RuleType.IP_CIDR || it.type == RuleType.GEOIP) }
            if (hasIpBasedRule || (isRule && settings.bypassCn)) {
                warn(
                    "FAKEIP_IP_RULE_NO_RESOLVE", "settings.dns.fakeIp",
                    "FakeIP 开启时 GEOIP/IP-CIDR 规则（含绕过大陆 geoip 半边）依赖域名解析，Mihomo 无 resolve 动作，可能无法命中",
                    "优先使用域名/GEOSITE 规则，或关闭 FakeIP 后使用 IP 规则",
                )
            }
            // DoT 853 可选 reject：FakeIP 模式下 53 劫持覆盖不到 DNS over TLS，规则模式下可选拒绝 853。
            if (isRule) ruleLines += "DST-PORT,853,REJECT"
        }
        // 全局/直连模式下用户路由规则不生效：生成器显式 warning，不静默忽略（UI 横幅另有明示）。
        if (!isRule) {
            val enabledRules = rules.count { it.enabled }
            if (enabledRules > 0) {
                warn(
                    "RULES_IGNORED_ROUTE_MODE",
                    "rules",
                    "当前为${if (settings.routeMode == RouteMode.DIRECT) "直连" else "全局"}模式：$enabledRules 条已启用的自定义路由规则不会生效",
                    "切换到「规则」模式后这些规则才会参与匹配",
                )
            }
        }
        val appRulesEnabled = isRule && rules.any {
            it.enabled && (it.type == RuleType.PACKAGE || it.type == RuleType.UID)
        }
        var packageFallbackWarned = false
        // 三核统一规则顺序（A 线）：FakeIP 段 REJECT（最前）→ 用户规则（sortOrder）→ bypassLan →
        // bypassCn → MATCH/final。bypassLan/bypassCn 仅在规则模式生效（全局/直连模式不生成）。
        if (isRule) {
            val enabledRules = rules.withIndex().filter { it.value.enabled }
                .sortedWith(compareBy({ it.value.sortOrder }, { it.index }))
            for ((index, rule) in enabledRules) {
                val path = "rules[$index]"
                val values = RuleValues.split(rule.type, rule.value)
                if (values.isEmpty()) { err("ERROR_INVALID_RULE", "$path.value", "规则值为空", "填写域名、IP、端口等匹配值"); continue }
                val target = resolveTarget(rule.outbound, path) ?: continue
                // (规则体, 目标后的选项后缀)；Mihomo 的目标在选项中前：IP-CIDR,<cidr>,<target>,no-resolve。
                val bodies = ArrayList<Pair<String, String>>()
                for (value in values) {
                    if (rule.type == RuleType.PACKAGE) {
                        // Android CMFA 从 TUN 元组查询真实 UID；PROCESS-NAME 无法区分未知或共享 UID。
                        val uid = request.packageUidMap[value.trim()]
                        if (uid != null && uid > 0) {
                            bodies += "UID,$uid" to ""
                            continue
                        }
                        if (request.platform.isAndroid) {
                            err("PACKAGE_UID_UNRESOLVED", "$path.value", "Mihomo 未获得该应用的有效 UID，无法应用按应用规则")
                            continue
                        }
                        if (!packageFallbackWarned) {
                            packageFallbackWarned = true
                            warn(
                                "PACKAGE_UID_APPROX",
                                path,
                                "Mihomo 无法把包名「$value」解析为 UID，已退回 PROCESS-NAME 近似匹配（子进程名 `包名:xxx` 可能漏命中）",
                                "在应用内重新选择已安装应用，或改用 UID 规则；共享 UID 的应用会按同一 UID 近似匹配",
                            )
                        }
                    }
                    if (rule.type == RuleType.IP_CIDR) {
                        if (!MihomoFormats.isValidCidrOrIp(value)) {
                            err("ERROR_INVALID_RULE", "$path.value", "IP CIDR 格式非法", "示例：192.168.1.0/24、2001:db8::/32 或单个 IP")
                            continue
                        }
                        val cidr = MihomoFormats.normalizeCidr(value)
                        val family = MihomoFormats.ipFamily(cidr.substringBefore('/'))
                        // IP-CIDR 按 v4/v6 分流：v6 必须写 IP-CIDR6，裸 IP 补 /32(/128)，用户 IP 规则默认 no-resolve。
                        val ruleName = if (family == 6) "IP-CIDR6" else "IP-CIDR"
                        bodies += "$ruleName,$cidr" to ",no-resolve"
                        continue
                    }
                    val normalized: String? = when (rule.type) {
                        RuleType.INBOUND -> when (value.trim().lowercase()) {
                            "tun-in", "tun" -> "tun"
                            "mixed-in", "mixed" -> "HTTP/HTTPS/SOCKS"
                            else -> {
                                err("ERROR_INVALID_RULE", "$path.value", "Mihomo IN-TYPE 不支持的入站值「$value」", "可用值：tun-in、mixed-in（映射为 tun / HTTP/HTTPS/SOCKS）")
                                null
                            }
                        }
                        RuleType.DOMAIN, RuleType.DOMAIN_SUFFIX, RuleType.DOMAIN_KEYWORD -> {
                            val d = normalizeDomain(value)
                            if (d == null) err("ERROR_INVALID_RULE", "$path.value", "域名值格式非法（不能为空、不能含空白/斜杠）", "示例：example.com")
                            d
                        }
                        RuleType.GEOSITE, RuleType.GEOIP -> {
                            val kind = if (rule.type == RuleType.GEOSITE) RuleSetKind.GEOSITE else RuleSetKind.GEOIP
                            // 规则集名规范化：trim + 小写（Mihomo geosite.dat 的 name 均为小写，CN/CN 大小写混写会匹配不到）。
                            val def = RuleSets.definition(kind, value.trim().lowercase())
                            if (def == null) {
                                err("ERROR_INVALID_RULE", "$path.value", "规则集名称非法（只允许字母、数字与 !@._-）", "示例：cn、geolocation-!cn、gfw")
                                null
                            } else def.name
                        }
                        RuleType.DOMAIN_REGEX -> value
                        else -> value.trim()
                    }
                    if (normalized == null) continue
                    val ruleName: String? = when (rule.type) {
                        RuleType.DOMAIN -> "DOMAIN"
                        RuleType.DOMAIN_SUFFIX -> "DOMAIN-SUFFIX"
                        RuleType.DOMAIN_KEYWORD -> "DOMAIN-KEYWORD"
                        RuleType.DOMAIN_REGEX -> "DOMAIN-REGEX"
                        RuleType.PORT -> "DST-PORT"
                        // 矩阵与校验器口径：Mihomo v1.19.36 没有嗅探协议规则（NETWORK 只支持 tcp/udp），
                        // 不再把 PROTOCOL 误映射成 NETWORK。
                        RuleType.PROTOCOL -> {
                            err(EngineCapabilities.CODE_UNSUPPORTED_RULE, "$path.type", "Mihomo v1.19.36 无嗅探协议规则（NETWORK 只支持 tcp/udp），不能生成 PROTOCOL 规则", "改用其他规则类型，或切换内核")
                            null
                        }
                        RuleType.GEOSITE -> "GEOSITE"
                        RuleType.GEOIP -> "GEOIP"
                        RuleType.PACKAGE -> "PROCESS-NAME"
                        RuleType.UID -> "UID"
                        RuleType.INBOUND -> "IN-TYPE"
                        RuleType.IP_CIDR -> "IP-CIDR"
                    }
                    if (ruleName == null) continue
                    bodies += ("$ruleName,$normalized") to (if (rule.type == RuleType.GEOIP) ",no-resolve" else "")
                }
                if (bodies.isEmpty()) continue
                if (rule.invert) {
                    // 多值取反必须合并为 NOT(OR(...))；逐值发 NOT 会变成 AND 语义（错误）。
                    if (bodies.size == 1) {
                        ruleLines += "NOT,((${bodies[0].first}${bodies[0].second})),$target"
                    } else {
                        val clauses = bodies.joinToString(",") { "(${it.first}${it.second})" }
                        ruleLines += "NOT,((OR,($clauses))),$target"
                    }
                } else {
                    bodies.forEach { ruleLines += "${it.first},$target${it.second}" }
                }
            }
        }
        // 内置：绕过局域网只在规则模式生效（三核统一；全局/直连模式不生成）。
        if (isRule && settings.bypassLan) {
            for (cidr in BYPASS_LAN_IPV4) ruleLines += "IP-CIDR,$cidr,DIRECT,no-resolve"
            if (settings.ipv6Mode != Ipv6Mode.DISABLED) for (cidr in BYPASS_LAN_IPV6) ruleLines += "IP-CIDR6,$cidr,DIRECT,no-resolve"
        }
        // 绕过大陆：Mihomo 使用内置离线 geodata（geosite.dat/geoip.dat），不读取 sing-box .srs。
        if (isRule && settings.bypassCn) {
            ruleLines += "GEOSITE,cn,DIRECT"
            ruleLines += "GEOIP,cn,DIRECT,no-resolve"
        }
        // 最终出站：规则模式用选中节点/组，直连模式 MATCH DIRECT（全直连），全局模式 MATCH GLOBAL
        // （GLOBAL 组首项固定为选中出站，保留显式 GLOBAL 组及 Clash API 选择语义）。
        when (settings.routeMode) {
            RouteMode.DIRECT -> ruleLines += "MATCH,DIRECT"
            RouteMode.GLOBAL -> if (globalGroupAdded) {
                ruleLines += "MATCH,GLOBAL"
            } else if (finalTag.isNotBlank()) {
                ruleLines += "MATCH,$finalTag"
            }
            RouteMode.RULE -> if (finalTag.isNotBlank()) ruleLines += "MATCH,$finalTag"
        }

        // DNS
        val dns = settings.dns
        if (dns.fakeIp) {
            // v1.19.36 dns/middleware.go withFakeIP responds with an empty answer
            // for HTTPS and SVCB. Entries on fake-ip-filter bypass that middleware.
            warn("DNS_HTTPS_SVCB_FILTER_EXEMPT", "settings.dns.fakeIp", "Mihomo 会对 FakeIP 域名的 HTTPS/SVCB 查询返回空应答。列入 FakeIP 排除列表的域名仍按实际 DNS 策略解析。")
            if (!isRule) warn("DNS_DOT_853_UNMITIGATED", "settings.dns.fakeIp", "当前模式只劫持 53，未自动拒绝 DoT 853；客户端 DoT 可绕过 DNS 规则", "在客户端关闭 DoT，或使用规则模式")
        }
        val remoteProxy = if (!isDirect) finalTag.takeIf { it.isNotBlank() && it != "DIRECT" } else null
        fun dnsServer(server: DnsServerConfig, detourProxy: String?, fieldPath: String): String? {
            if (server.host.isBlank()) return null
            if (!DnsServerRules.isValidPort(server.port)) {
                err("INVALID_PORT", "$fieldPath.port", "DNS 端口必须在 0 到 65535 之间", "0 表示使用协议默认端口")
                return null
            }
            if (!DnsServerRules.isValidHost(server.host)) {
                err("INVALID_FIELD", "$fieldPath.host", "DNS 服务器地址包含非法字符或格式错误", "只填写 IP 或域名，不要包含空白、/、?、# 等字符")
                return null
            }
            val dohPath = if (server.protocol == DnsProtocol.HTTPS) {
                DnsServerRules.normalizePath(server.path) ?: run {
                    err("INVALID_FIELD", "$fieldPath.path", "DoH path 不能包含空白、控制字符或查询串", "示例：/dns-query")
                    return null
                }
            } else {
                ""
            }
            val host = DnsServerRules.normalizeHost(server.host)
            if (DnsServerRules.isLanDomain(host)) {
                err(
                    "DNS_BOOTSTRAP_INVALID", "$fieldPath.host",
                    "局域网域名 DNS 上游会使用 default-nameserver 引导解析，已拒绝向公网 bootstrap 查询",
                    "将 DNS host 改为该服务器的私网 IP，或切换支持独立私网引导解析的配置",
                )
                return null
            }
            // URL 里的 IPv6 必须带方括号，否则 Mihomo 解析 udp://2400:...:53 会报端口错误。
            val urlHost = DnsServerRules.bracketIfIpv6(host)
            val scheme = when (server.protocol) {
                DnsProtocol.UDP -> "udp"
                DnsProtocol.TCP -> "tcp"
                DnsProtocol.TLS -> "tls"
                DnsProtocol.HTTPS -> "https"
                DnsProtocol.QUIC -> "quic"
            }
            val port = DnsServerRules.resolvePort(server)
            val base = if (server.protocol == DnsProtocol.HTTPS) {
                "https://$urlHost:$port$dohPath"
            } else "$scheme://$urlHost:$port"
            val suffix = detourProxy?.let { "#$it" } ?: ""
            return base + suffix
        }
        val remoteDns = dnsServer(dns.remote, if (dns.remote.detour.name == "PROXY") remoteProxy else null, "settings.dns.remote")
        val directDns = dnsServer(dns.direct, null, "settings.dns.direct")
        if (dns.direct.detour == com.yuybox.core.model.DnsDetour.PROXY) {
            warn("DNS_DIRECT_DETOUR_UNSUPPORTED", "settings.dns.direct.detour", "Mihomo 的直连/引导 DNS 固定直连，PROXY detour 不生效", "将直连 DNS detour 改为 DIRECT，或切换支持该配置的内核")
        }
        // 直连模式不得引用远程 DNS（包括用户 DNS 规则里的 REMOTE 目标）；统一落到直连 DNS。
        val remoteList = if (isDirect) emptyList() else listOfNotNull(remoteDns)
        val directList = listOfNotNull(directDns)
        // 远程/直连 DNS 缺失必须报错，不能静默丢弃（否则 DNS 规则/ final 会悄悄落到另一侧或空 servers 泄漏）。
        if (!isDirect && dns.remote.host.isBlank()) {
            err("MISSING_DNS_SERVER", "settings.dns.remote.host", "远程 DNS 服务器为空；规则/final 引用远程 DNS 时会静默失效", "配置远程 DNS 服务器，或把 DNS final 与规则改为直连/关闭")
        }
        if (dns.direct.host.isBlank()) {
            err("MISSING_DNS_SERVER", "settings.dns.direct.host", "直连 DNS 服务器为空；Mihomo 需要直连 DNS 做 bootstrap 与 DNS 解析", "配置直连 DNS（如 udp://223.5.5.5:53）")
        }
        if (!isDirect && remoteList.isEmpty() && directList.isEmpty() && !fakeIpActive) {
            err("DNS_EMPTY", "settings.dns", "远程与直连 DNS 都为空且 FakeIP 关闭，无法生成有效的 DNS servers", "至少配置一个可用 DNS 服务器，或开启 FakeIP")
        }
        val policy = LinkedHashMap<String, Any?>()
        // DNS 规则按 sortOrder 排序生成（与 sing-box/Xray 及 UI 列表口径一致）。
        val sortedDnsRules = dns.rules.withIndex().filter { it.value.enabled }
            .sortedWith(compareBy({ it.value.sortOrder }, { it.index }))
        for ((index, rule) in sortedDnsRules) {
            val path = "settings.dns.rules[$index]"
            val values = split(rule.value)
            if (values.isEmpty()) { err("INVALID_RULE", "$path.value", "DNS 规则值为空", "填写域名或规则集名称"); continue }
            val servers = when (rule.target) {
                DnsTarget.REMOTE -> if (isDirect) directList else remoteList
                DnsTarget.DIRECT -> directList
                DnsTarget.REJECT -> { err("UNSUPPORTED_DNS_RULE", path, "Mihomo DNS 规则不支持 REJECT 目标", "改用其他目标或内核"); emptyList() }
            }
            if (servers.isEmpty()) {
                err(
                    "MISSING_DNS_SERVER", "$path.target",
                    "DNS 规则目标 ${rule.target} 对应的 DNS 服务器为空/不可用，不能静默丢弃（会造成 DNS 走错或直连泄漏）",
                    "配置对应 DNS 服务器，或修改/删除该 DNS 规则",
                )
                continue
            }
            val keys = when (rule.type) {
                DnsRuleType.DOMAIN -> {
                    val out = ArrayList<String>(values.size)
                    for (value in values) {
                        val v = normalizeDnsPolicyDomain(value)
                        if (v == null) {
                            err("INVALID_RULE", "$path.value", "DNS 域名规则值非法", "示例：example.com")
                        } else {
                            out += v
                        }
                    }
                    out
                }
                DnsRuleType.DOMAIN_SUFFIX -> {
                    val out = ArrayList<String>(values.size)
                    for (value in values) {
                        val v = normalizeDnsPolicySuffix(value)
                        if (v == null) {
                            err("INVALID_RULE", "$path.value", "DNS 域名后缀规则值非法", "示例：example.cn")
                        } else {
                            // nameserver-policy 的 DOMAIN_SUFFIX 键统一为 +.<domain>，避免重复前缀。
                            out += "+.$v"
                        }
                    }
                    out
                }
                DnsRuleType.DOMAIN_KEYWORD -> {
                    err("UNSUPPORTED_DNS_RULE", "$path.type", "Mihomo nameserver-policy 不支持 DOMAIN_KEYWORD 规则", "改用 DOMAIN/DOMAIN_SUFFIX 规则")
                    emptyList()
                }
                DnsRuleType.GEOSITE -> values.map { "geosite:" + it.trim().lowercase().removePrefix("geosite:") }
            }
            for (key in keys) {
                if (DnsServerRules.isLanDomain(key)) {
                    if (servers != lanDnsList) warn("DNS_LAN_POLICY_FORCED_DIRECT", path, "局域网名称 $key 只使用底层网络私网 DNS，覆盖冲突的用户 DNS 目标")
                    policy[key] = lanDnsList
                    continue
                }
                if (policy.containsKey(key) && policy[key] != servers) {
                    warn("DNS_POLICY_CONFLICT", path, "DNS 规则重复设置「$key」，后出现的规则覆盖前一条")
                }
                policy[key] = servers
            }
        }
        if (isRule && settings.bypassCn) {
            if (directList.isEmpty()) {
                err("UNSUPPORTED_DNS", "settings.bypassCn", "绕过大陆需要可用的直连 DNS 来解析国内域名，当前直连 DNS 为空", "配置直连 DNS 或关闭绕过大陆")
            } else {
                // 国内域名走直连 DNS，和 GEOSITE,cn,DIRECT 的路由保持一致，避免 DNS 走代理泄漏。
                // 用户显式 DNS 规则优先：已有同名 policy（如用户把 geosite:cn 指向 remote）时不覆盖并警告。
                if (policy.containsKey("geosite:cn") && policy["geosite:cn"] != directList) {
                    warn(
                        "DNS_POLICY_USER_PRIORITY", "settings.bypassCn",
                        "用户 DNS 规则已为 geosite:cn 指定服务器，保留用户设置（绕过大陆不覆盖）",
                        "删除该用户 DNS 规则或关闭绕过大陆",
                    )
                } else if (!policy.containsKey("geosite:cn")) {
                    policy["geosite:cn"] = directList
                }
            }
        }
        // bootstrap 拆分：default-nameserver 必须用 IP 字面量的直连 DNS 做 bootstrap；
        // dns.direct 允许 DoH/DoT 直连（不强制明文 53），用 direct-nameserver / direct-nameserver-follow-policy 承担直连解析。
        val bootstrapHost = DnsServerRules.normalizeHost(dns.direct.host)
        val bootstrapOk = isIp(bootstrapHost)
        if (!bootstrapOk) {
            err(
                "DNS_BOOTSTRAP_INVALID",
                "settings.dns.direct.host",
                "Mihomo 的 default-nameserver 必须是 IP 字面量的直连 DNS 做 bootstrap（允许 DoH/DoT，不允许域名 host；当前 dns.direct=${dns.direct.protocol.name} ${dns.direct.host}）",
                "把直连 DNS 改为 IP（如 udp://223.5.5.5:53 或 https://223.5.5.5/dns-query），或改用其他内核",
            )
        }
        // 解析代理服务器域名：resolveProxyDomainsVia=REMOTE 时使用远程 DNS 列表；不再只给警告。
        val lanProxyProfiles = profiles.withIndex().filter { (_, profile) ->
            profile.enabled && profile.id in proxyTags && DnsServerRules.isLanDomain(profile.server)
        }
        val proxyServerNameservers: List<String> = if (lanProxyProfiles.isNotEmpty()) {
            if (lanServers.isEmpty()) {
                for ((index, _) in lanProxyProfiles) {
                    err("DNS_LAN_UNAVAILABLE", "profiles[$index].server", "节点使用局域网域名，但底层网络没有可用的私网 DNS；已拒绝向公网 DNS 查询", "连接提供私网 DNS 的局域网，或把节点服务器改为 IP")
                }
            } else {
                // 保持旧配置的私网引导策略，避免仅按后缀匹配时向默认解析器泄露局域网节点名。
                warn("DNS_LAN_BOOTSTRAP_FORCED_PRIVATE", "settings.dns.resolveProxyDomainsVia", "存在局域网域名节点：Mihomo 全部节点的引导解析强制使用底层私网 DNS，避免局域网名称发送到公网")
            }
            lanDnsList
        } else if (!isDirect && dns.resolveProxyDomainsVia == DnsTarget.REMOTE) {
            if (!isIp(DnsServerRules.normalizeHost(dns.remote.host))) {
                err("DNS_BOOTSTRAP_INVALID", "settings.dns.remote.host", "经代理解析节点域名时远程 DNS 必须为 IP，避免 DNS 自身解析形成环")
            }
            for ((index, profile) in profiles.withIndex()) {
                if (profile.enabled && profile.id in proxyTags && !isIp(profile.server)) {
                    err("DNS_BOOTSTRAP_INVALID", "profiles[$index].server", "经代理解析节点域名时节点服务器必须为 IP，避免连接代理前先依赖代理 DNS")
                }
            }
            if (remoteList.isEmpty()) {
                err(
                    "DNS_PROXY_RESOLVE_MISSING", "settings.dns.resolveProxyDomainsVia",
                    "resolveProxyDomainsVia=REMOTE 需要可用的远程 DNS 服务器（当前远程 DNS 为空）",
                    "配置远程 DNS，或把 resolveProxyDomainsVia 改回直连",
                )
                directList
            } else {
                remoteList
            }
        } else {
            directList
        }
        if (dns.resolveProxyDomainsVia == DnsTarget.REMOTE && isDirect) {
            warn("DNS_PROXY_RESOLVE_IGNORED_DIRECT", "settings.dns.resolveProxyDomainsVia", "直连模式不使用远程 DNS，解析代理服务器域名固定走直连 DNS")
        }
        val dnsEnabled = remoteList.isNotEmpty() || directList.isNotEmpty()
        // dns.strategy / dns.cache：Mihomo 只有 ipv6 开关与常开内存缓存，不支持严格策略/关闭缓存；
        // 能精确映射的（IPV4_ONLY → ipv6:false）直接映射，其余显式警告（PARTIAL）。
        val dnsIpv6 = settings.ipv6Mode != Ipv6Mode.DISABLED && dns.strategy != IpStrategy.IPV4_ONLY
        if (dns.strategy == IpStrategy.IPV6_ONLY) {
            warn("DNS_STRATEGY_APPROX", "settings.dns.strategy", "Mihomo 无法只解析 IPv6（ipv6 开关会同时屏蔽 AAAA），该策略仅近似为双栈")
        } else if (dns.strategy == IpStrategy.PREFER_IPV4 || dns.strategy == IpStrategy.PREFER_IPV6) {
            warn("DNS_STRATEGY_APPROX", "settings.dns.strategy", "Mihomo 无严格 IPv4/IPv6 优先开关，仅以 ipv6 双栈近似该策略")
        }
        if (!dns.cache) {
            warn("DNS_CACHE_ALWAYS_ON", "settings.dns.cache", "Mihomo 的 DNS 内存缓存常开，无法关闭（只支持 cache-algorithm 调优）", "缓存禁用仅对单次生成近似生效")
        }
        val dnsMap: Map<String, Any?>? = if (!dnsEnabled) null else LinkedHashMap<String, Any?>().apply {
            put("enable", true)
            put("ipv6", dnsIpv6)
            put("enhanced-mode", if (fakeIpActive) "fake-ip" else "redir-host")
            if (fakeIpActive) {
                put("fake-ip-range", "198.18.0.0/15")
                if (dnsIpv6) put("fake-ip-range6", "fc00::/18")
                // LAN 域名不得取得 FakeIP；与三核其余实现一致，DNS 直接解析到真实地址。
                put("fake-ip-filter", DnsServerRules.LAN_DOMAIN_SUFFIXES.map { "+.$it" })
                if (isRule && settings.bypassCn) {
                    // 国内域名不分配 FakeIP，走直连 DNS 解析；与 GEOSITE,cn,DIRECT 语义一致。
                    put("fake-ip-filter", DnsServerRules.LAN_DOMAIN_SUFFIXES.map { "+.$it" } + "geosite:cn")
                }
            }
            val finalServers = if (isDirect) directList else when (dns.finalTarget) {
                DnsTarget.REMOTE -> remoteList
                DnsTarget.DIRECT -> directList
                DnsTarget.REJECT -> { err("UNSUPPORTED_DNS", "settings.dns.finalTarget", "Mihomo DNS 不支持 REJECT final", "改用远程或直连 DNS"); remoteList }
            }
            if (finalServers.isNotEmpty()) put("nameserver", finalServers)
            // direct-nameserver：DIRECT 出站/直连解析专用直连 DNS（可 DoH/DoT），follow-policy 让 nameserver-policy 生效。
            if (directList.isNotEmpty()) {
                put("direct-nameserver", directList)
                put("direct-nameserver-follow-policy", true)
            }
            // 代理服务器域名解析：默认直连 bootstrap；resolveProxyDomainsVia=REMOTE 时使用远程 DNS。
            if (proxyServerNameservers.isNotEmpty()) put("proxy-server-nameserver", proxyServerNameservers)
            // default-nameserver 只接受 IP 字面量直连 DNS（bootstrap）。
            if (bootstrapOk && directList.isNotEmpty()) {
                put("default-nameserver", directList)
            }
            if (policy.isNotEmpty()) put("nameserver-policy", policy)
            // LAN suffix policy 必须独立指向直连 DNS，即使 final=REMOTE 或 FakeIP 打开也不交给 remote。
            run {
                for (suffix in DnsServerRules.LAN_DOMAIN_SUFFIXES) {
                    val key = "+.$suffix"
                    // LAN 解析不允许被用户的同名 policy 改为 remote，避免把局域网 DNS 查询送出网络。
                    if (policy[key] != null && policy[key] != lanDnsList) {
                        warn("DNS_LAN_POLICY_FORCED_DIRECT", "settings.dns.rules", "局域网后缀 $suffix 强制使用直连 DNS，覆盖冲突的用户 nameserver-policy")
                    }
                    policy[key] = lanDnsList
                }
                put("nameserver-policy", policy)
            }
        }

        // 入站 / TUN
        val root = LinkedHashMap<String, Any?>()
        // 1.0.11：三种路由模式统一写 mode: rule。Mihomo 的 direct/global 模式会完全忽略 rules，
        // 1.0.10 的 FakeIP 段 REJECT 在 direct/global 无法生效（旧缓存假 IP 直连 5 秒超时或被交给节点）。
        // direct 用 MATCH,DIRECT 保持全直连语义，global 用 MATCH,GLOBAL 保持显式 GLOBAL 组/选中语义，
        // 规则模式行为不变；安全规则（FakeIP 段 REJECT）在三种模式下都参与匹配。
        root["mode"] = "rule"
        // 复用 MihomoFormats.logLevelWire（warn→warning，并支持 silent/trace 取值）。
        root["log-level"] = MihomoFormats.logLevelWire(settings.logLevel.wire)
        root["ipv6"] = settings.ipv6Mode != Ipv6Mode.DISABLED
        // sniffEnabled 开关必须真实生效：开启时生成 Mihomo sniffer 块（此前开关无任何效果）。
        if (settings.sniffEnabled) {
            root["sniffer"] = linkedMapOf<String, Any?>(
                "enable" to true,
                "override-destination" to true,
                "sniff" to linkedMapOf<String, Any?>(
                    "HTTP" to linkedMapOf<String, Any?>("ports" to listOf(80, "8080-8880")),
                    "TLS" to linkedMapOf<String, Any?>("ports" to listOf(443, 8443)),
                    "QUIC" to linkedMapOf<String, Any?>("ports" to listOf(443, 8443)),
                ),
            )
        }
        // Android JNI 启动时复核原生 UID 规则、TUN 与常开进程查找三者一致。
        if (appRulesEnabled) {
            root["find-process-mode"] = "always"
        }
        // geodata-mode:true -> GEOIP 规则使用随包 geoip.dat，而不是运行时下载/缺失的 MMDB。
        root["geodata-mode"] = true
        // 随 APK 离线 geodata：运行时禁止 Mihomo 自动在线更新，更新只能随发版（scripts/fetch-geodata.sh）。
        root["geo-auto-update"] = false
        // 持久化 FakeIP 映射（缓存文件在 homeDir/cache.db），重启/重载后旧 fakeip 连接可恢复。
        root["profile"] = linkedMapOf<String, Any?>(
            "store-selected" to false,
            "store-fake-ip" to settings.dns.fakeIp,
        )
        if (settings.localMixedEnabled) {
            root["mixed-port"] = settings.localSocksPort
            if (settings.lanShareEnabled) {
                root["allow-lan"] = true
                root["bind-address"] = "*"
                if (settings.lanUsername.isBlank() || settings.lanPassword.isBlank()) {
                    err("LAN_NO_AUTH", "settings.lanShareEnabled", "局域网共享需要设置用户名和密码", "填写局域网用户名/密码，或关闭局域网共享")
                } else {
                    if (settings.lanUsername.contains(':')) {
                        err("INVALID_FIELD", "settings.lanUsername", "局域网认证用户名不能包含冒号（Mihomo 以第一个冒号分隔 user:pass）", "修改用户名")
                    }
                    if (settings.lanPassword.contains(':')) {
                        warn("LAN_PASSWORD_COLON", "settings.lanPassword", "局域网密码包含冒号；Mihomo 按第一个冒号拆 user:pass，密码中的冒号会原样保留（若认证失败请避免冒号）")
                    }
                    root["authentication"] = listOf("${settings.lanUsername}:${settings.lanPassword}")
                }
            } else {
                root["allow-lan"] = false
                root["bind-address"] = "127.0.0.1"
            }
        }
        if (probe != null) {
            root["listeners"] = listOf(linkedMapOf(
                "name" to RouteProbeListener.TAG,
                "type" to "http",
                "listen" to "127.0.0.1",
                "port" to probe.port,
                "users" to listOf(linkedMapOf("username" to probe.username, "password" to probe.password)),
            ))
        }
        if (dnsMap != null) root["dns"] = dnsMap
        root["proxies"] = proxies
        if (proxyGroups.isNotEmpty()) root["proxy-groups"] = proxyGroups
        root["rules"] = ruleLines
        if (settings.serviceMode == ServiceMode.VPN) {
            root["tun"] = LinkedHashMap<String, Any?>().apply {
                put("enable", true)
                // The Android allowlist excludes the host listener in every route mode.
                // Both mixed and system need its TCP replies to return through the TUN.
                val allowlist = settings.perAppVpnEnabled && settings.perAppVpnMode == PerAppVpnMode.ALLOWLIST
                val appTun = request.platform.isAndroid && (allowlist || appRulesEnabled)
                if (appTun && settings.tunStack != TunStack.GVISOR) {
                    val reason = if (allowlist) "分应用白名单" else "按应用规则"
                    warn(
                        "MIHOMO_APP_TUN_GVISOR", "settings.tunStack",
                        "Mihomo 启用$reason 时使用 gVisor 在 VPN 内完成 TCP 握手，本次连接未使用所选的 ${settings.tunStack.wire} 栈",
                    )
                }
                put("stack", if (appTun) TunStack.GVISOR.wire else settings.tunStack.wire)
                put("auto-route", false)
                put("auto-detect-interface", false)
                put("mtu", settings.tunMtu)
                put("dns-hijack", listOf("any:53"))
                // Mihomo 的 tun.dns-hijack 只支持 any:53（无排除项），无法在配置层放行发往局域网路由器的
                // 53 查询；这里显式警告而不是静默忽略（sing-box/Xray 已按 ip_is_private/私有 IP 放行）。
                warn(
                    "DNS_HIJACK_LAN_LIMITATION", "settings.tun.dnsHijack",
                    "Mihomo tun.dns-hijack 无法排除发往局域网路由器的 53 查询，路由器本地 DNS 仍会被内置 DNS 劫持",
                    "需要访问路由器本地 DNS 时请在规则中绕过对应域名/改用 sing-box/Xray，或关闭 TUN 层 DNS 劫持",
                )
                put("file-descriptor", 0)
            }
        }

        if (errors.isNotEmpty()) return EngineConfigResult.Failure(engine, errors.distinct())
        if (finalTag.isBlank()) {
            return EngineConfigResult.Failure(engine, listOf(ConfigMessage("NO_ACTIVE_PROFILE", "selectedProfileId", "没有可用的选中节点，无法确定默认出站", "先选择可用节点或切换到直连")))
        }
        return EngineConfigResult.Success(
            engine = engine,
            format = format,
            content = MihomoYaml.encode(root),
            warnings = warnings.distinct(),
            profileTags = proxyTags,
            groupTags = groupTags,
            finalTag = finalTag,
            ruleSetFiles = emptyList(),
            chainHopTags = chainHopTags,
            chainHopProfiles = chainHops.mapValues { (_, hops) -> hops.map { it.id } },
        )
    }

    private fun parseHeaders(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (line in raw.split('\n', '\r')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val idx = trimmed.indexOf(':')
            if (idx > 0) {
                val name = trimmed.substring(0, idx).trim()
                val value = trimmed.substring(idx + 1).trim()
                if (name.isNotEmpty()) result[name] = value
            }
        }
        return result
    }
}
