package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsDetour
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
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.RuleValues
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
    /** 与生成器共用 resolvedIpv6（AUTO 按当前网络能力解析为 ENABLED/DISABLED）。 */
    private val settings: AppSettings = request.settings.resolvedIpv6(request.platform.ipv6Available)

    private val isDirect: Boolean = settings.routeMode == RouteMode.DIRECT
    private val isRuleMode: Boolean = settings.routeMode == RouteMode.RULE

    private val messages = LinkedHashMap<String, ConfigMessage>()
    private val profileIndexById = HashMap<String, Int>()
    private val groupIndexById = HashMap<String, Int>()
    private val profileIssueCache = HashMap<String, List<ConfigMessage>>()
    private var invalidProfileIds: Set<String>? = null
    private val chainProblems = LinkedHashMap<String, String>()
    private var chainCycleGroups: Set<String> = emptySet()

    // ------------------------------------------------------------------ 基础工具
    private fun add(message: ConfigMessage) {
        val key = message.code + "|" + message.path + "|" + message.message
        if (!messages.containsKey(key)) messages[key] = message
    }

    private fun addError(code: String, path: String, message: String, hint: String = "") {
        add(ConfigMessage(EngineCapabilities.errorCode(code), path, message, hint))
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
        val ruleReferencedGroupIds = LinkedHashSet<String>()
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
                    ruleReferencedGroupIds += OutboundRefs.groupId(ref)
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

        invalidProfileIds = validateDetours(hardRefs)
        chainCycleGroups = findChainCycleGroups()

        validateGroups(referencedGroupIds, selectedGroupIds, hopGroupIds, ruleReferencedGroupIds)
        validateRules()
        validateDns()
        validateLanShare()

        return messages.values.toList()
    }

    /**
     * 单条规则预检（规则编辑器保存前）：只检查该规则使用的出站及其依赖，proxy 引用当前选中项。
     * 调用方（[EngineCapabilities.rulePreflight]）会把 routeMode 设为 RULE，保证与连接前口径一致。
     */
    fun runRulePreflight(): List<ConfigMessage> {
        indexEntities()
        validateRules()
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

    /** 解析当前选中项；返回被选中的 selector/urltest 分组 id（最终出站为组的情况）。 */
    private fun resolveSelection(hardRefs: MutableSet<String>): Set<String> {
        val selectedGroups = LinkedHashSet<String>()
        if (isDirect) return selectedGroups
        val selectedId = request.selectedProfileId?.trim().orEmpty()
        if (selectedId.isEmpty()) {
            addError("NO_ACTIVE_PROFILE", "selectedProfileId", "尚未选择节点", "在节点列表点击一个节点，或把路由模式切换为「直连」")
            return selectedGroups
        }
        // 解析顺序与三个生成器一致：先按节点 id 找，再按分组 id 找。
        // 同 id 同时是节点与分组时按节点处理，避免「校验说选中的是分组、生成说选中的是节点」的分歧。
        val index = profileIndexById[selectedId]
        if (index != null) {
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
        val selectedGroup = groupIndexById[selectedId]?.let { groups[it] }
        when {
            selectedGroup == null -> addError(
                "NO_ACTIVE_PROFILE", "selectedProfileId",
                "选中的节点不存在（可能已被删除）",
                "重新选择一个节点",
            )
            selectedGroup.type == GroupType.CHAIN -> {
                if (selectedGroup.members.none { it.isNotBlank() }) {
                    addError("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的链式分组「${safeName(selectedGroup.name)}」没有可用的跳", "在链式代理编辑器里设置首跳→末跳")
                }
            }
            // 直接选中 selector / urltest 组（三内核一致支持）：最终出站就是该组出站。
            selectedGroup.type == GroupType.SELECTOR || selectedGroup.type == GroupType.URL_TEST -> selectedGroups += selectedId
            else -> addError(
                "NO_ACTIVE_PROFILE", "selectedProfileId",
                "选中的分组「${safeName(selectedGroup.name)}」是普通文件夹，不能作为出站",
                "选择具体节点、选择/自动测速组或链式组",
            )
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
            val parsed = parseChainMember(rawMember) ?: continue
            val memberId = parsed.first
            val memberType = parsed.second
            if (memberType == null) {
                addProfileRef(memberId, hardRefs)
                continue
            }
            referencedGroupIds += memberId
            when (memberType) {
                GroupType.CHAIN -> collectChainRefs(memberId, hardRefs, referencedGroupIds, hopGroupIds, visiting)
                GroupType.SELECTOR, GroupType.URL_TEST -> hopGroupIds += memberId
                GroupType.FOLDER -> Unit
            }
        }
        visiting.remove(groupId)
    }

    /**
     * 解析 CHAIN 组的一个 member，与生成器 parseChainMember 口径一致：
     * 支持 `profile:<id>` / `group:<id>` 前缀（ChainDraft 会保存 `group:<id>`），也兼容裸 id。
     * 返回 (id, 分组类型)；null 表示无法解析（不存在/空）。
     */
    private fun parseChainMember(raw: String): Pair<String, GroupType?>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (OutboundRefs.isProfile(trimmed)) {
            val id = OutboundRefs.profileId(trimmed)
            if (id.isEmpty() || profileIndexById[id] == null) return null
            return id to null
        }
        if (OutboundRefs.isGroup(trimmed)) {
            val id = OutboundRefs.groupId(trimmed)
            val group = groupIndexById[id]?.let { groups[it] } ?: return null
            return id to group.type
        }
        profileIndexById[trimmed]?.let { return trimmed to null }
        groupIndexById[trimmed]?.let { return trimmed to groups[it].type }
        return null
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
            out += ConfigMessage(EngineCapabilities.errorCode(code), "$path.$field", message, hint)
        }

        fun warning(code: String, field: String, message: String, hint: String = "") {
            out += ConfigMessage(code, "$path.$field", message, hint)
        }

        fun feature(ref: EngineMatrix.ProfileFeatureRef) {
            val cap = ref.capability(engine)
            when (cap.status) {
                CapabilityStatus.SUPPORTED -> Unit
                CapabilityStatus.PARTIAL -> warning(
                    EngineCapabilities.CODE_PARTIAL_FEATURE, ref.field,
                    "${ref.subject} 在 ${engine.wire} 下部分支持：${cap.detail}", hintFor(ref.key),
                )
                CapabilityStatus.UNSUPPORTED -> error(
                    "UNSUPPORTED_FEATURE", ref.field,
                    "${ref.subject} 不受 ${engine.wire} 支持：${cap.detail}", hintFor(ref.key),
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
            profile.field(FieldKeys.SECURITY).trim().equals("reality", ignoreCase = true)
        val ech = profile.field(FieldKeys.ECH_CONFIG).trim()
        if (reality) {
            if (engine == KernelEngine.XRAY && type in setOf(Protocols.SHADOWSOCKS, Protocols.WIREGUARD, Protocols.SOCKS, Protocols.HTTP)) {
                error("INVALID_FIELD", "fields.${FieldKeys.REALITY}", "该 Xray 出站协议不能启用 Reality", "关闭 Reality 或使用 VLESS / VMess / Trojan")
            }
            if (EngineMatrix.isV2RayTransportProtocol(type) && network.isNotEmpty()) {
                if (engine == KernelEngine.XRAY && network !in setOf("tcp", "xhttp", "grpc")) {
                    error(
                        "UNSUPPORTED_TRANSPORT", "fields.${FieldKeys.NETWORK}",
                        "Xray REALITY 仅支持 RAW/XHTTP/gRPC 传输（当前 $network）",
                        "把传输改为 tcp/xhttp/grpc，或关闭 REALITY",
                    )
                }
                if (engine == KernelEngine.MIHOMO && type in setOf(Protocols.VLESS, Protocols.VMESS, Protocols.TROJAN) && network in setOf("ws", "httpupgrade")) {
                    error(
                        "UNSUPPORTED_TRANSPORT", "fields.${FieldKeys.NETWORK}",
                        "Mihomo v1.19.36 的 REALITY 不能与 WebSocket 组合（ws 分支不读取 reality-opts）",
                        "改用 tcp/http/grpc，或切换内核",
                    )
                }
            }
            if (ech.isNotEmpty()) {
                error("INVALID_FIELD", "fields.${FieldKeys.ECH_CONFIG}", "REALITY 与 ECH 不能同时启用", "移除其中之一")
            }
        }

        // mux
        val muxRaw = profile.field(FieldKeys.MUX).trim()
        if (muxRaw.isNotEmpty()) {
            val muxNormalized = muxRaw.lowercase()
            val off = muxNormalized in setOf("none", "off", "false", "0")
            if (!off) {
                if (muxNormalized !in setOf("true", "on", "1", "smux", "yamux", "h2mux")) {
                    error("INVALID_FIELD", "fields.${FieldKeys.MUX}", "多路复用协议不受支持：$muxRaw", "可用值：smux、yamux、h2mux，留空或 none 关闭")
                }
            }
        }

        // 字段级特性统一由矩阵 profileFeatureRefs 驱动（与 EngineCapabilities.profile / 生成器口径一致）
        for (ref in EngineMatrix.profileFeatureRefs(profile)) {
            feature(ref)
        }

        return out
    }

    // ------------------------------------------------------------------ 链式（节点 detour）
    private fun validateDetours(hardRefs: Set<String>): Set<String> {
        val invalidProfileIds = HashSet<String>()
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
        return invalidProfileIds
    }

    // 编辑器跳过了全局节点检查。仅按需验证规则引用的节点及其前跳，与连接时共用能力判定。
    private fun isProfileUsable(id: String): Boolean =
        invalidProfileIds?.let { id !in it } ?: isDetourTargetValid(id, forRuleEditor = true)

    private fun isDetourTargetValid(targetId: String, forRuleEditor: Boolean = false): Boolean {
        var current: String? = targetId
        val seen = HashSet<String>()
        while (current != null) {
            if (!seen.add(current)) return false
            val index = profileIndexById[current] ?: return false
            val profile = profiles[index]
            if (!profile.enabled) return false
            if (profileIssues(profile, index).any { EngineCapabilities.isError(it) }) return false
            // 完整生成时 Xray 会按实际硬引用报告失败并逐级拒绝依赖者，编辑器同样检查每一跳。
            if (forRuleEditor && engine == KernelEngine.XRAY && XrayConfigGenerator.wireGuardDetourError(profile) != null) return false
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
        ruleReferencedGroupIds: Set<String>,
    ) {
        for ((index, group) in groups.withIndex()) {
            when (group.type) {
                GroupType.FOLDER -> Unit
                GroupType.CHAIN -> if (!isDirect) validateChainGroup(group, index)
                GroupType.SELECTOR, GroupType.URL_TEST -> {
                    val referenced = group.id in referencedGroupIds ||
                        group.id in selectedGroupIds ||
                        group.id in hopGroupIds
                    // 1.0.16 追加审计：SELECTOR 组仅在「当前内核不支持规则引用选择器组」时被规则引用，
                    // 该引用必然在 rules[N].outbound 报 UNSUPPORTED_GROUP；组级错误（空组等）只是连带结果，
                    // 不能再当阻断错误（否则降级候选整体返回 null，弹窗不可达）。
                    val ruleOnlyUnsupportedSelector = group.type == GroupType.SELECTOR &&
                        group.id in ruleReferencedGroupIds &&
                        group.id !in selectedGroupIds &&
                        group.id !in hopGroupIds &&
                        EngineCapabilities.ruleSelectorGroupRef(engine).status == CapabilityStatus.UNSUPPORTED
                    validateSelectableGroup(group, index, referenced, ruleOnlyUnsupportedSelector)
                }
            }
        }
    }

    private fun validateSelectableGroup(
        group: ProxyGroup,
        index: Int,
        referenced: Boolean,
        ruleOnlyUnsupportedSelector: Boolean = false,
    ) {
        val path = "groups[$index]"
        val key = if (group.type == GroupType.SELECTOR) "feature.selector_group" else "feature.urltest_group"
        val cap = EngineCapabilities.capability(engine, key)
        when (cap.status) {
            CapabilityStatus.UNSUPPORTED -> {
                if (referenced && !ruleOnlyUnsupportedSelector) {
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
        // URL_TEST 组参数校验与三个生成器同一实现（[GroupParamRules]：上下限 + testUrl 格式）。
        // 被规则/选中项引用的组参数错误是 error；未被引用的组只给 warning 并跳过，不阻断整条连接生成。
        for (problem in GroupParamRules.validate(group)) {
            val problemPath = "$path.${problem.field}"
            if (referenced && !ruleOnlyUnsupportedSelector) {
                addError("INVALID_FIELD", problemPath, problem.message, problem.hint)
            } else {
                addWarning(
                    "GROUP_PARAM_INVALID",
                    problemPath,
                    problem.message + GroupParamRules.UNREFERENCED_NOTE,
                    problem.hint,
                )
            }
        }
        if (!hasSupportedMember(group.id)) {
            if (referenced && !ruleOnlyUnsupportedSelector) {
                addError("EMPTY_GROUP", path, "分组「${safeName(group.name)}」没有当前内核可用的成员，但被规则或选中项引用", "向分组添加可用节点，或把规则/选中项改到其他出站")
            } else {
                addWarning("EMPTY_GROUP_SKIPPED", path, "分组「${safeName(group.name)}」没有可用成员，已跳过")
            }
        }
    }

    private fun validateChainGroup(group: ProxyGroup, index: Int, reportMembers: Boolean = true) {
        val path = "groups[$index]"
        fun fail(code: String, memberPath: String, message: String, hint: String = "") {
            if (reportMembers) addError(code, memberPath, message, hint)
            if (!chainProblems.containsKey(group.id)) chainProblems[group.id] = message
        }
        if (group.members.isEmpty()) {
            fail("EMPTY_GROUP", "$path.members", "链式分组「${safeName(group.name)}」没有任何跳", "在链式代理编辑器里按首跳→末跳顺序添加节点/分组")
            return
        }
        if (group.members.size < 2) {
            fail("CHAIN_TOO_SHORT", "$path.members", "链式分组「${safeName(group.name)}」至少需要两跳", "添加节点跳")
        }
        val seen = HashSet<Pair<String, GroupType?>>()
        for ((memberIndex, rawMember) in group.members.withIndex()) {
            val memberPath = "$path.members[$memberIndex]"
            val memberId = rawMember.trim()
            if (memberId.isEmpty()) {
                fail("CHAIN_NOT_READY", memberPath, "链式分组存在空的成员 id", "在链式代理编辑器里补充该跳")
                continue
            }
            val parsed = parseChainMember(rawMember)
            if (parsed == null) {
                fail("CHAIN_NOT_READY", memberPath, "链式分组引用的节点/分组不存在（${safeName(memberId)}）", "在链式代理编辑器里重新选择这一跳")
                continue
            }
            if (!seen.add(parsed)) {
                fail("CHAIN_DUPLICATE", memberPath, "链式分组重复引用同一跳（${safeName(memberId)}）", "删除重复的跳；同一跳不能在一条链中出现两次")
            }
            val refId = parsed.first
            val groupType = parsed.second
            if (groupType == null) {
                val profileIndex = profileIndexById[refId] ?: continue
                val profile = profiles[profileIndex]
                if (!profile.enabled) {
                    fail("CHAIN_NOT_READY", memberPath, "链式分组引用的节点「${safeName(profile)}」已被禁用", "启用该节点或移除这一跳")
                    continue
                }
                val issue = profileIssues(profile, profileIndex).firstOrNull { EngineCapabilities.isError(it) }
                if (issue != null) {
                    fail(issue.code, memberPath, "链式分组的节点「${safeName(profile)}」在 ${engine.wire} 下不可用：${issue.message}", issue.hint)
                } else if (engine == KernelEngine.SING_BOX && Protocols.isEndpoint(profile.type.lowercase())) {
                    fail("CHAIN_HOP_UNSUPPORTED", memberPath, "sing-box 不支持 WireGuard 等端点作为链式跳", "改用普通出站节点")
                } else if (engine == KernelEngine.XRAY && memberIndex > 0 && profile.type.equals(Protocols.WIREGUARD, true)) {
                    fail("CHAIN_HOP_UNSUPPORTED", memberPath, "Xray WireGuard 出站无法通过前跳拨号", "把 WireGuard 移到首跳或更换节点")
                } else if (!profile.detourProfileId.isNullOrBlank()) {
                    fail("CHAIN_HOP_DETOUR_CONFLICT", memberPath, "链式跳「${safeName(profile)}」已设置前置代理", "移除该节点的前置代理或更换链式跳")
                } else if (!isProfileUsable(profile.id)) {
                    fail("CHAIN_NOT_READY", memberPath, "链式分组的节点「${safeName(profile)}」链式代理无效或不可用", "修正或移除该节点的链式代理设置")
                }
                continue
            }
            val groupIndex = groupIndexById[refId]
            if (groupIndex != null) {
                val member = groups[groupIndex]
                val hopCap = EngineCapabilities.chainHopGroup(engine)
                when {
                    member.type == GroupType.FOLDER -> {
                        fail("GROUP_NOT_OUTBOUND", memberPath, "分组「${safeName(member.name)}」是普通文件夹，不能作为链式跳", "改用具体节点")
                        continue
                    }
                    hopCap.status == CapabilityStatus.UNSUPPORTED -> {
                        fail("UNSUPPORTED_CHAIN", memberPath, "链式跳不能引用分组「${safeName(member.name)}」：${hopCap.detail}", "把该跳改为具体节点")
                        continue
                    }
                    memberIndex != 0 -> {
                        fail("UNSUPPORTED_CHAIN", memberPath, "分组「${safeName(member.name)}」只能作为首跳", "把分组移到首跳或改用具体节点")
                        continue
                    }
                    reportMembers && hopCap.status == CapabilityStatus.PARTIAL -> addWarning(
                        EngineCapabilities.CODE_PARTIAL_FEATURE, memberPath,
                        "链式跳引用分组「${safeName(member.name)}」在 ${engine.wire} 下部分支持：${hopCap.detail}",
                        hintFor("feature.chain_hop_group"),
                    )
                }
                if (member.type == GroupType.CHAIN) {
                    if (group.id in chainCycleGroups && member.id in chainCycleGroups) {
                        fail("CHAIN_CYCLE", memberPath, "链式分组「${safeName(group.name)}」引用的链式分组「${safeName(member.name)}」形成环", "删除造成环的成员")
                    }
                } else if (!hasSupportedMember(member.id)) {
                    fail("CHAIN_NOT_READY", memberPath, "链式跳引用的分组「${safeName(member.name)}」没有当前内核可用的成员", "向该分组添加可用节点")
                }
                continue
            }
            fail("CHAIN_NOT_READY", memberPath, "链式分组引用的节点/分组不存在（${safeName(memberId)}）", "在链式代理编辑器里重新选择这一跳")
        }
    }

    // 只有首跳可引用分组。沿首跳逐层检查，避免深层导入链和循环引用耗尽调用栈。
    private fun ruleChainProblem(start: Int): String? {
        var index = start
        val visited = HashSet<String>()
        while (true) {
            val group = groups[index]
            if (!visited.add(group.id)) return "链式分组「${safeName(group.name)}」形成环"
            if (invalidProfileIds == null) validateChainGroup(group, index, reportMembers = false)
            chainProblems[group.id]?.let { return it }
            val first = group.members.firstOrNull()?.let(::parseChainMember) ?: return null
            if (first.second != GroupType.CHAIN) return null
            index = groupIndexById.getValue(first.first)
        }
    }

    private fun hasSupportedMember(groupId: String): Boolean {
        for ((index, profile) in profiles.withIndex()) {
            if (!profile.enabled) continue
            if (profile.groupId != groupId) continue
            if (profileIndexById[profile.id] != index) continue
            if (isProfileUsable(profile.id)) return true
        }
        return false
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
                    val parsed = parseChainMember(rawMember) ?: continue
                    val memberId = parsed.first
                    if (parsed.second != GroupType.CHAIN) continue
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
    private val appWireGuard = AppRouteWireGuard(request, engine, ::isProfileUsable)

    private fun validateRules() {
        for ((index, rule) in rules.withIndex()) {
            if (!rule.enabled) continue
            validateRule(rule, "rules[$index]")
        }
    }

    /**
     * 单条规则校验（与编辑器保存前 [EngineCapabilities.rulePreflight] 共用）：
     * - RULE 模式：error 阻断生成（fail-closed）；
     * - 非 RULE 模式（GLOBAL / DIRECT）：规则本次不生效，但预检仍执行，所有 error 降级为
     *   warning（RULE_DEGRADED_INACTIVE），不阻断当前连接；
     * - 按应用规则要求 TUN 和可用的连接归属查询，直连保留在原路由顺序中。
     */
    private fun validateRule(rule: RouteRule, path: String) {
        val blocked = isRuleMode
        fun ruleError(code: String, at: String, message: String, hint: String = "") {
            if (blocked) {
                addError(code, at, message, hint)
            } else {
                addWarning(
                    "RULE_DEGRADED_INACTIVE", at,
                    "当前不是规则模式（该规则本次不生效）；切到规则模式后会报错：$message",
                    hint,
                )
            }
        }
        val values = RuleValues.split(rule.type, rule.value)
        if (values.isEmpty()) {
            ruleError("INVALID_RULE", "$path.value", "规则值为空", "填写域名、IP、端口等匹配值")
            return
        }
        if (engine == KernelEngine.MIHOMO && rule.type == RuleType.DOMAIN_REGEX && values.any { ',' in it }) {
            ruleError("INVALID_RULE", "$path.value", "Mihomo 的规则使用逗号分隔字段，不能安全表示含逗号的 DOMAIN-REGEX", "改写为不含逗号的等价正则，或使用 sing-box/Xray")
        }
        val ruleCap = EngineCapabilities.ruleType(engine, rule.type)
        AppRouteValidation.error(request, rule, path)?.let { ruleError(it.code, it.path, it.message, it.hint) }
        val outboundRef = rule.outbound.trim()
        when {
            ruleCap.status == CapabilityStatus.UNSUPPORTED -> {
                val message = "规则类型 ${rule.type} 在 ${engine.wire} 下不支持：${ruleCap.detail}"
                ruleError("UNSUPPORTED_RULE", "$path.type", message, "改用其他规则类型，或为该规则切换内核")
            }
            ruleCap.status == CapabilityStatus.PARTIAL -> addWarning(
                EngineCapabilities.CODE_PARTIAL_FEATURE, "$path.type",
                "规则类型 ${rule.type} 在 ${engine.wire} 下部分支持：${ruleCap.detail}",
                "确认生成器已按矩阵说明映射该规则",
            )
        }
        if (rule.invert) {
            val invertCap = EngineCapabilities.ruleInvert(engine)
            when (invertCap.status) {
                CapabilityStatus.UNSUPPORTED -> ruleError(
                    "UNSUPPORTED_RULE", "$path.invert",
                    "当前内核不支持规则取反：${invertCap.detail}",
                    "关闭取反，或把语义展开为显式规则",
                )
                CapabilityStatus.PARTIAL -> addWarning(EngineCapabilities.CODE_PARTIAL_FEATURE, "$path.invert", "规则取反在当前内核下部分支持：${invertCap.detail}")
                CapabilityStatus.SUPPORTED -> Unit
            }
        }
        if (ruleCap.status != CapabilityStatus.UNSUPPORTED) {
            validateRuleValues(rule, values, path) { code, at, message, hint -> ruleError(code, at, message, hint) }
        }
        validateRuleOutbound(rule.outbound, "$path.outbound") { code, at, message, hint -> ruleError(code, at, message, hint) }
        appWireGuard.warning(rule, path)?.let(::add)
        // FakeIP 开启时，当前内核的 FakeIP 段不能被用户 IP-CIDR 规则指向 DIRECT：
        // 假 IP 正式映射前/记录缺失时直连会失败或泄漏，必须先经 sniffing 还原域名。
        // 仅按当前内核段判断（sing-box/Mihomo: 198.18/15 + fc00::/18；Xray: 198.18/15 + 2001:2::/48），
        // 且仅在 FakeIP 开启时判断（关闭 FakeIP 时 IP-CIDR 针对真实 IP）。
        if (rule.type == RuleType.IP_CIDR && !isDirect &&
            outboundRef == OutboundRefs.DIRECT &&
            settings.dns.fakeIp
        ) {
            val ipv6On = settings.ipv6Mode != Ipv6Mode.DISABLED
            val conflict = values.any {
                FakeIpRangeGuard.conflictsWithFakeIpRange(it, engine, true, ipv6On, rule.invert)
            }
            if (conflict && !rule.invert) {
                ruleError(
                    "FAKEIP_RANGE_DIRECT", "$path.value",
                    "用户 IP-CIDR 规则命中当前内核 FakeIP 段且出站为 direct；FakeIP 连接必须经 sniffing 还原域名后路由，不能直接直连假 IP",
                    "把该规则改为域名/geosite/geoip 规则，或关闭 FakeIP 后使用真实 IP/CIDR 规则",
                )
            } else if (conflict && rule.invert) {
                addWarning(
                    "FAKEIP_RANGE_DIRECT_INVERT", "$path.value",
                    "取反的 IP-CIDR 规则补集覆盖 FakeIP 段；FakeIP 段兜底 reject 排在用户规则之前会优先拒绝假 IP",
                    "建议显式排除 FakeIP 段，或改用域名规则",
                )
            }
        }
    }

    private fun validateRuleValues(
        rule: RouteRule,
        values: List<String>,
        path: String,
        error: (String, String, String, String) -> Unit,
    ) {
        when (rule.type) {
            RuleType.DOMAIN, RuleType.DOMAIN_SUFFIX, RuleType.DOMAIN_KEYWORD,
            RuleType.PACKAGE, RuleType.INBOUND -> for (value in values) {
                val message = RuleValues.formatError(rule.type, value) ?: continue
                error("INVALID_RULE", "$path.value", message, "格式示例：域名 example.com、包名 com.example.app、入站 tun-in / mixed-in")
                return
            }
            RuleType.DOMAIN_REGEX -> for (value in values) {
                val message = RuleValues.regexError(value) ?: continue
                error("INVALID_RULE", "$path.value", message, "只接受 RE2 子集；每条正则写一行（正则内的逗号不会被拆分）")
                return
            }
            RuleType.IP_CIDR -> for (value in values) {
                if (!isValidIpOrCidr(value)) {
                    error("INVALID_RULE", "$path.value", "IP CIDR 格式非法", "示例：192.168.1.0/24 或 2001:db8::/32")
                    return
                }
            }
            RuleType.PORT -> for (value in values) {
                val message = RuleValues.portError(value) ?: continue
                error("INVALID_RULE", "$path.value", message, "示例：80,443,8000-9000（端口范围 1..65535）")
                return
            }
            RuleType.UID -> for (value in values) {
                val uid = value.toLongOrNull()
                if (uid == null || uid !in 0..Int.MAX_VALUE.toLong()) {
                    error("INVALID_RULE", "$path.value", "UID 必须是 0 到 2147483647 的整数", "")
                    return
                }
            }
            RuleType.PROTOCOL -> {
                val allowed = EngineMatrix.protocolRuleValues(engine)
                if (allowed.isNotEmpty()) {
                    val badValues = values.map { it.lowercase() }.filter { it !in allowed }
                    if (badValues.isNotEmpty()) {
                        error(
                            "INVALID_RULE", "$path.value",
                            "协议规则值不受支持：${badValues.joinToString()}",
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
                        error("INVALID_RULE", "$path.value", "规则集名称非法（只允许字母、数字与 !@._-）", "示例：cn、geolocation-!cn、gfw、category-ads-all")
                        continue
                    }
                    if (engine == KernelEngine.SING_BOX) {
                        if (definition.tag !in request.availableRuleSets) {
                            error(
                                "RULESET_MISSING", "$path.value",
                                "规则集 ${definition.tag} 尚未缓存，无法生成使用该规则集的规则",
                                "先在「规则集」页面更新/下载该规则集，或删除这条规则",
                            )
                        }
                    } else if (!request.geoDataAvailable) {
                        error(
                            "GEODATA_MISSING", "$path.value",
                            "GEOSITE/GEOIP 规则需要随包离线 geosite.dat/geoip.dat，当前 geodata 缺失或损坏",
                            "打开 设置 → GeoIP/GeoSite 数据 一键下载更新后再保存/连接",
                        )
                    }
                }
            }
            else -> Unit
        }
    }

    private fun validateRuleOutbound(raw: String, path: String, error: (String, String, String, String) -> Unit) {
        val ref = raw.trim()
        when {
            ref.isEmpty() -> error("MISSING_OUTBOUND", path, "规则出站为空", "选择 direct/代理/具体节点或分组")
            ref == OutboundRefs.DIRECT || ref == OutboundRefs.BLOCK -> Unit
            ref == OutboundRefs.PROXY -> {
                // 完整校验由 resolveSelection 检查。编辑器允许先建规则再选节点。
                if (invalidProfileIds != null) return
                val id = request.selectedProfileId?.trim()?.takeIf { it.isNotEmpty() } ?: return
                if (id in profileIndexById) {
                    validateProfileOutbound(id, path, error)
                } else {
                    validateGroupOutbound(id, path, error, selected = true)
                }
            }
            ref == OutboundRefs.DNS -> {
                val cap = EngineCapabilities.ruleOutboundDns(engine)
                when (cap.status) {
                    CapabilityStatus.SUPPORTED -> Unit
                    CapabilityStatus.PARTIAL -> addWarning(
                        EngineCapabilities.CODE_PARTIAL_FEATURE, path,
                        "规则出站 dns 在 ${engine.wire} 下部分支持：${cap.detail}",
                        hintFor("rule.outbound_dns"),
                    )
                    CapabilityStatus.UNSUPPORTED -> error(
                        "UNSUPPORTED_RULE", path,
                        "${engine.wire} 不支持规则出站 dns（hijack-dns）：${cap.detail}",
                        "把该规则改为直连/代理，或改用 DNS 模块配置",
                    )
                }
            }
            OutboundRefs.isProfile(ref) -> validateProfileOutbound(OutboundRefs.profileId(ref), path, error)
            OutboundRefs.isGroup(ref) -> validateGroupOutbound(OutboundRefs.groupId(ref), path, error)
            else -> error("MISSING_OUTBOUND", path, "规则引用了未知的出站", "可选：direct、block、proxy、dns、profile:<节点>、group:<分组>")
        }
    }

    private fun validateProfileOutbound(id: String, path: String, error: (String, String, String, String) -> Unit) {
        val index = profileIndexById[id]
        if (index == null) {
            error("MISSING_OUTBOUND", path, "规则引用的节点不存在", "把规则指向一个可用节点/分组，或删除该规则")
            return
        }
        val profile = profiles[index]
        if (!profile.enabled) {
            error("MISSING_OUTBOUND", path, "规则引用的节点「${safeName(profile)}」已被禁用", "启用该节点或修改规则出站")
            return
        }
        if (!isProfileUsable(id)) {
            val reason = profileIssues(profile, index).firstOrNull { EngineCapabilities.isError(it) }?.message
                ?: if (engine == KernelEngine.XRAY) XrayConfigGenerator.wireGuardDetourError(profile) else null
            error(
                "MISSING_OUTBOUND", path,
                "规则引用的节点「${safeName(profile)}」在当前内核不可用：${reason ?: "链式代理无效或配置不完整"}",
                "把规则指向一个可用节点/分组，或切换内核",
            )
        }
    }

    private fun validateGroupOutbound(
        id: String,
        path: String,
        error: (String, String, String, String) -> Unit,
        selected: Boolean = false,
    ) {
        val index = groupIndexById[id]
        if (index == null) {
            error("MISSING_OUTBOUND", path, "规则引用的分组不存在", "重新选择规则出站")
            return
        }
        val group = groups[index]
        when (group.type) {
            GroupType.FOLDER -> error(
                "GROUP_NOT_OUTBOUND", path,
                "分组「${safeName(group.name)}」是普通文件夹，不能作为规则出站",
                "把该分组类型改为「选择组」或「自动测速组」，或让规则指向具体节点",
            )
            GroupType.CHAIN -> {
                val problem = ruleChainProblem(index)
                if (problem != null) {
                    error("CHAIN_NOT_READY", path, "链式分组「${safeName(group.name)}」尚未就绪：$problem", "在链式代理编辑器中选择可用的跳并重新生成配置")
                } else if (EngineCapabilities.chain(engine).status == CapabilityStatus.UNSUPPORTED) {
                    error("UNSUPPORTED_CHAIN", path, "链式分组「${safeName(group.name)}」在当前内核不支持", "改用具体节点")
                }
            }
            GroupType.SELECTOR -> {
                val cap = if (selected) EngineCapabilities.group(engine, group) else EngineCapabilities.ruleSelectorGroupRef(engine)
                when (cap.status) {
                    CapabilityStatus.UNSUPPORTED -> {
                        error(
                            "UNSUPPORTED_GROUP", path,
                            "规则引用的分组「${safeName(group.name)}」在当前内核不支持：${cap.detail}",
                            "把规则固定到具体节点，或切换内核",
                        )
                        // 1.0.16 追加审计：根因已是「规则不能引用选择器分组」；不再叠加「成员为空」
                        // 的非能力码 MISSING_OUTBOUND（会让 RuleDegradePolicy 整体返回 null，弹窗不可达）。
                        return
                    }
                    CapabilityStatus.PARTIAL -> addWarning(
                        EngineCapabilities.CODE_PARTIAL_FEATURE, path,
                        "规则引用的分组「${safeName(group.name)}」：${cap.detail}", hintFor("feature.selector_group"),
                    )
                    CapabilityStatus.SUPPORTED -> Unit
                }
                if (!hasSupportedMember(group.id)) {
                    error("MISSING_OUTBOUND", path, "规则引用的分组「${safeName(group.name)}」没有当前内核可用的成员", "向该分组添加可用节点")
                }
            }
            GroupType.URL_TEST -> {
                val cap = EngineCapabilities.group(engine, group)
                when (cap.status) {
                    CapabilityStatus.UNSUPPORTED -> error("UNSUPPORTED_GROUP", path, "规则引用的分组「${safeName(group.name)}」在当前内核不支持：${cap.detail}", "改用具体节点/分组")
                    CapabilityStatus.PARTIAL -> addWarning(EngineCapabilities.CODE_PARTIAL_FEATURE, path, "规则引用的分组「${safeName(group.name)}」：${cap.detail}", hintFor("feature.urltest_group"))
                    CapabilityStatus.SUPPORTED -> Unit
                }
                if (!hasSupportedMember(group.id)) {
                    error("MISSING_OUTBOUND", path, "规则引用的分组「${safeName(group.name)}」没有当前内核可用的成员", "向该分组添加可用节点")
                }
            }
        }
    }

    // ------------------------------------------------------------------ 本地监听（lanShare / localMixed）
    /**
     * 1.0.16 #4：lanShare 开启但 localMixed 关闭（无本地监听）不能静默成功。
     * 三核（sing-box/Mihomo/Xray）统一 WARN「lanShare 开启但本地入站未启用，无本地监听」，不阻断生成。
     */
    private fun validateLanShare() {
        EngineCapabilities.lanShareNoInboundWarning(settings)?.let { add(it) }
        EngineCapabilities.unauthenticatedMixedWarning(settings)?.let { add(it) }
        EngineCapabilities.missingProxyOnlyInboundError(settings)?.let { add(it) }
    }

    // ------------------------------------------------------------------ DNS 校验
    private fun validateDns() {
        val dns = settings.dns
        if (settings.serviceMode == ServiceMode.PROXY_ONLY) {
            addWarning(
                "PROXY_ONLY_SYSTEM_DNS", "settings.serviceMode",
                "仅代理模式不接管系统 DNS：应用/系统的 DNS 查询可能绕过代理直连（不会走 hijack-dns）",
                "需要 DNS 防泄漏时使用 VPN 模式，或手动把系统/应用 DNS 指向本地入站",
            )
        }
        // 与生成器共用 resolvedIpv6 后的冲突检查：AUTO+无 IPv6+IPV6_ONLY 等组合必须显式报错/警告。
        if (settings.ipv6Mode == Ipv6Mode.DISABLED) {
            if (dns.strategy == IpStrategy.IPV6_ONLY) {
                addError(
                    "IPV6_STRATEGY_CONFLICT", "settings.dns.strategy",
                    "IPv6 已关闭（DISABLED 或 AUTO 解析为关闭），但 DNS 策略为仅 IPv6，无法生成/解析",
                    "把 DNS 策略改为 IPV4_ONLY / PREFER_IPV4，或开启 IPv6",
                )
            } else if (dns.strategy == IpStrategy.PREFER_IPV6) {
                addWarning(
                    "IPV6_STRATEGY_CONFLICT", "settings.dns.strategy",
                    "IPv6 已关闭，DNS 策略 PREFER_IPV6 将按 IPv4 处理（AAAA 被抑制）",
                    "改用 PREFER_IPV4，或开启 IPv6",
                )
            }
        }
        if (settings.routeMode == RouteMode.GLOBAL && settings.bypassCn) {
            addWarning(
                "DNS_GLOBAL_IGNORED", "settings.bypassCn",
                "GLOBAL 模式不应用绕过大陆的国内 DNS 直连规则（DNS 规则只按用户规则与 final 生效）",
                "需要国内域名走直连 DNS 时切换到「规则」模式",
            )
        }
        if (isDirect) {
            validateDnsServer(dns.direct, "settings.dns.direct")
            if (!dns.cache) checkDnsCapability("dns.cache_disable", "settings.dns.cache", "关闭 DNS 缓存")
            // DIRECT 模式下逐项警告被忽略的 DNS 设置（不静默丢弃）。
            if (dns.rules.any { it.enabled }) {
                addWarning("DNS_IGNORED_DIRECT", "settings.dns.rules", "直连模式忽略自定义 DNS 规则（统一走直连 DNS）", "需要自定义 DNS 规则时切换到「规则」模式")
            }
            addWarning("DNS_IGNORED_DIRECT", "settings.dns.remote", "直连模式忽略远程 DNS 服务器设置（只使用直连 DNS）", "切换回「规则/全局」模式后生效")
            addWarning("DNS_IGNORED_DIRECT", "settings.dns.finalTarget", "直连模式忽略 DNS final 设置（固定使用直连 DNS）", "切换回「规则/全局」模式后生效")
            if (dns.resolveProxyDomainsVia == DnsTarget.REMOTE) {
                addWarning("DNS_IGNORED_DIRECT", "settings.dns.resolveProxyDomainsVia", "直连模式忽略 resolveProxyDomainsVia 设置", "切换回「规则/全局」模式后生效")
            }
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
            if (rule.type == DnsRuleType.DOMAIN_KEYWORD && values.any { !DnsServerRules.isSafeDnsKeyword(it) }) {
                addError(
                    "INVALID_RULE", "$path.value",
                    "DNS 关键字不能以 geosite:/regexp:/domain: 等规则前缀开头（防止把关键字注入成其他匹配器）",
                    "只填写普通关键字，如 ads",
                )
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
                    if (engine == KernelEngine.SING_BOX) {
                        if (definition.tag !in request.availableRuleSets) {
                            addError(
                                "RULESET_MISSING", "$path.value",
                                "规则集 ${definition.tag} 尚未缓存，无法生成该 DNS 规则",
                                "先在「规则集」页面更新/下载该规则集，或删除这条 DNS 规则",
                            )
                        }
                    } else if (!request.geoDataAvailable) {
                        addError(
                            "GEODATA_MISSING", "$path.value",
                            "DNS GEOSITE 规则需要随包离线 geosite.dat，当前 geodata 缺失或损坏",
                            "打开 设置 → GeoIP/GeoSite 数据 一键下载更新后再保存/连接",
                        )
                    }
                }
            }
        }
    }

    private fun validateDnsServer(config: DnsServerConfig, path: String) {
        if (config.host.isNotBlank() && !DnsServerRules.isValidHost(config.host)) {
            addError("INVALID_FIELD", "$path.host", "DNS 服务器地址包含非法字符或格式错误", "只填写 IP 或域名，不要包含空白、/、?、# 等字符")
        }
        if (!DnsServerRules.isValidPort(config.port)) {
            addError("INVALID_PORT", "$path.port", "DNS 端口必须在 0 到 65535 之间", "0 表示使用协议默认端口")
        }
        if (config.protocol == DnsProtocol.HTTPS && DnsServerRules.normalizePath(config.path) == null) {
            addError("INVALID_FIELD", "$path.path", "DoH path 不能包含空白、控制字符或查询串", "示例：/dns-query")
        }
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
