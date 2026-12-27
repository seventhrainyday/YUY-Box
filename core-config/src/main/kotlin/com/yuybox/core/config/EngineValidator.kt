package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import java.net.InetAddress

/**
 * 三内核配置生成前校验器（E 线）。
 *
 * 只做“能力/引用/组合”层面的校验，不重复生成器已有的必填字段、端口、MTU 等校验。
 * error 与 warning 的区分见 [EngineCapabilities.isError]（error code 以 `ERROR_` 开头）。
 */
internal class EngineValidator(
    private val request: ConfigRequest,
    private val engine: KernelEngine,
) {
    private val profiles: List<ProxyProfile> = request.profiles
    private val groups: List<ProxyGroup> = request.groups
    private val rules: List<RouteRule> = request.rules
    private val settings: AppSettings = request.settings

    private val isDirect: Boolean = settings.routeMode == RouteMode.DIRECT
    private val isRuleMode: Boolean = settings.routeMode == RouteMode.RULE

    private val messages = LinkedHashMap<String, ConfigMessage>()
    private val profileIndexById = HashMap<String, Int>()
    private val groupIndexById = HashMap<String, Int>()
    private val profileIssueCache = HashMap<String, List<ConfigMessage>>()
    private val invalidProfileIds = HashSet<String>()
    private val chainProblems = LinkedHashMap<String, String>()
    private var chainCycleGroups: Set<String> = emptySet()

    // ------------------------------------------------------------------ 基础工具
    private fun add(message: ConfigMessage) {
        val key = message.code + "|" + message.path + "|" + message.message
        if (!messages.containsKey(key)) messages[key] = message
    }

    private fun addError(code: String, path: String, message: String, hint: String = "") {
        add(ConfigMessage(if (code.startsWith(EngineCapabilities.ERROR_CODE_PREFIX)) code else "ERROR_$code", path, message, hint))
    }

    private fun addWarning(code: String, path: String, message: String, hint: String = "") {
        add(ConfigMessage(code, path, message, hint))
    }

    private fun safeName(profile: ProxyProfile): String = safeName(profile.name.ifBlank { profile.id })

    private fun safeName(value: String): String = value.take(40).replace('\n', ' ')

    private fun splitValues(raw: String): List<String> =
        raw.split(',', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }

    private fun hintFor(key: String): String {
        val entry = EngineMatrix.entry(key) ?: return ""
        val detail = entry.forEngine(engine).detail
        return if (detail.isBlank()) "查看引擎功能矩阵（${engine.wire}）" else "矩阵项 ${entry.key}：$detail"
    }

    // ------------------------------------------------------------------ 入口
    fun run(): List<ConfigMessage> {
        indexEntities()

        val hardRefs = LinkedHashSet<String>()
        val referencedGroupIds = LinkedHashSet<String>()
        val hopGroupIds = LinkedHashSet<String>()
        val selectedGroupIds = LinkedHashSet<String>()

        // 链式分组的所有跳（含嵌套）始终参与生成，直接引用具体节点时视为硬引用。
        if (!isDirect) {
            for (group in groups) {
                if (group.type == GroupType.CHAIN) {
                    collectChainRefs(group.id, hardRefs, referencedGroupIds, hopGroupIds, HashSet())
                }
            }
        }

        selectedGroupIds.addAll(resolveSelection(hardRefs))

        if (isRuleMode) {
            for (rule in rules) {
                if (!rule.enabled) continue
                val ref = rule.outbound.trim()
                if (OutboundRefs.isProfile(ref)) {
                    addProfileRef(OutboundRefs.profileId(ref), hardRefs)
                } else if (OutboundRefs.isGroup(ref)) {
                    referencedGroupIds += OutboundRefs.groupId(ref)
                }
            }
        }

        // 逐节点
        for ((index, profile) in profiles.withIndex()) {
            if (!profile.enabled) continue
            val issues = profileIssues(profile, index)
            if (issues.isEmpty()) continue
            val canonical = profileIndexById[profile.id] == index
            val referenced = canonical && profile.id in hardRefs
            if (referenced) {
                issues.forEach { add(it) }
            } else {
                val errors = issues.filter { EngineCapabilities.isError(it) }
                if (errors.isNotEmpty()) {
                    addWarning(
                        EngineCapabilities.CODE_PROFILE_SKIPPED,
                        "profiles[$index]",
                        "节点「${safeName(profile)}」在 ${engine.wire} 下不可用，已跳过：${errors.first().message}",
                        "修正 ${errors.first().path}，或为该节点选择其他内核",
                    )
                } else {
                    issues.forEach { add(it) }
                }
            }
        }

        validateDetours(hardRefs)
        chainCycleGroups = findChainCycleGroups()

        validateGroups(referencedGroupIds, selectedGroupIds, hopGroupIds)
        validateRules()
        validateDns()

        return messages.values.toList()
    }

    private fun indexEntities() {
        for ((index, profile) in profiles.withIndex()) {
            val id = profile.id
            if (id.isNotBlank() && !profileIndexById.containsKey(id)) profileIndexById[id] = index
        }
        for ((index, group) in groups.withIndex()) {
            val id = group.id
            if (id.isNotBlank() && !groupIndexById.containsKey(id)) groupIndexById[id] = index
        }
    }

    /** 解析当前选中项；返回选中节点所在的 selector/urltest 分组 id（最终出站为组的情况）。 */
    private fun resolveSelection(hardRefs: MutableSet<String>): Set<String> {
        val selectedGroups = LinkedHashSet<String>()
        if (isDirect) return selectedGroups
        val selectedId = request.selectedProfileId?.trim().orEmpty()
        if (selectedId.isEmpty()) {
            addError("NO_ACTIVE_PROFILE", "selectedProfileId", "尚未选择节点", "在节点列表点击一个节点，或把路由模式切换为「直连」")
            return selectedGroups
        }
        val chain = groupIndexById[selectedId]?.let { groups[it] }?.takeIf { it.type == GroupType.CHAIN }
        if (chain != null) {
            if (chain.members.none { it.isNotBlank() }) {
                addError("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的链式分组「${safeName(chain.name)}」没有可用的跳", "在链式代理编辑器里设置首跳→末跳")
            }
            return selectedGroups
        }
        val index = profileIndexById[selectedId]
        if (index == null) {
            addError("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点不存在（可能已被删除）", "重新选择一个节点")
            return selectedGroups
        }
        val profile = profiles[index]
        if (!profile.enabled) {
            addError("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点「${safeName(profile)}」已被禁用", "启用该节点或选择其他节点")
            return selectedGroups
        }
        addProfileRef(selectedId, hardRefs)
        val gid = profile.groupId
        if (gid != null) {
            val gi = groupIndexById[gid]
            if (gi == null) {
                addWarning("MISSING_GROUP_FALLBACK", "profiles[$index].groupId", "选中节点所属的分组不存在，已按未分组节点处理")
            } else if (groups[gi].type == GroupType.SELECTOR || groups[gi].type == GroupType.URL_TEST) {
                selectedGroups += gid
            }
        }
        return selectedGroups
    }

    /** 把节点及其 detour 链上的目标一并标为硬引用。 */
    private fun addProfileRef(id: String, hardRefs: MutableSet<String>) {
        var current: String? = id
        val seen = HashSet<String>()
        while (!current.isNullOrBlank() && seen.add(current)) {
            hardRefs += current
            val index = profileIndexById[current] ?: break
            current = profiles[index].detourProfileId?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    /** 收集 CHAIN 分组成员引用：节点 → 硬引用；选择/测速组 → 分组引用；链式组 → 递归。 */
    private fun collectChainRefs(
        groupId: String,
        hardRefs: MutableSet<String>,
        referencedGroupIds: MutableSet<String>,
        hopGroupIds: MutableSet<String>,
        visiting: MutableSet<String>,
    ) {
        val gi = groupIndexById[groupId] ?: return
        val group = groups[gi]
        if (group.type != GroupType.CHAIN) return
        if (!visiting.add(groupId)) return
        for (rawMember in group.members) {
            val memberId = rawMember.trim()
            if (memberId.isEmpty()) continue
            if (profileIndexById.containsKey(memberId)) {
                addProfileRef(memberId, hardRefs)
                continue
            }
            val mgi = groupIndexById[memberId] ?: continue
            val mg = groups[mgi]
            referencedGroupIds += memberId
            when (mg.type) {
                GroupType.CHAIN -> collectChainRefs(memberId, hardRefs, referencedGroupIds, hopGroupIds, visiting)
                GroupType.SELECTOR, GroupType.URL_TEST -> hopGroupIds += memberId
                GroupType.FOLDER -> Unit
            }
        }
        visiting.remove(groupId)
    }

    // ------------------------------------------------------------------ 节点校验
    private fun profileIssues(profile: ProxyProfile, index: Int): List<ConfigMessage> {
        val key = profile.id + "#" + index
        return profileIssueCache.getOrPut(key) { computeProfileIssues(profile, index) }
    }

    /**
     * 节点能力校验：返回混合列表（error 带 ERROR_ 前缀，warning 不带）。
     * 只检查该节点在某内核下的组合支持，不检查必填字段完整性（生成器负责）。
     */
    private fun computeProfileIssues(profile: ProxyProfile, index: Int): List<ConfigMessage> {
        val out = ArrayList<ConfigMessage>()
        val path = "profiles[$index]"

        fun error(code: String, field: String, message: String, hint: String = "") {
            out += ConfigMessage("ERROR_$code", "$path.$field", message, hint)
        }

        fun warning(code: String, field: String, message: String, hint: String = "") {
            out += ConfigMessage(code, "$path.$field", message, hint)
        }

        fun feature(key: String, field: String, subject: String) {
            val cap = EngineCapabilities.capability(engine, key)
            when (cap.status) {
                CapabilityStatus.SUPPORTED -> Unit
                CapabilityStatus.PARTIAL -> warning(
                    EngineCapabilities.CODE_PARTIAL_FEATURE, field,
                    "$subject 在 ${engine.wire} 下部分支持：${cap.detail}", hintFor(key),
                )
                CapabilityStatus.UNSUPPORTED -> error(
                    "UNSUPPORTED_FEATURE", field,
                    "$subject 不受 ${engine.wire} 支持：${cap.detail}", hintFor(key),
                )
            }
        }

        val type = profile.type.trim().lowercase()
        if (type == Protocols.TSUBASA) {
            error("UNSUPPORTED_PROTOCOL", "type", "tsubasa endpoint 为预留扩展，${engine.wire} 未实现", "该节点会保留但无法用于连接")
            return out
        }
        val unsupportedReason = profile.unsupportedReason
        if (engine == KernelEngine.SING_BOX && unsupportedReason != null && unsupportedReason.isNotBlank()) {
            error("UNSUPPORTED_FEATURE", "unsupportedReason", unsupportedReason, "该节点已被解析阶段标记为不支持，请改用兼容的协议/传输配置")
            return out
        }
        val protocolCap = EngineCapabilities.protocol(engine, type)
        if (protocolCap.status == CapabilityStatus.UNSUPPORTED) {
            error(
                "UNSUPPORTED_PROTOCOL", "type",
                "协议「${Protocols.displayName(type)}」不受 ${engine.wire} 支持：${protocolCap.detail}",
                hintFor("protocol.$type"),
            )
            return out
        }
        if (protocolCap.status == CapabilityStatus.PARTIAL) {
            warning("ENGINE_PARTIAL_FEATURE", "type", "协议「${Protocols.displayName(type)}」在 ${engine.wire} 下部分支持：${protocolCap.detail}", hintFor("protocol.$type"))
        }

        // 传输
        val network = EngineMatrix.normalizeNetwork(profile.field(FieldKeys.NETWORK))
        if (network.isNotEmpty() && network != "tcp") {
            val cap = EngineCapabilities.transport(engine, type, network)
            when (cap.status) {
                CapabilityStatus.UNSUPPORTED -> error(
                    "UNSUPPORTED_TRANSPORT", "fields.${FieldKeys.NETWORK}",
                    "传输方式「${safeName(profile.field(FieldKeys.NETWORK))}」与 ${engine.wire} / ${Protocols.displayName(type)} 不兼容：${cap.detail}",
                    "改用支持的传输方式，或切换内核",
                )
                CapabilityStatus.PARTIAL -> warning(
                    EngineCapabilities.CODE_PARTIAL_FEATURE, "fields.${FieldKeys.NETWORK}",
                    "传输方式「${safeName(profile.field(FieldKeys.NETWORK))}」在 ${engine.wire} 下部分支持：${cap.detail}",
                    "生成器需按矩阵说明映射该传输",
                )
                CapabilityStatus.SUPPORTED -> Unit
            }
        }

        // REALITY 及其组合
        val reality = profile.fieldBool(FieldKeys.REALITY) ||
            profile.field(FieldKeys.SECURITY).equals("reality", ignoreCase = true) ||
            profile.field(FieldKeys.PUBLIC_KEY).isNotBlank()
        val ech = profile.field(FieldKeys.ECH_CONFIG).trim()
        if (reality) {
            feature("feature.reality", "fields.${FieldKeys.REALITY}", "REALITY")
            if (EngineMatrix.isV2RayTransportProtocol(type) && network.isNotEmpty()) {
                if (engine == KernelEngine.XRAY && network !in setOf("tcp", "xhttp", "grpc")) {
                    error(
                        "UNSUPPORTED_TRANSPORT", "fields.${FieldKeys.NETWORK}",
                        "Xray REALITY 仅支持 RAW/XHTTP/gRPC 传输（当前 $network）",
                        "把传输改为 tcp/xhttp/grpc，或关闭 REALITY",
                    )
                }
                if (engine == KernelEngine.MIHOMO && type in setOf(Protocols.VLESS, Protocols.VMESS) && network == "ws") {
                    error(
                        "UNSUPPORTED_TRANSPORT", "fields.${FieldKeys.NETWORK}",
                        "Mihomo v1.19.0 的 REALITY 不能与 WebSocket 组合（ws 分支不读取 reality-opts）",
                        "改用 tcp/http/grpc，或切换内核",
                    )
                }
            }
            if (profile.field("mldsa65Verify").isNotBlank()) {
                when (engine) {
                    KernelEngine.XRAY -> Unit
                    KernelEngine.SING_BOX -> error(
                        "UNSUPPORTED_FEATURE", "fields.mldsa65Verify",
                        "sing-box 1.14.11 的 REALITY 选项没有 mldsa65Verify（ML-DSA-65 证书验证）",
                        "改用标准 REALITY 或切换 Xray",
                    )
                    KernelEngine.MIHOMO -> error(
                        "UNSUPPORTED_FEATURE", "fields.mldsa65Verify",
                        "Mihomo v1.19.0 的 REALITY 选项只有 public-key/short-id，没有 mldsa65Verify（ML-DSA-65）",
                        "改用标准 REALITY 或切换 Xray",
                    )
                }
            }
            if (ech.isNotEmpty()) {
                error("INVALID_FIELD", "fields.${FieldKeys.ECH_CONFIG}", "REALITY 与 ECH 不能同时启用", "移除其中之一")
            }
        }

        // VLESS Encryption
        if (type == Protocols.VLESS) {
            val encryption = profile.field(FieldKeys.ENCRYPTION).trim()
            if (encryption.isNotEmpty() && !encryption.equals("none", ignoreCase = true)) {
                feature("feature.vless_encryption", "fields.${FieldKeys.ENCRYPTION}", "VLESS Encryption（$encryption）")
            }
        }

        // ECH
        if (ech.isNotEmpty() && !reality) {
            feature("feature.ech", "fields.${FieldKeys.ECH_CONFIG}", "ECH")
        }

        // 证书 pin
        if (profile.field(FieldKeys.CERT_PIN_SHA256).isNotBlank()) {
            feature("feature.cert_pin", "fields.${FieldKeys.CERT_PIN_SHA256}", "证书 pin")
        }

        // mux
        val muxRaw = profile.field(FieldKeys.MUX).trim()
        if (muxRaw.isNotEmpty()) {
            val muxNormalized = muxRaw.lowercase()
            val off = muxNormalized in setOf("none", "off", "false", "0")
            if (!off) {
                if (muxNormalized !in setOf("true", "1", "smux", "yamux", "h2mux")) {
                    error("INVALID_FIELD", "fields.${FieldKeys.MUX}", "多路复用协议不受支持：$muxRaw", "可用值：smux、yamux、h2mux，留空或 none 关闭")
                } else if (!muxAppliesTo(engine, type)) {
                    error(
                        "UNSUPPORTED_FEATURE", "fields.${FieldKeys.MUX}",
                        "${engine.wire} 的 ${Protocols.displayName(type)} 出站不支持 mux 设置",
                        "关闭 mux，或更换节点类型/内核",
                    )
                } else {
                    feature("feature.mux", "fields.${FieldKeys.MUX}", "mux")
                }
            }
        }

        // UDP over TCP
        if (profile.fieldBool(FieldKeys.UDP_OVER_TCP)) {
            val applicable = when (engine) {
                KernelEngine.SING_BOX -> type in setOf(Protocols.SHADOWSOCKS, Protocols.SOCKS, Protocols.NAIVE)
                KernelEngine.MIHOMO -> type == Protocols.SHADOWSOCKS
                KernelEngine.XRAY -> false
            }
            if (!applicable) {
                error(
                    "UNSUPPORTED_FEATURE", "fields.${FieldKeys.UDP_OVER_TCP}",
                    "${engine.wire} 的 ${Protocols.displayName(type)} 出站不支持 udp-over-tcp",
                    "关闭 udpOverTcp，或切换内核",
                )
            }
        }

        // Hysteria 端口跳跃
        if (type == Protocols.HYSTERIA || type == Protocols.HYSTERIA2) {
            val serverPorts = profile.field(FieldKeys.SERVER_PORTS)
            val hopInterval = profile.field(FieldKeys.HOP_INTERVAL)
            if (serverPorts.isNotBlank() || hopInterval.isNotBlank()) {
                val field = if (serverPorts.isNotBlank()) "fields.${FieldKeys.SERVER_PORTS}" else "fields.${FieldKeys.HOP_INTERVAL}"
                feature("feature.hop_interval", field, "端口跳跃（serverPorts/hopInterval）")
            }
        }

        // Hysteria2 obfs
        if (type == Protocols.HYSTERIA2 && profile.field(FieldKeys.OBFS).isNotBlank()) {
            feature("feature.hysteria2_obfs", "fields.${FieldKeys.OBFS}", "Hysteria2 obfs")
        }

        // Shadowsocks 插件
        if (type == Protocols.SHADOWSOCKS && profile.field(FieldKeys.PLUGIN).isNotBlank()) {
            feature("feature.ss_plugin", "fields.${FieldKeys.PLUGIN}", "Shadowsocks 插件「${safeName(profile.field(FieldKeys.PLUGIN))}」")
        }

        // SOCKS 版本
        if (type == Protocols.SOCKS) {
            val version = profile.field(FieldKeys.SOCKS_VERSION).trim().ifBlank { "5" }
            if (version != "5" && engine != KernelEngine.SING_BOX) {
                error(
                    "UNSUPPORTED_FEATURE", "fields.${FieldKeys.SOCKS_VERSION}",
                    "${engine.wire} 的 socks 出站仅支持 SOCKS5（当前 $version）",
                    "把 SOCKS 版本改为 5，或切换内核",
                )
            }
        }

        return out
    }

    private fun muxAppliesTo(engine: KernelEngine, type: String): Boolean = when (engine) {
        KernelEngine.SING_BOX -> type in setOf(Protocols.SHADOWSOCKS, Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)
        KernelEngine.MIHOMO -> type in Protocols.profileTypes
        KernelEngine.XRAY -> type in setOf(Protocols.SHADOWSOCKS, Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)
    }

    // ------------------------------------------------------------------ 链式（节点 detour）
    private fun validateDetours(hardRefs: Set<String>) {
        val canonical = ArrayList<Pair<Int, ProxyProfile>>()
        for ((index, profile) in profiles.withIndex()) {
            if (!profile.enabled) continue
            if (profileIndexById[profile.id] != index) continue
            canonical += index to profile
            if (profileIssues(profile, index).any { EngineCapabilities.isError(it) }) invalidProfileIds += profile.id
        }
        val detourOf = LinkedHashMap<String, String>()
        for ((_, profile) in canonical) {
            val target = profile.detourProfileId?.trim().orEmpty()
            if (target.isNotEmpty()) detourOf[profile.id] = target
        }
        val cycleNodes = findDetourCycleNodes(detourOf)

        for ((index, profile) in canonical) {
            val target = profile.detourProfileId?.trim().orEmpty()
            if (target.isEmpty()) continue
            val targetProfile = profileIndexById[target]?.let { profiles[it] }
            val valid = target != profile.id && isDetourTargetValid(target)
            if (valid) continue
            invalidProfileIds += profile.id
            val inCycle = profile.id in cycleNodes || target in cycleNodes || target == profile.id
            val code = if (inCycle) "DETOUR_CYCLE" else "MISSING_DETOUR"
            val reason = when {
                target == profile.id -> "链式代理指向了自身"
                targetProfile == null -> "链式代理指向的节点不存在"
                !targetProfile.enabled -> "链式代理指向的节点「${safeName(targetProfile)}」已被禁用"
                inCycle -> "链式代理形成环"
                else -> "链式代理目标「${safeName(targetProfile)}」不可用（自身配置错误、当前内核不支持或传递失效）"
            }
            val fieldPath = "profiles[$index].detourProfileId"
            if (!isDirect && profile.id in hardRefs) {
                addError(code, fieldPath, reason, "修正或移除该节点的链式代理设置")
            } else {
                addWarning(
                    EngineCapabilities.CODE_PROFILE_SKIPPED, "profiles[$index]",
                    "节点「${safeName(profile)}」已跳过：$reason",
                    "修正或移除链式代理设置（$fieldPath）",
                )
            }
        }
    }

    private fun isDetourTargetValid(targetId: String): Boolean {
        var current: String? = targetId
        val seen = HashSet<String>()
        while (current != null) {
            if (!seen.add(current)) return false
            val index = profileIndexById[current] ?: return false
            val profile = profiles[index]
            if (!profile.enabled) return false
            if (profileIssues(profile, index).any { EngineCapabilities.isError(it) }) return false
            current = profile.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }
        }
        return true
    }

    private fun findDetourCycleNodes(detourOf: Map<String, String>): Set<String> {
        val cycleNodes = HashSet<String>()
        val done = HashSet<String>()
        for (start in detourOf.keys) {
            if (start in done) continue
            val path = ArrayList<String>()
            val position = HashMap<String, Int>()
            var current: String? = start
            while (current != null && current !in done) {
                val existing = position[current]
                if (existing != null) {
                    for (i in existing until path.size) cycleNodes += path[i]
                    break
                }
                position[current] = path.size
                path += current
                val next = detourOf[current]
                if (next == null) break
                if (next == current) {
                    cycleNodes += current
                    break
                }
                current = next
            }
            done += path
        }
        return cycleNodes
    }

    // ------------------------------------------------------------------ 分组校验
    private fun validateGroups(
        referencedGroupIds: Set<String>,
        selectedGroupIds: Set<String>,
        hopGroupIds: Set<String>,
    ) {
        for ((index, group) in groups.withIndex()) {
            when (group.type) {
                GroupType.FOLDER -> Unit
                GroupType.CHAIN -> if (!isDirect) validateChainGroup(group, index)
                GroupType.SELECTOR, GroupType.URL_TEST -> {
                    val referenced = group.id in referencedGroupIds ||
                        group.id in selectedGroupIds ||
                        group.id in hopGroupIds
                    validateSelectableGroup(group, index, referenced)
                }
            }
        }
    }

    private fun validateSelectableGroup(group: ProxyGroup, index: Int, referenced: Boolean) {
        val path = "groups[$index]"
        val key = if (group.type == GroupType.SELECTOR) "feature.selector_group" else "feature.urltest_group"
        val cap = EngineCapabilities.capability(engine, key)
        when (cap.status) {
            CapabilityStatus.UNSUPPORTED -> {
                if (referenced) {
                    addError(
                        "UNSUPPORTED_GROUP", "$path.type",
                        "分组「${safeName(group.name)}」类型 ${group.type} 在 ${engine.wire} 下不支持：${cap.detail}",
                        "改用具体节点/其他分组类型，或切换内核",
                    )
                } else {
                    addWarning("GROUP_SKIPPED", path, "分组「${safeName(group.name)}」在 ${engine.wire} 下不支持，已跳过：${cap.detail}")
                }
            }
            CapabilityStatus.PARTIAL -> {
                if (referenced) {
                    addWarning(
                        EngineCapabilities.CODE_PARTIAL_FEATURE, "$path.type",
                        "分组「${safeName(group.name)}」在 ${engine.wire} 下部分支持：${cap.detail}",
                        hintFor(key),
                    )
                }
            }
            CapabilityStatus.SUPPORTED -> Unit
        }
        if (group.type == GroupType.URL_TEST) {
            if (group.testIntervalSeconds < 10) {
                addError("INVALID_FIELD", "$path.testIntervalSeconds", "URL 测速间隔不能小于 10 秒（当前 ${group.testIntervalSeconds}）", "建议 60 到 300 秒")
            }
            if (group.toleranceMs < 0) {
                addError("INVALID_FIELD", "$path.toleranceMs", "URL 测速容差不能为负数", "填写 0 或更大的毫秒数")
            }
        }
        if (supportedMemberCount(group.id) == 0) {
            if (referenced) {
                addError("EMPTY_GROUP", path, "分组「${safeName(group.name)}」没有当前内核可用的成员，但被规则或选中项引用", "向分组添加可用节点，或把规则/选中项改到其他出站")
            } else {
                addWarning("EMPTY_GROUP_SKIPPED", path, "分组「${safeName(group.name)}」没有可用成员，已跳过")
            }
        }
    }

    private fun validateChainGroup(group: ProxyGroup, index: Int) {
        val path = "groups[$index]"
        fun fail(code: String, memberPath: String, message: String, hint: String = "") {
            addError(code, memberPath, message, hint)
            if (!chainProblems.containsKey(group.id)) chainProblems[group.id] = message
        }
        if (group.members.isEmpty()) {
            fail("EMPTY_GROUP", "$path.members", "链式分组「${safeName(group.name)}」没有任何跳", "在链式代理编辑器里按首跳→末跳顺序添加节点/分组")
            return
        }
        val seen = HashSet<String>()
        for ((memberIndex, rawMember) in group.members.withIndex()) {
            val memberPath = "$path.members[$memberIndex]"
            val memberId = rawMember.trim()
            if (memberId.isEmpty()) {
                fail("CHAIN_NOT_READY", memberPath, "链式分组存在空的成员 id", "在链式代理编辑器里补充该跳")
                continue
            }
            if (!seen.add(memberId)) {
                fail("CHAIN_DUPLICATE", memberPath, "链式分组重复引用同一跳（${safeName(memberId)}）", "删除重复的跳；同一跳不能在一条链中出现两次")
            }
            val profileIndex = profileIndexById[memberId]
            if (profileIndex != null) {
                val profile = profiles[profileIndex]
                if (!profile.enabled) {
                    fail("CHAIN_NOT_READY", memberPath, "链式分组引用的节点「${safeName(profile)}」已被禁用", "启用该节点或移除这一跳")
                    continue
                }
                val issue = profileIssues(profile, profileIndex).firstOrNull { EngineCapabilities.isError(it) }
                if (issue != null) {
                    fail(issue.code, memberPath, "链式分组的节点「${safeName(profile)}」在 ${engine.wire} 下不可用：${issue.message}", issue.hint)
                } else if (profile.id in invalidProfileIds) {
                    fail("CHAIN_NOT_READY", memberPath, "链式分组的节点「${safeName(profile)}」链式代理无效或不可用", "修正或移除该节点的链式代理设置")
                }
                continue
            }
            val groupIndex = groupIndexById[memberId]
            if (groupIndex != null) {
                val member = groups[groupIndex]
                when (member.type) {
                    GroupType.FOLDER -> fail("GROUP_NOT_OUTBOUND", memberPath, "分组「${safeName(member.name)}」是普通文件夹，不能作为链式跳", "把该分组改为选择组/自动测速组，或改用具体节点")
                    GroupType.CHAIN -> {
                        if (chainCycleGroups.contains(group.id) && chainCycleGroups.contains(member.id)) {
                            fail("CHAIN_CYCLE", memberPath, "链式分组「${safeName(group.name)}」引用的链式分组「${safeName(member.name)}」形成环", "删除造成环的成员")
                        }
                        if (member.members.isEmpty()) {
                            fail("CHAIN_NOT_READY", memberPath, "链式跳引用的链式分组「${safeName(member.name)}」没有任何跳", "补全该链式分组")
                        }
                    }
                    GroupType.SELECTOR, GroupType.URL_TEST -> {
                        val hopCap = EngineCapabilities.chainHopGroup(engine)
                        when (hopCap.status) {
                            CapabilityStatus.UNSUPPORTED -> fail(
                                "UNSUPPORTED_CHAIN", memberPath,
                                "链式跳不能引用分组「${safeName(member.name)}」：${hopCap.detail}",
                                "把该跳改为具体节点",
                            )
                            CapabilityStatus.PARTIAL -> addWarning(
                                EngineCapabilities.CODE_PARTIAL_FEATURE, memberPath,
                                "链式跳引用分组「${safeName(member.name)}」在 ${engine.wire} 下部分支持：${hopCap.detail}",
                                hintFor("feature.chain_hop_group"),
                            )
                            CapabilityStatus.SUPPORTED -> Unit
                        }
                        if (supportedMemberCount(member.id) == 0) {
                            fail("CHAIN_NOT_READY", memberPath, "链式跳引用的分组「${safeName(member.name)}」没有当前内核可用的成员", "向该分组添加可用节点")
                        }
                    }
                }
                continue
            }
            fail("CHAIN_NOT_READY", memberPath, "链式分组引用的节点/分组不存在（${safeName(memberId)}）", "在链式代理编辑器里重新选择这一跳")
        }
    }

    private fun supportedMemberCount(groupId: String): Int {
        var count = 0
        for ((index, profile) in profiles.withIndex()) {
            if (!profile.enabled) continue
            if (profile.groupId != groupId) continue
            if (profileIndexById[profile.id] != index) continue
            if (profile.id in invalidProfileIds) continue
            count++
        }
        return count
    }

    private fun findChainCycleGroups(): Set<String> {
        val cycle = HashSet<String>()
        val state = HashMap<String, Int>()
        fun visit(id: String, stack: MutableList<String>) {
            state[id] = 1
            stack.add(id)
            val index = groupIndexById[id]
            val group = index?.let { groups[it] }
            if (group != null && group.type == GroupType.CHAIN) {
                for (rawMember in group.members) {
                    val memberId = rawMember.trim()
                    val memberIndex = groupIndexById[memberId] ?: continue
                    val member = groups[memberIndex]
                    if (member.type != GroupType.CHAIN) continue
                    when (state[memberId] ?: 0) {
                        0 -> visit(memberId, stack)
                        1 -> {
                            val start = stack.indexOf(memberId)
                            if (start >= 0) {
                                for (i in start until stack.size) cycle += stack[i]
                            }
                        }
                    }
                }
            }
            stack.removeAt(stack.size - 1)
            state[id] = 2
        }
        for (group in groups) {
            if (group.type == GroupType.CHAIN && (state[group.id] ?: 0) == 0) {
                visit(group.id, ArrayList())
            }
        }
        return cycle
    }

    // ------------------------------------------------------------------ 路由规则校验
    private fun validateRules() {
        if (!isRuleMode) return
        for ((index, rule) in rules.withIndex()) {
            if (!rule.enabled) continue
            val path = "rules[$index]"
            val values = splitValues(rule.value)
            if (values.isEmpty()) {
                addError("INVALID_RULE", "$path.value", "规则值为空", "填写域名、IP、端口等匹配值")
                continue
            }
            val ruleCap = EngineCapabilities.ruleType(engine, rule.type)
            when (ruleCap.status) {
                CapabilityStatus.UNSUPPORTED -> addError(
                    "UNSUPPORTED_RULE", "$path.type",
                    "规则类型 ${rule.type} 在 ${engine.wire} 下不支持：${ruleCap.detail}",
                    "改用其他规则类型，或为该规则切换内核",
                )
                CapabilityStatus.PARTIAL -> addWarning(
                    EngineCapabilities.CODE_PARTIAL_FEATURE, "$path.type",
                    "规则类型 ${rule.type} 在 ${engine.wire} 下部分支持：${ruleCap.detail}",
                    "确认生成器已按矩阵说明映射该规则",
                )
                CapabilityStatus.SUPPORTED -> Unit
            }
            if (rule.invert) {
                val invertCap = EngineCapabilities.ruleInvert(engine)
                when (invertCap.status) {
                    CapabilityStatus.UNSUPPORTED -> addError(
                        "UNSUPPORTED_RULE", "$path.invert",
                        "当前内核不支持规则取反：${invertCap.detail}",
                        "关闭取反，或把语义展开为显式规则",
                    )
                    CapabilityStatus.PARTIAL -> addWarning(EngineCapabilities.CODE_PARTIAL_FEATURE, "$path.invert", "规则取反在当前内核下部分支持：${invertCap.detail}")
                    CapabilityStatus.SUPPORTED -> Unit
                }
            }
            if (ruleCap.status != CapabilityStatus.UNSUPPORTED) {
                validateRuleValues(rule, values, path)
            }
            validateRuleOutbound(rule.outbound, "$path.outbound")
            // FakeIP 段不能被用户 IP-CIDR 规则指向 DIRECT：假 IP 正式映射前/记录缺失时直连会失败或泄漏，
            // 必须先经 sniffing 还原域名再走域名/真实 IP 规则。显式拦截而不是静默生成。
            if (rule.type == RuleType.IP_CIDR && request.settings.dns.fakeIp && !isDirect &&
                rule.outbound.trim() == OutboundRefs.DIRECT &&
                values.any { FakeIpRangeGuard.overlapsFakeIpRange(it) }
            ) {
                addError(
                    "FAKEIP_RANGE_DIRECT", "$path.value",
                    "用户 IP-CIDR 规则命中 FakeIP 段（198.18.0.0/15 / fc00::/18 / 2001:2::/48）且出站为 direct；FakeIP 连接必须经 sniffing 还原域名后路由，不能直接直连假 IP",
                    "把该规则改为域名/geosite/geoip 规则，或关闭 FakeIP 后使用真实 IP/CIDR 规则",
                )
            }
        }
    }

    private fun validateRuleValues(rule: RouteRule, values: List<String>, path: String) {
        when (rule.type) {
            RuleType.DOMAIN_REGEX -> for (value in values) {
                if (runCatching { Regex(value) }.isFailure) {
                    addError("INVALID_RULE", "$path.value", "域名正则表达式非法", "检查正则括号与转义")
                    return
                }
            }
            RuleType.IP_CIDR -> for (value in values) {
                if (!isValidIpOrCidr(value)) {
                    addError("INVALID_RULE", "$path.value", "IP CIDR 格式非法", "示例：192.168.1.0/24 或 2001:db8::/32")
                    return
                }
            }
            RuleType.PORT -> for (value in values) {
                if (!isValidPortValue(value)) {
                    addError("INVALID_RULE", "$path.value", "端口或端口范围格式非法", "示例：80,443,8000-9000")
                    return
                }
            }
            RuleType.UID -> for (value in values) {
                val uid = value.toLongOrNull()
                if (uid == null || uid !in 0..Int.MAX_VALUE.toLong()) {
                    addError("INVALID_RULE", "$path.value", "UID 必须是 0 到 2147483647 的整数")
                    return
                }
            }
            RuleType.PROTOCOL -> {
                val allowed = EngineMatrix.protocolRuleValues(engine)
                if (allowed.isNotEmpty()) {
                    val bad = values.map { it.lowercase() }.filter { it !in allowed }
                    if (bad.isNotEmpty()) {
                        addError(
                            "INVALID_RULE", "$path.value",
                            "协议规则值不受支持：${bad.joinToString()}",
                            "当前内核可用值：${allowed.joinToString()}",
                        )
                    }
                }
            }
            RuleType.GEOSITE, RuleType.GEOIP -> {
                val kind = if (rule.type == RuleType.GEOSITE) RuleSetKind.GEOSITE else RuleSetKind.GEOIP
                for (value in values) {
                    val definition = RuleSets.definition(kind, value)
                    if (definition == null) {
                        addError("INVALID_RULE", "$path.value", "规则集名称非法（只允许字母、数字与 !@._-）", "示例：cn、geolocation-!cn、gfw、category-ads-all")
                        continue
                    }
                    if (engine == KernelEngine.SING_BOX && definition.tag !in request.availableRuleSets) {
                        addError(
                            "RULESET_MISSING", "$path.value",
                            "规则集 ${definition.tag} 尚未缓存，无法生成使用该规则集的规则",
                            "先在「规则集」页面更新/下载该规则集，或删除这条规则",
                        )
                    }
                }
            }
            else -> Unit
        }
    }

    private fun validateRuleOutbound(raw: String, path: String) {
        val ref = raw.trim()
        when {
            ref.isEmpty() -> addError("MISSING_OUTBOUND", path, "规则出站为空", "选择 direct/代理/具体节点或分组")
            ref == OutboundRefs.DIRECT || ref == OutboundRefs.BLOCK || ref == OutboundRefs.PROXY -> Unit
            ref == OutboundRefs.DNS -> {
                if (engine == KernelEngine.XRAY) {
                    addError(
                        "UNSUPPORTED_RULE", path,
                        "Xray-core v26.9.30 没有等价的 hijack-dns 规则动作；规则出站不能使用 dns",
                        "把该规则改为直连/代理，或改用 DNS 模块配置",
                    )
                }
            }
            OutboundRefs.isProfile(ref) -> validateProfileOutbound(OutboundRefs.profileId(ref), path)
            OutboundRefs.isGroup(ref) -> validateGroupOutbound(OutboundRefs.groupId(ref), path)
            else -> addError("MISSING_OUTBOUND", path, "规则引用了未知的出站", "可选：direct、block、proxy、dns、profile:<节点>、group:<分组>")
        }
    }

    private fun validateProfileOutbound(id: String, path: String) {
        val index = profileIndexById[id]
        if (index == null) {
            addError("MISSING_OUTBOUND", path, "规则引用的节点不存在", "把规则指向一个可用节点/分组，或删除该规则")
            return
        }
        val profile = profiles[index]
        if (!profile.enabled) {
            addError("MISSING_OUTBOUND", path, "规则引用的节点「${safeName(profile)}」已被禁用", "启用该节点或修改规则出站")
            return
        }
        if (id in invalidProfileIds) {
            val issue = profileIssues(profile, index).firstOrNull { EngineCapabilities.isError(it) }
            addError(
                "MISSING_OUTBOUND", path,
                "规则引用的节点「${safeName(profile)}」在当前内核不可用：${issue?.message ?: "链式代理无效或配置不完整"}",
                "把规则指向一个可用节点/分组，或切换内核",
            )
        }
    }

    private fun validateGroupOutbound(id: String, path: String) {
        val index = groupIndexById[id]
        if (index == null) {
            addError("MISSING_OUTBOUND", path, "规则引用的分组不存在", "重新选择规则出站")
            return
        }
        val group = groups[index]
        when (group.type) {
            GroupType.FOLDER -> addError(
                "GROUP_NOT_OUTBOUND", path,
                "分组「${safeName(group.name)}」是普通文件夹，不能作为规则出站",
                "把该分组类型改为「选择组」或「自动测速组」，或让规则指向具体节点",
            )
            GroupType.CHAIN -> {
                val problem = chainProblems[group.id]
                if (problem != null) {
                    addError("CHAIN_NOT_READY", path, "链式分组「${safeName(group.name)}」尚未就绪：$problem", "在链式代理编辑器中选择可用的跳并重新生成配置")
                } else if (EngineCapabilities.chain(engine).status == CapabilityStatus.UNSUPPORTED) {
                    addError("UNSUPPORTED_CHAIN", path, "链式分组「${safeName(group.name)}」在当前内核不支持", "改用具体节点")
                }
            }
            GroupType.SELECTOR -> {
                if (engine == KernelEngine.XRAY) {
                    addError(
                        "UNSUPPORTED_GROUP", path,
                        "Xray 没有 selector 组，规则不能引用选择器分组「${safeName(group.name)}」",
                        "把规则固定到具体节点，或切换内核",
                    )
                } else {
                    val cap = EngineCapabilities.group(engine, group)
                    if (cap.status == CapabilityStatus.PARTIAL) {
                        addWarning(EngineCapabilities.CODE_PARTIAL_FEATURE, path, "规则引用的分组「${safeName(group.name)}」：${cap.detail}", hintFor("feature.selector_group"))
                    } else if (cap.status == CapabilityStatus.UNSUPPORTED) {
                        addError("UNSUPPORTED_GROUP", path, "规则引用的分组「${safeName(group.name)}」在当前内核不支持：${cap.detail}", "改用具体节点/分组")
                    }
                }
                if (supportedMemberCount(group.id) == 0) {
                    addError("MISSING_OUTBOUND", path, "规则引用的分组「${safeName(group.name)}」没有当前内核可用的成员", "向该分组添加可用节点")
                }
            }
            GroupType.URL_TEST -> {
                val cap = EngineCapabilities.group(engine, group)
                when (cap.status) {
                    CapabilityStatus.UNSUPPORTED -> addError("UNSUPPORTED_GROUP", path, "规则引用的分组「${safeName(group.name)}」在当前内核不支持：${cap.detail}", "改用具体节点/分组")
                    CapabilityStatus.PARTIAL -> addWarning(EngineCapabilities.CODE_PARTIAL_FEATURE, path, "规则引用的分组「${safeName(group.name)}」：${cap.detail}", hintFor("feature.urltest_group"))
                    CapabilityStatus.SUPPORTED -> Unit
                }
                if (supportedMemberCount(group.id) == 0) {
                    addError("MISSING_OUTBOUND", path, "规则引用的分组「${safeName(group.name)}」没有当前内核可用的成员", "向该分组添加可用节点")
                }
            }
        }
    }

    // ------------------------------------------------------------------ DNS 校验
    private fun validateDns() {
        val dns = settings.dns
        if (isDirect) {
            validateDnsServer(dns.direct, "settings.dns.direct")
            if (!dns.cache) checkDnsCapability("dns.cache_disable", "settings.dns.cache", "关闭 DNS 缓存")
            return
        }
        validateDnsServer(dns.remote, "settings.dns.remote")
        validateDnsServer(dns.direct, "settings.dns.direct")
        if (!dns.cache) checkDnsCapability("dns.cache_disable", "settings.dns.cache", "关闭 DNS 缓存")
        if (dns.fakeIp) checkDnsCapability("feature.fake_ip", "settings.dns.fakeIp", "FakeIP")
        val strategyKey = if (settings.ipv6Mode == Ipv6Mode.DISABLED) "dns.strategy.ipv4_only" else EngineMatrix.dnsStrategyKey(dns.strategy)
        checkDnsCapability(strategyKey, "settings.dns.strategy", "DNS 解析策略")
        checkDnsCapability(EngineMatrix.dnsFinalKey(dns.finalTarget), "settings.dns.finalTarget", "DNS final")
        checkDnsCapability(EngineMatrix.dnsResolveProxyKey(dns.resolveProxyDomainsVia), "settings.dns.resolveProxyDomainsVia", "解析代理服务器域名所用 DNS")
        for ((index, rule) in dns.rules.withIndex()) {
            if (!rule.enabled) continue
            val path = "settings.dns.rules[$index]"
            val values = splitValues(rule.value)
            if (values.isEmpty()) {
                addError("INVALID_RULE", "$path.value", "DNS 规则值为空", "填写域名或规则集名称")
                continue
            }
            checkDnsCapability("dns.rule.${rule.type.name.lowercase()}", "$path.type", "DNS 规则类型 ${rule.type}", "UNSUPPORTED_DNS_RULE")
            if (rule.target == DnsTarget.REJECT) {
                checkDnsCapability("dns.rule.target_reject", "$path.target", "DNS 规则目标 REJECT", "UNSUPPORTED_DNS_RULE")
            }
            if (rule.type == DnsRuleType.GEOSITE) {
                for (value in values) {
                    val definition = RuleSets.definition(RuleSetKind.GEOSITE, value)
                    if (definition == null) {
                        addError("INVALID_RULE", "$path.value", "规则集名称非法（只允许字母、数字与 !@._-）", "示例：cn、gfw")
                        continue
                    }
                    if (engine == KernelEngine.SING_BOX && definition.tag !in request.availableRuleSets) {
                        addError(
                            "RULESET_MISSING", "$path.value",
                            "规则集 ${definition.tag} 尚未缓存，无法生成该 DNS 规则",
                            "先在「规则集」页面更新/下载该规则集，或删除这条 DNS 规则",
                        )
                    }
                }
            }
        }
    }

    private fun validateDnsServer(config: DnsServerConfig, path: String) {
        val protocolCap = EngineCapabilities.dnsProtocol(engine, config.protocol)
        when (protocolCap.status) {
            CapabilityStatus.UNSUPPORTED -> addError(
                "UNSUPPORTED_DNS", "$path.protocol",
                "DNS 协议 ${config.protocol} 在 ${engine.wire} 下不支持：${protocolCap.detail}",
                "改用 UDP/TCP/DoT/DoQ/DoH，或切换内核",
            )
            CapabilityStatus.PARTIAL -> addWarning(
                EngineCapabilities.CODE_PARTIAL_FEATURE, "$path.protocol",
                "DNS 协议 ${config.protocol} 在 ${engine.wire} 下部分支持：${protocolCap.detail}",
                hintFor("dns.protocol.${config.protocol.name.lowercase()}"),
            )
            CapabilityStatus.SUPPORTED -> Unit
        }
        if (config.insecure) {
            checkDnsCapability("dns.insecure", "$path.insecure", "DNS 跳过证书校验（insecure）")
        }
        if (config.serverName.isNotBlank()) {
            checkDnsCapability("dns.server_name", "$path.serverName", "DNS 自定义 serverName")
        }
        if (config.detour == DnsDetour.PROXY) {
            checkDnsCapability("dns.detour_proxy", "$path.detour", "DNS 查询经代理发出")
        }
    }

    private fun checkDnsCapability(key: String, path: String, subject: String, errorCode: String = "UNSUPPORTED_DNS") {
        val cap = EngineCapabilities.capability(engine, key)
        when (cap.status) {
            CapabilityStatus.SUPPORTED -> Unit
            CapabilityStatus.PARTIAL -> addWarning(
                EngineCapabilities.CODE_PARTIAL_FEATURE, path,
                "$subject 在 ${engine.wire} 下部分支持：${cap.detail}",
                hintFor(key),
            )
            CapabilityStatus.UNSUPPORTED -> addError(
                errorCode, path,
                "$subject 在 ${engine.wire} 下不支持：${cap.detail}",
                "调整该 DNS 设置，或切换内核",
            )
        }
    }

    // ------------------------------------------------------------------ 值校验工具
    private fun isValidPortValue(value: String): Boolean {
        val token = value.trim()
        if (token.isEmpty()) return false
        val sep = token.indexOfFirst { it == '-' || it == ':' }
        return if (sep > 0) {
            val start = token.substring(0, sep).trim().toIntOrNull()
            val end = token.substring(sep + 1).trim().toIntOrNull()
            start != null && end != null && start in 1..65535 && end in 1..65535 && start <= end
        } else {
            val port = token.toIntOrNull()
            port != null && port in 0..65535
        }
    }

    private fun isValidIpOrCidr(value: String): Boolean {
        val v = value.trim()
        val slash = v.indexOf('/')
        if (slash < 0) return ipFamily(v) != null
        if (v.indexOf('/', slash + 1) >= 0) return false
        val address = v.substring(0, slash)
        val prefix = v.substring(slash + 1).toIntOrNull() ?: return false
        return when (ipFamily(address)) {
            4 -> prefix in 0..32
            6 -> prefix in 0..128
            else -> false
        }
    }

    private fun ipFamily(address: String): Int? {
        val addr = address.trim()
        if (addr.isEmpty() || addr.contains('%')) return null
        if (IPV4_REGEX.matches(addr)) {
            val parts = addr.split('.')
            if (parts.size == 4 && parts.all { (it.toIntOrNull() ?: 256) in 0..255 }) return 4
            return null
        }
        if (!addr.contains(':') || !IPV6_CHARS_REGEX.matches(addr)) return null
        if (addr.count { it == ':' } > 7 && !addr.contains("::")) return null
        if (addr.split("::").size > 2) return null
        return try {
            val bytes = InetAddress.getByName(addr).address
            when (bytes.size) {
                16 -> 6
                4 -> 4
                else -> null
            }
        } catch (t: Throwable) {
            null
        }
    }

    private companion object {
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val IPV6_CHARS_REGEX = Regex("""^[0-9a-fA-F:.]+$""")
    }
}
