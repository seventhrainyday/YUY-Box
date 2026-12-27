package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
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
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.ServiceMode
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
    private val PRIVATE_IPV4 = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24",
        "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/3",
    )
    private val PRIVATE_IPV6 = listOf("::/127", "fc00::/7", "fe80::/10", "ff00::/8")
    private val VMESS_CIPHERS = setOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305", "aes-128-cfb")

    private fun safe(id: String): String = id.filter { it.isLetterOrDigit() || it == '_' }
    private fun pTag(id: String): String = "p_" + safe(id)
    private fun gTag(id: String): String = "g_" + safe(id)
    private fun splitValues(raw: String): List<String> =
        raw.split(',', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }

    private fun isIpLiteral(raw: String): Boolean =
        raw.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$""")) || raw.contains(':')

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
        // 直连模式不启用 FakeIP（sing-box 同语义）；Xray FakeIP 依赖 sniffing 还原域名，开启 FakeIP 时强制嗅探。
        val fakeIpActive = settings.dns.fakeIp && !isDirect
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
                        g.type == GroupType.URL_TEST || g.type == GroupType.SELECTOR -> selectedGroup = g
                        else -> err("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的分组「${g.name}」不能作为出站", "选择具体节点或链式组")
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
                        addGroupMembersToHardRefs(it)
                    }
                }
            }
        }
        selectedGroup?.let { addGroupMembersToHardRefs(it) }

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
            if (profile.id in hardProfileIds) err(code, path, message, hint)
            else {
                invalidIds += profile.id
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
                }
                else -> Unit
            }
            val type3 = type in setOf(Protocols.VLESS, Protocols.VMESS, Protocols.TROJAN)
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
        }.map { it.value.id }.toSet()

        fun profileTagOrNull(id: String): String? = if (id in validProfileIds) pTag(id) else null

        // 组（SELECTOR / URL_TEST）→ 当前选中成员 / balancer
        fun groupMembers(group: ProxyGroup): List<ProxyProfile> =
            profiles.withIndex().filter { (index, p) ->
                p.enabled && p.groupId == group.id && usable(p, index) && p.id !in invalidIds
            }.map { it.value }
                .sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))

        val referencedGroupIds = HashSet<String>()
        if (isRule) {
            rules.filter { it.enabled }.forEach { rule ->
                if (OutboundRefs.isGroup(rule.outbound)) referencedGroupIds += OutboundRefs.groupId(rule.outbound)
            }
        }
        selectedGroup?.let { referencedGroupIds += it.id }
        for (group in groups) {
            if (group.type == GroupType.FOLDER || group.type == GroupType.CHAIN) continue
            val members = groupMembers(group)
            val tags = members.mapNotNull { profileTagOrNull(it.id) }.distinct()
            val referenced = group.id in referencedGroupIds
            if (tags.isEmpty()) {
                if (referenced) err("EMPTY_GROUP", "groups[${groupIndex[group.id]}].members", "分组「${group.name}」没有可用的 Xray 节点", "向分组添加可用节点或修改规则/选中项")
                else warn("EMPTY_GROUP_SKIPPED", "groups[${groupIndex[group.id]}]", "分组「${group.name}」没有可用节点，已跳过")
                continue
            }
            if (group.type == GroupType.URL_TEST) {
                val tag = gTag(group.id)
                groupTags[group.id] = tag
                val testUrl = group.testUrl.ifBlank { settings.testUrl }.ifBlank { "https://www.gstatic.com/generate_204" }
                val interval = group.testIntervalSeconds.coerceAtLeast(10)
                balancers += buildJsonObject {
                    put("tag", tag)
                    putJsonArray("selector") { tags.forEach { add(JsonPrimitive(it)) } }
                    putJsonObject("strategy") { put("type", "leastPing") }
                }
                observatoryTags += tags
                warnings += ConfigMessage(
                    "ENGINE_PARTIAL_FEATURE",
                    "groups[${groupIndex[group.id]}]",
                    "Xray 以 balancer+observatory 近似自动测速组（interval=${interval}s, url=$testUrl）；无常驻手动切换",
                )
            } else {
                // SELECTOR：Xray 无运行时可切换 selector，按当前选中成员生成固定出站。
                val chosen = selectedProfile?.takeIf { it.id in members.map { m -> m.id } } ?: members.first()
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

        // 节点 detour 检查（E 矩阵已做主要校验，这里保证引用只指向本引擎有效节点）
        fun detourTarget(profile: ProxyProfile): ProxyProfile? =
            profile.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }?.let { profileById[it] }

        outbounds += buildJsonObject { put("tag", "direct"); put("protocol", "freedom") }
        outbounds += buildJsonObject { put("tag", "block"); put("protocol", "blackhole") }
        outbounds += buildJsonObject { put("tag", "dns"); put("protocol", "dns"); put("settings", buildJsonObject { }) }

        fun buildProfileOutbound(profile: ProxyProfile, tag: String, dialerProxy: String?): JsonObject? {
            val type = profile.type.lowercase()
            val server = profile.server.trim().removePrefix("[").removeSuffix("]")
            val port = profile.port
            fun f(key: String): String = profile.field(key)
            fun fb(key: String): Boolean = profile.fieldBool(key)
            val network = normalizeNetwork(f(FieldKeys.NETWORK))
            val securityRaw = f(FieldKeys.SECURITY).lowercase()
            val reality = fb(FieldKeys.REALITY) || securityRaw == "reality" || f(FieldKeys.PUBLIC_KEY).isNotBlank()
            val tlsDefault = type == Protocols.TROJAN || type == Protocols.HYSTERIA2
            val tlsFlag = f(FieldKeys.TLS).trim().lowercase()
            val tlsEnabled = if (tlsFlag == "false") false else (tlsFlag == "true" || securityRaw == "tls" || tlsDefault) && !reality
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
                            if (f(FieldKeys.USERNAME).isNotBlank() || f(FieldKeys.PASSWORD).isNotBlank()) {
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
                            if (f(FieldKeys.USERNAME).isNotBlank() || f(FieldKeys.PASSWORD).isNotBlank()) {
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
                                put("endpoint", "$server:$port")
                                putJsonArray("allowedIPs") { add(JsonPrimitive("0.0.0.0/0")); add(JsonPrimitive("::/0")) }
                                f(FieldKeys.PRE_SHARED_KEY).takeIf { it.isNotBlank() }?.let { put("preSharedKey", it) }
                                f(FieldKeys.PERSISTENT_KEEPALIVE).toIntOrNull()?.takeIf { it > 0 }?.let { put("keepAlive", it) }
                            })
                        }
                        f(FieldKeys.MTU).toIntOrNull()?.takeIf { it > 0 }?.let { put("mtu", it) }
                        if (reserved.isNotEmpty()) put("reserved", Base64.getEncoder().encodeToString(reserved))
                    }
                }
                Protocols.HYSTERIA2 -> buildJsonObject {
                    put("version", 2)
                    put("address", server)
                    put("port", port)
                }
                else -> buildJsonObject { }
            }
            val finalStream = if (network != "tcp" || tlsLike || dialerProxy != null || type == Protocols.HYSTERIA2 || network == "tcp" && f(FieldKeys.HEADER_TYPE).equals("http", true)) {
                buildJsonObject {
                    if (network != "tcp") put("network", network)
                    if (reality) {
                        put("security", "reality")
                        putJsonObject("realitySettings") {
                            val sni = f(FieldKeys.SNI).ifBlank { f(FieldKeys.HOST) }.ifBlank { if (isIpLiteral(server)) "" else server }
                            if (sni.isNotBlank()) put("serverName", sni)
                            put("fingerprint", f(FieldKeys.FINGERPRINT).ifBlank { "chrome" }.lowercase())
                            put("publicKey", f(FieldKeys.PUBLIC_KEY))
                            put("shortId", f(FieldKeys.SHORT_ID))
                            f("spiderX").takeIf { it.isNotBlank() }?.let { put("spiderX", it) }
                            f("mldsa65Verify").takeIf { it.isNotBlank() }?.let { put("mldsa65Verify", it) }
                        }
                    } else if (tlsEnabled) {
                        put("security", "tls")
                        putJsonObject("tlsSettings") {
                            val sni = f(FieldKeys.SNI).ifBlank { if (isIpLiteral(server)) "" else server }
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
                        }
                        "xhttp" -> putJsonObject("xhttpSettings") {
                            f(FieldKeys.HOST).takeIf { it.isNotBlank() }?.let { put("host", it) }
                            f(FieldKeys.PATH).takeIf { it.isNotBlank() }?.let { put("path", it) }
                            f(FieldKeys.MODE).takeIf { it.isNotBlank() }?.let { put("mode", it) }
                        }
                        "httpupgrade" -> putJsonObject("httpupgradeSettings") {
                            f(FieldKeys.HOST).takeIf { it.isNotBlank() }?.let { put("host", it) }
                            f(FieldKeys.PATH).takeIf { it.isNotBlank() }?.let { put("path", it) }
                        }
                        "kcp" -> putJsonObject("kcpSettings") { }
                        "tcp" -> if (f(FieldKeys.HEADER_TYPE).equals("http", ignoreCase = true)) {
                            putJsonObject("tcpSettings") { putJsonObject("header") { put("type", "http") } }
                        }
                    }
                    if (dialerProxy != null) putJsonObject("sockopt") { put("dialerProxy", dialerProxy) }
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
                                    val sni = f(FieldKeys.SNI).ifBlank { if (isIpLiteral(server)) "" else server }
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

        val profileOutbounds = HashMap<String, JsonObject>()
        for ((index, profile) in profiles.withIndex()) {
            if (profile.id !in validProfileIds) continue
            val detour = detourTarget(profile)
            var dialer: String? = null
            if (detour != null) {
                if (detour.id !in validProfileIds) {
                    if (profile.id in hardProfileIds) {
                        err("MISSING_DETOUR", "profiles[$index].detourProfileId", "链式代理目标「${detour.name}」不可用", "修正或移除该节点的链式代理设置")
                    } else {
                        invalidIds += profile.id
                        warn("PROFILE_SKIPPED", "profiles[$index]", "节点「${profile.name}」的链式代理目标不可用，已跳过")
                    }
                    continue
                }
                dialer = pTag(detour.id)
            }
            val outbound = buildProfileOutbound(profile, pTag(profile.id), dialer)
            if (outbound != null) {
                profileOutbounds[profile.id] = outbound
                profileTags[profile.id] = pTag(profile.id)
            }
        }
        outbounds += profileOutbounds.values

        // 链式出站
        for ((chainId, hops) in chainHops) {
            val tags = ChainTags.hopTags(chainId, hops.size)
            for ((i, hop) in hops.withIndex()) {
                if (hop.id !in validProfileIds) {
                    err("CHAIN_HOP_INVALID", "groups[${groupIndex[chainId]}]", "链跳节点「${hop.name}」字段无效", "修正该节点字段或更换链跳")
                    continue
                }
                val dialer = if (i == 0) null else tags[i - 1]
                val outbound = buildProfileOutbound(hop, tags[i], dialer)
                if (outbound != null) outbounds += outbound
            }
            chainHopTags[chainId] = tags
            groupTags[chainId] = tags.last()
        }

        // URL_TEST balancer 的 observatory（只列有效节点 tag）
        val observatory = if (observatoryTags.isEmpty()) null else buildJsonObject {
            putJsonArray("subjectSelector") { observatoryTags.forEach { add(JsonPrimitive(it)) } }
            put("probeURL", settings.testUrl.ifBlank { "https://www.gstatic.com/generate_204" })
            put("probeInterval", "30s")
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

        // ------------------------------------------------------------ 规则
        val routeRules = ArrayList<JsonObject>()
        fun ruleObj(
            add: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
            outboundTag: String?,
            balancerTag: String?,
        ): JsonObject = buildJsonObject {
            put("type", "field")
            add()
            if (balancerTag != null) put("balancerTag", balancerTag) else if (outboundTag != null) put("outboundTag", outboundTag)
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
        // DNS 劫持：TUN/本地写入的 DNS 查询交给 Xray 内置 DNS（永不直连泄漏）
        routeRules += buildJsonObject {
            put("type", "field")
            put("port", "53")
            put("outboundTag", "dns")
        }
        if (!isDirect && settings.dns.fakeIp) {
            // FakeIP 必须在 sniffing 还原域名后匹配域名/真实 IP；若 fakeDNS 记录缺失（例如跨内核切换）
            // sniffing 无法还原，这里直接 blackhole，绝不把 198.18/2001:2 假 IP 发给代理节点或直连。
            // fc00::/18 同时兜住 sing-box FakeIP IPv6 池：跨内核切换后残留映射也不发给节点。
            routeRules += ruleObj({
                putJsonArray("ip") {
                    add(JsonPrimitive("198.18.0.0/15"))
                    add(JsonPrimitive("fc00::/18"))
                    if (settings.ipv6Mode != Ipv6Mode.DISABLED) add(JsonPrimitive("2001:2::/48"))
                }
            }, outboundTag = "block", balancerTag = null)
        }
        fun resolveRuleRef(ref: String, path: String): Pair<String, Boolean>? {
            val r = ref.trim()
            return when {
                r == OutboundRefs.DIRECT -> "direct" to false
                r == OutboundRefs.BLOCK -> "block" to false
                r == OutboundRefs.DNS -> "dns" to false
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
                        err("MISSING_OUTBOUND", "$path.outbound", "规则引用的节点不存在、已禁用或不可用于 Xray", "重新选择规则出站")
                        null
                    } else tag to false
                }
                OutboundRefs.isGroup(r) -> {
                    val id = OutboundRefs.groupId(r)
                    val group = groupById[id]
                    if (group == null) {
                        err("MISSING_OUTBOUND", "$path.outbound", "规则引用的分组不存在", "重新选择规则出站")
                        null
                    } else if (group.type == GroupType.FOLDER) {
                        err("GROUP_NOT_OUTBOUND", "$path.outbound", "分组「${group.name}」是普通文件夹，不能作为规则出站", "改为选择组/自动测速组或具体节点")
                        null
                    } else {
                        val tag = groupTags[id]
                        if (tag == null) {
                            err("MISSING_OUTBOUND", "$path.outbound", "规则引用的分组「${group.name}」没有可用 Xray 出站", "修正分组或选择其他出站")
                            null
                        } else tag to (group.type == GroupType.URL_TEST)
                    }
                }
                else -> {
                    err("MISSING_OUTBOUND", "$path.outbound", "不支持的规则出站「$ref」", "重新选择规则出站")
                    null
                }
            }
        }
        // 内置规则顺序：私有/局域网直连 → geosite:cn 直连 → geoip:cn 直连 → 用户规则 → MATCH 选中节点。
        if (!isDirect && settings.bypassLan) {
            val cidrs = PRIVATE_IPV4 + if (settings.ipv6Mode != Ipv6Mode.DISABLED) PRIVATE_IPV6 else emptyList()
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
        if (isRule) {
            val enabledRules = rules.withIndex().filter { it.value.enabled }
                .sortedWith(compareBy({ it.value.sortOrder }, { it.index }))
            for ((index, rule) in enabledRules) {
                val path = "rules[$index]"
                val values = splitValues(rule.value)
                if (values.isEmpty()) {
                    err("INVALID_RULE", "$path.value", "规则值为空", "填写域名、IP、端口等匹配值")
                    continue
                }
                if (rule.invert) {
                    err("UNSUPPORTED_RULE", "$path.invert", "Xray 路由规则不支持 invert", "改写为等价规则或删除取反")
                    continue
                }
                val ref = resolveRuleRef(rule.outbound, path) ?: continue
                val outboundTag = ref.first
                val balancerTag = if (ref.second) outboundTag else null
                val condition: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = when (rule.type) {
                    RuleType.DOMAIN -> {
                        { putJsonArray("domain") { values.forEach { add(JsonPrimitive("full:$it")) } } }
                    }
                    RuleType.DOMAIN_SUFFIX -> {
                        { putJsonArray("domain") { values.forEach { add(JsonPrimitive("domain:$it")) } } }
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
                        { put("port", values.joinToString(",")) }
                    }
                    RuleType.PROTOCOL -> {
                        { put("network", values.joinToString(",") { it.lowercase() }) }
                    }
                    RuleType.INBOUND -> {
                        { putJsonArray("inboundTag") { values.forEach { add(JsonPrimitive(it)) } } }
                    }
                    RuleType.GEOSITE -> {
                        { putJsonArray("domain") { values.forEach { add(JsonPrimitive("geosite:$it")) } } }
                    }
                    RuleType.GEOIP -> {
                        { putJsonArray("ip") { values.forEach { add(JsonPrimitive("geoip:$it")) } } }
                    }
                    RuleType.PACKAGE, RuleType.UID -> {
                        err("UNSUPPORTED_RULE", "$path.type", "Xray 不支持按应用包名/UID 路由", "分应用 VPN 请在设置中启用；或改用其他内核")
                        null
                    }
                }
                if (condition == null) continue
                routeRules += ruleObj(condition, outboundTag = if (balancerTag != null) null else outboundTag, balancerTag = balancerTag)
            }
        }
        if (finalTag.isNotBlank()) {
            routeRules += ruleObj({ put("network", "tcp,udp") }, outboundTag = if (finalIsBalancer) null else finalTag, balancerTag = if (finalIsBalancer) finalTag else null)
        }

        // ------------------------------------------------------------ DNS
        val dnsServers = ArrayList<JsonObject>()
        val remoteDomainRules = ArrayList<String>()
        val directDomainRules = ArrayList<String>()
        run {
            val dns = settings.dns
            fun serverAddress(server: DnsServerConfig): String? = when (server.protocol) {
                DnsProtocol.UDP -> server.host
                DnsProtocol.TCP -> "tcp://${server.host}:${server.port}"
                DnsProtocol.HTTPS -> {
                    val path = server.path.ifBlank { "/dns-query" }
                    "https://${server.host}:${server.port}${if (path.startsWith('/')) path else "/$path"}"
                }
                DnsProtocol.QUIC -> "quic+local://${server.host}:${server.port}"
                DnsProtocol.TLS -> null
            }
            fun addDnsServer(server: DnsServerConfig, tag: String, domains: List<String>?, finalQuery: Boolean): Boolean {
                if (server.host.isBlank()) return false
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
                    if (server.protocol == DnsProtocol.UDP && server.port != 53) put("port", server.port)
                    if (domains != null && domains.isNotEmpty()) putJsonArray("domains") { domains.forEach { add(JsonPrimitive(it)) } }
                    if (finalQuery) put("finalQuery", true)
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
                    DnsRuleType.DOMAIN -> values.map { "full:$it" }
                    DnsRuleType.DOMAIN_SUFFIX -> values.map { "domain:$it" }
                    DnsRuleType.DOMAIN_KEYWORD -> values
                    DnsRuleType.GEOSITE -> {
                        if (values.any { RuleSets.definition(RuleSetKind.GEOSITE, it) == null }) {
                            err("INVALID_RULE", "$path.value", "规则集名称非法", "检查 DNS 规则")
                            emptyList()
                        } else {
                            values.map { "geosite:$it" }
                        }
                    }
                }
                when (rule.target) {
                    DnsTarget.REMOTE -> remoteDomainRules += mapped
                    DnsTarget.DIRECT -> directDomainRules += mapped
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
            if (settings.dns.fakeIp && isDirect) {
                warn("FAKEIP_DISABLED_DIRECT", "settings.dns.fakeIp", "Xray 直连模式不使用 FakeIP，已改用真实 DNS（避免 FakeIP 直连失效）")
            }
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
                addDnsServer(settings.dns.remote, "dns-remote", remoteDomainRules.takeIf { it.isNotEmpty() }, remoteFinal)
                addDnsServer(settings.dns.direct, "dns-direct", directDomainRules.takeIf { it.isNotEmpty() }, directFinal)
            } else {
                addDnsServer(settings.dns.direct, "dns-direct", directDomainRules.takeIf { it.isNotEmpty() }, true)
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

        // ------------------------------------------------------------ 入站
        val inbounds = ArrayList<JsonObject>()
        val sniffingEnabled = !isDirect && (settings.sniffEnabled || fakeIpActive)
        if (fakeIpActive && !settings.sniffEnabled) {
            warn("FAKEIP_FORCES_SNIFF", "settings.sniffEnabled", "Xray FakeIP 必须启用 sniffing(destOverride=fakedns) 才能还原域名，已在该配置中自动启用嗅探")
        }
        val destOverride = buildJsonArray {
            add(JsonPrimitive("http")); add(JsonPrimitive("tls")); add(JsonPrimitive("quic"))
            if (fakeIpActive) add(JsonPrimitive("fakedns"))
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
            put("domainStrategy", if (isDirect) "AsIs" else "IPIfNonMatch")
            putJsonArray("rules") { routeRules.forEach { add(it) } }
            if (balancers.isNotEmpty()) putJsonArray("balancers") { balancers.forEach { add(it) } }
        }
        val logLevel = when (settings.logLevel.wire) {
            "warn" -> "warning"
            else -> settings.logLevel.wire
        }
        val root = buildJsonObject {
            putJsonObject("log") {
                put("loglevel", logLevel)
                put("access", "${request.workingDir.trimEnd('/')}/xray-access.log")
                put("error", "${request.workingDir.trimEnd('/')}/xray-error.log")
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
            return EngineConfigResult.Failure(engine, errors.distinct())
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

}
