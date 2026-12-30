package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsDetour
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
import com.yuybox.core.model.PrettyJson
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.ServiceMode
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Xray-core v26.9.30 JSON 配置生成器。
 *
 * 生成前运行 [EngineCapabilities.validate]；矩阵 error 或本生成器的字段级错误一律返回 Failure，
 * 不静默丢弃节点/规则，不降级为直连。链式使用 `streamSettings.sockopt.dialerProxy`（v26.9.30
 * 已移除 outbound `proxySettings`），TUN 使用原生 `tun` inbound（Android 由 JNI 通过
 * `xray.tun.fd` 提供 VpnService fd）。
 */
object XrayConfigGenerator : EngineConfigGenerator {
    override val engine: KernelEngine = KernelEngine.XRAY
    override val format: ConfigFormat = ConfigFormat.XRAY_JSON

    private val SUPPORTED_TYPES = setOf(
        Protocols.VLESS, Protocols.VMESS, Protocols.TROJAN, Protocols.SHADOWSOCKS,
        Protocols.SOCKS, Protocols.HTTP, Protocols.WIREGUARD, Protocols.HYSTERIA2,
    )
    private val VMESS_CIPHERS = setOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305", "aes-128-cfb")
    private val SS_METHODS = setOf(
        "none", "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305",
        "aes-128-gcm", "aes-192-gcm", "aes-256-gcm", "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
        "aes-128-ctr", "aes-192-ctr", "aes-256-ctr", "aes-128-cfb", "aes-192-cfb", "aes-256-cfb",
        "rc4-md5", "chacha20-ietf", "xchacha20", "chacha20", "salsa20",
    )
    private val UTLS_FINGERPRINTS = setOf(
        "chrome", "firefox", "safari", "edge", "ios", "android", "random", "randomized", "360", "qq",
    )
    private val XRAY_INBOUND_TAGS = setOf("tun-in", "mixed-in", "dns-remote", "dns-direct", "dns-lan", "dns")
    private val KCP_HEADER_TYPES = setOf("none", "srtp", "utp", "wechat-video", "dtls", "wireguard")
    private const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"

    private fun safe(id: String): String = id.filter { it.isLetterOrDigit() || it == '_' }
    private fun gTag(id: String): String = "g_" + safe(id)
    private fun splitValues(raw: String): List<String> =
        raw.split(',', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }

    private fun realityEnabled(profile: ProxyProfile): Boolean =
        profile.fieldBool(FieldKeys.REALITY) || profile.field(FieldKeys.SECURITY).trim().equals("reality", true)

    private fun wireGuardAllowedRaw(profile: ProxyProfile): String =
        profile.fields["allowedIPs"] ?: profile.fields["allowedIps"].orEmpty()

    private fun tlsExplicitlyOff(profile: ProxyProfile): Boolean =
        profile.field(FieldKeys.TLS).trim().lowercase() in setOf("false", "0", "no", "off") ||
            profile.field(FieldKeys.SECURITY).trim().equals("none", true)

    private fun isIpLiteral(raw: String): Boolean =
        raw.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$""")) || raw.contains(':')

    /** IPv6 字面量放进 `host:port` 时加方括号，避免 `2400::1:443` 被解析成错误端口。 */
    private fun bracketHost(host: String): String {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        return if (h.contains(':')) "[$h]" else h
    }

    private fun normalizeXrayDnsName(raw: String): String? {
        val v = raw.trim().lowercase().trimEnd('.')
        if (v.isEmpty() || v.any { it.isWhitespace() || it == ':' || it == '/' }) return null
        return v
    }

    /** DNS 规则 domain_suffix：去 `+.`/`.`/`*.` 前缀与尾点，Xray domains 统一输出 `domain:<suffix>`。 */
    private fun normalizeXrayDnsSuffix(raw: String): String? {
        var v = raw.trim().lowercase()
        if (v.startsWith("+.")) v = v.substring(2)
        if (v.startsWith("*.")) v = v.substring(2)
        v = v.trimStart('.').trimEnd('.')
        if (v.isEmpty() || v.any { it.isWhitespace() || it == ':' || it == '/' }) return null
        return v
    }

    private fun normalizeNetwork(raw: String): String = when (raw.trim().lowercase()) {
        "", "raw", "tcp" -> "tcp"
        "ws", "websocket" -> "ws"
        "grpc", "gun" -> "grpc"
        "httpupgrade" -> "httpupgrade"
        "xhttp", "splithttp" -> "xhttp"
        "kcp", "mkcp" -> "kcp"
        "http", "h2" -> "http"
        "quic" -> "quic"
        else -> raw.trim().lowercase()
    }

    override fun generate(request: ConfigRequest): EngineConfigResult {
        val issues = EngineCapabilities.validate(request, KernelEngine.XRAY)
        val errors = EngineCapabilities.errorsOf(issues).toMutableList()
        val warnings = EngineCapabilities.warningsOf(issues).toMutableList()

        val settings = request.settings.resolvedIpv6(request.platform.ipv6Available)
        val lanServers = DnsServerRules.lanServers(request.platform, settings.ipv6Mode != Ipv6Mode.DISABLED)
        val profiles = request.profiles
        val groups = request.groups
        val rules = request.rules
        val profileById = HashMap<String, ProxyProfile>()
        val profileIndex = HashMap<String, Int>()
        for ((index, profile) in profiles.withIndex()) {
            if (!profileById.containsKey(profile.id)) {
                profileById[profile.id] = profile
                profileIndex[profile.id] = index
            }
        }
        val groupById = HashMap<String, ProxyGroup>()
        val groupIndex = HashMap<String, Int>()
        for ((index, group) in groups.withIndex()) {
            if (!groupById.containsKey(group.id)) {
                groupById[group.id] = group
                groupIndex[group.id] = index
            }
        }

        fun err(code: String, path: String, message: String, hint: String = "") {
            errors += ConfigMessage(code, path, message, hint)
        }
        fun warn(code: String, path: String, message: String, hint: String = "") {
            warnings += ConfigMessage(code, path, message, hint)
        }
        if (lanServers.isEmpty()) {
            warn("DNS_LAN_UNAVAILABLE", "platform.lanDnsServers", "当前底层网络未提供可用的私网 DNS：局域网域名解析和连接会明确拒绝，不会转发到公网 DNS", "连接提供私网 DNS 的局域网后重连")
        }
        // 1.0.16 #4：lanShare 开启但 localMixed 关闭 → 不会生成 mixed-in 入站（无本地监听），
        // 三核统一 WARN、不阻断。EngineCapabilities.validate 已给同一份，按 code 去重后再补。
        EngineCapabilities.lanShareNoInboundWarning(settings)?.let { msg ->
            if (warnings.none { it.code == msg.code }) warn(msg.code, msg.path, msg.message, msg.hint)
        }

        // E 矩阵对未被硬引用的不支持/失效节点给 PROFILE_SKIPPED：这些节点不应写入配置。
        val skippedIndices = warnings.filter { it.code == EngineCapabilities.CODE_PROFILE_SKIPPED }
            .mapNotNull { w -> Regex("^profiles\\[(\\d+)]$").find(w.path)?.groupValues?.get(1)?.toIntOrNull() }
            .toSet()
        val skippedIds = skippedIndices.mapNotNull { profiles.getOrNull(it)?.id }.toSet()

        fun effectiveEngine(profile: ProxyProfile): KernelEngine = profile.engineOverride ?: KernelEngine.XRAY
        fun usable(profile: ProxyProfile, index: Int): Boolean {
            if (!profile.enabled || profile.id in skippedIds || index in skippedIndices) return false
            if (effectiveEngine(profile) != KernelEngine.XRAY) return false
            return profile.type.lowercase() in SUPPORTED_TYPES
        }

        val isDirect = settings.routeMode == RouteMode.DIRECT
        val isRule = settings.routeMode == RouteMode.RULE
        // 1.0.10 起直连模式与 sing-box/Mihomo 保持一致：保留 FakeIP 映射/嗅探（切直连后旧假 IP 可还原域名，
        // 无映射假 IP 由路由 blackhole 兜底快速失败）；Xray FakeIP 依赖 sniffing 还原域名，开启 FakeIP 时强制嗅探。
        val fakeIpActive = settings.dns.fakeIp
        warn("BUILTIN_SAFETY_RULE_PRIORITY", "rules", "DNS 查询出口、假 IP 拒绝、LAN 名称/私网 DNS 保护先于用户规则；规则模式 FakeIP 开启时还会优先拒绝 DoT 853")
        val selectedId = request.selectedProfileId?.trim().orEmpty()

        // ------------------------------------------------------------ 选中项
        var selectedProfile: ProxyProfile? = null
        var selectedGroup: ProxyGroup? = null
        var selectedChain: ProxyGroup? = null
        if (!isDirect) {
            if (selectedId.isEmpty()) {
                err("NO_ACTIVE_PROFILE", "selectedProfileId", "尚未选择节点", "在节点列表选择一个节点，或把路由模式切换为「直连」")
            } else {
                val directProfile = profileById[selectedId]
                if (directProfile != null) {
                    selectedProfile = directProfile
                    if (!directProfile.enabled) {
                        err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点「${directProfile.name}」已被禁用", "启用该节点或选择其他节点")
                    }
                    val memberGroup = directProfile.groupId?.let { groupById[it] }
                    if (memberGroup != null && memberGroup.type == GroupType.CHAIN) {
                        err(
                            "CHAIN_SELECTED_BY_MEMBER",
                            "profiles[${profileIndex[directProfile.id]}].groupId",
                            "选中节点「${directProfile.name}」的所属分组指向链式分组「${memberGroup.name}」，链式组不能通过成员节点选中",
                            "直接选中链式组 id 激活链路，或把节点移出链式分组",
                        )
                    } else if (memberGroup != null && memberGroup.type != GroupType.FOLDER) {
                        selectedGroup = memberGroup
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

        // ------------------------------------------------------------ 硬引用与内核一致性
        val hardProfileIds = LinkedHashSet<String>()
        val referencedChainIds = LinkedHashSet<String>()
        selectedProfile?.let { hardProfileIds += it.id }
        selectedGroup?.let { g ->
            profiles.filter { it.enabled && it.groupId == g.id }.forEach { hardProfileIds += it.id }
        }
        selectedChain?.let { referencedChainIds += it.id }

        fun addGroupMembersToHardRefs(group: ProxyGroup) {
            when (group.type) {
                GroupType.CHAIN -> group.members.forEach { raw ->
                    val m = raw.trim()
                    val id = when {
                        m.startsWith("profile:") -> m.removePrefix("profile:")
                        m.startsWith("group:") -> null
                        else -> if (profileById.containsKey(m)) m else null
                    }
                    if (id != null) hardProfileIds += id
                    else {
                        val gid = m.removePrefix("group:")
                        groupById[gid]?.let { nested ->
                            if (nested.type == GroupType.CHAIN) referencedChainIds += nested.id
                        }
                    }
                }
                GroupType.FOLDER -> Unit
                else -> profiles.filter { it.enabled && it.groupId == group.id }.forEach { hardProfileIds += it.id }
            }
        }
        if (isRule) {
            for (rule in rules) {
                if (!rule.enabled) continue
                val ref = rule.outbound.trim()
                when {
                    OutboundRefs.isProfile(ref) -> hardProfileIds += OutboundRefs.profileId(ref)
                    OutboundRefs.isGroup(ref) -> groupById[OutboundRefs.groupId(ref)]?.let {
                        if (it.type == GroupType.CHAIN) referencedChainIds += it.id
                        // 1.0.16 追加审计：Xray 规则不能引用 SELECTOR 组（ruleSelectorGroupRef=UNSUPPORTED），
                        // 该规则必然在规则级报 ERROR_UNSUPPORTED_GROUP；不能再把组员当硬引用，否则组员的
                        // 字段/内核问题会以 profiles[N] 错误出现，把整份降级候选冲成 null（弹窗不可达）。
                        val ruleSelectorUnsupported = it.type == GroupType.SELECTOR &&
                            EngineCapabilities.ruleSelectorGroupRef(engine).status == CapabilityStatus.UNSUPPORTED
                        if (!ruleSelectorUnsupported) addGroupMembersToHardRefs(it)
                    }
                }
            }
        }
        selectedGroup?.let { addGroupMembersToHardRefs(it) }

        // Xray 独有的字段限制也必须沿 detour 链按硬引用处理。
        val pendingDetourRefs = ArrayDeque(hardProfileIds)
        while (pendingDetourRefs.isNotEmpty()) {
            val target = profileById[pendingDetourRefs.removeFirst()]?.detourProfileId?.trim().orEmpty()
            if (target.isNotEmpty() && hardProfileIds.add(target)) pendingDetourRefs.addLast(target)
        }

        for (hard in hardProfileIds) {
            val p = profileById[hard] ?: continue
            if (effectiveEngine(p) != KernelEngine.XRAY) {
                err(
                    "ENGINE_MISMATCH",
                    "profiles[${profileIndex[hard]}].engineOverride",
                    "节点「${p.name}」使用 ${effectiveEngine(p).wire} 内核，不能写入 Xray 配置",
                    "将该节点/链/规则的 engineOverride 改为 Xray 或跟随全局默认内核",
                )
            }
        }

        // ------------------------------------------------------------ 逐节点字段/支持校验
        val invalidIds = LinkedHashSet<String>()
        fun addFieldProblem(profile: ProxyProfile, code: String, field: String, message: String, hint: String = "") {
            val index = profileIndex[profile.id] ?: return
            val path = "profiles[$index].fields.$field"
            invalidIds += profile.id
            if (profile.id in hardProfileIds) err(code, path, message, hint)
            else {
                warn("PROFILE_SKIPPED", "profiles[$index]", "节点「${profile.name}」已跳过：$message", hint)
            }
        }
        for ((index, profile) in profiles.withIndex()) {
            if (!profile.enabled || profile.id in skippedIds) continue
            if (effectiveEngine(profile) != KernelEngine.XRAY) continue
            val type = profile.type.lowercase()
            if (type !in SUPPORTED_TYPES) continue // 矩阵已报不支持；硬引用会是 error
            if (profile.unsupportedReason != null && type !in setOf(Protocols.VLESS, Protocols.VMESS, Protocols.TROJAN, Protocols.SHADOWSOCKS, Protocols.SOCKS, Protocols.HTTP, Protocols.WIREGUARD, Protocols.HYSTERIA2)) {
                continue
            }
            if (profile.server.isBlank()) addFieldProblem(profile, "MISSING_FIELD", "server", "节点缺少服务器地址")
            if (DnsServerRules.isLanDomain(profile.server) && lanServers.isEmpty()) {
                addFieldProblem(profile, "DNS_LAN_UNAVAILABLE", "server", "节点使用局域网域名，但底层网络没有可用的私网 DNS；已拒绝向公网 DNS 查询", "连接提供私网 DNS 的局域网，或把节点服务器改为 IP")
            }
            if (profile.port !in 1..65535) addFieldProblem(profile, "INVALID_FIELD", "port", "端口必须在 1..65535")
            fun need(key: String, label: String) {
                if (profile.field(key).isBlank()) addFieldProblem(profile, "MISSING_FIELD", key, "缺少$label")
            }
            when (type) {
                Protocols.VLESS, Protocols.VMESS -> need(FieldKeys.UUID, "UUID")
                Protocols.TROJAN -> need(FieldKeys.PASSWORD, "密码")
                Protocols.SHADOWSOCKS -> {
                    need(FieldKeys.METHOD, "加密方式")
                    need(FieldKeys.PASSWORD, "密码")
                    if (profile.field(FieldKeys.PLUGIN).isNotBlank()) {
                        addFieldProblem(profile, "UNSUPPORTED_FEATURE", FieldKeys.PLUGIN, "Xray 不支持 Shadowsocks SIP003 插件")
                    }
                }
                Protocols.HYSTERIA2 -> {
                    need(FieldKeys.PASSWORD, "密码")
                    if (tlsExplicitlyOff(profile)) {
                        addFieldProblem(profile, "INVALID_FIELD", FieldKeys.TLS, "Xray Hysteria2 使用 QUIC，不能关闭 TLS", "启用 TLS 或移除显式关闭选项")
                    }
                    if (profile.field(FieldKeys.OBFS).isNotBlank()) {
                        addFieldProblem(profile, "UNSUPPORTED_FEATURE", FieldKeys.OBFS, "Xray Hysteria2 不支持 obfs/salamander")
                    }
                    if (profile.field(FieldKeys.SERVER_PORTS).isNotBlank() || profile.field(FieldKeys.HOP_INTERVAL).isNotBlank()) {
                        addFieldProblem(profile, "UNSUPPORTED_FEATURE", FieldKeys.SERVER_PORTS, "Xray Hysteria2 不支持端口跳跃/hop interval")
                    }
                    if (profile.field(FieldKeys.UP_MBPS).isNotBlank() || profile.field(FieldKeys.DOWN_MBPS).isNotBlank()) {
                        addFieldProblem(profile, "UNSUPPORTED_FEATURE", FieldKeys.UP_MBPS, "Xray Hysteria2 不支持 up/down 带宽参数")
                    }
                }
                Protocols.WIREGUARD -> {
                    need(FieldKeys.PRIVATE_KEY, "私钥")
                    need(FieldKeys.PEER_PUBLIC_KEY, "对端公钥")
                    need(FieldKeys.LOCAL_ADDRESS, "本地地址")
                    if (!DnsServerRules.isIpLiteral(profile.server)) {
                        addFieldProblem(profile, "DNS_BOOTSTRAP_INVALID", "server", "Xray WireGuard 自行解析 endpoint，无法兑现指定的节点 DNS 路径；请使用 IP 地址")
                    }
                }
                else -> Unit
            }
            val type3 = type in setOf(Protocols.VLESS, Protocols.VMESS, Protocols.TROJAN)
            val securityLower = profile.field(FieldKeys.SECURITY).trim().lowercase()
            val realityOn = realityEnabled(profile)
            val fp = profile.field(FieldKeys.FINGERPRINT).trim().lowercase()
            if (fp.isNotEmpty() && fp !in UTLS_FINGERPRINTS) {
                addFieldProblem(
                    profile, "INVALID_FIELD", FieldKeys.FINGERPRINT, "uTLS 指纹不受支持",
                    "可用值：${UTLS_FINGERPRINTS.sorted().joinToString("、")}",
                )
            }
            if (type == Protocols.VMESS) {
                val explicitCipher = profile.field("cipher").trim().lowercase()
                if (explicitCipher.isNotEmpty() && explicitCipher !in VMESS_CIPHERS) {
                    addFieldProblem(
                        profile, "INVALID_FIELD", "cipher", "VMess 加密方式不受支持",
                        "可用值：${VMESS_CIPHERS.sorted().joinToString("、")}",
                    )
                }
                if (securityLower.isNotEmpty() && securityLower !in VMESS_CIPHERS && securityLower !in setOf("tls", "reality")) {
                    addFieldProblem(
                        profile, "INVALID_FIELD", FieldKeys.SECURITY, "VMess security 字段不受支持",
                        "可用值：tls / reality 或合法 VMess cipher",
                    )
                }
                val alterRaw = profile.field(FieldKeys.ALTER_ID).trim()
                if (alterRaw.isNotEmpty() && (alterRaw.toIntOrNull()?.let { it in 0..65535 } != true)) {
                    addFieldProblem(profile, "INVALID_FIELD", FieldKeys.ALTER_ID, "VMess alterId 必须是 0 到 65535 的整数", "通常填 0")
                }
            }
            if (type == Protocols.SHADOWSOCKS) {
                val method = profile.field(FieldKeys.METHOD).trim().lowercase()
                if (method.isNotEmpty() && method !in SS_METHODS) {
                    addFieldProblem(
                        profile, "INVALID_FIELD", FieldKeys.METHOD, "Shadowsocks 加密方式不受支持",
                        "可用值：aes-128-gcm、chacha20-ietf-poly1305、2022-blake3-* 等",
                    )
                }
            }
            if ((type == Protocols.SOCKS || type == Protocols.HTTP) &&
                profile.field(FieldKeys.PASSWORD).isNotBlank() && profile.field(FieldKeys.USERNAME).isBlank()
            ) {
                addFieldProblem(
                    profile, "INVALID_FIELD", FieldKeys.USERNAME, "设置了密码但用户名为空，Xray 认证无效",
                    "填写用户名或清空密码",
                )
            }
            if (realityOn) {
                if (profile.field(FieldKeys.PUBLIC_KEY).isBlank()) {
                    addFieldProblem(profile, "MISSING_FIELD", FieldKeys.PUBLIC_KEY, "Reality 需要公钥 (publicKey)", "重新导入链接或补全公钥")
                }
                if (type == Protocols.HYSTERIA2) {
                    addFieldProblem(
                        profile, "INVALID_FIELD", FieldKeys.REALITY, "Hysteria2 强制使用 TLS，不能同时启用 Reality",
                        "关闭 reality 或改用 VLESS/Trojan",
                    )
                }
            }
            if (type == Protocols.WIREGUARD) {
                val rawReserved = profile.field(FieldKeys.RESERVED)
                val reserved = rawReserved.trim().replace("\r\n", "\n").split(',', '\n', '\r').map { it.trim() }
                if (rawReserved.isNotBlank() && (reserved.size != 3 || reserved.any { (it.toIntOrNull() ?: -1) !in 0..255 })) {
                    addFieldProblem(
                        profile, "INVALID_FIELD", FieldKeys.RESERVED, "reserved 必须是 3 个 0 到 255 的整数",
                        "用逗号分隔，例如 1,2,3",
                    )
                }
                val allowedRaw = wireGuardAllowedRaw(profile)
                val allowed = splitValues(allowedRaw)
                if (("allowedIPs" in profile.fields || "allowedIps" in profile.fields) &&
                    (allowed.isEmpty() || allowed.any { !MihomoFormats.isValidCidrOrIp(it) })) {
                    addFieldProblem(profile, "INVALID_FIELD", "allowedIPs", "allowedIPs 必须是有效 IP 或 CIDR", "例如 10.0.0.0/24, fd00::/8")
                } else if (allowed.isNotEmpty() && settings.ipv6Mode == Ipv6Mode.DISABLED && allowed.all { ':' in it }) {
                    addFieldProblem(profile, "INVALID_FIELD", "allowedIPs", "关闭 IPv6 后没有可用的 allowedIPs", "添加 IPv4 CIDR 或开启 IPv6")
                }
            }
            for (field in listOf(FieldKeys.EXTRA_HEADERS, FieldKeys.PACKET_ENCODING)) {
                if (profile.field(field).isNotBlank()) {
                    warn(EngineCapabilities.CODE_PARTIAL_FEATURE, "profiles[$index].fields.$field", "Xray 不映射节点字段 $field，本次生成已忽略")
                }
            }
            if (type3) {
                val networkForHeader = normalizeNetwork(profile.field(FieldKeys.NETWORK))
                val headerType = profile.field(FieldKeys.HEADER_TYPE).trim().lowercase()
                if (networkForHeader == "tcp" && headerType.isNotEmpty() && headerType != "none" && headerType != "http") {
                    addFieldProblem(profile, "UNSUPPORTED_FEATURE", FieldKeys.HEADER_TYPE, "Xray TCP 头伪装只支持 none / http", "改用 http 或清空")
                }
                if (networkForHeader == "kcp" && headerType.isNotEmpty() && headerType !in KCP_HEADER_TYPES) {
                    addFieldProblem(
                        profile, "UNSUPPORTED_FEATURE", FieldKeys.HEADER_TYPE, "Xray mKCP 头伪装类型不受支持",
                        "可用值：${KCP_HEADER_TYPES.sorted().joinToString("、")}",
                    )
                }
                if (networkForHeader == "grpc") {
                    val mm = profile.field("multiMode").trim().lowercase()
                    if (mm.isNotEmpty() && mm !in setOf("true", "false", "1", "0", "yes", "no", "on", "off")) {
                        addFieldProblem(profile, "INVALID_FIELD", "multiMode", "grpc multiMode 必须是布尔值", "可用值：true / false")
                    }
                }
                if (networkForHeader == "xhttp") {
                    val extra = profile.field("extra").trim()
                    if (extra.isNotEmpty() && runCatching { Json.parseToJsonElement(extra) }.getOrNull() !is JsonObject) {
                        addFieldProblem(profile, "INVALID_FIELD", "extra", "xhttp extra 必须是 JSON 对象字符串", "示例：{\"xmux\":{\"maxConcurrency\":\"16\"}}")
                    }
                }
            }
            if (type3) {
                val network = normalizeNetwork(profile.field(FieldKeys.NETWORK))
                if (network == "http" || network == "quic") {
                    addFieldProblem(profile, "UNSUPPORTED_TRANSPORT", FieldKeys.NETWORK, "Xray v26.9.30 已移除 HTTP/2 与 QUIC 传输")
                } else if (network !in setOf("tcp", "ws", "grpc", "httpupgrade", "xhttp", "kcp")) {
                    addFieldProblem(profile, "UNSUPPORTED_TRANSPORT", FieldKeys.NETWORK, "Xray 不支持的传输方式「${profile.field(FieldKeys.NETWORK)}」")
                }
            }
            // Xray v26.9.30 移除了 allowInsecure，且只接受 DER 证书 SHA-256（hex），
            // 本应用解析的是 SPKI pin（base64）；不能安全转换，必须明确报错而不是静默忽略。
            if (profile.fieldBool(FieldKeys.INSECURE) || profile.fieldBool(FieldKeys.ALLOW_INSECURE)) {
                addFieldProblem(profile, "UNSUPPORTED_FEATURE", FieldKeys.INSECURE, "Xray v26.9.30 已移除 allowInsecure（TLS 跳过校验）")
            }
            if (profile.field(FieldKeys.CERT_PIN_SHA256).isNotBlank()) {
                addFieldProblem(profile, "UNSUPPORTED_FEATURE", FieldKeys.CERT_PIN_SHA256, "Xray 只接受 DER 证书 SHA-256 警告 pin，当前 SPKI pin 无法转换")
            }
            if (type == Protocols.HYSTERIA2 && profile.field(FieldKeys.OBFS).isBlank() && profile.field(FieldKeys.PLUGIN).isNotBlank()) {
                addFieldProblem(profile, "UNSUPPORTED_FEATURE", FieldKeys.PLUGIN, "Xray 不支持该插件字段")
            }
            if (type == Protocols.VLESS) {
                val enc = profile.field(FieldKeys.ENCRYPTION).trim()
                if (enc.isNotEmpty() && !enc.equals("none", true) && !isValidVlessEncryption(enc)) {
                    addFieldProblem(
                        profile,
                        "INVALID_FIELD",
                        FieldKeys.ENCRYPTION,
                        "VLESS Encryption 字符串格式不合法（应为 mlkem768x25519plus.<native|xorpub|random>.<1rtt|0rtt>.<base64url 密钥>）",
                    )
                }
            }
        }

        // ------------------------------------------------------------ 链式解析（Xray 只支持节点跳）
        val chainHops = LinkedHashMap<String, List<ProxyProfile>>()
        val chainHopTags = LinkedHashMap<String, List<String>>()
        fun resolveChain(group: ProxyGroup): List<ProxyProfile>? {
            val gIndex = groupIndex[group.id] ?: -1
            val path = if (gIndex >= 0) "groups[$gIndex].members" else "groups[id=${group.id}].members"
            val hops = ArrayList<ProxyProfile>()
            val seen = LinkedHashSet<String>()
            var ok = true
            if (group.members.isEmpty()) {
                err("CHAIN_EMPTY", path, "链式分组「${group.name}」没有任何跳", "至少添加两个节点跳")
                return null
            }
            for ((j, raw) in group.members.withIndex()) {
                val m = raw.trim()
                val mpath = "$path[$j]"
                if (m.isEmpty()) {
                    err("CHAIN_HOP_MISSING", mpath, "链式分组第 ${j + 1} 跳为空", "删除空项或选择一个节点")
                    ok = false; continue
                }
                if (m.startsWith("group:")) {
                    err("CHAIN_HOP_UNSUPPORTED", mpath, "Xray 不支持链跳引用分组/嵌套链", "把该跳改成具体节点")
                    ok = false; continue
                }
                val id = if (m.startsWith("profile:")) m.removePrefix("profile:") else m
                val p = profileById[id]
                if (p == null) {
                    err("CHAIN_HOP_MISSING", mpath, "链式分组第 ${j + 1} 跳引用的节点不存在", "重新选择该跳")
                    ok = false; continue
                }
                if (!p.enabled) {
                    err("CHAIN_HOP_DISABLED", mpath, "链式分组第 ${j + 1} 跳节点「${p.name}」已被禁用", "启用该节点或从链中移除")
                    ok = false; continue
                }
                if (effectiveEngine(p) != KernelEngine.XRAY) {
                    err("CHAIN_HOP_UNSUPPORTED", mpath, "链跳节点「${p.name}」不是 Xray 内核节点", "选择 Xray 节点或调整 engineOverride")
                    ok = false; continue
                }
                if (p.type.lowercase() !in SUPPORTED_TYPES) {
                    err("CHAIN_HOP_UNSUPPORTED", mpath, "链跳节点「${p.name}」的协议不被 Xray 支持", "更换链跳节点")
                    ok = false; continue
                }
                if (j > 0 && p.type.lowercase() == Protocols.WIREGUARD) {
                    // Xray WireGuard 出站自行创建 UDP socket，streamSettings.sockopt.dialerProxy 不生效，
                    // 放在第二跳起会绕过第一跳直连（泄漏），生成期直接拦截而不是静默写出悬空 dialer。
                    err(
                        "CHAIN_HOP_UNSUPPORTED",
                        mpath,
                        "Xray WireGuard 跳「${p.name}」不支持 dialerProxy（会绕过第一跳直连泄漏）",
                        "把该节点移到首跳、改用其他协议节点，或删掉这个跳",
                    )
                    ok = false; continue
                }
                if (!seen.add(p.id)) {
                    err("CHAIN_DUPLICATE_HOP", mpath, "链式分组出现重复跳「${p.name}」", "移除重复的跳")
                    ok = false; continue
                }
                if (p.detourProfileId?.isNotBlank() == true) {
                    err("CHAIN_HOP_DETOUR_CONFLICT", mpath, "链跳节点「${p.name}」自身设置了链式代理 detour，不能在链式组中重复挂接", "移除该节点的 detour 或从链中移除")
                    ok = false; continue
                }
                hops += p
            }
            // 环：成员只能引用节点（组跳已拒绝），重复跳/自引用已在上面覆盖；
            // 仍检测嵌套自引用（members 含当前链组 id 裸写会落入 group 查找，被上面拒绝）。
            if (hops.size < 2) {
                err("CHAIN_TOO_SHORT", path, "链式分组至少需要 2 跳", "添加至少两个节点跳")
                ok = false
            }
            return if (ok) hops else null
        }
        for (chainId in referencedChainIds.toList()) {
            val group = groupById[chainId] ?: continue
            if (group.type != GroupType.CHAIN) continue
            val hops = resolveChain(group)
            if (hops != null) {
                chainHops[group.id] = hops
                chainHopTags[group.id] = ChainTags.hopTags(group.id, hops.size)
            }
        }
        // 引用链但解析失败的 error 已在 resolveChain 中记录；未引用的坏链不写入配置。

        // ------------------------------------------------------------ 出站
        val outbounds = ArrayList<JsonObject>()
        val profileTags = LinkedHashMap<String, String>()
        val groupTags = LinkedHashMap<String, String>()
        val balancers = ArrayList<JsonObject>()
        val observatoryTags = LinkedHashSet<String>()

        val validProfileIds = profiles.withIndex().filter { (index, p) ->
            usable(p, index) && p.id !in invalidIds
        }.mapTo(LinkedHashSet()) { it.value.id }
        fun rejectDetour(profile: ProxyProfile, code: String, message: String) {
            val path = "profiles[${profileIndex[profile.id]}]"
            validProfileIds.remove(profile.id)
            if (profile.id in hardProfileIds) err(code, "$path.detourProfileId", message, "修正或移除链式代理设置")
            else warn("PROFILE_SKIPPED", path, "节点「${profile.name}」已跳过：$message")
        }
        for (id in validProfileIds.toList()) {
            val profile = profileById.getValue(id)
            if (profile.type.equals(Protocols.WIREGUARD, true) && !profile.detourProfileId.isNullOrBlank()) {
                rejectDetour(profile, "UNSUPPORTED_FEATURE", "Xray WireGuard 不支持链式代理 detour，不能绕过前跳直连")
            }
        }
        // Xray 特有的出站拒绝传递到每个依赖者，不能留下悬空的 dialerProxy。
        var removed: Boolean
        do {
            removed = false
            for (id in validProfileIds.toList()) {
                val profile = profileById.getValue(id)
                val target = profile.detourProfileId?.trim().orEmpty()
                if (target.isNotEmpty() && target !in validProfileIds) {
                    rejectDetour(profile, "MISSING_DETOUR", "链式代理目标不可用于 Xray（包含传递失效）")
                    removed = true
                }
            }
        } while (removed)

        // 组（SELECTOR / URL_TEST）→ 当前选中成员 / balancer
        fun groupMembers(group: ProxyGroup): List<ProxyProfile> =
            profiles.filter { p -> p.id in validProfileIds && p.groupId == group.id }
                .sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))

        val referencedGroupIds = HashSet<String>()
        val ruleReferencedGroupIds = HashSet<String>()
        var observatoryProbeUrl: String? = null
        var observatoryProbeInterval: Int? = null
        if (isRule) {
            rules.filter { it.enabled }.forEach { rule ->
                if (OutboundRefs.isGroup(rule.outbound)) {
                    referencedGroupIds += OutboundRefs.groupId(rule.outbound)
                    ruleReferencedGroupIds += OutboundRefs.groupId(rule.outbound)
                }
            }
        }
        selectedGroup?.let { referencedGroupIds += it.id }
        val probedGroupIds = groups.filter { it.type == GroupType.URL_TEST && it.id in referencedGroupIds && !isDirect }
            .mapTo(HashSet()) { it.id }
        // Xray v26.9.30 的 HandlerSelector.Select 使用纯字符串前缀，不识别正则锚点。
        // 把 $ 写进实际 tag；ID 清洗禁止 $，所以任何其他出站都不会以这个 tag 为前缀。
        fun pTag(id: String): String = "p_" + safe(id) + if (profileById[id]?.groupId?.let { it in probedGroupIds } == true) "$" else ""
        fun profileTagOrNull(id: String): String? = if (id in validProfileIds) pTag(id) else null
        // 1.0.16 追加审计：仅被「当前内核不支持规则引用的 SELECTOR 组」的规则引用（且未被选为最终出站）的组，
        // 其组级错误（空组/参数）只是规则级 UNSUPPORTED_GROUP 的连带结果，不能再当阻断错误（会挡住降级弹窗）。
        fun ruleOnlyUnsupportedSelectorGroup(group: ProxyGroup): Boolean =
            group.type == GroupType.SELECTOR &&
                group.id in ruleReferencedGroupIds &&
                group.id != selectedGroup?.id &&
                EngineCapabilities.ruleSelectorGroupRef(engine).status == CapabilityStatus.UNSUPPORTED
        // Xray 只有一个 observatory；优先采用实际选中的测速组参数。
        for (group in groups.sortedBy { it.id != selectedGroup?.id }) {
            if (group.type == GroupType.FOLDER || group.type == GroupType.CHAIN) continue
            val members = groupMembers(group)
            val tags = members.mapNotNull { profileTagOrNull(it.id) }.distinct()
            val referenced = group.id in referencedGroupIds
            val ruleOnlyUnsupported = ruleOnlyUnsupportedSelectorGroup(group)
            if (tags.isEmpty()) {
                if (referenced && !ruleOnlyUnsupported) {
                    err("EMPTY_GROUP", "groups[${groupIndex[group.id]}].members", "分组「${group.name}」没有可用的 Xray 节点", "向分组添加可用节点或修改规则/选中项")
                } else {
                    warn("EMPTY_GROUP_SKIPPED", "groups[${groupIndex[group.id]}]", "分组「${group.name}」没有可用节点，已跳过")
                }
                continue
            }
            val paramProblems = GroupParamRules.validate(group)
            if (paramProblems.isNotEmpty()) {
                // 参数问题全量报告（与 sing-box / Mihomo 同文案）：被引用是 error，未引用是 warning 并跳过该组。
                for (problem in paramProblems) {
                    val at = "groups[${groupIndex[group.id]}].${problem.field}"
                    if (referenced && !ruleOnlyUnsupported) {
                        err("INVALID_FIELD", at, problem.message, problem.hint)
                    } else {
                        warn("GROUP_PARAM_INVALID", at, problem.message + GroupParamRules.UNREFERENCED_NOTE, problem.hint)
                    }
                }
                continue
            }
            if (!referenced || isDirect) continue
            if (group.type == GroupType.URL_TEST) {
                val tag = gTag(group.id)
                if (tag in groupTags.values) {
                    err("DUPLICATE_TAG", "groups[${groupIndex[group.id]}]", "测速组规范化后 tag 冲突：$tag", "修改分组 ID")
                }
                groupTags[group.id] = tag
                val testUrl = GroupParamRules.effectiveUrl(group, settings.testUrl)
                val interval = group.testIntervalSeconds.coerceIn(
                    GroupParamRules.MIN_INTERVAL_SECONDS,
                    GroupParamRules.MAX_INTERVAL_SECONDS,
                )
                balancers += buildJsonObject {
                    put("tag", tag)
                    putJsonArray("selector") { tags.forEach { add(JsonPrimitive(it)) } }
                    putJsonObject("strategy") { put("type", "leastPing") }
                    tags.firstOrNull()?.let { put("fallbackTag", it) }
                }
                if (observatoryProbeUrl == null) {
                    observatoryProbeUrl = testUrl
                    observatoryProbeInterval = interval
                }
                observatoryTags += tags
                warnings += ConfigMessage(
                    "ENGINE_PARTIAL_FEATURE",
                    "groups[${groupIndex[group.id]}]",
                    "Xray 以 balancer+observatory 近似自动测速组（url=$testUrl, interval=${interval}s, fallbackTag=${tags.first()}）；" +
                        "observatory 为全局单例（优先使用选中的测速组参数），tolerance=${group.toleranceMs}ms 不生效，无常驻手动切换",
                )
            } else {
                // SELECTOR：Xray 无运行时可切换 selector，按默认成员生成固定出站
                // （组上 defaultMemberId → 当前选中成员 → 成员首项，三内核一致）。
                val defaultMemberId = GroupDefaults.resolveDefaultMemberId(
                    group = group,
                    memberIds = members.map { it.id },
                    selectedMemberId = selectedProfile?.takeIf { it.groupId == group.id }?.id,
                )
                val chosen = members.firstOrNull { it.id == defaultMemberId } ?: members.first()
                groupTags[group.id] = chosen.let { profileTagOrNull(it.id) } ?: tags.first()
                if (referenced) {
                    warnings += ConfigMessage(
                        "ENGINE_PARTIAL_FEATURE",
                        "groups[${groupIndex[group.id]}]",
                        "Xray 无原生 selector 组，已固定使用当前成员「${chosen.name}」；运行时切换出站不可用",
                    )
                }
            }
        }

        // 配置文件（profile）tag 冲突检查
        val seenTag = HashMap<String, String>()
        for ((index, profile) in profiles.withIndex()) {
            if (profile.id !in validProfileIds) continue
            val tag = pTag(profile.id)
            val prev = seenTag.put(tag, profile.id)
            if (prev != null) {
                err("DUPLICATE_TAG", "profiles[$index]", "节点「${profile.name}」与另一节点规范化后 tag 相同", "重新导入或修改节点 id")
            }
        }

        outbounds += buildJsonObject { put("tag", "direct"); put("protocol", "freedom") }
        if (lanServers.isNotEmpty()) {
            outbounds += buildJsonObject {
                put("tag", "direct-lan")
                put("protocol", "freedom")
                // ForceIP 不允许内置 LAN DNS 失败后交给系统 resolver 重试（可能递归或泄漏）。
                putJsonObject("settings") { put("targetStrategy", "ForceIP") }
            }
        }
        outbounds += buildJsonObject { put("tag", "block"); put("protocol", "blackhole") }
        outbounds += buildJsonObject { put("tag", "dns"); put("protocol", "dns"); put("settings", buildJsonObject { }) }

        fun buildProfileOutbound(profile: ProxyProfile, tag: String, dialerProxy: String?): JsonObject? {
            val type = profile.type.lowercase()
            val server = profile.server.trim().removePrefix("[").removeSuffix("]")
            val port = profile.port
            fun f(key: String): String = profile.field(key)
            fun fb(key: String): Boolean = profile.fieldBool(key)
            fun sniValue(): String = f(FieldKeys.SNI).trim().ifBlank { f(FieldKeys.HOST).trim() }
                .ifBlank { if (isIpLiteral(server)) "" else server }
            val network = normalizeNetwork(f(FieldKeys.NETWORK))
            val securityRaw = f(FieldKeys.SECURITY).trim().lowercase()
            val reality = realityEnabled(profile)
            val tlsDefault = type == Protocols.TROJAN || type == Protocols.HYSTERIA2
            val tlsEnabled = !tlsExplicitlyOff(profile) && (fb(FieldKeys.TLS) || securityRaw == "tls" || tlsDefault) && !reality
            val tlsLike = reality || tlsEnabled
            val settingsObj: JsonObject = when (type) {
                Protocols.VLESS -> buildJsonObject {
                    putJsonArray("vnext") {
                        add(buildJsonObject {
                            put("address", server); put("port", port)
                            putJsonArray("users") {
                                add(buildJsonObject {
                                    put("id", f(FieldKeys.UUID))
                                    put("encryption", f(FieldKeys.ENCRYPTION).ifBlank { "none" })
                                    f(FieldKeys.FLOW).takeIf { it.isNotBlank() }?.let { put("flow", it) }
                                })
                            }
                        })
                    }
                }
                Protocols.VMESS -> buildJsonObject {
                    putJsonArray("vnext") {
                        add(buildJsonObject {
                            put("address", server); put("port", port)
                            putJsonArray("users") {
                                add(buildJsonObject {
                                    put("id", f(FieldKeys.UUID))
                                    put("alterId", f(FieldKeys.ALTER_ID).toIntOrNull() ?: 0)
                                    val explicitCipher = f("cipher").trim().lowercase()
                                    val security = f(FieldKeys.SECURITY).trim().lowercase()
                                    val cipher = when {
                                        explicitCipher.isNotEmpty() -> explicitCipher.takeIf { it in VMESS_CIPHERS } ?: "auto"
                                        security in VMESS_CIPHERS -> security
                                        else -> "auto"
                                    }
                                    put("security", cipher)
                                    put("level", 0)
                                })
                            }
                        })
                    }
                }
                Protocols.TROJAN -> buildJsonObject {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", server); put("port", port)
                            put("password", f(FieldKeys.PASSWORD))
                        })
                    }
                }
                Protocols.SHADOWSOCKS -> buildJsonObject {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", server); put("port", port)
                            put("method", f(FieldKeys.METHOD).trim().lowercase())
                            put("password", f(FieldKeys.PASSWORD))
                        })
                    }
                }
                Protocols.SOCKS -> buildJsonObject {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", server); put("port", port)
                            if (f(FieldKeys.USERNAME).isNotBlank()) {
                                putJsonArray("users") {
                                    add(buildJsonObject {
                                        put("user", f(FieldKeys.USERNAME)); put("pass", f(FieldKeys.PASSWORD))
                                    })
                                }
                            }
                        })
                    }
                }
                Protocols.HTTP -> buildJsonObject {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", server); put("port", port)
                            if (f(FieldKeys.USERNAME).isNotBlank()) {
                                putJsonArray("users") {
                                    add(buildJsonObject {
                                        put("user", f(FieldKeys.USERNAME)); put("pass", f(FieldKeys.PASSWORD))
                                    })
                                }
                            }
                        })
                    }
                }
                Protocols.WIREGUARD -> {
                    val addresses = splitValues(f(FieldKeys.LOCAL_ADDRESS)).map { raw ->
                        if (raw.contains('/')) raw else if (raw.contains(':')) "$raw/128" else "$raw/32"
                    }
                    val reserved = splitValues(f(FieldKeys.RESERVED)).mapNotNull { it.toIntOrNull()?.toByte() }.toByteArray()
                    buildJsonObject {
                        put("secretKey", f(FieldKeys.PRIVATE_KEY))
                        putJsonArray("address") { addresses.forEach { add(JsonPrimitive(it)) } }
                        putJsonArray("peers") {
                            add(buildJsonObject {
                                put("publicKey", f(FieldKeys.PEER_PUBLIC_KEY))
                                put("endpoint", "${bracketHost(server)}:$port")
                                putJsonArray("allowedIPs") {
                                    val configured = splitValues(wireGuardAllowedRaw(profile))
                                    val allowed = configured.ifEmpty { listOf("0.0.0.0/0", "::/0") }
                                    allowed.filter { settings.ipv6Mode != Ipv6Mode.DISABLED || ':' !in it }
                                        .map(MihomoFormats::normalizeCidr).distinct().forEach { add(JsonPrimitive(it)) }
                                }
                                f(FieldKeys.PRE_SHARED_KEY).takeIf { it.isNotBlank() }?.let { put("preSharedKey", it) }
                                f(FieldKeys.PERSISTENT_KEEPALIVE).toIntOrNull()?.takeIf { it > 0 }?.let { put("keepAlive", it) }
                            })
                        }
                        f(FieldKeys.MTU).toIntOrNull()?.takeIf { it > 0 }?.let { put("mtu", it) }
                        if (reserved.size == 3) put("reserved", Base64.getEncoder().encodeToString(reserved))
                    }
                }
                Protocols.HYSTERIA2 -> buildJsonObject {
                    put("version", 2)
                    put("address", server)
                    put("port", port)
                }
                else -> buildJsonObject { }
            }
            val resolveNodeViaDns = type != Protocols.WIREGUARD && !DnsServerRules.isIpLiteral(server)
            val finalStream = if (resolveNodeViaDns || network != "tcp" || tlsLike || dialerProxy != null || type == Protocols.HYSTERIA2 || network == "tcp" && f(FieldKeys.HEADER_TYPE).equals("http", true)) {
                buildJsonObject {
                    if (network != "tcp") put("network", network)
                    if (reality) {
                        put("security", "reality")
                        putJsonObject("realitySettings") {
                            val sni = sniValue()
                            if (sni.isNotBlank()) put("serverName", sni)
                            put("fingerprint", f(FieldKeys.FINGERPRINT).ifBlank { "chrome" }.lowercase())
                            put("publicKey", f(FieldKeys.PUBLIC_KEY))
                            put("shortId", f(FieldKeys.SHORT_ID))
                            f(FieldKeys.SPIDER_X).takeIf { it.isNotBlank() }?.let { put("spiderX", it) }
                            f("mldsa65Verify").takeIf { it.isNotBlank() }?.let { put("mldsa65Verify", it) }
                        }
                    } else if (tlsEnabled) {
                        put("security", "tls")
                        putJsonObject("tlsSettings") {
                            val sni = sniValue()
                            if (sni.isNotBlank()) put("serverName", sni)
                            val alpn = splitValues(f(FieldKeys.ALPN))
                            if (alpn.isNotEmpty()) putJsonArray("alpn") { alpn.forEach { add(JsonPrimitive(it)) } }
                            f(FieldKeys.FINGERPRINT).trim().lowercase().takeIf { it.isNotBlank() }?.let { put("fingerprint", it) }
                            f(FieldKeys.ECH_CONFIG).takeIf { it.isNotBlank() }?.let { put("echConfigList", it) }
                        }
                    }
                    when (network) {
                        "ws" -> putJsonObject("wsSettings") {
                            f(FieldKeys.PATH).takeIf { it.isNotBlank() }?.let { put("path", it) }
                            f(FieldKeys.HOST).takeIf { it.isNotBlank() }?.let { put("host", it) }
                        }
                        "grpc" -> putJsonObject("grpcSettings") {
                            f(FieldKeys.SERVICE_NAME).takeIf { it.isNotBlank() }?.let { put("serviceName", it) }
                            f(FieldKeys.HOST).takeIf { it.isNotBlank() }?.let { put("authority", it) }
                            val mm = f("multiMode").trim().lowercase()
                            if (mm.isNotEmpty()) {
                                val on = mm in setOf("true", "1", "yes", "on")
                                val off = mm in setOf("false", "0", "no", "off")
                                if (on || off) put("multiMode", on)
                            }
                        }
                        "xhttp" -> putJsonObject("xhttpSettings") {
                            f(FieldKeys.HOST).takeIf { it.isNotBlank() }?.let { put("host", it) }
                            f(FieldKeys.PATH).takeIf { it.isNotBlank() }?.let { put("path", it) }
                            f(FieldKeys.MODE).takeIf { it.isNotBlank() }?.let { put("mode", it) }
                            val extra = f("extra").trim()
                            if (extra.isNotEmpty()) {
                                val parsed = runCatching { Json.parseToJsonElement(extra) }.getOrNull()
                                if (parsed is JsonObject) put("extra", parsed)
                            }
                        }
                        "httpupgrade" -> putJsonObject("httpupgradeSettings") {
                            f(FieldKeys.HOST).takeIf { it.isNotBlank() }?.let { put("host", it) }
                            f(FieldKeys.PATH).takeIf { it.isNotBlank() }?.let { put("path", it) }
                        }
                        "kcp" -> putJsonObject("kcpSettings") {
                            f("seed").trim().takeIf { it.isNotBlank() }?.let { put("seed", it) }
                            val header = f(FieldKeys.HEADER_TYPE).trim().lowercase()
                            if (header.isNotEmpty() && header != "none" && header in KCP_HEADER_TYPES) {
                                putJsonObject("header") { put("type", header) }
                            }
                        }
                        "tcp" -> if (f(FieldKeys.HEADER_TYPE).equals("http", ignoreCase = true)) {
                            putJsonObject("tcpSettings") {
                                putJsonObject("header") {
                                    put("type", "http")
                                    val httpPath = f(FieldKeys.PATH).trim()
                                    val httpHost = f(FieldKeys.HOST).trim()
                                    if (httpPath.isNotBlank() || httpHost.isNotBlank()) {
                                        putJsonObject("request") {
                                            if (httpPath.isNotBlank()) putJsonArray("path") { add(JsonPrimitive(httpPath)) }
                                            if (httpHost.isNotBlank()) {
                                                putJsonObject("headers") {
                                                    putJsonArray("Host") { add(JsonPrimitive(httpHost)) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (dialerProxy != null || resolveNodeViaDns) putJsonObject("sockopt") {
                        if (dialerProxy != null) put("dialerProxy", dialerProxy)
                        if (resolveNodeViaDns) put("domainStrategy", "ForceIP")
                    }
                }
            } else null
            return buildJsonObject {
                put("tag", tag)
                put("protocol", if (type == Protocols.HYSTERIA2) "hysteria" else type)
                put("settings", settingsObj)
                if (finalStream != null) {
                    if (type == Protocols.HYSTERIA2) {
                        // Hysteria2 需要 hysteria transport + auth
                        val merged = buildJsonObject {
                            finalStream.forEach { (k, v) -> put(k, v) }
                            put("network", "hysteria")
                            put("security", "tls")
                            putJsonObject("hysteriaSettings") {
                                put("version", 2)
                                put("auth", f(FieldKeys.PASSWORD))
                            }
                            if (!finalStream.containsKey("tlsSettings")) {
                                putJsonObject("tlsSettings") {
                                    val sni = sniValue()
                                    if (sni.isNotBlank()) put("serverName", sni)
                                    val alpn = splitValues(f(FieldKeys.ALPN))
                                    if (alpn.isNotEmpty()) putJsonArray("alpn") { alpn.forEach { add(JsonPrimitive(it)) } }
                                    f(FieldKeys.FINGERPRINT).trim().lowercase().takeIf { it.isNotBlank() }?.let { put("fingerprint", it) }
                                }
                            }
                        }
                        put("streamSettings", merged)
                    } else {
                        put("streamSettings", finalStream)
                    }
                }
            }
        }

        // 只写被引用节点的出站：被选中/规则/分组成员/链跳/detour 目标；直连不写代理出站。
        val referencedOutboundIds = LinkedHashSet<String>()
        referencedOutboundIds += hardProfileIds
        chainHops.values.forEach { hops -> hops.forEach { referencedOutboundIds += it.id } }
        var refChanged = true
        while (refChanged) {
            refChanged = false
            for (id in referencedOutboundIds.toList()) {
                val next = profileById[id]?.detourProfileId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                if (referencedOutboundIds.add(next)) refChanged = true
            }
        }
        val profileOutbounds = HashMap<String, JsonObject>()
        for (profile in profiles) {
            if (profile.id !in validProfileIds || profile.id !in referencedOutboundIds) continue
            val dialer = profile.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }?.let(::pTag)
            val outbound = buildProfileOutbound(profile, pTag(profile.id), dialer)
            if (outbound != null) {
                profileOutbounds[profile.id] = outbound
                profileTags[profile.id] = pTag(profile.id)
            }
        }
        outbounds += profileOutbounds.values

        // 链式出站
        val activeHopTags = HashSet<String>()
        for ((chainId, hops) in chainHops) {
            val tags = ChainTags.hopTags(chainId, hops.size)
            for ((i, hop) in hops.withIndex()) {
                if (hop.id !in validProfileIds) {
                    err("CHAIN_HOP_INVALID", "groups[${groupIndex[chainId]}]", "链跳节点「${hop.name}」字段无效", "修正该节点字段或更换链跳")
                    continue
                }
                val dialer = if (i == 0) null else tags[i - 1]
                if (i > 0 && hop.type.lowercase() == Protocols.WIREGUARD) {
                    err(
                        "CHAIN_HOP_UNSUPPORTED",
                        "groups[${groupIndex[chainId]}].members[$i]",
                        "Xray WireGuard 跳「${hop.name}」不支持 dialerProxy（会绕过第一跳直连泄漏）",
                        "把该节点移到首跳或改用其他协议节点",
                    )
                    continue
                }
                val outbound = buildProfileOutbound(hop, tags[i], dialer)
                if (outbound != null) {
                    if (!activeHopTags.add(tags[i])) {
                        err("DUPLICATE_TAG", "groups[${groupIndex[chainId]}].members[$i]", "链跳规范化后 tag 冲突：${tags[i]}", "修改分组 ID")
                    }
                    outbounds += outbound
                }
            }
            chainHopTags[chainId] = tags
            groupTags[chainId] = tags.last()
        }

        // URL_TEST balancer 的 observatory（只列有效节点 tag）
        val observatory = if (observatoryTags.isEmpty()) null else buildJsonObject {
            putJsonArray("subjectSelector") { observatoryTags.forEach { add(JsonPrimitive(it)) } }
            put("probeURL", observatoryProbeUrl ?: settings.testUrl.ifBlank { DEFAULT_TEST_URL })
            put("probeInterval", "${(observatoryProbeInterval ?: 30).coerceAtLeast(10)}s")
            put("enableConcurrency", true)
        }

        // ------------------------------------------------------------ 最终出站
        var finalTag = ""
        var finalIsBalancer = false
        if (isDirect) {
            finalTag = "direct"
        } else if (selectedChain != null) {
            val group = selectedChain
            val tags = chainHopTags[group.id]
            if (tags.isNullOrEmpty()) {
                // resolveChain 已记录 error；补一个定位错误保证不悬空
                if (errors.none { it.path.startsWith("groups[${groupIndex[group.id]}]") }) {
                    err("CHAIN_NOT_READY", "groups[${groupIndex[group.id]}]", "链式分组「${group.name}」无法展开为出站链", "修正链跳后重试")
                }
            } else {
                finalTag = tags.last()
            }
        } else if (selectedGroup != null) {
            val group = selectedGroup
            val tag = groupTags[group.id]
            if (tag.isNullOrBlank()) {
                err("EMPTY_GROUP", "groups[${groupIndex[group.id]}].members", "选中的分组「${group.name}」没有可用节点", "向分组添加可用节点")
            } else {
                finalTag = tag
                finalIsBalancer = group.type == GroupType.URL_TEST
            }
        } else if (selectedProfile != null) {
            val p = selectedProfile
            val tag = profileTags[p.id]
            if (tag == null) {
                // 字段/支持错误已定位；补 NO_ACTIVE_PROFILE 表明不能得到默认出站
                if (errors.none { it.code == "NO_ACTIVE_PROFILE" }) {
                    err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点「${p.name}」无法用于 Xray", "修正该节点或选择其他节点")
                }
            } else {
                finalTag = tag
            }
        }

        if (selectedProfile != null && selectedGroup != null && !isDirect) {
            warn("SELECTED_MEMBER_USES_GROUP", "selectedProfileId", "当前默认出站由所属分组决定，不保证固定走选中的成员节点", "如需固定节点，请移到普通文件夹或取消分组")
        }
        // ------------------------------------------------------------ 规则
        val routeRules = ArrayList<JsonObject>()
        fun ruleObj(
            add: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
            outboundTag: String?,
            balancerTag: String?,
        ): JsonObject = buildJsonObject {
            put("type", "field")
            add()
            if (balancerTag != null && balancerTag.isNotBlank()) {
                put("balancerTag", balancerTag)
            } else if (outboundTag != null && outboundTag.isNotBlank()) {
                put("outboundTag", outboundTag)
            }
        }
        // DNS 查询来源显式路由：Xray 的 DNS client 会把 nameserver.tag 写入 session.Inbound.Tag，
        // 因此这里用 inboundTag=dns-remote/dns-direct 把 DNS 上游查询显式送进代理/直连，防止 remote DNS 直连泄漏。
        val remoteDnsViaProxy = !isDirect && settings.dns.remote.detour == com.yuybox.core.model.DnsDetour.PROXY
        val remoteRouteOutbound = if (remoteDnsViaProxy) finalTag else "direct"
        routeRules += ruleObj({
            putJsonArray("inboundTag") { add(JsonPrimitive("dns-remote")) }
        }, outboundTag = if (remoteDnsViaProxy && finalIsBalancer) null else remoteRouteOutbound,
            balancerTag = if (remoteDnsViaProxy && finalIsBalancer) finalTag else null)
        routeRules += ruleObj({
            putJsonArray("inboundTag") { add(JsonPrimitive("dns-direct")) }
        }, outboundTag = "direct", balancerTag = null)
        routeRules += ruleObj({
            putJsonArray("inboundTag") { add(JsonPrimitive("dns-lan")) }
        }, outboundTag = if (lanServers.isEmpty()) "block" else "direct", balancerTag = null)
        // FakeIP 地址段兜底（FakeIP 开/关、直连/规则/全局都生效）：FakeIP 开启时若 sniffing 未能还原
        // 域名（记录缺失/跨内核残留），或 FakeIP 关闭/直连模式下客户端仍缓存旧假 IP，一律 blackhole，
        // 绝不把 198.18/fc00::/18/2001:2 假 IP 发给节点或直连。
        // 1.0.16 追加审计：FakeIP 兜底必须排在 DNS 劫持与私有 IP:53 直连旁路之前——假 IP 的 53 查询
        // 同样要先命中 blackhole，不能被后面的直连旁路/DNS 劫持吞掉。
        routeRules += ruleObj({
            putJsonArray("ip") {
                add(JsonPrimitive("198.18.0.0/15"))
                add(JsonPrimitive("fc00::/18"))
                if (settings.ipv6Mode != Ipv6Mode.DISABLED) add(JsonPrimitive("2001:2::/48"))
            }
        }, outboundTag = "block", balancerTag = null)
        if (settings.ipv6Mode == Ipv6Mode.DISABLED) {
            routeRules += ruleObj({
                putJsonArray("ip") { add(JsonPrimitive("::/0")) }
            }, outboundTag = "block", balancerTag = null)
        }
        if (settings.localMixedEnabled && !isDirect && finalTag.isNotBlank()) {
            routeRules += ruleObj({
                putJsonArray("inboundTag") { add(JsonPrimitive("mixed-in")) }
            }, outboundTag = if (finalIsBalancer) null else finalTag,
                balancerTag = if (finalIsBalancer) finalTag else null)
        }
        // hijack-dns 收窄范围：发往局域网路由器/私有 IP 的 53 查询不劫持，直接直连（在 port 53 劫持之前）。
        // 1.0.16 #8：私网段与 bypassLan 共用 [LanBypassRules]（RFC1918 + 链路本地）。
        // 1.0.16 追加审计：[LanBypassRules.ranges] 的 fc00::/7 覆盖 FakeIP fc00::/18，不能直接用在这条
        // 排在 FakeIP block 之前的直连旁路上；改用 [LanBypassRules.dnsBypassRanges]（挖掉 198.18.0.0/15、
        // fc00::/18、2001:2::/48），并让本规则位于 FakeIP block 之后，双保险确保假 IP 兜底先命中。
        val privateDnsBypassIps = LanBypassRules.dnsBypassRanges(settings.ipv6Mode != Ipv6Mode.DISABLED)
        routeRules += ruleObj({
            putJsonArray("ip") { privateDnsBypassIps.forEach { add(JsonPrimitive(it)) } }
            put("port", "53")
        }, outboundTag = "direct", balancerTag = null)
        // DNS 劫持：TUN/本地写入的 DNS 查询交给 Xray 内置 DNS（永不直连泄漏）
        routeRules += buildJsonObject {
            put("type", "field")
            put("port", "53")
            put("outboundTag", "dns")
        }
        // 局域网域名三内核常驻过滤（三种模式都生成）：.lan/.local/.home.arpa/.internal/localhost 直连。
        routeRules += ruleObj({
            putJsonArray("domain") {
                DnsServerRules.LAN_DOMAIN_SUFFIXES.forEach { add(JsonPrimitive("domain:$it")) }
            }
        }, outboundTag = if (lanServers.isEmpty()) "block" else "direct-lan", balancerTag = null)
        // FakeIP 下 GEOIP/IP-CIDR 规则（含 bypassCn geoip 半边）无法在 Xray 里插入 resolve 动作，
        // 生成期明确警告，不静默不命中。
        if (fakeIpActive) {
            val hasIpBasedRule = rules.any { it.enabled && (it.type == RuleType.IP_CIDR || it.type == RuleType.GEOIP) }
            if (hasIpBasedRule || (isRule && settings.bypassCn)) {
                warn(
                    "FAKEIP_IP_RULE_NO_RESOLVE", "settings.dns.fakeIp",
                    "FakeIP 开启时 GEOIP/IP-CIDR 规则（含绕过大陆 geoip 半边）依赖域名解析，Xray 无独立 resolve 动作，可能无法命中",
                    "优先改用域名/geosite 规则，或关闭 FakeIP 后使用 IP 规则",
                )
            }
            // DoT 853 可选 reject：FakeIP 模式下 53 劫持覆盖不到 DoT，规则模式下可选拒绝 853。
            if (isRule) {
                routeRules += ruleObj({ put("port", "853") }, outboundTag = "block", balancerTag = null)
            }
        }
        fun resolveRuleRef(ref: String, path: String): Pair<String, Boolean>? {
            val r = ref.trim()
            return when {
                r == OutboundRefs.DIRECT -> "direct" to false
                r == OutboundRefs.BLOCK -> "block" to false
                r == OutboundRefs.DNS -> {
                    // 口径统一：Xray 没有 hijack-dns 规则动作（矩阵 rule.outbound_dns = UNSUPPORTED）
                    err(EngineCapabilities.CODE_UNSUPPORTED_RULE, "$path.outbound", "Xray 不支持规则出站 dns（hijack-dns）", "把该规则改为直连/代理，或改用 DNS 模块配置")
                    null
                }
                r == OutboundRefs.PROXY -> {
                    if (finalTag.isBlank()) {
                        err("NO_ACTIVE_PROFILE", "$path.outbound", "规则默认出站 proxy 没有可用的选中节点", "先选择可用节点或切到直连")
                        null
                    } else finalTag to finalIsBalancer
                }
                OutboundRefs.isProfile(r) -> {
                    val id = OutboundRefs.profileId(r)
                    val tag = profileTags[id]
                    if (tag == null) {
                        err("ERROR_MISSING_OUTBOUND", "$path.outbound", "规则引用的节点不存在、已禁用或不可用于 Xray", "重新选择规则出站")
                        null
                    } else tag to false
                }
                OutboundRefs.isGroup(r) -> {
                    val id = OutboundRefs.groupId(r)
                    val group = groupById[id]
                    if (group == null) {
                        err("ERROR_MISSING_OUTBOUND", "$path.outbound", "规则引用的分组不存在", "重新选择规则出站")
                        null
                    } else if (group.type == GroupType.FOLDER) {
                        err("ERROR_GROUP_NOT_OUTBOUND", "$path.outbound", "分组「${group.name}」是普通文件夹，不能作为规则出站", "改为选择组/自动测速组或具体节点")
                        null
                    } else if (group.type == GroupType.SELECTOR &&
                        EngineCapabilities.ruleSelectorGroupRef(engine).status == CapabilityStatus.UNSUPPORTED
                    ) {
                        // 1.0.16 追加审计：校验器已在同一 rules[N].outbound 报同一根因（ERROR_UNSUPPORTED_GROUP），
                        // 不再追加第二条（错误去重：同一原因多条不重复）。
                        if (errors.none { it.code == EngineCapabilities.CODE_UNSUPPORTED_GROUP && it.path == "$path.outbound" }) {
                            err(
                                EngineCapabilities.CODE_UNSUPPORTED_GROUP, "$path.outbound",
                                "规则不能引用选择器分组「${group.name}」：${EngineCapabilities.ruleSelectorGroupRef(engine).detail}",
                                "把规则固定到具体节点，或切换内核",
                            )
                        }
                        null
                    } else {
                        val tag = groupTags[id]
                        if (tag == null) {
                            err("ERROR_MISSING_OUTBOUND", "$path.outbound", "规则引用的分组「${group.name}」没有可用 Xray 出站", "修正分组或选择其他出站")
                            null
                        } else tag to (group.type == GroupType.URL_TEST)
                    }
                }
                else -> {
                    err("ERROR_MISSING_OUTBOUND", "$path.outbound", "不支持的规则出站「$ref」", "重新选择规则出站")
                    null
                }
            }
        }
        // 全局/直连模式下用户路由规则不生效：生成器显式 warning，不静默忽略（UI 横幅另有明示）。
        if (!isRule) {
            val enabledRules = rules.count { it.enabled }
            if (enabledRules > 0) {
                warn(
                    "RULES_IGNORED_ROUTE_MODE",
                    "rules",
                    "当前为${if (isDirect) "直连" else "全局"}模式：$enabledRules 条已启用的自定义路由规则不会生效",
                    "切换到「规则」模式后这些规则才会参与匹配",
                )
            }
        }
        // 三核统一规则顺序（A 线）：DNS 劫持 / FakeIP 段 block（最前，见上）→ 用户规则（sortOrder）
        // → bypassLan → bypassCn → MATCH/final。bypassLan/bypassCn 仅在规则模式生效（全局/直连不生成）。
        if (isRule) {
            val enabledRules = rules.withIndex().filter { it.value.enabled }
                .sortedWith(compareBy({ it.value.sortOrder }, { it.index }))
            val hasTunInbound = settings.serviceMode == ServiceMode.VPN
            val hasMixedInbound = settings.localMixedEnabled
            fun domainMatch(value: String, prefix: String): String {
                val name = value.lowercase()
                if (!name.startsWith("*.")) return "$prefix:$name"
                val suffix = name.removePrefix("*.").replace(".", "\\.")
                return "regexp:^.+\\.$suffix$"
            }
            for ((index, rule) in enabledRules) {
                val path = "rules[$index]"
                val values = RuleValues.split(rule.type, rule.value)
                if (values.isEmpty()) {
                    err("ERROR_INVALID_RULE", "$path.value", "规则值为空", "填写域名、IP、端口等匹配值")
                    continue
                }
                if (rule.invert) {
                    err(EngineCapabilities.CODE_UNSUPPORTED_RULE, "$path.invert", "Xray 路由规则不支持 invert", "改写为等价规则或删除取反")
                    continue
                }
                val ref = resolveRuleRef(rule.outbound, path) ?: continue
                val outboundTag = ref.first
                val balancerTag = if (ref.second) outboundTag else null
                val condition: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = when (rule.type) {
                    RuleType.DOMAIN -> {
                        { putJsonArray("domain") { values.forEach { add(JsonPrimitive(domainMatch(it, "full"))) } } }
                    }
                    RuleType.DOMAIN_SUFFIX -> {
                        { putJsonArray("domain") { values.forEach { add(JsonPrimitive(domainMatch(it, "domain"))) } } }
                    }
                    RuleType.DOMAIN_KEYWORD -> {
                        { putJsonArray("domain") { values.forEach { add(JsonPrimitive(it)) } } }
                    }
                    RuleType.DOMAIN_REGEX -> {
                        { putJsonArray("domain") { values.forEach { add(JsonPrimitive("regexp:$it")) } } }
                    }
                    RuleType.IP_CIDR -> {
                        { putJsonArray("ip") { values.forEach { add(JsonPrimitive(it)) } } }
                    }
                    RuleType.PORT -> {
                        { put("port", values.joinToString(",") { it.replace(':', '-').filterNot(Char::isWhitespace) }) }
                    }
                    RuleType.PROTOCOL -> {
                        if ((!settings.sniffEnabled && !fakeIpActive) || (!hasTunInbound && !hasMixedInbound)) {
                            warn("XRAY_RULE_NEVER_MATCH", "$path.value", "没有启用嗅探的 Xray 入站，PROTOCOL 规则无法命中")
                        }
                        ({ putJsonArray("protocol") { values.forEach { add(JsonPrimitive(it.lowercase())) } } })
                    }
                    RuleType.INBOUND -> {
                        val bad = values.filter { it !in XRAY_INBOUND_TAGS }
                        if (bad.isNotEmpty()) {
                            err(
                                "ERROR_INVALID_RULE", "$path.value",
                                "Xray 入站规则值不受支持：${bad.joinToString()}",
                                "可用值：${XRAY_INBOUND_TAGS.joinToString()}",
                            )
                            null
                        } else {
                            val absent = values.filter { tag ->
                                when (tag) {
                                    "tun-in" -> !hasTunInbound
                                    "mixed-in" -> !hasMixedInbound
                                    "dns" -> true // DNS 出站不是入站。
                                    else -> false
                                }
                            }
                            if (absent.isNotEmpty()) {
                                warn("XRAY_RULE_NEVER_MATCH", "$path.value", "未生成 Xray 入站 ${absent.joinToString()}，这些 INBOUND 值无法命中")
                            }
                            ({ putJsonArray("inboundTag") { values.forEach { add(JsonPrimitive(it)) } } })
                        }
                    }
                    RuleType.GEOSITE -> {
                        { putJsonArray("domain") { values.forEach { add(JsonPrimitive("geosite:$it")) } } }
                    }
                    RuleType.GEOIP -> {
                        { putJsonArray("ip") { values.forEach { add(JsonPrimitive("geoip:$it")) } } }
                    }
                    RuleType.PACKAGE, RuleType.UID -> {
                        // TUN 在嗅探前按原始五元组取得 UID。仅允许 tun-in 内部身份，
                        // mixed-in 的用户名不能伪造。与其他规则共用原生首命中顺序和出口。
                        val uids = values.map { value ->
                            if (rule.type == RuleType.PACKAGE) request.packageUidMap[value] else value.toIntOrNull()
                        }
                        if (uids.any { it == null || it <= 0 }) {
                            if (errors.none { it.path == "$path.value" }) {
                                err("INVALID_RULE", "$path.value", "按应用规则无法确定有效的 Android UID")
                            }
                            null
                        } else {
                            {
                                put("ruleTag", "yuy-app-${rule.type.name}-$index")
                                putJsonArray("inboundTag") { add(JsonPrimitive("tun-in")) }
                                putJsonArray("user") { uids.distinct().forEach { add(JsonPrimitive("yuy-uid-$it")) } }
                            }
                        }
                    }
                }
                if (condition == null) continue
                routeRules += ruleObj(condition, outboundTag = if (balancerTag != null) null else outboundTag, balancerTag = balancerTag)
            }
        }
        if (isRule && settings.bypassLan) {
            val cidrs = LanBypassRules.ranges(settings.ipv6Mode != Ipv6Mode.DISABLED)
            routeRules += ruleObj({
                putJsonArray("ip") { cidrs.forEach { add(JsonPrimitive(it)) } }
            }, outboundTag = "direct", balancerTag = null)
        }
        if (isRule && settings.bypassCn) {
            routeRules += ruleObj({
                putJsonArray("domain") { add(JsonPrimitive("geosite:cn")) }
            }, outboundTag = "direct", balancerTag = null)
            routeRules += ruleObj({
                putJsonArray("ip") { add(JsonPrimitive("geoip:cn")) }
            }, outboundTag = "direct", balancerTag = null)
        }
        if (finalTag.isNotBlank()) {
            routeRules += ruleObj({ put("network", "tcp,udp") }, outboundTag = if (finalIsBalancer) null else finalTag, balancerTag = if (finalIsBalancer) finalTag else null)
        }

        // ------------------------------------------------------------ DNS
        val dnsServers = ArrayList<JsonObject>()
        val remoteDomainRules = ArrayList<String>()
        val directDomainRules = ArrayList<String>()
        val nodeBootstrapDomains = profiles.filter { it.id in referencedOutboundIds && it.id in validProfileIds }
            .map { it.server.trim().lowercase() }.filter { !DnsServerRules.isIpLiteral(it) && !DnsServerRules.isLanDomain(it) }.toSet()
        directDomainRules += nodeBootstrapDomains.map { "full:$it" }
        run {
            val dns = settings.dns
            // LAN 服务器排在所有用户/公网服务器前，失败时 finalQuery 禁止转发给其它上游。
            // 无私网 DNS 时 loopback 仅用于建立可被 dns-lan tag 明确 blackhole 的查询，绝不实际发包。
            dnsServers += buildJsonObject {
                put("address", lanServers.firstOrNull() ?: "127.0.0.1")
                put("tag", "dns-lan")
                putJsonArray("domains") { DnsServerRules.LAN_DOMAIN_SUFFIXES.forEach { add(JsonPrimitive("domain:$it")) } }
                put("finalQuery", true)
                put("skipFallback", true)
                put("timeoutMs", 250)
            }
            // Xray 无法把「解析代理服务器域名」单独指定走远程 DNS：所有出站域名解析共用 dns 模块。
            // 明确报错而不是静默按直连/远程混合行为生成。
            if (!isDirect && dns.resolveProxyDomainsVia == DnsTarget.REMOTE) {
                err(
                    "UNSUPPORTED_DNS", "settings.dns.resolveProxyDomainsVia",
                    "Xray-core v26.9.30 的 DNS 模块不区分「解析代理服务器域名」所用服务器（所有出站域名共用同一 DNS 模块），无法实现 resolveProxyDomainsVia=REMOTE",
                    "把 resolveProxyDomainsVia 改回直连 DNS，或切换 sing-box/Mihomo 内核",
                )
                if (dns.remote.host.isNotBlank() && !DnsServerRules.isIpLiteral(dns.remote.host)) {
                    err("DNS_BOOTSTRAP_INVALID", "settings.dns.remote.host", "REMOTE 解析模式下 Xray remote DNS host 必须为 IP 字面量，避免 DNS 解析环", "将 remote DNS host 改为 IP，或将代理域名解析改为 DIRECT")
                }
                for ((index, profile) in profiles.withIndex()) {
                    if (profile.enabled && profile.server.isNotBlank() && !DnsServerRules.isIpLiteral(profile.server)) {
                        err("DNS_BOOTSTRAP_INVALID", "profiles[$index].server", "REMOTE 解析模式下域名节点需要先解析才能连接，可能形成 DNS bootstrap 环", "将节点 server 改为 IP，或将代理域名解析改为 DIRECT")
                    }
                }
            }
            if (dns.remote.detour == DnsDetour.PROXY) {
                warn("DNS_REMOTE_DETOUR_UNSUPPORTED", "settings.dns.remote.detour", "Xray DNS 服务器配置不支持按 DNS detour 经代理发送，remote DNS 查询可能直连", "改用支持 DNS detour 的内核或选择 DIRECT")
            }
            if (dns.direct.detour == DnsDetour.PROXY) {
                warn("DNS_DIRECT_DETOUR_UNSUPPORTED", "settings.dns.direct.detour", "Xray 的直连 DNS 固定直连，PROXY detour 不生效", "将直连 DNS detour 改为 DIRECT，或切换支持该配置的内核")
            }
            if (dns.fakeIp) {
                warn("DNS_HTTPS_SVCB_SUPPRESSED", "settings.dns.fakeIp", "FakeIP 模式下 HTTPS/SVCB 查询类型可能被抑制或无法按配置兑现；Xray fakeDns 不保证该行为")
                if (settings.routeMode == RouteMode.RULE) warn("DNS_DOT_853_UNMITIGATED", "settings.dns.fakeIp", "DNS 劫持只覆盖 53 端口；DoT 853 可能绕过 DNS 规则", "在路由规则中显式拒绝 853，或在客户端关闭 DoT")
            }
            fun serverAddress(server: DnsServerConfig): String? = when (server.protocol) {
                DnsProtocol.UDP -> DnsServerRules.bracketIfIpv6(DnsServerRules.normalizeHost(server.host))
                DnsProtocol.TCP -> "tcp://${bracketHost(server.host)}:${DnsServerRules.resolvePort(server)}"
                DnsProtocol.HTTPS -> {
                    val path = DnsServerRules.normalizePath(server.path) ?: "/dns-query"
                    "https://${bracketHost(server.host)}:${DnsServerRules.resolvePort(server)}$path"
                }
                DnsProtocol.QUIC -> "quic+local://${bracketHost(server.host)}:${DnsServerRules.resolvePort(server)}"
                DnsProtocol.TLS -> null
            }
            fun addDnsServer(
                server: DnsServerConfig,
                tag: String,
                domains: List<String>?,
                finalQuery: Boolean,
                skipFallback: Boolean = false,
            ): Boolean {
                if (server.host.isBlank()) return false
                if (!DnsServerRules.isIpLiteral(server.host)) {
                    err("DNS_BOOTSTRAP_INVALID", "settings.dns.$tag.host", "Xray DNS 上游必须使用 IP 地址：当前宿主未提供独立的 DNS endpoint bootstrap，不能回落系统解析", "将 DNS host 改为 IP 地址，或切换支持独立 bootstrap 的内核")
                    return false
                }
                if (!DnsServerRules.isValidHost(server.host)) {
                    err("INVALID_FIELD", "settings.dns.$tag.host", "DNS 服务器地址包含非法字符或格式错误", "只填写 IP 或域名，不要包含空白、/、?、# 等字符")
                    return false
                }
                if (!DnsServerRules.isValidPort(server.port)) {
                    err("INVALID_PORT", "settings.dns.$tag.port", "DNS 端口必须在 0 到 65535 之间", "0 表示使用协议默认端口")
                    return false
                }
                if (server.protocol == DnsProtocol.HTTPS && DnsServerRules.normalizePath(server.path) == null) {
                    err("INVALID_FIELD", "settings.dns.$tag.path", "DoH path 不能包含空白、控制字符或查询串", "示例：/dns-query")
                    return false
                }
                val address = serverAddress(server)
                if (address == null) {
                    err("UNSUPPORTED_DNS", "settings.dns.$tag", "Xray v26.9.30 不支持 DoT（DNS over TLS）", "改用 UDP/TCP/HTTPS/QUIC DNS")
                    return false
                }
                if (server.protocol == DnsProtocol.QUIC && server.detour.name == "PROXY") {
                    err("UNSUPPORTED_DNS", "settings.dns.$tag", "Xray 的 DoQ 仅支持本地直连（quic+local），不能经代理发出", "改用 HTTPS/TCP 或直连 DNS")
                    return false
                }
                dnsServers += buildJsonObject {
                    put("address", address)
                    val port = DnsServerRules.resolvePort(server)
                    if (server.protocol == DnsProtocol.UDP && port != 53) put("port", port)
                    if (domains != null && domains.isNotEmpty()) putJsonArray("domains") { domains.forEach { add(JsonPrimitive(it)) } }
                    if (finalQuery) put("finalQuery", true)
                    if (skipFallback) put("skipFallback", true)
                    put("tag", tag)
                }
                return true
            }
            val dnsRules = settings.dns.rules.withIndex().filter { it.value.enabled }
                .sortedWith(compareBy({ it.value.sortOrder }, { it.index }))
            for ((index, rule) in dnsRules) {
                val path = "settings.dns.rules[$index]"
                val values = splitValues(rule.value)
                if (values.isEmpty()) {
                    err("INVALID_RULE", "$path.value", "DNS 规则值为空", "填写域名或规则集名称")
                    continue
                }
                val mapped = when (rule.type) {
                    DnsRuleType.DOMAIN -> values.mapNotNull { raw ->
                        val v = normalizeXrayDnsName(raw)
                        if (v == null) {
                            err("INVALID_RULE", "$path.value", "DNS 域名规则值非法（不能包含空白、冒号或斜杠）", "示例：only.example.com")
                            null
                        } else {
                            "full:$v"
                        }
                    }
                    DnsRuleType.DOMAIN_SUFFIX -> values.mapNotNull { raw ->
                        val v = normalizeXrayDnsSuffix(raw)
                        if (v == null) {
                            err("INVALID_RULE", "$path.value", "DNS 域名后缀规则值非法（不能包含空白、冒号或斜杠）", "示例：example.cn")
                            null
                        } else {
                            "domain:$v"
                        }
                    }
                    DnsRuleType.DOMAIN_KEYWORD -> values.mapNotNull { raw ->
                        val v = raw.trim()
                        if (!DnsServerRules.isSafeDnsKeyword(v)) {
                            err("INVALID_RULE", "$path.value", "DNS 关键字不能以 geosite:/regexp:/domain: 等规则前缀开头", "只填写普通关键字，如 ads")
                            null
                        } else {
                            "keyword:$v"
                        }
                    }
                    DnsRuleType.GEOSITE -> {
                        if (values.any { RuleSets.definition(RuleSetKind.GEOSITE, it) == null }) {
                            err("INVALID_RULE", "$path.value", "规则集名称非法", "检查 DNS 规则")
                            emptyList()
                        } else {
                            values.map { "geosite:" + it.trim().lowercase().removePrefix("geosite:") }
                        }
                    }
                }
                val isolated = mapped.filterNot { value ->
                    val isLan = (value.startsWith("full:") || value.startsWith("domain:")) && DnsServerRules.isLanDomain(value.substringAfter(':'))
                    if (isLan) warn("DNS_LAN_POLICY_FORCED_DIRECT", path, "局域网名称只使用底层网络私网 DNS，忽略冲突的用户 DNS 目标")
                    val isBootstrap = value.startsWith("full:") && value.substringAfter(':') in nodeBootstrapDomains
                    if (isBootstrap && rule.target != DnsTarget.DIRECT) warn("DNS_PROXY_BOOTSTRAP_FORCED_DIRECT", path, "节点服务器域名固定使用指定的直连 DNS，覆盖冲突的用户 DNS 目标")
                    isLan || isBootstrap
                }
                when (rule.target) {
                    DnsTarget.REMOTE -> remoteDomainRules += isolated
                    DnsTarget.DIRECT -> directDomainRules += isolated
                    DnsTarget.REJECT -> err("UNSUPPORTED_DNS_RULE", path, "Xray DNS 不支持 REJECT 目标", "改用其他目标或内核")
                }
            }
            if (isRule && settings.bypassCn) {
                if (settings.dns.direct.host.isBlank()) {
                    err("UNSUPPORTED_DNS", "settings.bypassCn", "绕过大陆需要可用的直连 DNS（dns.direct）来解析国内域名", "配置直连 DNS 或关闭绕过大陆")
                } else {
                    directDomainRules += "geosite:cn"
                }
            }
            // FakeIP 全覆盖模型：fakedns 无 domains 排第一位，覆盖所有未被用户 DNS 规则 / bypassCn 显式
            // domains 命中的 A/AAAA 查询；dns-remote/dns-direct 通过 domains 精确匹配优先（用户规则与国内域名豁免）。
            // 注意：Xray DNS 按 server 的 domains 规则匹配，无 domains 的 fakedns 是 FakeIP 开启时的兜底服务器。
            if (fakeIpActive) {
                dnsServers += buildJsonObject { put("address", "fakedns"); put("tag", "dns-fakeip") }
            }
            val finalTarget = settings.dns.finalTarget
            val remoteFinal = finalTarget == DnsTarget.REMOTE
            val directFinal = finalTarget == DnsTarget.DIRECT
            if (finalTarget == DnsTarget.REJECT) {
                err("UNSUPPORTED_DNS", "settings.dns.finalTarget", "Xray DNS 不支持 REJECT final", "改用远程或直连 DNS")
            }
            if (!isDirect) {
                if (settings.dns.remote.host.isBlank()) {
                    err(
                        "MISSING_DNS_SERVER", "settings.dns.remote.host",
                        "远程 DNS 服务器为空；DNS 规则/final 引用远程 DNS 时会静默失效或泄漏",
                        "配置远程 DNS 服务器，或把 DNS final/规则改为直连",
                    )
                }
                if (settings.dns.direct.host.isBlank()) {
                    err(
                        "MISSING_DNS_SERVER", "settings.dns.direct.host",
                        "直连 DNS 服务器为空；绕过大陆与直连 DNS 规则（含 53 劫持后的解析）需要它",
                        "配置直连 DNS 服务器（如 223.5.5.5）",
                    )
                }
                if (finalTarget == DnsTarget.DIRECT) {
                    // final=DIRECT 必须真生效：dns-direct 排在前面并标 finalQuery；
                    // dns-remote 加 skipFallback，避免作为 fallback 抢走未匹配查询。
                    addDnsServer(settings.dns.direct, "dns-direct", directDomainRules.takeIf { it.isNotEmpty() }, true)
                    addDnsServer(settings.dns.remote, "dns-remote", remoteDomainRules.takeIf { it.isNotEmpty() }, false, skipFallback = true)
                } else {
                    // final=REMOTE 时直连 DNS 仅服务显式 direct domains，不得作为未命中查询的 fallback。
                    addDnsServer(settings.dns.remote, "dns-remote", remoteDomainRules.takeIf { it.isNotEmpty() }, remoteFinal)
                    addDnsServer(settings.dns.direct, "dns-direct", directDomainRules.takeIf { it.isNotEmpty() }, directFinal, skipFallback = remoteFinal)
                }
            } else {
                if (settings.dns.direct.host.isBlank()) {
                    err("MISSING_DNS_SERVER", "settings.dns.direct.host", "直连 DNS 服务器为空，直连模式无法解析域名", "配置直连 DNS 服务器（如 223.5.5.5）")
                }
                addDnsServer(settings.dns.direct, "dns-direct", directDomainRules.takeIf { it.isNotEmpty() }, true)
            }
            if (dnsServers.isEmpty() && !fakeIpActive) {
                err("DNS_EMPTY", "settings.dns", "远程与直连 DNS 都为空且 FakeIP 关闭，不能生成空 DNS servers", "至少配置一个可用 DNS 服务器，或开启 FakeIP")
            }
        }
        val queryStrategy = when {
            settings.ipv6Mode == Ipv6Mode.DISABLED || settings.dns.strategy == IpStrategy.IPV4_ONLY -> "UseIPv4"
            settings.dns.strategy == IpStrategy.IPV6_ONLY -> "UseIPv6"
            settings.dns.strategy == IpStrategy.PREFER_IPV6 -> "UseIPv6v4"
            settings.dns.strategy == IpStrategy.PREFER_IPV4 -> "UseIPv4v6"
            else -> "UseIP"
        }
        val dnsObj = buildJsonObject {
            putJsonArray("servers") { dnsServers.forEach { add(it) } }
            put("queryStrategy", queryStrategy)
            // 匹配上游失败就是失败，不尝试其它服务器；remote 失败不能落到 direct 明文。
            put("disableFallback", true)
            put("disableFallbackIfMatch", true)
            if (!settings.dns.cache) put("disableCache", true)
        }
        // Xray v26.9.30 的 top-level fakeDns 格式是 FakeDNSConfig：对象 {"ipPool","poolSize"} 或
        // 该对象的数组（不是 {"pools":[...]}；写错会被解析成空池，报 invalid fakeDNS setting）。
        // ipPool/poolSize 约束：poolSize 必须 >0 且 log2(poolSize) < 前缀可用位数（198.18.0.0/15 最大 131071）。
        val fakeDnsArr: JsonArray? = if (fakeIpActive) buildJsonArray {
            val ipv4Enabled = queryStrategy != "UseIPv6"
            val ipv6Enabled = queryStrategy != "UseIPv4"
            if (ipv4Enabled) {
                add(buildJsonObject {
                    put("ipPool", "198.18.0.0/15")
                    put("poolSize", 65535)
                })
            }
            if (ipv6Enabled) {
                add(buildJsonObject {
                    put("ipPool", "2001:2::/48")
                    put("poolSize", 32768)
                })
            }
        } else null
        if (fakeIpActive) {
            warn(
                "FAKEIP_NO_PERSISTENCE", "fakeDns",
                "Xray-core v26.9.30 的 fakeDns 没有持久化映射字段：重启/重载后旧假 IP 由路由 FakeIP 段 block 兜底快速拒绝",
                "需要跨重启保留 FakeIP 映射时使用 sing-box/Mihomo",
            )
        }

        // ------------------------------------------------------------ 入站
        val inbounds = ArrayList<JsonObject>()
        // 普通嗅探评估（1.0.12/13 既有选择，不回归）：保持 routeOnly=false / metadataOnly=false，
        // 避免只改路由不改目标破坏既有直连/规则语义；LAN 排除由局域网域名常驻直连 + 私有 IP 规则承担。
        val sniffingEnabled = settings.sniffEnabled || fakeIpActive
        if (fakeIpActive && !settings.sniffEnabled) {
            warn("FAKEIP_FORCES_SNIFF", "settings.sniffEnabled", "Xray FakeIP 必须启用 sniffing(destOverride=fakedns) 才能还原域名，已在该配置中自动启用嗅探")
        }
        val destOverride = buildJsonArray {
            // fakedns 必须排第一：FakeDNS 元数据命中优先于内容嗅探，记录缺失时才回退 http/tls/quic 内容嗅探。
            if (fakeIpActive) add(JsonPrimitive("fakedns"))
            add(JsonPrimitive("http")); add(JsonPrimitive("tls")); add(JsonPrimitive("quic"))
        }
        if (settings.serviceMode == ServiceMode.VPN) {
            inbounds += buildJsonObject {
                put("tag", "tun-in")
                put("protocol", "tun")
                putJsonObject("settings") {
                    put("name", "tun-in")
                    put("mtu", settings.tunMtu)
                }
                if (sniffingEnabled) putJsonObject("sniffing") {
                    put("enabled", true)
                    put("destOverride", destOverride)
                    // metadataOnly=false：Xray 仍会读取 payload 嗅探 TLS/HTTP 后执行 override；
                    // fakedns 元数据嗅探先命中，FakeDNS 记录缺失时也能靠内容嗅探还原域名。
                    put("metadataOnly", false)
                    put("routeOnly", false)
                }
            }
        }
        if (settings.localMixedEnabled) {
            if (settings.lanShareEnabled && (settings.lanUsername.isBlank() || settings.lanPassword.isBlank())) {
                err("LAN_NO_AUTH", "settings.lanShareEnabled", "局域网共享需要设置用户名和密码", "填写局域网用户名/密码，或关闭局域网共享")
            }
            inbounds += buildJsonObject {
                put("tag", "mixed-in")
                put("protocol", "mixed")
                put("listen", if (settings.lanShareEnabled) "0.0.0.0" else "127.0.0.1")
                put("port", settings.localSocksPort)
                putJsonObject("settings") {
                    if (settings.lanShareEnabled) {
                        put("auth", "password")
                        putJsonArray("accounts") {
                            add(buildJsonObject {
                                put("user", settings.lanUsername)
                                put("pass", settings.lanPassword)
                            })
                        }
                    } else {
                        put("auth", "noauth")
                    }
                    put("udp", true)
                }
                if (sniffingEnabled) putJsonObject("sniffing") {
                    put("enabled", true)
                    put("destOverride", destOverride)
                    // metadataOnly=false：Xray 仍会读取 payload 嗅探 TLS/HTTP 后执行 override；
                    // fakedns 元数据嗅探先命中，FakeDNS 记录缺失时也能靠内容嗅探还原域名。
                    put("metadataOnly", false)
                    put("routeOnly", false)
                }
            }
        }

        // ------------------------------------------------------------ 组装
        val routing = buildJsonObject {
            // FakeIP 开启时用 AsIs：目标域名已由 FakeDNS 还原，IPIfNonMatch 会再次解析并可能得到 FakeIP，
            // 让 IP 规则误命中；直连模式同样 AsIs，其余用 IPIfNonMatch（域名规则先匹配，未命中再解析 IP）。
            put("domainStrategy", if (isDirect || fakeIpActive) "AsIs" else "IPIfNonMatch")
            putJsonArray("rules") { routeRules.forEach { add(it) } }
            if (balancers.isNotEmpty()) putJsonArray("balancers") { balancers.forEach { add(it) } }
        }
        val logLevel = when (settings.logLevel.wire) {
            "debug" -> "debug"
            "info" -> "info"
            "warn", "warning" -> "warning"
            "error" -> "error"
            "silent" -> "none"
            "trace" -> "debug"
            else -> "info"
        }
        val logDir = request.workingDir.trim().trimEnd('/')
        val root = buildJsonObject {
            putJsonObject("log") {
                put("loglevel", logLevel)
                // workingDir 为空时不写文件日志（避免生成 "/xray-access.log" 这类根目录路径）
                if (logDir.isNotEmpty()) {
                    put("access", "$logDir/xray-access.log")
                    put("error", "$logDir/xray-error.log")
                }
            }
            put("dns", dnsObj)
            if (fakeDnsArr != null) put("fakeDns", fakeDnsArr)
            putJsonArray("inbounds") { inbounds.forEach { add(it) } }
            putJsonArray("outbounds") { outbounds.forEach { add(it) } }
            put("routing", routing)
            putJsonObject("policy") {
                putJsonObject("system") {
                    put("statsInboundUplink", true)
                    put("statsInboundDownlink", true)
                    put("statsOutboundUplink", true)
                    put("statsOutboundDownlink", true)
                }
            }
            put("stats", buildJsonObject { })
            if (observatory != null) put("observatory", observatory)
        }

        if (errors.isNotEmpty()) {
            return EngineConfigResult.Failure(engine, dedupeErrors(errors))
        }
        if (finalTag.isBlank()) {
            return EngineConfigResult.Failure(
                engine,
                listOf(ConfigMessage("NO_ACTIVE_PROFILE", "selectedProfileId", "没有可用的选中节点，无法确定默认出站", "先选择可用节点或切换到直连")),
            )
        }
        return EngineConfigResult.Success(
            engine = engine,
            format = format,
            content = PrettyJson.encodeToString(JsonElement.serializer(), root),
            warnings = warnings.distinct(),
            profileTags = profileTags,
            groupTags = groupTags,
            finalTag = finalTag,
            ruleSetFiles = emptyList(),
            chainHopTags = chainHopTags,
            chainHopProfiles = chainHops.mapValues { (_, hops) -> hops.map { it.id } },
        )
    }
    /** Xray v26.9.30 的 VLESS Encryption 客户端格式校验（与 infra/conf/vless.go 一致）。 */
    private fun isValidVlessEncryption(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size < 4 || parts[0] != "mlkem768x25519plus") return false
        if (parts[1] !in setOf("native", "xorpub", "random")) return false
        if (parts[2] !in setOf("1rtt", "0rtt")) return false
        for (part in parts.drop(3)) {
            if (part.length < 20) continue
            val decoded = runCatching { java.util.Base64.getUrlDecoder().decode(part) }.getOrNull() ?: return false
            if (decoded.size != 32 && decoded.size != 1184) return false
        }
        return true
    }

    /**
     * 1.0.16 追加审计：错误去重（同一原因多条不重复）。
     *
     * 校验器与生成器对同一根因各自报错时（同 code + 同 path，消息相同或互为包含），只保留首条；
     * 典型如 Xray 规则引用 SELECTOR 组：校验器与生成器都定位 rules[N].outbound。
     */
    private fun dedupeErrors(errors: List<ConfigMessage>): List<ConfigMessage> {
        val out = ArrayList<ConfigMessage>()
        for (error in errors) {
            val duplicate = out.any { kept ->
                kept.code == error.code && kept.path == error.path &&
                    (kept.message == error.message ||
                        kept.message.contains(error.message) ||
                        error.message.contains(kept.message))
            }
            if (!duplicate) out += error
        }
        return out
    }

}
