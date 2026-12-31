package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsDetour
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
import com.yuybox.core.model.PrettyJson
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.isPositiveDuration
import com.yuybox.core.model.normalizeHopInterval
import java.net.InetAddress
import java.net.URI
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
import java.io.File

/**
 * sing-box 1.14.12 配置生成器。
 *
 * 设计要点：
 * - 生成前校验，错误可定位（path 精确到字段），错误信息里不出现任何凭据值；
 * - 出站/端点 tag 全局唯一，规则引用不存在的出站会在生成阶段拦截（MISSING_OUTBOUND）；
 * - GLOBAL / DIRECT 模式下不输出自定义路由规则（界面会明确提示规则不生效）；
 * - 规则集只引用本地已缓存文件，未下载的规则集对应规则被跳过并产生警告；
 * - 纯 JVM 实现，可在单元测试与 Android 后台线程中调用。
 */
object ConfigGenerator {
    fun generate(request: ConfigRequest): ConfigResult = Generator(request).build()

    fun validate(request: ConfigRequest): List<ConfigMessage> = when (val result = generate(request)) {
        is ConfigResult.Failure -> result.errors
        is ConfigResult.Success -> emptyList()
    }
}

private class Generator(private val request: ConfigRequest) {
    private val settings: AppSettings = request.settings.resolvedIpv6(request.platform.ipv6Available)
    private val profiles: List<ProxyProfile> = request.profiles
    private val groups: List<ProxyGroup> = request.groups
    private val rules: List<RouteRule> = request.rules

    private val errors = LinkedHashMap<String, ConfigMessage>()
    private val warnings = LinkedHashMap<String, ConfigMessage>()
    private val probe = request.routeProbeListener { addError(it.code, it.path, it.message) }
    private val usedRuleSets = LinkedHashMap<String, RuleSetFile>()

    private val profileIndexById = HashMap<String, Int>()
    private val groupIndexById = HashMap<String, Int>()
    private val firstGroupIdByName = HashMap<String, Int>()
    /** 未被引用且参数无效的 URL_TEST 组 id（已给 warning，生成时跳过该组出站）。 */
    private val invalidGroupIds = HashSet<String>()

    private data class BuiltProfile(
        val profile: ProxyProfile,
        val tag: String,
        val isEndpoint: Boolean,
        val detourTargetId: String?,
    )

    private data class BuiltGroup(
        val group: ProxyGroup,
        val tag: String,
        val type: String,
        val memberTags: List<String>,
        val defaultTag: String?,
    )

    private enum class ChainHopKind { PROFILE, GROUP }

    /** 展平前的链跳：节点 id 或分组 id，[path] 指向 members 中原始位置。 */
    private data class ChainHopDescriptor(
        val kind: ChainHopKind,
        val id: String,
        val path: String,
    )

    /** 展平后的链跳：节点跳是独立合成出站（[tag]），分组跳直接复用分组出站 tag。 */
    private data class BuiltChainHop(
        val kind: ChainHopKind,
        val id: String,
        val tag: String,
        /** 仅节点跳使用：合成出站的 detour 目标（首跳为 null）。 */
        val detourTag: String?,
    )

    private data class BuiltChain(
        val group: ProxyGroup,
        val hops: List<BuiltChainHop>,
        val hopTags: List<String>,
        val lastTag: String,
    )

    private val generatedProfiles = LinkedHashMap<String, BuiltProfile>()
    private val failedProfiles = LinkedHashMap<String, ConfigMessage>()
    private val generatedGroups = LinkedHashMap<String, BuiltGroup>()
    private val generatedChains = LinkedHashMap<String, BuiltChain>()
    private val chainOutbounds = LinkedHashMap<String, JsonObject>()
    private val failedChains = HashSet<String>()
    private var selected: ProxyProfile? = null
    private var selectedIndex: Int = -1
    /** 选中项是 CHAIN 组 id 时的链组 id（不是节点）。 */
    private var selectedChainId: String? = null
    /** 选中项是 SELECTOR / URL_TEST 组 id 时直接作为最终出站（三内核一致支持）。 */
    private var selectedGroupId: String? = null
    private var finalTag: String = ""
    private var finalGroupId: String? = null

    private val routeMode: RouteMode get() = settings.routeMode
    private val isRuleMode: Boolean get() = routeMode == RouteMode.RULE
    private val isDirectMode: Boolean get() = routeMode == RouteMode.DIRECT
    private val ipv6Enabled: Boolean get() = settings.ipv6Mode != Ipv6Mode.DISABLED

    // ------------------------------------------------------------------ 基础工具
    private fun addError(code: String, path: String, message: String, hint: String = "") {
        val key = "$code|$path|$message"
        errors.putIfAbsent(key, ConfigMessage(code, path, message, hint))
    }

    private fun addWarning(code: String, path: String, message: String, hint: String = "") {
        val key = "$code|$path|$message"
        warnings.putIfAbsent(key, ConfigMessage(code, path, message, hint))
    }

    private fun profilePath(index: Int): String = "profiles[$index]"

    private fun profilePathById(id: String): String {
        val index = profileIndexById[id]
        return if (index != null) "profiles[$index]" else "profiles[id=$id]"
    }

    private fun groupPath(index: Int): String = "groups[$index]"

    private fun profileTag(id: String): String =
        "p_" + id.filter { it.isLetterOrDigit() || it == '_' }

    private fun groupTag(id: String): String =
        "g_" + id.filter { it.isLetterOrDigit() || it == '_' }

    private fun splitValues(raw: String): List<String> =
        raw.split(',', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }

    // ------------------------------------------------------------------ 入口
    fun build(): ConfigResult {
        indexEntities()
        validateSettings()
        validateGroups()
        resolveSelection()

        val hardReferencedIds = LinkedHashSet<String>()
        selected?.let { if (!isDirectMode) hardReferencedIds += it.id }
        selectedGroupId?.let { gid ->
            profiles.filter { it.enabled && it.groupId == gid }.forEach { hardReferencedIds += it.id }
        }
        if (isRuleMode) {
            for (rule in rules) {
                if (!rule.enabled) continue
                if (OutboundRefs.isProfile(rule.outbound)) hardReferencedIds += OutboundRefs.profileId(rule.outbound)
            }
        }
        // 被选中或被规则引用的链整链都是硬引用：任何一跳失效、成环、重复都必须报错，
        // 并且该链的节点跳也视为硬引用，节点自身校验失败时不能降级为警告。
        val hardChainIds = collectHardChainIds()
        for (chainId in hardChainIds) collectChainProfileIds(chainId, HashSet(), hardReferencedIds)

        validateAllProfiles(hardReferencedIds)
        resolveDetours(hardReferencedIds)
        buildGeneratedProfiles(hardReferencedIds)
        resolveFinalTag()
        buildGroups()
        if (selectedGroupId != null) {
            val built = generatedGroups[selectedGroupId]
            if (built != null) {
                finalTag = built.tag
                finalGroupId = built.group.id
            }
        }
        buildChains(hardChainIds)
        if (selectedChainId != null) {
            val built = generatedChains[selectedChainId]
            if (built != null) {
                finalTag = built.lastTag
                finalGroupId = built.group.id
            }
        }
        // 1.0.16：final 出站必须真实存在。任何被跳过的分组/链都不能让 route.final 悬空到不存在的 tag
        // （悬空 final 会让 sing-box 直接拒绝加载配置；这里在生成阶段整份报错，绝不输出坏配置）。
        val knownOutboundTags = HashSet<String>()
        knownOutboundTags += "direct"
        knownOutboundTags += "block"
        generatedProfiles.values.forEach { knownOutboundTags += it.tag }
        generatedGroups.values.forEach { knownOutboundTags += it.tag }
        generatedChains.values.forEach { knownOutboundTags += it.lastTag }
        knownOutboundTags += chainOutbounds.keys
        if (!isDirectMode && FinalTagGuard.danglingFinal(finalTag, knownOutboundTags)) {
            addError(
                "FINAL_OUTBOUND_MISSING",
                "selectedProfileId",
                "默认出站「$finalTag」不存在（所属分组/链被跳过或未生成出站），拒绝生成 final 指向不存在出站的配置",
                "修复选中节点所属分组/链的配置，或改选可用节点 / 直连模式",
            )
        }
        // 全局/直连模式下用户路由规则不生效：绝不能静默忽略，必须产生 warning（UI 横幅另有明示）。
        if (!isRuleMode) {
            val enabledRules = rules.count { it.enabled }
            if (enabledRules > 0) {
                addWarning(
                    "RULES_IGNORED_ROUTE_MODE",
                    "rules",
                    "当前为${if (isDirectMode) "直连" else "全局"}模式：$enabledRules 条已启用的自定义路由规则不会生效",
                    "切换到「规则」模式后这些规则才会参与匹配",
                )
            }
        }
        val routeRules = if (isRuleMode) buildRouteRules() else emptyList()
        // 先生成规则 JSON：这一步会登记路由规则用到的规则集（与 DNS 规则共用 usedRuleSets）。
        val ruleJsons = buildRuleJsons(routeRules)
        val dns = buildDns()
        val inbounds = buildInbounds()
        val outbounds = buildOutbounds(routeRules)
        val ruleSetFiles = usedRuleSets.values.sortedBy { it.tag }

        if (errors.isNotEmpty()) {
            return ConfigResult.Failure(errors.values.toList())
        }
        if (finalTag.isBlank()) {
            return ConfigResult.Failure(
                listOf(
                    ConfigMessage(
                        "NO_ACTIVE_PROFILE",
                        "selectedProfileId",
                        "没有可用的选中节点，无法确定默认出站",
                        "请先选择一个可用节点，或把路由模式切换为「直连」",
                    ),
                ),
            )
        }
        val root = buildJsonObject {
            put("log", buildJsonObject {
                put("level", settings.logLevel.wire)
                put("timestamp", true)
            })
            put("dns", dns)
            put("inbounds", inbounds)
            put("outbounds", outbounds)
            val endpoints = buildEndpoints()
            if (endpoints.isNotEmpty()) put("endpoints", endpoints)
            put("route", buildRoute(ruleJsons, ruleSetFiles))
            val experimental = buildExperimental()
            if (experimental != null) put("experimental", experimental)
        }
        val json = PrettyJson.encodeToString(JsonElement.serializer(), root)
        return ConfigResult.Success(
            json = json,
            warnings = warnings.values.toList(),
            profileTags = generatedProfiles.mapValues { it.value.tag },
            groupTags = generatedGroups.mapValues { it.value.tag } +
                generatedChains.mapValues { it.value.lastTag },
            finalTag = finalTag,
            ruleSetFiles = ruleSetFiles,
            chainHopTags = generatedChains.mapValues { it.value.hopTags },
            chainHopProfiles = generatedChains.mapValues { it.value.hops.map { hop -> hop.id } },
        )
    }

    private fun indexEntities() {
        for ((index, profile) in profiles.withIndex()) {
            if (profile.id.isBlank()) {
                addError("MISSING_FIELD", profilePath(index) + ".id", "节点缺少 id", "重新创建或导入该节点")
            } else if (profileIndexById.containsKey(profile.id)) {
                addError(
                    "DUPLICATE_TAG",
                    profilePath(index) + ".id",
                    "节点 id 重复，无法生成唯一出站标签（节点「${safeName(profile)}」）",
                    "删除或重新导入重复的节点",
                )
            } else {
                profileIndexById[profile.id] = index
            }
        }
        for ((index, group) in groups.withIndex()) {
            if (group.id.isBlank()) {
                addError("MISSING_FIELD", groupPath(index) + ".id", "分组缺少 id")
            } else if (groupIndexById.containsKey(group.id)) {
                addError("DUPLICATE_TAG", groupPath(index) + ".id", "分组 id 重复（分组「${safeName(group.name)}」）")
            } else {
                groupIndexById[group.id] = index
            }
        }
    }

    private fun safeName(profile: ProxyProfile): String = safeName(profile.name.ifBlank { profile.id })

    private fun safeName(name: String): String = name.take(40).replace('\n', ' ')

    private fun validateSettings() {
        if (settings.tunMtu !in 1280..65535) {
            addError("INVALID_MTU", "settings.tunMtu", "MTU 必须在 1280 到 65535 之间（当前 ${settings.tunMtu}）", "在 TUN 设置里改回常用值 9000 或 1500")
        }
        if (settings.localMixedEnabled && settings.localSocksPort !in 1..65535) {
            addError("INVALID_PORT_SETTING", "settings.localSocksPort", "本地代理端口必须在 1 到 65535 之间", "在设置里改一个未占用的端口")
        }
        EngineCapabilities.missingProxyOnlyInboundError(settings)?.let {
            addError(it.code.removePrefix(EngineCapabilities.ERROR_CODE_PREFIX), it.path, it.message, it.hint)
        }
        // 只有真的会监听本地入站时才要求 lanShare 凭据（与 Mihomo/Xray 的 localMixedEnabled 门控一致）：
        // localMixed 关闭时没有任何本地监听，不能拿「缺少账号密码」阻断整个配置。
        if (settings.localMixedEnabled && settings.lanShareEnabled && (settings.lanUsername.isBlank() || settings.lanPassword.isBlank())) {
            addError(
                "LAN_NO_AUTH",
                "settings.lanShareEnabled",
                "局域网共享已开启但未设置用户名和密码（拒绝明文无鉴权共享）",
                "在设置里填写局域网用户名与密码，或关闭局域网共享",
            )
        }
        // 1.0.16 #4：lanShare 开启但 localMixed 关闭 → 不会生成 mixed-in 入站（无本地监听），
        // 三核统一 WARN，不阻断；文案/判定与 EngineCapabilities.lanShareNoInboundWarning 共用一份。
        EngineCapabilities.lanShareNoInboundWarning(settings)?.let {
            addWarning(it.code, it.path, it.message, it.hint)
        }
        EngineCapabilities.unauthenticatedMixedWarning(settings)?.let {
            addWarning(it.code, it.path, it.message, it.hint)
        }
        if (settings.testUrl.isNotBlank() && !isValidHttpUrl(settings.testUrl)) {
            addError(
                "INVALID_FIELD",
                "settings.testUrl",
                "全局测速地址必须是 http:// 或 https:// 开头的完整地址",
                "示例：https://www.gstatic.com/generate_204",
            )
        }
        // AUTO 经 resolvedIpv6 落到 DISABLED 后，与 DNS 策略 IPV6_ONLY 冲突必须生成期报错。
        if (settings.ipv6Mode == Ipv6Mode.DISABLED) {
            if (settings.dns.strategy == IpStrategy.IPV6_ONLY) {
                addError(
                    "IPV6_STRATEGY_CONFLICT", "settings.dns.strategy",
                    "IPv6 已关闭（DISABLED 或 AUTO 解析为关闭），但 DNS 策略为仅 IPv6，无法生成/解析",
                    "把 DNS 策略改为 IPV4_ONLY / PREFER_IPV4，或开启 IPv6",
                )
            } else if (settings.dns.strategy == IpStrategy.PREFER_IPV6) {
                addWarning(
                    "IPV6_STRATEGY_CONFLICT", "settings.dns.strategy",
                    "IPv6 已关闭，DNS 策略 PREFER_IPV6 将按 IPv4 处理（AAAA 被抑制）",
                    "改用 PREFER_IPV4，或开启 IPv6",
                )
            }
        }
        if (settings.serviceMode == ServiceMode.PROXY_ONLY) {
            addWarning(
                "PROXY_ONLY_SYSTEM_DNS", "settings.serviceMode",
                "仅代理模式不接管系统 DNS：应用/系统的 DNS 查询可能绕过代理直连（不会走 hijack-dns）",
                "需要 DNS 防泄漏时使用 VPN 模式，或手动把系统/应用 DNS 指向本地入站",
            )
        }
        if (settings.routeMode == RouteMode.GLOBAL && settings.bypassCn) {
            addWarning(
                "DNS_GLOBAL_IGNORED", "settings.bypassCn",
                "GLOBAL 模式不应用绕过大陆的国内 DNS 直连规则（DNS 规则只按用户规则与 final 生效）",
                "需要国内域名走直连 DNS 时切换到「规则」模式",
            )
        }
        if (settings.routeMode == RouteMode.GLOBAL && settings.dns.direct.detour == DnsDetour.DIRECT) {
            addWarning("DNS_GLOBAL_PRIVATE_DIRECT", "settings.dns.direct.detour", "GLOBAL 模式中配置为 DIRECT detour 的直连 DNS 仍会直连，不保证 DNS 查询经代理", "若需 DNS 查询经代理，将直连 DNS detour 改为 PROXY")
        }
        if (settings.routeMode == RouteMode.DIRECT) {
            if (settings.dns.rules.any { it.enabled }) {
                addWarning("DNS_IGNORED_DIRECT", "settings.dns.rules", "直连模式忽略自定义 DNS 规则（统一走直连 DNS）", "需要自定义 DNS 规则时切换到「规则」模式")
            }
            addWarning("DNS_IGNORED_DIRECT", "settings.dns.remote", "直连模式忽略远程 DNS 服务器设置（只使用直连 DNS）", "切换回「规则/全局」模式后生效")
            addWarning("DNS_IGNORED_DIRECT", "settings.dns.finalTarget", "直连模式忽略 DNS final 设置（固定使用直连 DNS）", "切换回「规则/全局」模式后生效")
            if (settings.dns.resolveProxyDomainsVia == DnsTarget.REMOTE) {
                addWarning("DNS_IGNORED_DIRECT", "settings.dns.resolveProxyDomainsVia", "直连模式忽略 resolveProxyDomainsVia 设置", "切换回「规则/全局」模式后生效")
            }
        }
    }

    private fun validateGroups() {
        // 未引用的分组参数错误不阻断整条连接生成：只给 warning 并在生成时跳过该组；
        // 被规则/选中项引用的分组仍是 error。校验实现与 Mihomo/Xray 共用 [GroupParamRules]（同一文案/上下限）。
        val referencedGroupIds = HashSet<String>()
        request.selectedProfileId?.trim()?.takeIf { it in groupIndexById }?.let { referencedGroupIds += it }
        for (rule in rules) {
            if (rule.enabled && OutboundRefs.isGroup(rule.outbound)) referencedGroupIds += OutboundRefs.groupId(rule.outbound)
        }
        for ((index, group) in groups.withIndex()) {
            val problems = GroupParamRules.validate(group)
            if (problems.isEmpty()) continue
            val path = groupPath(index)
            val referenced = group.id in referencedGroupIds
            for (problem in problems) {
                val at = "$path.${problem.field}"
                if (referenced) {
                    addError("INVALID_FIELD", at, problem.message, problem.hint)
                } else {
                    addWarning("GROUP_PARAM_INVALID", at, problem.message + GroupParamRules.UNREFERENCED_NOTE, problem.hint)
                }
            }
            // 未引用且参数无效：生成时跳过该组，避免「说已跳过却仍写出坏参数出站」。
            if (!referenced) invalidGroupIds += group.id
        }
    }

    private fun resolveSelection() {
        val selectedId = request.selectedProfileId
        if (isDirectMode) {
            selected = selectedId?.let { id -> profileIndexById[id]?.let { profiles[it] } }
            selectedIndex = selected?.let { profileIndexById[it.id] } ?: -1
            return
        }
        if (selectedId.isNullOrBlank()) {
            addError("NO_ACTIVE_PROFILE", "selectedProfileId", "尚未选择节点", "在节点列表点击一个节点，或把路由模式切换为「直连」")
            return
        }
        val index = profileIndexById[selectedId]
        if (index == null) {
            val group = groupIndexById[selectedId]?.let { groups[it] }
            when {
                group != null && group.type == GroupType.CHAIN -> {
                    // 选中 CHAIN 组：默认出站由链展开结果决定（末跳合成 tag），节点校验留给链跳本身。
                    selectedChainId = selectedId
                    return
                }
                group != null && (group.type == GroupType.SELECTOR || group.type == GroupType.URL_TEST) -> {
                    // 直接选中 selector/urltest 组（三内核一致）：最终出站就是该组出站。
                    selectedGroupId = selectedId
                    return
                }
                else -> {
                    addError("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点不存在（可能已被删除）", "重新选择一个节点")
                    return
                }
            }
        }
        val profile = profiles[index]
        selected = profile
        selectedIndex = index
        if (!profile.enabled) {
            addError("NO_ACTIVE_PROFILE", "selectedProfileId", "选中的节点「${safeName(profile)}」已被禁用", "启用该节点或选择其他节点")
        }
    }

    /** 被选中或被启用规则引用的 CHAIN 组 id（整链硬引用）。 */
    private fun collectHardChainIds(): Set<String> {
        val result = LinkedHashSet<String>()
        if (!isDirectMode) {
            selectedChainId?.let { result += it }
        }
        if (isRuleMode) {
            for (rule in rules) {
                if (!rule.enabled) continue
                if (OutboundRefs.isGroup(rule.outbound)) {
                    val id = OutboundRefs.groupId(rule.outbound)
                    if (groupIndexById[id]?.let { groups[it].type == GroupType.CHAIN } == true) result += id
                }
            }
        }
        return result
    }

    /** 递归收集链（及其嵌套 CHAIN 组）引用的节点 id，用于把链跳节点纳入硬引用。 */
    private fun collectChainProfileIds(chainId: String, visiting: MutableSet<String>, out: MutableSet<String>) {
        if (!visiting.add(chainId)) return
        val group = groupIndexById[chainId]?.let { groups[it] } ?: return
        if (group.type != GroupType.CHAIN) return
        for (raw in group.members) {
            val ref = parseChainMember(raw)
            when {
                ref == null -> Unit
                ref.second == null -> out += ref.first
                else -> {
                    val nestedId = ref.first
                    val nested = groupIndexById[nestedId]?.let { groups[it] }
                    if (nested != null && nested.type == GroupType.CHAIN) {
                        collectChainProfileIds(nestedId, visiting, out)
                    }
                }
            }
        }
        visiting.remove(chainId)
    }

    /**
     * 解析 CHAIN 组的一个 member：返回 (id, 分组类型)。
     * 分组类型为 null 表示节点引用；非 null 表示按该类型引用的组（`group:` 前缀允许引用任意组）。
     * 无法解析（如指向不存在的 `group:` 目标）返回 null，由调用方报 CHAIN_HOP_MISSING。
     */
    private fun parseChainMember(raw: String): Pair<String, GroupType?>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("profile:")) {
            val id = OutboundRefs.profileId(trimmed)
            if (id.isEmpty() || profileIndexById[id] == null) return null
            return id to null
        }
        if (trimmed.startsWith("group:")) {
            val id = OutboundRefs.groupId(trimmed)
            val group = groupIndexById[id]?.let { groups[it] } ?: return null
            return id to group.type
        }
        profileIndexById[trimmed]?.let { return trimmed to null }
        groupIndexById[trimmed]?.let { return trimmed to groups[it].type }
        return null
    }

    // ------------------------------------------------------------------ 节点校验
    private fun validateAllProfiles(hardReferencedIds: Set<String>) {
        for ((index, profile) in profiles.withIndex()) {
            if (!profile.enabled) continue
            val errs = validateProfile(profile, index)
            if (errs.isEmpty()) continue
            if (profile.id in hardReferencedIds || profile.id == selected?.id) {
                errs.forEach { addError(it.code, it.path, it.message, it.hint) }
                failedProfiles[profile.id] = errs.first()
            } else {
                failedProfiles[profile.id] = errs.first()
                addWarning(
                    "PROFILE_SKIPPED",
                    profilePath(index),
                    "节点「${safeName(profile)}」配置不完整或不受支持，已跳过：${errs.first().message}",
                    "修正该节点（${errs.first().path}）或禁用它",
                )
            }
        }
    }

    private fun validateProfile(profile: ProxyProfile, index: Int): List<ConfigMessage> {
        val path = profilePath(index)
        val out = ArrayList<ConfigMessage>()
        fun err(code: String, field: String, message: String, hint: String = "") {
            out += ConfigMessage(code, "$path.$field", message, hint)
        }
        val type = profile.type.lowercase()
        // 解析/导入阶段标记为不支持的特性（XHTTP、kcp、未知传输等）必须在这里拦截，
        // 不能把 unsupportedReason 当装饰字段直接生成配置。
        val unsupported = profile.unsupportedReason
        if (!unsupported.isNullOrBlank()) {
            err("UNSUPPORTED_FEATURE", "unsupportedReason", unsupported, "该节点已被标记为不支持，请改用兼容的协议/传输配置")
            return out
        }
        if (type == Protocols.TSUBASA) {
            err("UNSUPPORTED_PROTOCOL", "type", "tsubasa endpoint 为预留扩展，尚未从私有分支移植实现", "该节点会保留但无法用于连接")
            return out
        }
        if (type !in Protocols.profileTypes) {
            err("UNSUPPORTED_PROTOCOL", "type", "不支持的协议类型「${safeName(profile.type)}」", "支持的协议：${Protocols.profileTypes.joinToString()}")
            return out
        }
        if (profile.server.isBlank()) err("MISSING_FIELD", "server", "缺少服务器地址", "填写域名或 IP")
        else if (!isValidHostName(profile.server)) err("INVALID_FIELD", "server", "服务器地址格式非法", "填写域名或 IP")
        if (DnsServerRules.isLanDomain(profile.server) &&
            DnsServerRules.lanServers(request.platform, ipv6Enabled).isEmpty()) {
            err("DNS_LAN_UNAVAILABLE", "server", "节点使用局域网域名，但底层网络没有可用的私网 DNS；已拒绝向公网 DNS 查询", "连接提供私网 DNS 的局域网，或把节点服务器改为 IP")
        }
        if (profile.port !in 1..65535) err("INVALID_PORT", "port", "端口必须在 1 到 65535 之间", "检查链接或手动填写端口")

        fun require(key: String, label: String) {
            if (profile.field(key).isBlank()) err("MISSING_FIELD", "fields.$key", "缺少$label", "重新导入该节点或补全必填字段")
        }
        fun checkUuidLabel(label: String) {
            val value = profile.field(FieldKeys.UUID).trim()
            if (value.isNotEmpty() && !UUID_REGEX.matches(value)) {
                err("INVALID_FIELD", "fields.${FieldKeys.UUID}", "$label 的 UUID 格式非法", "应为 8-4-4-4-12 十六进制 UUID")
            }
        }
        fun checkBoolean(key: String) {
            val raw = profile.field(key).trim()
            if (raw.isNotEmpty() && parseStrictBoolean(raw) == null) {
                err("INVALID_FIELD", "fields.$key", "$key 必须是布尔值", "可用值：true、false、1、0")
            }
        }
        fun checkBandwidth(key: String, label: String) {
            val raw = profile.field(key).trim()
            if (raw.isEmpty()) return
            val value = raw.toIntOrNull()
            if (value == null || value <= 0) {
                err("INVALID_FIELD", "fields.$key", "$label 必须是正整数（Mbps）", "填写正整数，如 100")
            }
        }
        fun checkHopInterval() {
            val raw = profile.field(FieldKeys.HOP_INTERVAL).trim()
            if (raw.isEmpty()) return
            val normalized = normalizeHopInterval(raw)
            if (normalized == null || !isPositiveDuration(normalized)) {
                err("INVALID_FIELD", "fields.${FieldKeys.HOP_INTERVAL}", "hopInterval 格式非法", "示例：30s、500ms、2m；纯数字按秒处理")
            } else if (profile.field(FieldKeys.SERVER_PORTS).isBlank()) {
                err(
                    "MISSING_FIELD",
                    "fields.${FieldKeys.SERVER_PORTS}",
                    "设置了 hopInterval 但缺少 serverPorts，端口跳跃无法生效",
                    "填写 serverPorts（如 20000-30000），或清空 hopInterval",
                )
            }
        }
        fun checkKey32(key: String, label: String) {
            val raw = profile.field(key).trim()
            if (raw.isEmpty()) return
            if (decodeBase64Lenient(raw)?.size != 32) {
                err("INVALID_FIELD", "fields.$key", "$label 必须是 base64 编码的 32 字节密钥")
            }
        }

        BOOLEAN_FIELD_KEYS.forEach { checkBoolean(it) }

        val fingerprint = profile.field(FieldKeys.FINGERPRINT).trim()
        if (fingerprint.isNotEmpty() && fingerprint.lowercase() !in UTLS_FINGERPRINTS) {
            err(
                "INVALID_FIELD",
                "fields.${FieldKeys.FINGERPRINT}",
                "uTLS 指纹不受支持",
                "可用值：${UTLS_FINGERPRINTS.sorted().joinToString("、")}",
            )
        }
        val certPin = profile.field(FieldKeys.CERT_PIN_SHA256).trim()
        if (certPin.isNotEmpty()) {
            if (!Protocols.supportsTls(type)) {
                err("INVALID_FIELD", "fields.${FieldKeys.CERT_PIN_SHA256}", "该协议不支持证书 pin (certPinSha256)", "清空该字段或改用 TLS 协议")
            } else if (!isTlsActiveForPin(profile, type)) {
                err("INVALID_FIELD", "fields.${FieldKeys.CERT_PIN_SHA256}", "当前未启用 TLS，证书 pin 不会生效", "启用 TLS 或清空该字段")
            } else if (!isValidCertPinList(certPin)) {
                err(
                    "INVALID_FIELD",
                    "fields.${FieldKeys.CERT_PIN_SHA256}",
                    "certPinSha256 必须是 base64 编码的 32 字节 SHA-256 公钥 pin（多个用逗号分隔）",
                    "重新导入链接或清空该字段",
                )
            }
        }
        val echConfig = profile.field(FieldKeys.ECH_CONFIG).trim()
        if (echConfig.isNotEmpty() && !isValidEchConfig(echConfig)) {
            err(
                "INVALID_FIELD",
                "fields.${FieldKeys.ECH_CONFIG}",
                "ECH 配置必须是 base64 或 ECH CONFIGS PEM 格式",
                "检查是否粘贴了完整配置",
            )
        }
        val publicKey = profile.field(FieldKeys.PUBLIC_KEY).trim()
        val shortId = profile.field(FieldKeys.SHORT_ID).trim()
        val reality = profile.fieldBool(FieldKeys.REALITY) || profile.field(FieldKeys.SECURITY).trim().equals("reality", ignoreCase = true)
        if ((reality || publicKey.isNotEmpty()) && publicKey.isNotEmpty() &&
            decodeBase64Lenient(publicKey)?.size != 32
        ) {
            err(
                "INVALID_FIELD",
                "fields.${FieldKeys.PUBLIC_KEY}",
                "Reality 公钥必须是 32 字节的 X25519 公钥（base64 或 base64url）",
                "重新导入链接或补全公钥",
            )
        }
        if (shortId.isNotEmpty() && (!SHORT_ID_REGEX.matches(shortId) || shortId.length % 2 != 0)) {
            err(
                "INVALID_FIELD",
                "fields.${FieldKeys.SHORT_ID}",
                "Reality shortId 必须是 1 到 16 位、偶数长度的十六进制字符串",
                "示例：0123abcd",
            )
        }
        // ---- 1.0.16 硬校验：TLS/REALITY 组合、SNI、互斥与残留字段 ----
        val tlsFlagRaw = profile.field(FieldKeys.TLS).trim().lowercase()
        if (type in setOf(Protocols.HYSTERIA, Protocols.HYSTERIA2, Protocols.TUIC, Protocols.ANYTLS) &&
            (!profile.fieldBool(FieldKeys.TLS, default = true) || profile.field(FieldKeys.SECURITY).trim().equals("none", true))) {
            err("INVALID_FIELD", "fields.${FieldKeys.TLS}", "sing-box 的 $type 出站不能关闭 TLS", "启用 TLS 或移除显式关闭选项")
        }
        if (profile.fieldBool("disableSni") && profile.field(FieldKeys.SNI).isNotBlank()) {
            err("INVALID_FIELD", "fields.disableSni", "disable_sni 与 server_name(SNI) 互斥", "只保留其中一个")
        }
        if (reality && tlsFlagRaw in setOf("false", "0", "no", "off")) {
            err("INVALID_FIELD", "fields.${FieldKeys.TLS}", "tls=false 与 reality=true 冲突：Reality 必须启用 TLS", "移除 tls=false 或关闭 REALITY")
        }
        val sniValue = profile.field(FieldKeys.SNI).trim()
        if (sniValue.isNotEmpty() && !isValidHostName(sniValue)) {
            err("INVALID_FIELD", "fields.${FieldKeys.SNI}", "SNI 域名格式非法", "填写合法域名")
        }
        if (reality) {
            val realNetwork = normalizeNetwork(profile.field(FieldKeys.NETWORK))
            if (realNetwork.isNotEmpty() && realNetwork != "tcp" && realNetwork != "raw") {
                err(
                    "UNSUPPORTED_TRANSPORT", "fields.${FieldKeys.NETWORK}",
                    "sing-box 的 REALITY 仅支持 TCP 传输（当前 ${profile.field(FieldKeys.NETWORK)}）",
                    "把传输改为 tcp，或关闭 REALITY",
                )
            }
            if (sniValue.isBlank()) {
                err("MISSING_FIELD", "fields.${FieldKeys.SNI}", "REALITY 必须填写 SNI（server_name）", "填写伪装目标域名")
            }
            if (echConfig.isNotEmpty()) {
                err("INVALID_FIELD", "fields.${FieldKeys.ECH_CONFIG}", "REALITY 与 ECH 不能同时启用", "移除其中之一")
            }
        }
        val networkAll = normalizeNetwork(profile.field(FieldKeys.NETWORK))
        if (networkAll == "quic") {
            if (reality) {
                err("UNSUPPORTED_TRANSPORT", "fields.${FieldKeys.NETWORK}", "QUIC 传输不能与 REALITY 组合", "改用 TCP 或关闭 REALITY")
            }
            if (fingerprint.isNotEmpty()) {
                err("UNSUPPORTED_FEATURE", "fields.${FieldKeys.FINGERPRINT}", "QUIC 传输不能使用 uTLS 指纹", "清空 fingerprint 或改用 TCP/WS 传输")
            }
        }
        if (networkAll == "tcp" && profile.field(FieldKeys.HEADER_TYPE).equals("http", ignoreCase = true)) {
            err("UNSUPPORTED_TRANSPORT", "fields.${FieldKeys.HEADER_TYPE}", "sing-box 1.14.12 不支持 TCP HTTP 伪装（headerType=http）", "改用 httpupgrade/ws，或改用 Xray")
        }
        val packetEncoding = profile.field(FieldKeys.PACKET_ENCODING).trim()
        if (packetEncoding.isNotEmpty() && packetEncoding.lowercase() !in setOf("packetaddr", "xudp")) {
            err("INVALID_FIELD", "fields.${FieldKeys.PACKET_ENCODING}", "packetEncoding 取值不受支持", "可用值：packetaddr、xudp")
        }
        // TLS 未启用时 SNI/ALPN/指纹/pin/ECH/insecure 全是残留字段：警告而非静默丢弃。
        val tlsActive = when (type) {
            Protocols.VMESS, Protocols.VLESS -> v2rayTlsEnabled(profile)
            Protocols.TROJAN -> trojanTlsEnabled(profile)
            Protocols.HYSTERIA, Protocols.HYSTERIA2, Protocols.TUIC, Protocols.ANYTLS -> true
            Protocols.NAIVE -> profile.fieldBool(FieldKeys.TLS) || profile.fieldBool(FieldKeys.QUIC)
            Protocols.HTTP -> profile.fieldBool(FieldKeys.TLS)
            else -> false
        }
        if (
            type in setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN, Protocols.HTTP, Protocols.NAIVE) &&
            !tlsActive
        ) {
            val residual = listOf(
                FieldKeys.SNI, FieldKeys.ALPN, FieldKeys.FINGERPRINT,
                FieldKeys.CERT_PIN_SHA256, FieldKeys.ECH_CONFIG, FieldKeys.INSECURE, FieldKeys.ALLOW_INSECURE,
            ).filter { profile.field(it).isNotBlank() }
            if (residual.isNotEmpty()) {
                addWarning(
                    "TLS_FIELDS_IGNORED", "$path.fields.${residual.first()}",
                    "TLS 未启用，以下字段被忽略：${residual.joinToString()}",
                    "启用 TLS/REALITY，或清空这些字段",
                )
            }
        }
        if (certPin.isNotEmpty() && (profile.fieldBool(FieldKeys.INSECURE) || profile.fieldBool(FieldKeys.ALLOW_INSECURE))) {
            addWarning(
                "TLS_INSECURE_PIN_IGNORED", "$path.fields.${FieldKeys.CERT_PIN_SHA256}",
                "已启用 insecure（跳过证书校验），证书 pin 校验将被绕过",
                "关闭 insecure 或清空证书 pin",
            )
        }

        when (type) {
            Protocols.SHADOWSOCKS -> {
                require(FieldKeys.METHOD, "加密方式 (method)")
                require(FieldKeys.PASSWORD, "密码")
                val method = profile.field(FieldKeys.METHOD).trim().lowercase()
                if (method.isNotEmpty() && method !in SS_METHODS) {
                    err(
                        "INVALID_FIELD",
                        "fields.${FieldKeys.METHOD}",
                        "Shadowsocks 加密方式不受支持",
                        "可用值：aes-256-gcm、chacha20-ietf-poly1305、2022-blake3-* 等 sing-box 支持的方式",
                    )
                }
                val plugin = profile.field(FieldKeys.PLUGIN).trim()
                if (plugin.isNotEmpty()) {
                    val pluginLower = plugin.lowercase()
                    if (pluginLower.contains("shadow-tls") || pluginLower.contains("shadowtls")) {
                        err(
                            "UNSUPPORTED_FEATURE", "fields.${FieldKeys.PLUGIN}",
                            "sing-box 1.14.12 不支持 ShadowTLS 插件（shadow-tls）",
                            "改用 obfs-local / v2ray-plugin，或切换内核",
                        )
                    } else if (pluginLower !in setOf("obfs-local", "v2ray-plugin")) {
                        err(
                            "UNSUPPORTED_FEATURE", "fields.${FieldKeys.PLUGIN}",
                            "Shadowsocks 插件「${safeName(plugin)}」不受 sing-box 1.14.12 支持",
                            "可用值：obfs-local、v2ray-plugin",
                        )
                    }
                }
                val keyBytes = SS_2022_KEY_BYTES[method]
                val password = profile.field(FieldKeys.PASSWORD)
                if (keyBytes != null && password.isNotEmpty()) {
                    // 2022 多用户密码是 iPSK:uPSK（两段都是同长度 base64 密钥），不能按单密钥拒绝。
                    val parts = password.split(':')
                    val ok = parts.size in 1..2 && parts.all { decodeBase64Lenient(it)?.size == keyBytes }
                    if (!ok) {
                        err(
                            "INVALID_FIELD",
                            "fields.${FieldKeys.PASSWORD}",
                            "Shadowsocks 2022 密码必须是 base64 编码的 $keyBytes 字节密钥（多用户为 iPSK:uPSK）",
                            "重新导入该节点或补全正确密钥",
                        )
                    }
                }
            }
            Protocols.VMESS -> {
                require(FieldKeys.UUID, "UUID")
                checkUuidLabel("VMess")
                // cipher（VMess 加密）与 security（传输安全 tls/reality/none）是不同字段：
                // Clash 解析会把 security=tls 存进 fields.security。只有显式 cipher 字段非法才报错；
                // 无 cipher 时，security 仅在是合法 VMess 加密方式时才作为 cipher 回退，tls/reality 按 auto。
                val explicitCipher = profile.field("cipher").trim()
                if (explicitCipher.isNotEmpty() && explicitCipher.lowercase() !in VMESS_SECURITY) {
                    err("INVALID_FIELD", "fields.cipher", "VMess 加密方式不受支持", "可用值：auto、none、zero、aes-128-gcm、chacha20-poly1305、aes-128-cfb")
                }
                val security = profile.field(FieldKeys.SECURITY).trim()
                val securityLower = security.lowercase()
                // security 是传输安全（tls/reality/none）或遗留的 VMess cipher 值；两者都允许。
                if (securityLower.isNotEmpty() && securityLower !in VMESS_SECURITY && securityLower !in VMESS_TRANSPORT_SECURITY) {
                    err("INVALID_FIELD", "fields.${FieldKeys.SECURITY}", "VMess 传输安全字段不支持", "可用值：tls / none / reality / auto")
                }
                val alterId = profile.field(FieldKeys.ALTER_ID).trim()
                if (alterId.isNotEmpty() && (alterId.toIntOrNull()?.let { it in 0..65535 } != true)) {
                    err("INVALID_FIELD", "fields.${FieldKeys.ALTER_ID}", "VMess alterId 必须是 0 到 65535 的整数", "通常填 0")
                }
            }
            Protocols.VLESS -> {
                require(FieldKeys.UUID, "UUID")
                checkUuidLabel("VLESS")
                val flow = profile.field(FieldKeys.FLOW).trim()
                if (flow.isNotBlank() && flow != "xtls-rprx-vision") {
                    err("INVALID_FIELD", "fields.${FieldKeys.FLOW}", "VLESS flow 不受支持", "仅支持 xtls-rprx-vision（或留空）")
                }
                val encryption = profile.field(FieldKeys.ENCRYPTION).trim()
                if (encryption.isNotEmpty() && !encryption.equals("none", ignoreCase = true)) {
                    // sing-box 1.14.12 VLESSOutboundOptions 没有 encryption 字段：必须拦截，不能静默丢掉。
                    err(
                        "UNSUPPORTED_FEATURE", "fields.${FieldKeys.ENCRYPTION}",
                        "sing-box 1.14.12 不支持 VLESS Encryption（参数已保留但无法连接）",
                        "改用 Xray 内核或清空 encryption",
                    )
                }
                if (flow == "xtls-rprx-vision") {
                    if (!v2rayTlsEnabled(profile)) {
                        err("INVALID_FIELD", "fields.${FieldKeys.FLOW}", "VLESS Vision 需要启用 TLS 或 REALITY", "设置 tls=true / security=tls|reality")
                    }
                    val visionNetwork = normalizeNetwork(profile.field(FieldKeys.NETWORK))
                    if (visionNetwork.isNotEmpty() && visionNetwork != "tcp" && visionNetwork != "raw") {
                        err("UNSUPPORTED_TRANSPORT", "fields.${FieldKeys.NETWORK}", "VLESS Vision 只支持 TCP 传输", "把传输改为 tcp 或清空 flow")
                    }
                }
            }
            Protocols.TROJAN -> require(FieldKeys.PASSWORD, "密码")
            Protocols.HYSTERIA -> {
                if (profile.field(FieldKeys.PASSWORD).isBlank() && profile.field(FieldKeys.AUTH).isBlank()) {
                    err("MISSING_FIELD", "fields.${FieldKeys.PASSWORD}", "缺少认证密码 (auth/auth_str)")
                }
                val hyObfs = profile.field(FieldKeys.OBFS).trim()
                if (hyObfs.isNotEmpty() && hyObfs.lowercase() != "xplus") {
                    err("INVALID_FIELD", "fields.${FieldKeys.OBFS}", "Hysteria 1.x 仅支持 xplus obfs", "可用值：xplus")
                }
                if (hyObfs.isEmpty() && profile.field(FieldKeys.OBFS_PASSWORD).isNotBlank()) {
                    err("MISSING_FIELD", "fields.${FieldKeys.OBFS}", "设置了 obfs 密码但缺少 obfs 类型", "填写 obfs=xplus 或清空密码")
                }
                checkBandwidth(FieldKeys.UP_MBPS, "Hysteria 上行带宽")
                checkBandwidth(FieldKeys.DOWN_MBPS, "Hysteria 下行带宽")
                checkHopInterval()
                validateServerPorts(profile, path, out)
            }
            Protocols.HYSTERIA2 -> {
                require(FieldKeys.PASSWORD, "密码")
                if (profile.field(FieldKeys.OBFS).isNotBlank() && profile.field(FieldKeys.OBFS_PASSWORD).isBlank()) {
                    err("MISSING_FIELD", "fields.${FieldKeys.OBFS_PASSWORD}", "启用了 obfs 但缺少 obfs 密码")
                }
                val hy2Obfs = profile.field(FieldKeys.OBFS).trim()
                if (hy2Obfs.isNotEmpty() && hy2Obfs.lowercase() != "salamander") {
                    err("INVALID_FIELD", "fields.${FieldKeys.OBFS}", "Hysteria2 仅支持 salamander obfs", "可用值：salamander")
                }
                if (hy2Obfs.isEmpty() && profile.field(FieldKeys.OBFS_PASSWORD).isNotBlank()) {
                    err("MISSING_FIELD", "fields.${FieldKeys.OBFS}", "设置了 obfs 密码但缺少 obfs 类型", "填写 obfs=salamander 或清空密码")
                }
                checkBandwidth(FieldKeys.UP_MBPS, "Hysteria2 上行带宽")
                checkBandwidth(FieldKeys.DOWN_MBPS, "Hysteria2 下行带宽")
                checkHopInterval()
                validateServerPorts(profile, path, out)
            }
            Protocols.TUIC -> {
                require(FieldKeys.UUID, "UUID")
                checkUuidLabel("TUIC")
                require(FieldKeys.PASSWORD, "密码")
                val congestion = profile.field(FieldKeys.CONGESTION_CONTROL).trim()
                if (congestion.isNotEmpty() && congestion.lowercase() !in TUIC_CONGESTION_CONTROL) {
                    err("INVALID_FIELD", "fields.${FieldKeys.CONGESTION_CONTROL}", "TUIC 拥塞控制算法不受支持", "可用值：cubic、new_reno、bbr")
                }
                val relayMode = profile.field(FieldKeys.UDP_RELAY_MODE).trim()
                if (relayMode.isNotEmpty() && relayMode.lowercase() !in TUIC_UDP_RELAY_MODES) {
                    err("INVALID_FIELD", "fields.${FieldKeys.UDP_RELAY_MODE}", "TUIC UDP 转发模式不受支持", "可用值：native、quic")
                }
                val heartbeat = profile.field(FieldKeys.HEARTBEAT).trim()
                if (heartbeat.isNotEmpty()) {
                    val normalized = normalizeHopInterval(heartbeat)
                    if (normalized == null || !isPositiveDuration(normalized)) {
                        err("INVALID_FIELD", "fields.${FieldKeys.HEARTBEAT}", "TUIC heartbeat 必须是正的时间间隔", "示例：10s；纯数字按秒处理")
                    }
                }
            }
            Protocols.WIREGUARD -> {
                require(FieldKeys.PRIVATE_KEY, "WireGuard 私钥")
                require(FieldKeys.PEER_PUBLIC_KEY, "对端公钥")
                checkKey32(FieldKeys.PRIVATE_KEY, "WireGuard 私钥")
                checkKey32(FieldKeys.PEER_PUBLIC_KEY, "WireGuard 对端公钥")
                checkKey32(FieldKeys.PRE_SHARED_KEY, "WireGuard 预共享密钥")
                val addresses = splitValues(profile.field(FieldKeys.LOCAL_ADDRESS))
                if (addresses.isEmpty()) {
                    err("MISSING_FIELD", "fields.${FieldKeys.LOCAL_ADDRESS}", "缺少本地地址 (address)")
                } else if (addresses.any { !isValidCidr(it) && !isIpLiteral(it) }) {
                    err("INVALID_FIELD", "fields.${FieldKeys.LOCAL_ADDRESS}", "本地地址必须是合法 CIDR 或 IP（例如 10.0.0.2/32、fd00::2/128）")
                }
                val mtu = profile.field(FieldKeys.MTU)
                if (mtu.isNotBlank() && (mtu.toIntOrNull()?.let { it in 576..65535 } != true)) {
                    err("INVALID_MTU", "fields.${FieldKeys.MTU}", "WireGuard MTU 必须在 576 到 65535 之间")
                }
                val reserved = splitValues(profile.field(FieldKeys.RESERVED))
                if (reserved.isNotEmpty() && (reserved.size != 3 || reserved.any { (it.toIntOrNull() ?: -1) !in 0..255 })) {
                    err("INVALID_FIELD", "fields.${FieldKeys.RESERVED}", "reserved 必须是 3 个 0 到 255 的整数，用逗号分隔")
                }
                val allowedIpsRaw = profile.fields["allowedIPs"] ?: profile.fields["allowedIps"]
                val allowedIps = splitValues(allowedIpsRaw.orEmpty())
                if (allowedIpsRaw != null && (allowedIps.isEmpty() || allowedIps.any { !isValidCidrOrIp(it) } ||
                        (!ipv6Enabled && allowedIps.all { ':' in it }))) {
                    err("INVALID_FIELD", "fields.allowedIPs", "allowedIPs 必须是合法 CIDR 或 IP（逗号分隔）", "示例：0.0.0.0/0, ::/0")
                }
                val keepalive = profile.field(FieldKeys.PERSISTENT_KEEPALIVE).trim()
                if (keepalive.isNotEmpty() && (keepalive.toIntOrNull()?.let { it in 0..65535 } != true)) {
                    err("INVALID_FIELD", "fields.${FieldKeys.PERSISTENT_KEEPALIVE}", "persistentKeepalive 必须是 0 到 65535 的整数（秒）")
                }
            }
            Protocols.ANYTLS -> {
                require(FieldKeys.PASSWORD, "密码")
                listOf(FieldKeys.IDLE_SESSION_TIMEOUT, FieldKeys.IDLE_SESSION_CHECK_INTERVAL).forEach { key ->
                    val raw = profile.field(key).trim()
                    if (raw.isNotEmpty()) {
                        val normalized = normalizeHopInterval(raw)
                        if (normalized == null || !isPositiveDuration(normalized)) {
                            err("INVALID_FIELD", "fields.$key", "$key 必须是正的时间间隔", "示例：30s、1m；纯数字按秒处理")
                        }
                    }
                }
                val minIdle = profile.field(FieldKeys.MIN_IDLE_SESSION).trim()
                if (minIdle.isNotEmpty() && (minIdle.toIntOrNull()?.let { it >= 0 } != true)) {
                    err("INVALID_FIELD", "fields.${FieldKeys.MIN_IDLE_SESSION}", "minIdleSession 必须是非负整数", "填写 0 或更大的整数")
                }
            }
            Protocols.NAIVE -> {
                require(FieldKeys.USERNAME, "用户名")
                require(FieldKeys.PASSWORD, "密码")
            }
            Protocols.SSH -> {
                require(FieldKeys.USERNAME, "SSH 用户名")
                if (profile.field(FieldKeys.PASSWORD).isBlank() && profile.field(FieldKeys.SSH_PRIVATE_KEY).isBlank()) {
                    err("MISSING_FIELD", "fields.${FieldKeys.PASSWORD}", "SSH 需要密码或私钥")
                }
                val sshPrivateKey = profile.field(FieldKeys.SSH_PRIVATE_KEY).trim()
                val sshPassphrase = profile.field(FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE).trim()
                if (sshPassphrase.isNotEmpty() && sshPrivateKey.isEmpty()) {
                    err("MISSING_FIELD", "fields.${FieldKeys.SSH_PRIVATE_KEY}", "设置了私钥口令但没有私钥（孤立 passphrase）", "填写 sshPrivateKey 或清空口令")
                }
                if (sshPrivateKey.isNotEmpty() && !isValidPemPrivateKey(sshPrivateKey)) {
                    err("INVALID_FIELD", "fields.${FieldKeys.SSH_PRIVATE_KEY}", "SSH 私钥必须是 PEM 格式（-----BEGIN ... PRIVATE KEY-----）", "粘贴完整 PEM 私钥")
                }
                val hostKey = profile.field(FieldKeys.HOST_KEY).trim()
                if (hostKey.isNotEmpty() && !isValidSshHostKey(hostKey)) {
                    err("INVALID_FIELD", "fields.${FieldKeys.HOST_KEY}", "SSH hostKey 必须是合法的公钥（如 ssh-ed25519 AAAA...）")
                }
                val clientVersion = profile.field(FieldKeys.CLIENT_VERSION).trim()
                if (clientVersion.isNotEmpty() && !isValidSshClientVersion(clientVersion)) {
                    err("INVALID_FIELD", "fields.${FieldKeys.CLIENT_VERSION}", "SSH clientVersion 必须是单行、不含空白的版本字符串")
                }
            }
            Protocols.HTTP -> {
                val headers = profile.field(FieldKeys.EXTRA_HEADERS)
                if (headers.isNotBlank()) {
                    for (line in headers.lines()) {
                        val trimmed = line.trim()
                        if (trimmed.isEmpty()) continue
                        val idx = trimmed.indexOf(':')
                        val name = if (idx > 0) trimmed.substring(0, idx) else ""
                        if (idx <= 0 || !HTTP_HEADER_NAME_REGEX.matches(name)) {
                            err("INVALID_FIELD", "fields.${FieldKeys.EXTRA_HEADERS}", "extraHeaders 每行必须是合法的 Header: value（Header 名只能使用 RFC 7230 token 字符）")
                            break
                        }
                    }
                }
            }
            Protocols.SOCKS -> {
                val version = profile.field(FieldKeys.SOCKS_VERSION).trim().lowercase()
                if (version.isNotEmpty() && version !in SOCKS_VERSIONS) {
                    err("INVALID_FIELD", "fields.${FieldKeys.SOCKS_VERSION}", "SOCKS 版本不受支持", "可用值：4、4a、5")
                }
            }
        }

        if (type in V2RAY_TRANSPORT_PROTOCOLS) {
            val network = normalizeNetwork(profile.field(FieldKeys.NETWORK))
            when {
                network in V2RAY_NETWORKS -> Unit
                network == "xhttp" || network == "splithttp" ->
                    err(
                        "UNSUPPORTED_TRANSPORT",
                        "fields.${FieldKeys.NETWORK}",
                        "sing-box 1.14.12 不支持 XHTTP 传输，该节点无法用于连接",
                        "改用支持 XHTTP 的客户端，或等待内核升级后再连接；节点已保留",
                    )
                network.isNotBlank() ->
                    err(
                        "UNSUPPORTED_TRANSPORT",
                        "fields.${FieldKeys.NETWORK}",
                        "不支持的传输方式「${safeName(profile.field(FieldKeys.NETWORK))}」",
                        "sing-box 1.14.12 支持 tcp/ws/grpc/http/httpupgrade/quic；XHTTP 不支持",
                    )
            }
            if (normalizeMux(profile.field(FieldKeys.MUX)) == INVALID_MUX) {
                err("INVALID_FIELD", "fields.${FieldKeys.MUX}", "多路复用协议不受支持", "可用值：smux、yamux、h2mux，留空或 none 关闭")
            }
        }
        if (type == Protocols.SHADOWSOCKS && normalizeMux(profile.field(FieldKeys.MUX)) == INVALID_MUX) {
            err("INVALID_FIELD", "fields.${FieldKeys.MUX}", "多路复用协议不受支持", "可用值：smux、yamux、h2mux")
        }

        if (reality && publicKey.isEmpty()) {
            err("MISSING_FIELD", "fields.${FieldKeys.PUBLIC_KEY}", "Reality 需要公钥 (publicKey)", "重新导入链接或补全公钥")
        }
        if (profile.fieldBool(FieldKeys.UDP_OVER_TCP)) {
            val version = profile.field(FieldKeys.UDP_OVER_TCP_VERSION)
            if (version.isNotBlank() && version.toIntOrNull() !in 1..2) {
                err("INVALID_FIELD", "fields.${FieldKeys.UDP_OVER_TCP_VERSION}", "UDP over TCP 版本只能是 1 或 2")
            }
        }
        // 1.0.16：sing-box 也跑 EngineCapabilities 矩阵（与 EngineValidator / Mihomo / Xray 同一份判定来源）。
        // 矩阵判定为 UNSUPPORTED 的节点字段必须明确报错，绝不能被生成器静默丢弃：
        // 典型如 REALITY 的 mldsa65Verify（sing-box 1.14.12 的 REALITY 选项没有该字段）、
        // 非支持协议上的 mux / udpOverTcp。已在上面逐字段给出更具体诊断的项不重复报（SING_BOX_MATRIX_HANDLED）。
        for (ref in EngineMatrix.profileFeatureRefs(profile)) {
            if (ref.key in SING_BOX_MATRIX_HANDLED) continue
            val cap = ref.capability(KernelEngine.SING_BOX)
            if (cap.status != CapabilityStatus.UNSUPPORTED) continue
            err(
                "UNSUPPORTED_FEATURE",
                ref.field,
                "${ref.subject} 不受 ${KernelEngine.SING_BOX.wire} 支持：${cap.detail}",
                "改用兼容的节点配置，或改用支持该特性的内核",
            )
        }
        return out
    }

    private fun validateServerPorts(profile: ProxyProfile, path: String, out: MutableList<ConfigMessage>) {
        val raw = profile.field(FieldKeys.SERVER_PORTS)
        if (raw.isBlank()) return
        if (parseServerPorts(raw) == null) {
            out += ConfigMessage(
                "INVALID_PORT",
                "$path.fields.${FieldKeys.SERVER_PORTS}",
                "端口跳跃列表格式错误",
                "示例：443 或 20000-30000（逗号分隔多个）",
            )
        }
    }

    /** 把 `443,20000-30000` 规范化为 sing-box 的 `443:443` / `20000:30000`。 */
    private fun parseServerPorts(raw: String): List<String>? {
        val tokens = splitValues(raw)
        if (tokens.isEmpty()) return null
        val result = ArrayList<String>(tokens.size)
        for (token in tokens) {
            val parts = when {
                token.contains('-') -> token.split('-', limit = 2)
                token.contains(':') -> token.split(':', limit = 2)
                else -> listOf(token, token)
            }
            if (parts.size != 2) return null
            val start = parts[0].trim().toIntOrNull() ?: return null
            val end = parts[1].trim().toIntOrNull() ?: return null
            if (start !in 1..65535 || end !in 1..65535 || start > end) return null
            result += "$start:$end"
        }
        return result
    }

    // ------------------------------------------------------------------ 链式代理
    /**
     * 链式代理的传递有效性：用不动点迭代计算「最终能生成配置」的节点集合。
     * 任何 detour 目标不在最终集合内（不存在/被禁用/自身校验失败/成环）都会让当前节点
     * 从一个方向被剔除，直到集合稳定；不存在「悄悄回退直连」的路径。
     */
    private val cycleMembers = HashSet<String>()

    private fun resolveDetours(hardReferencedIds: Set<String>) {
        cycleMembers.clear()
        val candidates = LinkedHashMap<String, ProxyProfile>()
        for (profile in profiles) {
            if (!profile.enabled || failedProfiles.containsKey(profile.id)) continue
            if (profile.id in candidates) continue
            candidates[profile.id] = profile
        }
        val valid = LinkedHashSet<String>(candidates.keys)

        // 不动点：反复剔除 detour 目标不在 valid 中的节点，以及处于环中的节点，直到稳定。
        var changed = true
        while (changed) {
            changed = false
            val iterator = valid.iterator()
            while (iterator.hasNext()) {
                val id = iterator.next()
                val target = candidates[id]?.detourProfileId?.takeIf { it.isNotBlank() } ?: continue
                if (target !in valid || target == id) {
                    iterator.remove()
                    changed = true
                }
            }
            // 环检测：在剩余集合内跑三色 DFS，把所有环上的节点剔除。
            val cycleNodes = HashSet<String>()
            val state = HashMap<String, Int>() // 0/absent 未访问，1 访问中，2 完成
            fun walk(id: String) {
                state[id] = 1
                val next = candidates[id]?.detourProfileId?.takeIf { it.isNotBlank() }
                if (next != null && next in valid && next != id) {
                    when (state[next] ?: 0) {
                        1 -> {
                            var cur = id
                            while (true) {
                                cycleNodes += cur
                                if (cur == next) break
                                cur = candidates[cur]?.detourProfileId ?: break
                            }
                        }
                        0 -> walk(next)
                    }
                }
                state[id] = 2
            }
            for (id in valid) if ((state[id] ?: 0) == 0) walk(id)
            if (cycleNodes.isNotEmpty()) {
                valid.removeAll(cycleNodes)
                // 记录环成员，后面错误文案可区分 DETOUR_CYCLE/MISSING_DETOUR。
                cycleMembers.addAll(cycleNodes)
                changed = true
            }
        }

        fun failPath(profile: ProxyProfile, field: String): String = profilePathById(profile.id) + "." + field

        for ((id, profile) in candidates) {
            if (id in valid) continue
            val target = profile.detourProfileId?.takeIf { it.isNotBlank() }
            val reason = when {
                target == null -> "链式代理配置无效"
                target == id -> "链式代理指向了自身"
                target !in candidates -> "链式代理指向的节点不存在、已禁用或自身配置无效"
                else -> "链式代理目标「${safeName(candidates[target]?.name ?: target)}」不可用（成环或传递失效）"
            }
            val code = if (target == id || id in cycleMembers || (target != null && isInCycle(profile, candidates, valid))) {
                "DETOUR_CYCLE"
            } else {
                "MISSING_DETOUR"
            }
            val failure = ConfigMessage(
                code,
                failPath(profile, "detourProfileId"),
                reason,
                "修正或移除该节点的链式代理设置",
            )
            failedProfiles[id] = failure
            if (id in hardReferencedIds || id == selected?.id) {
                addError(failure.code, failure.path, failure.message, failure.hint)
            } else {
                addWarning(
                    "DETOUR_INVALID",
                    failure.path,
                    "节点「${safeName(profile)}」已跳过：${failure.message}",
                    "修正或移除链式代理设置",
                )
            }
        }
    }

    private fun isInCycle(start: ProxyProfile, candidates: Map<String, ProxyProfile>, valid: Set<String>): Boolean {
        // 仅当沿 detour 链走一圈回到起点时才算环。
        val seen = HashSet<String>()
        var current = start
        while (true) {
            val nextId = current.detourProfileId?.takeIf { it.isNotBlank() } ?: return false
            if (nextId == start.id) return true
            if (!seen.add(nextId)) return false
            current = candidates[nextId] ?: return false
        }
    }

    private fun buildGeneratedProfiles(hardReferencedIds: Set<String>) {
        if (isDirectMode) return
        val seenTags = HashMap<String, String>()
        for ((index, profile) in profiles.withIndex()) {
            if (!profile.enabled || failedProfiles.containsKey(profile.id)) continue
            val tag = profileTag(profile.id)
            val hard = profile.id in hardReferencedIds || profile.id == selected?.id
            val existing = seenTags.put(tag, profile.id)
            if (existing != null) {
                if (hard) {
                    addError(
                        "DUPLICATE_TAG",
                        profilePath(index),
                        "出站标签冲突（节点「${safeName(profile)}」与另一节点的 id 规范化后相同）",
                        "删除其中一个节点或重新导入以生成新 id",
                    )
                } else {
                    addWarning(
                        "PROFILE_SKIPPED",
                        profilePath(index),
                        "节点「${safeName(profile)}」与另一节点 id 规范化后相同（标签冲突），已跳过",
                        "重新导入该节点以生成新 id",
                    )
                }
                failedProfiles[profile.id] = ConfigMessage("DUPLICATE_TAG", profilePath(index), "出站标签冲突")
                continue
            }
            if (tag in RESERVED_TAGS) {
                if (hard) {
                    addError("DUPLICATE_TAG", profilePath(index), "节点标签与内置标签冲突", "重新创建该节点")
                } else {
                    addWarning("PROFILE_SKIPPED", profilePath(index), "节点「${safeName(profile)}」标签与内置标签冲突，已跳过", "重新创建该节点")
                }
                failedProfiles[profile.id] = ConfigMessage("DUPLICATE_TAG", profilePath(index), "标签冲突")
                continue
            }
            generatedProfiles[profile.id] = BuiltProfile(
                profile = profile,
                tag = tag,
                isEndpoint = Protocols.isEndpoint(profile.type.lowercase()),
                detourTargetId = profile.detourProfileId?.takeIf { it.isNotBlank() },
            )
        }
        generatedProfiles.keys.removeAll(failedProfiles.keys)
        // detour 目标缺失必须报错/跳过，绝不静默生成无 detour 的出站（fail-open 直连拨号）。
        for ((index, profile) in profiles.withIndex()) {
            if (!profile.enabled) continue
            val built = generatedProfiles[profile.id] ?: continue
            val target = built.detourTargetId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (target != profile.id && generatedProfiles.containsKey(target)) continue
            val path = "profiles[$index].detourProfileId"
            val msg = ConfigMessage("MISSING_DETOUR", path, "链式代理目标「${safeName(profiles[profileIndexById[target] ?: index].name.ifBlank { target })}」不可用", "修正或移除该节点的链式代理设置")
            failedProfiles[profile.id] = msg
            if (profile.id in hardReferencedIds || profile.id == selected?.id) {
                addError(msg.code, msg.path, msg.message, msg.hint)
            } else {
                addWarning("DETOUR_INVALID", msg.path, "节点「${safeName(profile)}」已跳过：${msg.message}", msg.hint)
            }
        }
        generatedProfiles.keys.removeAll(failedProfiles.keys)
    }

    // ------------------------------------------------------------------ 最终出站
    private fun resolveFinalTag() {
        if (isDirectMode) {
            finalTag = "direct"
            return
        }
        val sel = selected ?: return
        if (!generatedProfiles.containsKey(sel.id)) return
        val group = sel.groupId?.let { gid -> groupIndexById[gid]?.let { groups[it] } }
        if (group == null && sel.groupId != null) {
            addWarning(
                "MISSING_GROUP_FALLBACK",
                profilePath(selectedIndex) + ".groupId",
                "选中节点所属的分组不存在，已按未分组节点处理",
            )
        }
        if (group != null && group.type == GroupType.CHAIN) {
            // CHAIN 组的有序跳在 group.members 中，节点 groupId 不表示链成员；
            // 若按节点选中而 groupId 指向 CHAIN 组，旧逻辑会生成不存在的 g_<chainId> 出站（fail-open/悬空）。
            // 必须明确报错：链只能通过 selectedProfileId = 链组 id 选中。
            addError(
                "CHAIN_SELECTED_BY_MEMBER",
                profilePath(selectedIndex) + ".groupId",
                "选中节点「${safeName(sel)}」的所属分组指向链式分组「${safeName(group.name)}」（链式组），但链式组的跳在 members 中，不能用节点 groupId 归属",
                "请直接选中该链式组的 id（或从链式构建器「设为当前链路」），或把该节点的 groupId 改为普通分组/留空",
            )
            return
        }
        if (group != null && group.type != GroupType.FOLDER) {
            if (group.id in invalidGroupIds) {
                // 1.0.16：该分组未被规则/选中项引用且参数无效，validateGroups 已给 warning、
                // buildGroups 会跳过它（不写出坏参数出站）；final 绝不能再指向不存在的 g_<id>，
                // 改指选中节点自身的出站并明确警告（不静默、不悬空）。
                finalTag = generatedProfiles.getValue(sel.id).tag
                addWarning(
                    "GROUP_SKIPPED_FINAL_FALLBACK",
                    profilePath(selectedIndex) + ".groupId",
                    "选中节点所属分组「${safeName(group.name)}」参数无效已被跳过，默认出站改指节点自身（$finalTag）",
                    "修复该分组的测速参数，或把该节点移出该分组",
                )
            } else {
                finalGroupId = group.id
                finalTag = groupTag(group.id)
                addWarning(
                    "SELECTED_MEMBER_USES_GROUP",
                    profilePath(selectedIndex) + ".groupId",
                    "当前默认出站由所属分组「${safeName(group.name)}」决定，不保证固定走选中的成员节点",
                    "如果必须固定走此节点，请将其移到普通文件夹或取消分组",
                )
            }
        } else {
            finalTag = generatedProfiles.getValue(sel.id).tag
        }
    }

    private fun buildGroups() {
        if (isDirectMode) return
        val referencedGroupIds = HashSet<String>()
        selectedGroupId?.let { referencedGroupIds += it }
        if (isRuleMode) {
            for (rule in rules) {
                if (rule.enabled && OutboundRefs.isGroup(rule.outbound)) {
                    referencedGroupIds += OutboundRefs.groupId(rule.outbound)
                }
            }
        }
        // Chains are emitted below too: their group hops are references even when not the final group.
        // Use the same parser as chain expansion so prefixed/node/group ID collisions stay consistent.
        for (chain in groups.filter { it.type == GroupType.CHAIN }) {
            for (member in chain.members) {
                val (id, type) = parseChainMember(member) ?: continue
                if (type == GroupType.SELECTOR || type == GroupType.URL_TEST) referencedGroupIds += id
            }
        }
        for ((index, group) in groups.withIndex()) {
            // CHAIN 组由链式代理构建器展开为显式出站链（见 ChainBuilder）；此处不按成员归组。
            if (group.type == GroupType.FOLDER || group.type == GroupType.CHAIN) continue
            if (group.type == GroupType.URL_TEST && group.id !in referencedGroupIds && group.id != finalGroupId) continue
            // 未引用且参数无效的组：validateGroups 已给 GROUP_PARAM_INVALID warning，这里跳过不写出坏参数出站。
            if (group.id in invalidGroupIds) continue
            val members = profiles.withIndex()
                .filter { (_, p) -> p.enabled && p.groupId == group.id && generatedProfiles.containsKey(p.id) }
                .map { it.value }
                .sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))
            val memberTags = members.map { generatedProfiles.getValue(it.id).tag }.distinct()
            val tag = groupTag(group.id)
            if (memberTags.isEmpty()) {
                if (group.id in referencedGroupIds || group.id == finalGroupId) {
                    addError(
                        "EMPTY_GROUP",
                        groupPath(index),
                        "分组「${safeName(group.name)}」没有可用的节点，但被规则或当前选中项引用",
                        "向分组添加可用节点，或把规则/选中项改到其他出站",
                    )
                } else {
                    addWarning("EMPTY_GROUP_SKIPPED", groupPath(index), "分组「${safeName(group.name)}」没有可用节点，已跳过")
                }
                continue
            }
            if (tag in RESERVED_TAGS || generatedProfiles.values.any { it.tag == tag }) {
                addError("DUPLICATE_TAG", groupPath(index), "分组标签与已有出站冲突", "重新创建该分组")
                continue
            }
            if (generatedGroups.values.any { it.tag == tag }) {
                addError("DUPLICATE_TAG", groupPath(index), "两个分组规范化后的标签相同，无法同时作为出站", "重新创建其中一个分组")
                continue
            }
            val type = if (group.type == GroupType.SELECTOR) "selector" else "urltest"
            val defaultMemberId = GroupDefaults.resolveDefaultMemberId(
                group = group,
                memberIds = members.map { it.id },
                selectedMemberId = selected?.takeIf { it.groupId == group.id }?.id,
            )
            val defaultTag = if (group.type == GroupType.SELECTOR) {
                defaultMemberId?.let { id -> generatedProfiles[id]?.tag } ?: memberTags.first()
            } else {
                null
            }
            generatedGroups[group.id] = BuiltGroup(group, tag, type, memberTags, defaultTag)
        }
    }

    // ------------------------------------------------------------------ 链式组展开
    /**
     * 展开所有 CHAIN 组为显式出站链：
     * - 节点跳：生成独立合成出站（tag = ChainTags.hopTag(groupId, index)），不修改原节点自身出站；
     *   首跳无 detour，之后每跳 detour 指向前一跳 tag；链组对外 tag = 末跳 tag。
     * - 组跳（SELECTOR / URL_TEST / 嵌套 CHAIN）：只能作为首跳，后续跳的 detour 指向该组出站 tag。
     *   分组出站不支持 detour，因此放在中间/末尾会静默跳过前一跳，必须报 CHAIN_HOP_UNSUPPORTED。
     * - 被选中或被规则引用的链是硬引用：任一问题均为 error；未被引用的坏链以 warning 报告并跳过。
     */
    private fun buildChains(hardChainIds: Set<String>) {
        if (isDirectMode) return
        val hardClosure = LinkedHashSet<String>()
        fun addClosure(chainId: String) {
            if (!hardClosure.add(chainId)) return
            val group = groupIndexById[chainId]?.let { groups[it] } ?: return
            if (group.type != GroupType.CHAIN) return
            for (raw in group.members) {
                val ref = parseChainMember(raw) ?: continue
                if (ref.second == GroupType.CHAIN) addClosure(ref.first)
            }
        }
        hardChainIds.forEach(::addClosure)
        val building = LinkedHashSet<String>()
        for ((index, group) in groups.withIndex()) {
            if (group.type != GroupType.CHAIN) continue
            buildChainGroup(index, hardClosure, building)
        }
    }

    private fun buildChainGroup(index: Int, hardChainIds: Set<String>, building: MutableSet<String>): Boolean {
        val group = groups[index]
        val gid = group.id
        if (generatedChains.containsKey(gid)) return true
        if (gid in failedChains) return false
        if (!building.add(gid)) return false
        val hard = gid in hardChainIds
        val path = groupPath(index)
        val problems = ArrayList<ConfigMessage>()
        fun problem(code: String, at: String, message: String, hint: String = "") {
            problems += ConfigMessage(code, at, message, hint)
        }
        fun fail(): Boolean {
            building.remove(gid)
            failedChains += gid
            if (hard) {
                problems.forEach { addError(it.code, it.path, it.message, it.hint) }
            } else {
                problems.forEach { addWarning(it.code, it.path, it.message, it.hint) }
                addWarning(
                    "CHAIN_SKIPPED",
                    path,
                    "链式组「${safeName(group.name)}」不可用，已跳过：${problems.firstOrNull()?.message ?: "配置无效"}",
                    "修复该链的跳配置后重新生成",
                )
            }
            return false
        }

        val members = group.members
        if (members.isEmpty()) {
            problem(
                "CHAIN_EMPTY",
                "$path.members",
                "链式组「${safeName(group.name)}」没有任何跳",
                "在链式构建器中添加至少两个节点跳（首跳→末跳）",
            )
            return fail()
        }

        // 直接节点跳的位置表：用于判断节点自带 detour 是否与链顺序形成合并环
        // （detour 指向自身或后面的跳 = 环；指向前面的跳 = 与链同向，仍属冲突但不成环）。
        val hopNodePositions = HashMap<String, Int>()
        members.forEachIndexed { j, raw ->
            val ref = parseChainMember(raw) ?: return@forEachIndexed
            if (ref.second == null) hopNodePositions.putIfAbsent(ref.first, j)
        }
        val descriptors = ArrayList<ChainHopDescriptor>()
        val seenHops = HashMap<String, Int>()
        for ((j, raw) in members.withIndex()) {
            val mpath = "$path.members[$j]"
            if (raw.isBlank()) {
                problem("CHAIN_HOP_MISSING", mpath, "链式组的第 ${j + 1} 跳为空", "删除空项或选择一个节点/分组")
                continue
            }
            val ref = parseChainMember(raw)
            if (ref == null) {
                problem("CHAIN_HOP_MISSING", mpath, "第 ${j + 1} 跳引用的节点或分组不存在（可能已被删除）", "重新选择该跳或删除它")
                continue
            }
            val (refId, groupType) = ref
            val key = if (groupType == null) "p:$refId" else "g:$refId"
            val firstSeen = seenHops.putIfAbsent(key, j)
            if (firstSeen != null) {
                problem(
                    "CHAIN_DUPLICATE_HOP",
                    mpath,
                    "第 ${j + 1} 跳与第 ${firstSeen + 1} 跳重复引用同一${if (groupType == null) "节点" else "分组"}",
                    "链中每个节点/分组只能出现一次",
                )
            }
            if (groupType != null && refId == gid) {
                problem("CHAIN_SELF_REFERENCE", mpath, "链式组「${safeName(group.name)}」引用了自身", "移除指向自身的跳")
                continue
            }
            if (groupType == null) {
                val pIndex = profileIndexById[refId] ?: continue
                val profile = profiles[pIndex]
                if (!profile.detourProfileId.isNullOrBlank()) {
                    problem(
                        "CHAIN_HOP_DETOUR_CONFLICT",
                        mpath,
                        "节点「${safeName(profile)}」自带链式代理（先经由另一节点），不能同时作为链式组的一跳",
                        "移除该节点的「先经由」设置，或把它从链式组中移除",
                    )
                    val laterHopIds = hopNodePositions.filterValues { it >= j }.keys
                    if (detourChainHits(profile.id, laterHopIds)) {
                        problem(
                            "CHAIN_CYCLE",
                            mpath,
                            "节点「${safeName(profile)}」的链式代理与链式组的跳形成环",
                            "移除该节点的「先经由」设置或调整链式组的跳顺序",
                        )
                    }
                    continue
                }
                if (!profile.enabled) {
                    problem("CHAIN_HOP_DISABLED", mpath, "第 ${j + 1} 跳节点「${safeName(profile)}」已被禁用", "启用该节点或从链中移除")
                    continue
                }
                if (!profile.unsupportedReason.isNullOrBlank()) {
                    problem(
                        "CHAIN_HOP_UNSUPPORTED",
                        mpath,
                        "第 ${j + 1} 跳节点「${safeName(profile)}」不受支持：${safeName(profile.unsupportedReason.orEmpty())}",
                        "改用兼容协议的节点，或从链中移除",
                    )
                    continue
                }
                if (Protocols.isEndpoint(profile.type.lowercase())) {
                    problem(
                        "CHAIN_HOP_UNSUPPORTED",
                        mpath,
                        "第 ${j + 1} 跳节点「${safeName(profile)}」是 endpoint 类型（如 WireGuard），不支持作为链式跳",
                        "改用普通出站节点，或从链中移除",
                    )
                    continue
                }
                if (failedProfiles.containsKey(refId) || !generatedProfiles.containsKey(refId)) {
                    val detail = failedProfiles[refId]?.message?.let { "：$it" } ?: ""
                    problem(
                        "CHAIN_HOP_INVALID",
                        mpath,
                        "第 ${j + 1} 跳节点「${safeName(profile)}」无法生成配置$detail",
                        "修正该节点（检查协议/服务器/端口等字段）或从链中移除",
                    )
                    continue
                }
                descriptors += ChainHopDescriptor(ChainHopKind.PROFILE, refId, mpath)
            } else {
                val gIndex = groupIndexById[refId] ?: continue
                val hopGroup = groups[gIndex]
                when (groupType) {
                    GroupType.FOLDER -> {
                        problem(
                            "CHAIN_HOP_UNSUPPORTED",
                            mpath,
                            "分组「${safeName(hopGroup.name)}」是普通文件夹，不能作为链式跳",
                            "改为选择组/自动测速组，或直接选择其中的节点",
                        )
                        continue
                    }
                    GroupType.CHAIN -> {
                        if (refId in building) {
                            problem(
                                "CHAIN_CYCLE",
                                mpath,
                                "嵌套链式组「${safeName(hopGroup.name)}」形成环",
                                "调整嵌套链式组的引用，避免互相引用",
                            )
                            continue
                        }
                        val nestedOk = buildChainGroup(gIndex, hardChainIds, building)
                        if (!nestedOk) {
                            problem(
                                "CHAIN_HOP_INVALID",
                                mpath,
                                "嵌套链式组「${safeName(hopGroup.name)}」不可用",
                                "修复嵌套链式组，或从当前链中移除",
                            )
                            continue
                        }
                        if (j != 0) {
                            problem(
                                "CHAIN_HOP_UNSUPPORTED",
                                mpath,
                                "链式组「${safeName(hopGroup.name)}」只能作为首跳（作为后续跳的 detour 目标）",
                                "把分组跳移到首跳，或改为选择具体节点",
                            )
                            continue
                        }
                        descriptors += ChainHopDescriptor(ChainHopKind.GROUP, refId, mpath)
                    }
                    GroupType.SELECTOR, GroupType.URL_TEST -> {
                        if (j != 0) {
                            problem(
                                "CHAIN_HOP_UNSUPPORTED",
                                mpath,
                                "分组「${safeName(hopGroup.name)}」只能作为首跳（作为后续跳的 detour 目标）",
                                "把分组跳移到首跳，或改为选择具体节点",
                            )
                            continue
                        }
                        if (!generatedGroups.containsKey(refId)) {
                            problem(
                                "CHAIN_HOP_INVALID",
                                mpath,
                                "分组「${safeName(hopGroup.name)}」没有可用成员，不能作为链式跳",
                                "向该分组添加可用节点，或从链中移除",
                            )
                            continue
                        }
                        descriptors += ChainHopDescriptor(ChainHopKind.GROUP, refId, mpath)
                    }
                }
            }
        }

        if (problems.isEmpty() && descriptors.size < 2) {
            problem(
                "CHAIN_TOO_SHORT",
                "$path.members",
                "链式组「${safeName(group.name)}」至少需要 2 跳（首跳和末跳）",
                "再添加一个节点跳",
            )
        }
        if (problems.isNotEmpty()) return fail()

        val hops = ArrayList<BuiltChainHop>()
        val hopTags = ArrayList<String>()
        val createdOutboundTags = ArrayList<String>()
        var previousTag: String? = null
        for ((j, desc) in descriptors.withIndex()) {
            val tag: String
            if (desc.kind == ChainHopKind.PROFILE) {
                tag = ChainTags.hopTag(gid, j)
                val existingProfileTag = generatedProfiles.values.firstOrNull { it.tag == tag }
                if (tag in RESERVED_TAGS || existingProfileTag != null ||
                    generatedGroups.values.any { it.tag == tag } || chainOutbounds.containsKey(tag)
                ) {
                    problem(
                        "CHAIN_DUPLICATE_HOP",
                        desc.path,
                        "链跳合成出站 tag「$tag」与已有出站冲突",
                        "重新创建该链式组（id 规范化后可能与已有出站相同）",
                    )
                    break
                }
                val profile = profiles[profileIndexById.getValue(desc.id)]
                val detourTag = previousTag
                chainOutbounds[tag] = buildOutboundJson(profile, tag, detourTag)
                createdOutboundTags += tag
                hops += BuiltChainHop(ChainHopKind.PROFILE, desc.id, tag, detourTag)
            } else {
                val hopGroup = groups[groupIndexById.getValue(desc.id)]
                val groupTagValue = if (hopGroup.type == GroupType.CHAIN) {
                    generatedChains[desc.id]?.lastTag
                } else {
                    generatedGroups[desc.id]?.tag
                }
                if (groupTagValue == null) {
                    problem(
                        "CHAIN_HOP_INVALID",
                        desc.path,
                        "分组「${safeName(hopGroup.name)}」未能生成出站",
                        "检查该分组的成员或重新生成配置",
                    )
                    break
                }
                tag = groupTagValue
                hops += BuiltChainHop(ChainHopKind.GROUP, desc.id, tag, null)
            }
            hopTags += tag
            previousTag = tag
        }
        if (problems.isNotEmpty()) {
            // 回滚只删本链新建的合成分出站，绝不误删分组复用 tag 或其它链的出站。
            createdOutboundTags.forEach { chainOutbounds.remove(it) }
            return fail()
        }
        val lastTag = hops.lastOrNull()?.tag
        if (lastTag == null) {
            problem("CHAIN_EMPTY", "$path.members", "链式组「${safeName(group.name)}」没有任何可用的跳", "添加至少两个节点跳")
            return fail()
        }
        generatedChains[gid] = BuiltChain(group = group, hops = hops, hopTags = hopTags, lastTag = lastTag)
        building.remove(gid)
        return true
    }

    /** 沿节点的 detour 链前进，是否命中 [targets] 或自身成环（链 + detour 合并环检测）。 */
    private fun detourChainHits(startId: String, targets: Set<String>): Boolean {
        var current = profiles.firstOrNull { it.id == startId }?.detourProfileId?.takeIf { it.isNotBlank() }
        val seen = HashSet<String>()
        while (current != null) {
            if (current in targets) return true
            if (!seen.add(current)) return true
            current = profiles.firstOrNull { it.id == current }?.detourProfileId?.takeIf { it.isNotBlank() }
        }
        return false
    }

    // ------------------------------------------------------------------ 路由规则
    private sealed interface RuleAction {
        data class Route(val outboundTag: String) : RuleAction
        data object Reject : RuleAction
        data object HijackDns : RuleAction
    }

    private fun resolveRuleAction(ref: String, path: String): RuleAction? {
        val r = ref.trim()
        return when {
            r == OutboundRefs.DIRECT -> RuleAction.Route("direct")
            r == OutboundRefs.BLOCK -> RuleAction.Reject
            r == OutboundRefs.DNS -> RuleAction.HijackDns
            r == OutboundRefs.PROXY -> {
                if (finalTag.isBlank()) {
                    addError("ERROR_MISSING_OUTBOUND", "$path.outbound", "规则指向当前节点，但当前没有可用节点", "选择一个节点，或把规则出站改为直连/具体节点")
                    null
                } else {
                    RuleAction.Route(finalTag)
                }
            }
            OutboundRefs.isProfile(r) -> {
                val id = OutboundRefs.profileId(r)
                val built = generatedProfiles[id]
                if (built != null) {
                    RuleAction.Route(built.tag)
                } else {
                    val known = profiles.firstOrNull { it.id == id }
                    val reason = when {
                        known == null -> "规则引用的节点不存在"
                        !known.enabled -> "规则引用的节点「${safeName(known)}」已被禁用"
                        else -> "规则引用的节点「${safeName(known)}」无法生成配置（请检查该节点）"
                    }
                    addError("ERROR_MISSING_OUTBOUND", "$path.outbound", reason, "把规则指向一个可用节点/分组，或删除该规则")
                    null
                }
            }
            OutboundRefs.isGroup(r) -> {
                val id = OutboundRefs.groupId(r)
                val group = groups.firstOrNull { it.id == id }
                when {
                    group == null -> {
                        addError("ERROR_MISSING_OUTBOUND", "$path.outbound", "规则引用的分组不存在", "重新选择规则出站")
                        null
                    }
                    group.type == GroupType.CHAIN -> {
                        val built = generatedChains[id]
                        if (built == null) {
                            addError(
                                "ERROR_CHAIN_NOT_READY",
                                "$path.outbound",
                                "链式分组「${safeName(group.name)}」尚未展开为出站链",
                                "在链式代理编辑器中选择可用的跳并重新生成配置",
                            )
                            null
                        } else {
                            RuleAction.Route(built.lastTag)
                        }
                    }
                    group.type == GroupType.FOLDER -> {
                        addError(
                            "ERROR_GROUP_NOT_OUTBOUND",
                            "$path.outbound",
                            "分组「${safeName(group.name)}」是普通文件夹，不能作为规则出站",
                            "把该分组类型改为「选择组」或「自动测速组」，或让规则指向具体节点",
                        )
                        null
                    }
                    else -> {
                        val built = generatedGroups[id]
                        if (built == null) {
                            addError(
                                "ERROR_MISSING_OUTBOUND",
                                "$path.outbound",
                                "规则引用的分组「${safeName(group.name)}」没有可用成员",
                                "向该分组添加可用节点",
                            )
                            null
                        } else {
                            RuleAction.Route(built.tag)
                        }
                    }
                }
            }
            else -> {
                addError(
                    "ERROR_MISSING_OUTBOUND",
                    "$path.outbound",
                    "规则引用了未知的出站",
                    "可选：direct、block、proxy、dns、profile:<节点>、group:<分组>",
                )
                null
            }
        }
    }

    private fun buildRouteRules(): List<RouteRule> {
        return rules.filter { it.enabled }.sortedWith(compareBy({ it.sortOrder }))
    }

    private fun conditionFor(rule: RouteRule, path: String, values: List<String>): JsonObject? {
        fun list(key: String, entries: List<String> = values): JsonObject = buildJsonObject {
            putJsonArray(key) { entries.forEach { add(JsonPrimitive(it)) } }
        }
        // 与 EngineValidator 共用 RuleValues 格式校验（sing-box 没有走 E 校验器，这里必须同样拦截）
        if (rule.type in setOf(
                RuleType.DOMAIN, RuleType.DOMAIN_SUFFIX, RuleType.DOMAIN_KEYWORD,
                RuleType.PACKAGE, RuleType.INBOUND, RuleType.PORT,
            )
        ) {
            for (value in values) {
                val message = RuleValues.formatError(rule.type, value) ?: continue
                addError("ERROR_INVALID_RULE", "$path.value", message, "检查规则值格式")
                return null
            }
        }
        return when (rule.type) {
            // 1.14.12 DomainForMatch 小写化查询名。旧备份可能绕过编辑器的规范化，
            // 字面量须同样小写化，正则表达式则保持原样。
            RuleType.DOMAIN -> list("domain", values.map { it.lowercase() })
            RuleType.DOMAIN_SUFFIX -> list("domain_suffix", values.map { it.lowercase() })
            RuleType.DOMAIN_KEYWORD -> list("domain_keyword", values.map { it.lowercase() })
            RuleType.DOMAIN_REGEX -> {
                for (value in values) {
                    val message = RuleValues.regexError(value)
                    if (message != null) {
                        addError("ERROR_INVALID_RULE", "$path.value", message, "只接受 RE2 子集；每条正则写一行")
                        return null
                    }
                }
                list("domain_regex")
            }
            RuleType.IP_CIDR -> {
                for (value in values) {
                    if (!isValidCidrOrIp(value)) {
                        addError("ERROR_INVALID_RULE", "$path.value", "IP CIDR 格式非法", "示例：192.168.1.0/24 或 2001:db8::/32")
                        return null
                    }
                }
                list("ip_cidr")
            }
            RuleType.PORT -> buildPortCondition(values, path)
            RuleType.PROTOCOL -> {
                val allowed = values.map { it.lowercase() }
                val bad = allowed.filter { it !in SNIFF_PROTOCOLS }
                if (bad.isNotEmpty()) {
                    addError(
                        "ERROR_INVALID_RULE",
                        "$path.value",
                        "协议规则值不受支持",
                        "可用值：${SNIFF_PROTOCOLS.joinToString()}",
                    )
                    return null
                }
                buildJsonObject { putJsonArray("protocol") { allowed.forEach { add(JsonPrimitive(it)) } } }
            }
            RuleType.INBOUND -> list("inbound", probe.userInboundTags(values))
            RuleType.PACKAGE -> list("package_name")
            RuleType.UID -> {
                val ids = ArrayList<Int>()
                for (value in values) {
                    val uid = value.toLongOrNull()
                    if (uid == null || uid !in 0..Int.MAX_VALUE.toLong()) {
                        addError("ERROR_INVALID_RULE", "$path.value", "UID 必须是 0 到 2147483647 的整数")
                        return null
                    }
                    ids += uid.toInt()
                }
                buildJsonObject { putJsonArray("user_id") { ids.forEach { add(JsonPrimitive(it)) } } }
            }
            RuleType.GEOSITE, RuleType.GEOIP -> {
                val kind = if (rule.type == RuleType.GEOSITE) RuleSetKind.GEOSITE else RuleSetKind.GEOIP
                val tags = ArrayList<String>()
                for (name in values) {
                    val definition = RuleSets.definition(kind, name)
                    if (definition == null) {
                        addError(
                            "ERROR_INVALID_RULE",
                            "$path.value",
                            "规则集名称非法（只允许字母、数字与 !@._-）",
                            "示例：cn、geolocation-!cn、gfw、category-ads-all",
                        )
                        continue
                    }
                    if (definition.tag in request.availableRuleSets) {
                        usedRuleSets.putIfAbsent(definition.tag, RuleSetFile(definition.tag, definition.fileName, definition.url))
                        tags += definition.tag
                    } else {
                        addError(
                            "ERROR_RULESET_MISSING",
                            "$path.value",
                            "规则集 ${definition.tag} 尚未缓存，无法生成使用该规则集的规则",
                            "先在「规则集」页面更新/下载该规则集，或删除这条规则",
                        )
                    }
                }
                if (tags.isEmpty()) return null
                buildJsonObject { putJsonArray("rule_set") { tags.distinct().forEach { add(JsonPrimitive(it)) } } }
            }
        }
    }

    private fun buildPortCondition(values: List<String>, path: String): JsonObject? {
        val ports = ArrayList<Int>()
        val ranges = ArrayList<String>()
        for (value in values) {
            val token = value.trim()
            if (token.isEmpty()) continue
            val rangeSep = token.indexOfFirst { it == '-' || it == ':' }
            if (rangeSep > 0) {
                val start = token.substring(0, rangeSep).trim().toIntOrNull()
                val end = token.substring(rangeSep + 1).trim().toIntOrNull()
                if (start == null || end == null || start !in 1..65535 || end !in 1..65535 || start > end) {
                    addError("ERROR_INVALID_RULE", "$path.value", "端口范围格式非法", "示例：80,443,8000-9000")
                    return null
                }
                ranges += "$start:$end"
            } else {
                val port = token.toIntOrNull()
                if (port == null || port !in 1..65535) {
                    addError("ERROR_INVALID_RULE", "$path.value", "端口必须是 1 到 65535 的整数", "示例：80,443,8000-9000")
                    return null
                }
                ports += port
            }
        }
        if (ports.isEmpty() && ranges.isEmpty()) {
            addError("ERROR_INVALID_RULE", "$path.value", "端口规则为空")
            return null
        }
        return when {
            ports.isNotEmpty() && ranges.isEmpty() -> buildJsonObject {
                putJsonArray("port") { ports.forEach { add(JsonPrimitive(it)) } }
            }
            ports.isEmpty() -> buildJsonObject {
                putJsonArray("port_range") { ranges.forEach { add(JsonPrimitive(it)) } }
            }
            else -> buildJsonObject {
                put("type", "logical")
                put("mode", "or")
                putJsonArray("rules") {
                    add(buildJsonObject {
                        putJsonArray("port") { ports.forEach { add(JsonPrimitive(it)) } }
                    })
                    add(buildJsonObject {
                        putJsonArray("port_range") { ranges.forEach { add(JsonPrimitive(it)) } }
                    })
                }
            }
        }
    }

    private fun actionObject(action: RuleAction): JsonObject = buildJsonObject {
        when (action) {
            is RuleAction.Route -> {
                put("action", "route")
                put("outbound", action.outboundTag)
            }
            RuleAction.Reject -> put("action", "reject")
            RuleAction.HijackDns -> put("action", "hijack-dns")
        }
    }

    // 先生成路由规则 JSON 数组（同时登记规则集引用与相关校验）
    private fun buildRuleJsons(routeRules: List<RouteRule>): List<JsonObject> {
        val jsonRules = ArrayList<JsonObject>()
        if (probe != null) {
            // Check the authenticated tunnel's payload before even the DNS hijack rule.
            // Allow a cold TLS client to start without extending the global sniff timeout.
            jsonRules += buildJsonObject {
                put("inbound", RouteProbeListener.TAG)
                put("network", "tcp")
                put("port", 443)
                put("action", "sniff")
                put("sniffer", "tls")
                put("timeout", "2s")
            }
            jsonRules += buildJsonObject {
                put("type", "logical")
                put("mode", "and")
                putJsonArray("rules") {
                    add(buildJsonObject { put("inbound", RouteProbeListener.TAG) })
                    add(buildJsonObject {
                        put("network", "tcp")
                        put("port", 443)
                        put("protocol", "tls")
                        put("invert", true)
                    })
                }
                put("action", "reject")
            }
        }
        // sniff 是非终结动作：放在最前面，对连接做协议/域名嗅探后继续匹配后续规则。
        // 无条件生成 sniff：即使设置里关闭嗅探、FakeIP 也关闭，hijack-dns 的 protocol=dns 条件仍依赖 sniff，
        // 否则 DNS 劫持会静默失效（不劫持系统 DNS -> 直连泄漏）。
        jsonRules += buildJsonObject { put("action", "sniff") }
        // 三种模式都无条件插入 DNS 劫持规则（sniff 之后、用户规则之前）。
        // 必须带 protocol=dns 条件：不加条件会劫持所有 UDP（STUN/QUIC 等），导致应用无网。
        // 53 劫持范围收窄：ip_is_private=false 表示发往局域网路由器（192.168/10/172.16/fe80 等）的 53 查询
        // 不劫持，交给后面的局域网直连规则直接发给路由器；只劫持发往公网 DNS 的查询。
        jsonRules += buildJsonObject {
            put("protocol", "dns")
            put("ip_is_private", false)
            put("action", "hijack-dns")
        }
        // 三内核 FakeIP 段安全兜底（198.18.0.0/15、fc00::/18、2001:2::/48）：
        // 放在 hijack-dns 之后、用户规则与 bypassLan/ip_is_private 之前，覆盖规则/全局/直连三种模式与
        // FakeIP 开/关两种状态。假 IP 只能经 FakeIP 映射还原为域名后路由，绝不能直接拨号或发给节点。
        //
        // sing-box 1.14 语义（route/route.go prepareMatchMetadata）：
        // - FakeIP 开启且映射存在：目标在进入规则匹配前已被 FakeIP store 还原成域名（Destination=Fqdn），
        //   本规则的 ip_cidr 条件不会命中，域名规则/直连/节点仍按原样生效；
        // - FakeIP 开启且映射缺失：FakeIP store 在规则匹配前直接返回 "missing fakeip record"，
        //   连接快速失败（不会拨号/发往节点）；本规则是任何仍以假 IP 进入路由时的兜底 REJECT；
        // - FakeIP 关闭或跨内核残留假 IP：store 不接管，本规则快速 REJECT（浏览器可重查 DNS），
        //   避免落到 bypassLan 的 ip_is_private 直连或 MATCH 节点造成 5 秒超时/发给节点。
        // 直连模式也必须保留：切直连后旧 FakeIP 缓存无法映射时同样快速 REJECT。
        jsonRules += buildJsonObject {
            putJsonArray("ip_cidr") {
                add(JsonPrimitive("198.18.0.0/15"))
                add(JsonPrimitive("fc00::/18"))
                add(JsonPrimitive("2001:2::/48"))
            }
            put("action", "reject")
            // no_drop：使用默认 reject（发 RST/拒绝应答）而不是静默丢包，客户端可立即重查 DNS。
            put("no_drop", true)
        }
        if (settings.ipv6Mode == Ipv6Mode.DISABLED) {
            jsonRules += buildJsonObject {
                putJsonArray("ip_cidr") { add(JsonPrimitive("::/0")) }
                put("action", "reject")
            }
        }
        // An explicit proxy client must not be redirected to DIRECT by LAN/user bypass rules.
        if (settings.localMixedEnabled && !isDirectMode && finalTag.isNotBlank()) {
            jsonRules += buildJsonObject {
                putJsonArray("inbound") { add(JsonPrimitive("mixed-in")) }
                put("action", "route")
                put("outbound", finalTag)
            }
        }
        // 局域网域名三内核常驻过滤（规则/全局/直连三种模式都生成）：
        // .lan / .local / .home.arpa / .internal / localhost 永远直连，不走代理也不落入 FakeIP。
        jsonRules += buildJsonObject {
            putJsonArray("domain_suffix") { DnsServerRules.LAN_DOMAIN_SUFFIXES.forEach { add(JsonPrimitive(it)) } }
            if (DnsServerRules.lanServers(request.platform, settings.ipv6Mode != Ipv6Mode.DISABLED).isEmpty()) {
                put("action", "reject")
            } else {
                put("action", "route")
                put("outbound", "direct-lan")
            }
        }
        // 公网 DNS 才劫持；私网 DNS 在所有模式下直达底层网络，不落入 GLOBAL 代理出口。
        jsonRules += buildJsonObject {
            putJsonArray("ip_cidr") { LanBypassRules.dnsBypassRanges(ipv6Enabled).forEach { add(JsonPrimitive(it)) } }
            putJsonArray("port") { add(JsonPrimitive(53)) }
            put("action", "route")
            put("outbound", "direct")
        }
        addWarning("BUILTIN_SAFETY_RULE_PRIORITY", "rules", "DNS 劫持、假 IP 拒绝、LAN 名称/私网 DNS 保护先于用户规则；规则模式 FakeIP 开启时还会优先拒绝 DoT 853")
        // FakeIP 下 GEOIP / IP-CIDR 规则：FakeIP 开启时目标地址已被还原成域名，IP 规则不会直接命中。
        // 这里插入非终结 resolve 动作，让 sing-box 先按 DNS 规则解析出真实 IP 再继续匹配后续 IP 规则；
        // 绕过大陆的 geoip-cn 半边同理（不然它会被静默跳过）。
        var ipResolutionInserted = false
        fun ensureIpResolution() {
            if (!settings.dns.fakeIp || ipResolutionInserted) return
            ipResolutionInserted = true
            jsonRules += buildJsonObject { put("action", "resolve") }
            addWarning(
                "FAKEIP_IP_RULE_RESOLVE",
                "settings.dns.fakeIp",
                "FakeIP 的真实 IP 解析放在首条需要它的 IP/GEOIP 规则之前，前序已命中的域名/应用规则不会额外解析",
                "如需严格控制解析行为，可改用域名规则或关闭 FakeIP",
            )
        }
        // DoT 853 可选 reject：FakeIP 模式下 53 劫持覆盖不到 DNS over TLS，可选把 853 直接拒绝，
        // 让客户端回退到被劫持的 53（避免 DoT 绕过 FakeIP/DNS 规则）。
        if (isRuleMode && settings.dns.fakeIp) {
            jsonRules += buildJsonObject {
                putJsonArray("port") { add(JsonPrimitive(853)) }
                put("action", "reject")
            }
        }
        if (isRuleMode) {
            val appWireGuard = AppRouteWireGuard(
                request, KernelEngine.SING_BOX, generatedProfiles::containsKey,
                generatedProxy = finalGroupId?.let(OutboundRefs::group) ?: selected?.id?.let(OutboundRefs::profile),
            )
            for ((ruleIndex, rule) in routeRules.withIndex()) {
                val path = "rules[$ruleIndex]"
                val values = RuleValues.split(rule.type, rule.value)
                if (values.isEmpty()) {
                    addError("ERROR_INVALID_RULE", "$path.value", "规则值为空", "填写域名、IP、端口等匹配值")
                    continue
                }
                if (rule.type == RuleType.IP_CIDR && !isDirectMode &&
                    rule.outbound.trim() == OutboundRefs.DIRECT
                ) {
                    val conflict = values.any {
                        FakeIpRangeGuard.conflictsWithFakeIpRange(
                            it, KernelEngine.SING_BOX, settings.dns.fakeIp, ipv6Enabled, rule.invert,
                        )
                    }
                    if (conflict && !rule.invert) {
                        addError(
                            "ERROR_FAKEIP_RANGE_DIRECT", "$path.value",
                            "用户 IP-CIDR 规则命中当前内核 FakeIP 段且出站为 direct；FakeIP 连接必须经 sniffing 还原域名后路由，不能直接直连假 IP",
                            "把该规则改为域名/geosite/geoip 规则，或关闭 FakeIP 后使用真实 IP/CIDR 规则",
                        )
                        continue
                    }
                    if (conflict && rule.invert) {
                        addWarning(
                            "FAKEIP_RANGE_DIRECT_INVERT", "$path.value",
                            "取反的 IP-CIDR 规则补集覆盖 FakeIP 段；FakeIP 段兜底 reject 排在用户规则之前会优先拒绝假 IP",
                            "建议显式排除 FakeIP 段，或改用域名规则",
                        )
                    }
                }
                val action = resolveRuleAction(rule.outbound, path) ?: continue
                val condition = conditionFor(rule, path, values) ?: continue
                val appError = AppRouteValidation.error(request, rule, path)
                if (appError != null) {
                    addError(appError.code, appError.path, appError.message, appError.hint)
                    continue
                }
                appWireGuard.warning(rule, path)?.let { addWarning(it.code, it.path, it.message, it.hint) }
                if (rule.type == RuleType.IP_CIDR || rule.type == RuleType.GEOIP) ensureIpResolution()
                val inverted = LinkedHashMap<String, JsonElement>(condition)
                if (rule.invert) inverted["invert"] = JsonPrimitive(true)
                for ((key, value) in actionObject(action)) inverted[key] = value
                jsonRules += JsonObject(inverted)
            }
        }
        // 三核统一（A 线）：bypassLan/bypassCn 仅在「规则」模式生效；全局/直连模式全部流量走
        // MATCH/final，内置直连规则同样不生效（否则全局模式下 LAN 会绕过当前节点，语义不一致）。
        // 规则顺序：sniff → hijack-dns → FakeIP 段 REJECT → 用户规则（sortOrder）→ bypassLan → bypassCn → final。
        if (isRuleMode && settings.bypassLan) {
            jsonRules += buildJsonObject {
                // 1.0.16 #8：bypassLan 私网段与 Mihomo / Xray 共用 [LanBypassRules]（RFC1918 + 链路本地）。
                // 不再用 sing-box 内置 ip_is_private（其集合还包含 0/8、127/8、CGNAT、198.18/15 FakeIP 等，
                // 与另外两核口径不一致，且会把 FakeIP 段直连）。
                // 1.0.16 追加审计：IPv6 ULA fc00::/7 仍覆盖 sing-box FakeIP 池 fc00::/18，但本规则排在 FakeIP 段
                // REJECT（最前）之后，假 IP 先被拒；只有排在 FakeIP 之前的直连旁路（Xray 私有 IP:53）才需用
                // [LanBypassRules.dnsBypassRanges] 挖掉 FakeIP 段（sing-box 由 hijack-dns 的 ip_is_private=false 收窄）。
                putJsonArray("ip_cidr") {
                    LanBypassRules.ranges(ipv6Enabled).forEach { add(JsonPrimitive(it)) }
                }
                put("action", "route")
                put("outbound", "direct")
            }
        }
        if (isRuleMode) {
            if (settings.bypassCn) {
                for ((kind, name) in listOf(RuleSetKind.GEOSITE to "cn", RuleSetKind.GEOIP to "cn")) {
                    val definition = RuleSets.definition(kind, name) ?: continue
                    if (definition.tag in request.availableRuleSets) {
                        usedRuleSets.putIfAbsent(definition.tag, RuleSetFile(definition.tag, definition.fileName, definition.url))
                        if (kind == RuleSetKind.GEOIP) ensureIpResolution()
                        jsonRules += buildJsonObject {
                            putJsonArray("rule_set") { add(JsonPrimitive(definition.tag)) }
                            put("action", "route")
                            put("outbound", "direct")
                        }
                    } else {
                        addError(
                            "ERROR_RULESET_MISSING",
                            "settings.bypassCn",
                            "规则集 ${definition.tag} 尚未缓存，无法启用「绕过大陆」",
                            "先在「规则集」页面更新/下载该规则集，或关闭「绕过大陆」",
                        )
                    }
                }
            }
        }
        return jsonRules
    }

    private fun buildRoute(jsonRules: List<JsonObject>, ruleSetFiles: List<RuleSetFile>): JsonObject {
        val ruleSetJson = buildJsonArray {
            for (file in ruleSetFiles) {
                add(buildJsonObject {
                    put("tag", file.tag)
                    put("type", "local")
                    put("format", "binary")
                    put("path", File(request.ruleSetDir, file.fileName).path)
                })
            }
        }
        val resolverTarget = when {
            isDirectMode -> "dns-direct"
            settings.dns.resolveProxyDomainsVia == DnsTarget.REMOTE -> "dns-remote"
            else -> "dns-direct"
        }
        return buildJsonObject {
            putJsonArray("rules") { jsonRules.forEach { add(it) } }
            if (ruleSetJson.isNotEmpty()) put("rule_set", ruleSetJson)
            put("final", if (isDirectMode) "direct" else finalTag)
            put("auto_detect_interface", true)
            // 只有存在按应用（PACKAGE/UID）规则时才需要进程/UID 查找；其余配置不开 find_process。
            val needsProcessLookup = isRuleMode && rules.any {
                it.enabled && (it.type == RuleType.PACKAGE || it.type == RuleType.UID)
            }
            if (request.platform.isAndroid && needsProcessLookup) put("find_process", true)
            put("default_domain_resolver", resolverTarget)
        }
    }

    // ------------------------------------------------------------------ DNS
    private fun buildDns(): JsonObject {
        val dns = settings.dns
        val dnsRules = ArrayList<JsonObject>()
        val servers = ArrayList<JsonObject>()
        val lanServers = DnsServerRules.lanServers(request.platform, settings.ipv6Mode != Ipv6Mode.DISABLED)
        if (lanServers.isEmpty()) {
            addWarning("DNS_LAN_UNAVAILABLE", "platform.lanDnsServers", "当前底层网络未提供可用的私网 DNS：局域网域名解析和连接会明确拒绝，不会转发到公网 DNS", "连接提供私网 DNS 的局域网后重连")
        } else {
            servers += buildJsonObject {
                put("type", "udp")
                put("tag", "dns-lan")
                put("server", lanServers.first())
                put("server_port", 53)
                put("detour", "direct")
            }
        }
        // 必须先于用户规则，且 FakeIP 开关不影响 LAN 隔离。
        dnsRules += dnsLanDirectRule()
        if (dns.remote.detour == DnsDetour.DIRECT && dns.finalTarget == DnsTarget.REMOTE && !isDirectMode) {
            addWarning("DNS_REMOTE_DETOUR_DIRECT", "settings.dns.remote.detour", "DNS final/规则可选择远程服务器，但该服务器配置为 DIRECT detour，查询不会经代理", "如需经代理查询，请选择 PROXY，并确认对应出站可用")
        }
        if (dns.fakeIp) {
            addWarning("DNS_HTTPS_SVCB_SUPPRESSED", "settings.dns.fakeIp", "FakeIP 模式下 HTTPS/SVCB 查询类型会被空 NOERROR 应答抑制，相关服务绑定提示不可用")
        }
        if (dns.fakeIp) {
            addWarning("DNS_DOT_853_UNMITIGATED", "settings.dns.fakeIp", "FakeIP/DNS 劫持只覆盖 53 端口；DoT 853 可能绕过 DNS 规则", "在路由规则中显式拒绝 853，或在客户端关闭 DoT")
        }

        // 解析环与 bootstrap：sing-box 的 route.default_domain_resolver 必须是 IP 字面量的直连服务器；
        // 仅当显式选择 resolveProxyDomainsVia=REMOTE 时才用 dns-remote，并要求 remote host 与节点服务器都是 IP。
        val remoteResolverMode = !isDirectMode && dns.resolveProxyDomainsVia == DnsTarget.REMOTE
        if (remoteResolverMode) {
            if (dns.remote.host.isNotBlank() && !isIpLiteral(dns.remote.host)) {
                addError(
                    "DNS_BOOTSTRAP_INVALID", "settings.dns.remote.host",
                    "resolveProxyDomainsVia=REMOTE 时远程 DNS 服务器必须是 IP 字面量（域名会经 default_domain_resolver 指向自身形成解析环）",
                    "把远程 DNS 改为 IP（如 1.1.1.1），或把 resolveProxyDomainsVia 改回直连",
                )
            }
            for ((index, profile) in profiles.withIndex()) {
                if (!profile.enabled) continue
                if (profile.server.isNotBlank() && !isIpLiteral(profile.server)) {
                    addError(
                        "DNS_BOOTSTRAP_INVALID", "profiles[$index].server",
                        "resolveProxyDomainsVia=REMOTE 时节点服务器必须是 IP 字面量：域名节点需先解析才能连代理，经代理的远程 DNS 会形成解析环",
                        "把节点服务器改为 IP，或把 resolveProxyDomainsVia 改回直连",
                    )
                }
            }
        } else if (dns.direct.host.isNotBlank() && !isIpLiteral(dns.direct.host)) {
            addError(
                "DNS_BOOTSTRAP_INVALID", "settings.dns.direct.host",
                "直连 DNS 服务器必须是 IP 字面量的 bootstrap：域名 host 会经 default_domain_resolver 指向自身递归解析",
                "把直连 DNS 改为 IP（如 223.5.5.5），或为它单独配置 bootstrap",
            )
        }
        val bootstrapTag = if (remoteResolverMode) "dns-remote" else "dns-direct"
        val ipv4OnlyEffective = settings.ipv6Mode == Ipv6Mode.DISABLED || dns.strategy == IpStrategy.IPV4_ONLY
        val ipv6OnlyEffective = settings.ipv6Mode != Ipv6Mode.DISABLED && dns.strategy == IpStrategy.IPV6_ONLY
        val fakeIpQueryTypes = when {
            ipv4OnlyEffective -> listOf("A")
            ipv6OnlyEffective -> listOf("AAAA")
            else -> listOf("A", "AAAA")
        }
        val suppressedQueryTypes = when {
            ipv4OnlyEffective -> listOf("AAAA")
            ipv6OnlyEffective -> listOf("A")
            else -> emptyList()
        }
        val dnsStrategy = when {
            ipv4OnlyEffective -> "ipv4_only"
            ipv6OnlyEffective -> "ipv6_only"
            dns.strategy == IpStrategy.PREFER_IPV6 -> "prefer_ipv6"
            else -> "prefer_ipv4"
        }

        if (isDirectMode) {
            val directServer = dnsServerJson(
                "dns-direct", dns.direct, "dns.direct",
                forceDirect = true,
                domainResolverTag = if (isIpLiteral(dns.direct.host)) null else bootstrapTag.takeIf { it != "dns-direct" },
            )
            if (directServer != null) servers += directServer
            // 1.0.10：直连模式也保留 FakeIP 服务/映射，切模式后浏览器旧假 IP 连接可经映射还原域名并直连；
            // 无映射的假 IP 由 FakeIP 服务/兜底快速失败，不再 5 秒直连拨号超时。
            if (dns.fakeIp) servers += dnsFakeIpServer()
            if (suppressedQueryTypes.isNotEmpty()) dnsRules += dnsPredefinedRule(suppressedQueryTypes)
            if (dns.fakeIp) {
                dnsRules += dnsHttpsHintRule()
                dnsRules += dnsFakeIpRouteRule(fakeIpQueryTypes)
            }
            return buildJsonObject {
                putJsonArray("servers") { servers.forEach { add(it) } }
                putJsonArray("rules") { dnsRules.forEach { add(it) } }
                put("final", "dns-direct")
                put("strategy", dnsStrategy)
                if (!dns.cache) put("disable_cache", true)
            }
        }

        val remoteServer = dnsServerJson(
            "dns-remote", dns.remote, "dns.remote", forceDirect = false,
            domainResolverTag = if (isIpLiteral(dns.remote.host)) null else bootstrapTag.takeIf { it != "dns-remote" },
        )
        if (remoteServer != null) servers += remoteServer
        val directServer = dnsServerJson(
            "dns-direct", dns.direct, "dns.direct", forceDirect = false,
            domainResolverTag = if (isIpLiteral(dns.direct.host)) null else bootstrapTag.takeIf { it != "dns-direct" },
        )
        if (directServer != null) servers += directServer
        val fakeIpEnabled = dns.fakeIp
        if (fakeIpEnabled) servers += dnsFakeIpServer()
        if (suppressedQueryTypes.isNotEmpty()) dnsRules += dnsPredefinedRule(suppressedQueryTypes)
        // 用户 DNS 规则（按 sortOrder 排序，path 使用原列表下标便于定位）
        val sortedDnsRules = dns.rules.withIndex()
            .filter { it.value.enabled }
            .sortedWith(compareBy({ it.value.sortOrder }, { it.index }))
        for ((originalIndex, rule) in sortedDnsRules) {
            val path = "dns.rules[$originalIndex]"
            val rawValues = splitValues(rule.value)
            if (rawValues.isEmpty()) {
                addError("INVALID_RULE", "$path.value", "DNS 规则值为空", "填写域名或规则集名称")
                continue
            }
            val values = normalizeDnsRuleValues(rule.type, rawValues, path) ?: continue
            if (values.isEmpty()) continue
            val condition = when (rule.type) {
                DnsRuleType.DOMAIN -> buildJsonObject { putJsonArray("domain") { values.forEach { add(JsonPrimitive(it)) } } }
                DnsRuleType.DOMAIN_SUFFIX -> buildJsonObject { putJsonArray("domain_suffix") { values.forEach { add(JsonPrimitive(it)) } } }
                DnsRuleType.DOMAIN_KEYWORD -> buildJsonObject { putJsonArray("domain_keyword") { values.forEach { add(JsonPrimitive(it)) } } }
                DnsRuleType.GEOSITE -> {
                    val tags = ArrayList<String>()
                    for (name in values) {
                        val definition = RuleSets.definition(RuleSetKind.GEOSITE, name)
                        if (definition == null) {
                            addError("INVALID_RULE", "$path.value", "规则集名称非法（只允许字母、数字与 !@._-）")
                            continue
                        }
                        if (definition.tag in request.availableRuleSets) {
                            usedRuleSets.putIfAbsent(definition.tag, RuleSetFile(definition.tag, definition.fileName, definition.url))
                            tags += definition.tag
                        } else {
                            addError(
                                "RULESET_MISSING",
                                "$path.value",
                                "规则集 ${definition.tag} 尚未缓存，无法生成该 DNS 规则",
                                "先在「规则集」页面更新/下载该规则集，或删除这条 DNS 规则",
                            )
                        }
                    }
                    if (tags.isEmpty()) continue
                    buildJsonObject { putJsonArray("rule_set") { tags.distinct().forEach { add(JsonPrimitive(it)) } } }
                }
            }
            val json = LinkedHashMap<String, JsonElement>(condition)
            when (rule.target) {
                DnsTarget.REMOTE -> {
                    json["action"] = JsonPrimitive("route")
                    json["server"] = JsonPrimitive("dns-remote")
                }
                DnsTarget.DIRECT -> {
                    json["action"] = JsonPrimitive("route")
                    json["server"] = JsonPrimitive("dns-direct")
                }
                DnsTarget.REJECT -> json["action"] = JsonPrimitive("reject")
            }
            dnsRules += JsonObject(json)
        }
        // 绕过大陆 DNS 配套：用户 DNS 规则之后、FakeIP 之前插入 geosite-cn -> dns-direct，
        // 与 Mihomo fake-ip-filter(geosite:cn)/nameserver-policy、Xray dns-direct domains 对齐；
        // 国内域名因此不会拿到 FakeIP，也避免 DNS 走代理泄漏。
        if (isRuleMode && settings.bypassCn) {
            val definition = RuleSets.definition(RuleSetKind.GEOSITE, "cn")
            if (definition != null) {
                if (definition.tag in request.availableRuleSets) {
                    usedRuleSets.putIfAbsent(definition.tag, RuleSetFile(definition.tag, definition.fileName, definition.url))
                    dnsRules += buildJsonObject {
                        putJsonArray("rule_set") { add(JsonPrimitive(definition.tag)) }
                        put("action", "route")
                        put("server", "dns-direct")
                    }
                } else {
                    addError(
                        "RULESET_MISSING", "settings.bypassCn",
                        "规则集 ${definition.tag} 尚未缓存，无法插入绕过大陆的 DNS 直连规则",
                        "先在「规则集」页面更新/下载该规则集，或关闭「绕过大陆」",
                    )
                }
            }
        }
        if (fakeIpEnabled) {
            // HTTPS/SVCB 记录不交给 FakeIP，统一返回空应答，避免客户端用 DNS hint 绕过 FakeIP 映射。
            dnsRules += dnsHttpsHintRule()
            // 局域网域名不分配 FakeIP，走直连 DNS。
        }
        if (dns.finalTarget == DnsTarget.REJECT) {
            // 先于 FakeIP 规则：final=REJECT 不能被 FakeIP 的 A/AAAA 路由架空。
            dnsRules += buildJsonObject { put("action", "reject") }
        }
        if (fakeIpEnabled) {
            dnsRules += dnsFakeIpRouteRule(fakeIpQueryTypes)
        }
        val finalServer = when (dns.finalTarget) {
            DnsTarget.REMOTE -> "dns-remote"
            DnsTarget.DIRECT -> "dns-direct"
            DnsTarget.REJECT -> "dns-direct"
        }
        return buildJsonObject {
            putJsonArray("servers") { servers.forEach { add(it) } }
            putJsonArray("rules") { dnsRules.forEach { add(it) } }
            put("final", finalServer)
            put("strategy", dnsStrategy)
            if (!dns.cache) put("disable_cache", true)
        }
    }

    private fun dnsPredefinedRule(queryTypes: List<String>): JsonObject = buildJsonObject {
        putJsonArray("query_type") { queryTypes.forEach { add(JsonPrimitive(it)) } }
        put("action", "predefined")
        put("rcode", "NOERROR")
    }

    private fun dnsFakeIpServer(): JsonObject = buildJsonObject {
        put("type", "fakeip")
        put("tag", "dns-fakeip")
        put("inet4_range", "198.18.0.0/15")
        if (settings.ipv6Mode != Ipv6Mode.DISABLED) put("inet6_range", "fc00::/18")
    }

    /** FakeIP 模式下 HTTPS/SVCB 记录返回空应答（避免客户端靠 DNS hint 绕过 FakeIP）。 */
    private fun dnsHttpsHintRule(): JsonObject = buildJsonObject {
        putJsonArray("query_type") {
            add(JsonPrimitive("HTTPS"))
            add(JsonPrimitive("SVCB"))
        }
        put("action", "predefined")
        put("rcode", "NOERROR")
    }

    /** LAN 仅使用底层网络私网 DNS，未提供时明确拒绝；绝不使用公网 dns-direct。 */
    private fun dnsLanDirectRule(): JsonObject = buildJsonObject {
        putJsonArray("domain_suffix") { DnsServerRules.LAN_DOMAIN_SUFFIXES.forEach { add(JsonPrimitive(it)) } }
        if (DnsServerRules.lanServers(request.platform, settings.ipv6Mode != Ipv6Mode.DISABLED).isEmpty()) {
            put("action", "reject")
        } else {
            put("action", "route")
            put("server", "dns-lan")
        }
    }

    private fun dnsFakeIpRouteRule(queryTypes: List<String>): JsonObject = buildJsonObject {
        putJsonArray("query_type") { queryTypes.forEach { add(JsonPrimitive(it)) } }
        put("action", "route")
        put("server", "dns-fakeip")
    }

    /**
     * DNS 规则值规范化：domain 去尾点/小写，domain_suffix 去通配符与冗余点，
     * keyword 禁止以 geosite:/regexp:/domain: 等规则前缀开头（防止把关键字注入成其他匹配器）。
     */
    private fun normalizeDnsRuleValues(type: DnsRuleType, values: List<String>, path: String): List<String>? {
        val out = ArrayList<String>(values.size)
        for (raw in values) {
            when (type) {
                DnsRuleType.DOMAIN -> {
                    val v = normalizeDnsName(raw)
                    if (v == null) {
                        addError("INVALID_RULE", "$path.value", "DNS 域名规则值非法（不能包含空白、冒号或斜杠）", "示例：only.example.com")
                        return null
                    }
                    out += v
                }
                DnsRuleType.DOMAIN_SUFFIX -> {
                    val v = normalizeDnsSuffix(raw)
                    if (v == null) {
                        addError("INVALID_RULE", "$path.value", "DNS 域名后缀规则值非法（不能包含空白、冒号或斜杠）", "示例：example.cn")
                        return null
                    }
                    out += v
                }
                DnsRuleType.DOMAIN_KEYWORD -> {
                    val v = raw.trim()
                    if (!isSafeDnsKeyword(v)) {
                        addError("INVALID_RULE", "$path.value", "DNS 关键字不能以 geosite:/regexp:/domain: 等规则前缀开头", "只填写普通关键字，如 ads")
                        return null
                    }
                    out += v
                }
                DnsRuleType.GEOSITE -> out += raw.trim()
            }
        }
        return out
    }

    private fun normalizeDnsName(raw: String): String? {
        val v = raw.trim().lowercase().trimEnd('.')
        if (v.isEmpty() || v.any { it.isWhitespace() || it == ':' || it == '/' }) return null
        return v
    }

    private fun normalizeDnsSuffix(raw: String): String? {
        var v = raw.trim().lowercase()
        if (v.startsWith("*.")) v = v.substring(2)
        v = v.trimStart('.').trimEnd('.')
        if (v.isEmpty() || v.any { it.isWhitespace() || it == ':' || it == '/' }) return null
        return v
    }

    private fun isSafeDnsKeyword(raw: String): Boolean {
        return DnsServerRules.isSafeDnsKeyword(raw)
    }

    private fun dnsServerJson(
        tag: String,
        config: DnsServerConfig,
        path: String,
        forceDirect: Boolean,
        domainResolverTag: String? = null,
    ): JsonObject? {
        val host = DnsServerRules.normalizeHost(config.host)
        if (host.isBlank()) {
            addError("MISSING_FIELD", "$path.host", "DNS 服务器地址不能为空", "填写 IP 地址（如 1.1.1.1）或域名")
            return null
        }
        if (!DnsServerRules.isValidHost(host)) {
            addError("INVALID_FIELD", "$path.host", "DNS 服务器地址包含非法字符或格式错误", "只填写 IP 或域名，不要包含空白、/、?、# 等字符")
            return null
        }
        if (DnsServerRules.isLanDomain(host)) {
            addError(
                "DNS_BOOTSTRAP_INVALID", "$path.host",
                "局域网域名 DNS 上游不支持独立私网引导解析，已拒绝向公网 bootstrap 查询",
                "将 DNS host 改为该服务器的私网 IP；DoH/DoT 可另填 TLS serverName",
            )
            return null
        }
        if (!DnsServerRules.isValidPort(config.port)) {
            addError("INVALID_PORT", "$path.port", "DNS 端口必须在 1 到 65535 之间", "留空使用默认端口")
            return null
        }
        val port = DnsServerRules.resolvePort(config)
        if (port !in 1..65535) {
            addError("INVALID_PORT", "$path.port", "DNS 端口必须在 1 到 65535 之间", "留空使用默认端口")
            return null
        }
        val type = when (config.protocol) {
            DnsProtocol.UDP -> "udp"
            DnsProtocol.TCP -> "tcp"
            DnsProtocol.TLS -> "tls"
            DnsProtocol.QUIC -> "quic"
            DnsProtocol.HTTPS -> "https"
        }
        val normalizedPath = if (config.protocol == DnsProtocol.HTTPS) {
            DnsServerRules.normalizePath(config.path) ?: run {
                addError("INVALID_FIELD", "$path.path", "DoH 路径不能包含空白、控制字符或查询串", "示例：/dns-query")
                return null
            }
        } else {
            null
        }
        val hostIsIp = DnsServerRules.isIpLiteral(host)
        if (!hostIsIp && (domainResolverTag == null || domainResolverTag == tag)) {
            // bootstrap 校验已在 buildDns 报错，这里跳过该服务器避免生成解析环配置。
            return null
        }
        val detour = if (forceDirect || isDirectMode || config.detour == DnsDetour.DIRECT) {
            null
        } else {
            finalTag.takeIf { it.isNotBlank() && it != "direct" }
        }
        return buildJsonObject {
            put("type", type)
            put("tag", tag)
            put("server", host)
            put("server_port", port)
            if (!hostIsIp && domainResolverTag != null) put("domain_resolver", domainResolverTag)
            if (normalizedPath != null) put("path", normalizedPath)
            if (config.protocol != DnsProtocol.UDP && config.protocol != DnsProtocol.TCP) {
                putJsonObject("tls") {
                    put("enabled", true)
                    val serverName = config.serverName.ifBlank { if (hostIsIp) "" else host }
                    if (serverName.isNotBlank()) put("server_name", serverName)
                    if (config.insecure) put("insecure", true)
                }
            }
            if (detour != null) put("detour", detour)
        }
    }

    // ------------------------------------------------------------------ 入站
    private fun buildInbounds(): JsonArray {
        val inbounds = ArrayList<JsonObject>()
        if (settings.serviceMode == ServiceMode.VPN) {
            inbounds += buildJsonObject {
                put("type", "tun")
                put("tag", "tun-in")
                putJsonArray("address") {
                    add(JsonPrimitive("172.19.0.1/30"))
                    // Keep IPv6 inside the VPN even when the routing policy rejects it.
                    add(JsonPrimitive("fdfe:dcba:9876::1/126"))
                }
                put("mtu", settings.tunMtu)
                put("auto_route", true)
                put("stack", settings.tunStack.wire)
                // 注意：sing-box 1.13 起移除了 TUN 入站的 legacy sniff 字段，改为路由里的
                // {"action":"sniff"}（在 buildRuleJsons 中作为首条规则生成）。
                val exclude = ArrayList<String>()
                if (settings.ipv6Mode == Ipv6Mode.PROXY_ONLY) {
                    exclude += "fc00::/7"
                    exclude += "fe80::/10"
                }
                // FakeIP IPv6 段 fc00::/18 不能从 TUN 排除（否则域名分流失效）。
                // 仅代理模式原本排除 fc00::/7；开启 FakeIP 时在排除列表里「挖掉」fc00::/18，
                // 改为排除 fc00::/7 中除 fc00::/18 以外的其余前缀（下方补集），保证 FakeIP 走 TUN。
                if (settings.dns.fakeIp && settings.ipv6Mode == Ipv6Mode.PROXY_ONLY) {
                    exclude.removeAll { it == "fc00::/7" }
                    exclude += listOf(
                        "fc00:4000::/18", "fc00:8000::/17", "fc01::/16", "fc02::/15", "fc04::/14",
                        "fc08::/13", "fc10::/12", "fc20::/11", "fc40::/10", "fc80::/9", "fd00::/8",
                    )
                }
                if (exclude.isNotEmpty()) {
                    putJsonArray("route_exclude_address") { exclude.distinct().forEach { add(JsonPrimitive(it)) } }
                }
            }
        }
        if (settings.localMixedEnabled) {
            inbounds += buildJsonObject {
                put("type", "mixed")
                put("tag", "mixed-in")
                put("listen", if (settings.lanShareEnabled) "0.0.0.0" else "127.0.0.1")
                put("listen_port", settings.localSocksPort)
                put("set_system_proxy", false)
                if (settings.lanShareEnabled && settings.lanUsername.isNotBlank() && settings.lanPassword.isNotBlank()) {
                    putJsonArray("users") {
                        add(buildJsonObject {
                            put("username", settings.lanUsername)
                            put("password", settings.lanPassword)
                        })
                    }
                }
            }
        }
        if (probe != null) inbounds += buildJsonObject {
            put("type", "http")
            put("tag", RouteProbeListener.TAG)
            put("listen", "127.0.0.1")
            put("listen_port", probe.port)
            put("set_system_proxy", false)
            putJsonArray("users") {
                add(buildJsonObject {
                    put("username", probe.username)
                    put("password", probe.password)
                })
            }
        }
        return buildJsonArray { inbounds.forEach { add(it) } }
    }

    // ------------------------------------------------------------------ 出站
    private fun buildOutbounds(routeRules: List<RouteRule>): JsonArray {
        val list = ArrayList<JsonObject>()
        list += buildJsonObject {
            put("type", "direct")
            put("tag", "direct")
            // direct 出站单独指定 domain_resolver=dns-direct：直连出站解析目标域名时始终走直连 DNS，
            // 即使 resolveProxyDomainsVia=REMOTE 也不把直连目标的解析交给远程 DNS。
            put("domain_resolver", "dns-direct")
        }
        if (DnsServerRules.lanServers(request.platform, settings.ipv6Mode != Ipv6Mode.DISABLED).isNotEmpty()) {
            list += buildJsonObject {
                put("type", "direct")
                put("tag", "direct-lan")
                put("domain_resolver", "dns-lan")
            }
        }
        list += buildJsonObject {
            // sing-box 1.14.12 仍支持 legacy block 出站（已核实；规则层用 action reject），保留以兼容既有 golden。
            put("type", "block")
            put("tag", "block")
        }
        for (built in generatedProfiles.values) {
            if (built.isEndpoint) continue
            list += buildOutbound(built)
        }
        for (built in generatedGroups.values) {
            list += buildGroupOutbound(built)
        }
        // CHAIN 组展开的合成出站（首跳→末跳），tag 统一由 ChainTags 生成。
        for (outbound in chainOutbounds.values) {
            list += outbound
        }
        // 单节点测速使用内核现有 URLTest API；未被路由引用的 yuy_auto 没有消费者，不创建常驻探测组。
        return buildJsonArray { list.forEach { add(it) } }
    }

    private fun buildEndpoints(): JsonArray {
        val list = ArrayList<JsonObject>()
        for (built in generatedProfiles.values) {
            if (!built.isEndpoint) continue
            list += buildOutbound(built)
        }
        return buildJsonArray { list.forEach { add(it) } }
    }

    private fun buildGroupOutbound(built: BuiltGroup): JsonObject = buildJsonObject {
        put("type", built.type)
        put("tag", built.tag)
        putJsonArray("outbounds") { built.memberTags.forEach { add(JsonPrimitive(it)) } }
        if (built.type == "selector") {
            built.defaultTag?.let { put("default", it) }
            put("interrupt_exist_connections", true)
        } else {
            put("url", built.group.testUrl.ifBlank { settings.testUrl.ifBlank { DEFAULT_TEST_URL } })
            put("interval", "${built.group.testIntervalSeconds.coerceAtLeast(10)}s")
            put("tolerance", built.group.toleranceMs.coerceAtLeast(0))
            put("idle_timeout", "${built.group.testIntervalSeconds.coerceAtLeast(10)}s")
        }
    }

    private fun buildOutbound(built: BuiltProfile): JsonObject {
        return buildOutboundJson(
            profile = built.profile,
            tag = built.tag,
            detourTag = built.detourTargetId?.let { generatedProfiles[it]?.tag },
        )
    }

    private fun buildOutboundJson(profile: ProxyProfile, tag: String, detourTag: String?): JsonObject {
        val type = profile.type.lowercase()
        val host = profile.server.trim().removePrefix("[").removeSuffix("]")
        val hostIsIp = isIpLiteral(host)
        // 显式 domain_resolver 不经过 DNS 规则；LAN 节点必须单独选私网 resolver。
        val nodeDomainResolver = when {
            DnsServerRules.isLanDomain(host) -> "dns-lan"
            !isDirectMode && settings.dns.resolveProxyDomainsVia == DnsTarget.REMOTE -> "dns-remote"
            else -> "dns-direct"
        }
        val commonDetour: (kotlinx.serialization.json.JsonObjectBuilder) -> Unit = { builder ->
            if (detourTag != null) builder.put("detour", detourTag)
        }
        val serverPorts: List<String>? = if (type == Protocols.HYSTERIA || type == Protocols.HYSTERIA2) {
            profile.field(FieldKeys.SERVER_PORTS).takeIf { it.isNotBlank() }?.let { parseServerPorts(it) }
        } else {
            null
        }
        return buildJsonObject {
            put("tag", tag)
            if (type == Protocols.WIREGUARD) {
                put("type", "wireguard")
                if (!hostIsIp) put("domain_resolver", nodeDomainResolver)
                val addresses = splitValues(profile.field(FieldKeys.LOCAL_ADDRESS)).map { normalizeCidr(it) }
                putJsonArray("address") { addresses.forEach { add(JsonPrimitive(it)) } }
                put("private_key", profile.field(FieldKeys.PRIVATE_KEY).trim())
                put("mtu", profile.field(FieldKeys.MTU).toIntOrNull()?.takeIf { it in 576..65535 } ?: 1420)
                putJsonArray("peers") {
                    add(buildJsonObject {
                        put("address", host)
                        put("port", profile.port)
                        put("public_key", profile.field(FieldKeys.PEER_PUBLIC_KEY).trim())
                        val psk = profile.field(FieldKeys.PRE_SHARED_KEY).trim()
                        if (psk.isNotBlank()) put("pre_shared_key", psk)
                        // allowed_ips 尊重节点配置（allowedIPs/allowedIps）并按 ipv6Mode 过滤 IPv6 段。
                        val allowedRaw = profile.fields["allowedIPs"] ?: profile.fields["allowedIps"]
                        val configured = splitValues(allowedRaw.orEmpty()).map { normalizeCidr(it) }.filter { it.isNotEmpty() }
                        val allowed = if (configured.isNotEmpty()) {
                            configured.filter { ipv6Enabled || !it.contains(':') }
                        } else {
                            val defaults = ArrayList<String>()
                            defaults += "0.0.0.0/0"
                            if (ipv6Enabled) defaults += "::/0"
                            defaults
                        }
                        putJsonArray("allowed_ips") { allowed.forEach { add(JsonPrimitive(it)) } }
                        val keepalive = profile.field(FieldKeys.PERSISTENT_KEEPALIVE).toIntOrNull()
                        if (keepalive != null && keepalive > 0) put("persistent_keepalive_interval", keepalive)
                        val reserved = splitValues(profile.field(FieldKeys.RESERVED)).mapNotNull { it.toIntOrNull() }
                        if (reserved.isNotEmpty()) {
                            putJsonArray("reserved") { reserved.forEach { add(JsonPrimitive(it)) } }
                        }
                    })
                }
                commonDetour(this)
                return@buildJsonObject
            }
            put("type", type)
            put("server", host)
            if (serverPorts == null) put("server_port", profile.port)
            if (!hostIsIp) put("domain_resolver", nodeDomainResolver)
            commonDetour(this)
            when (type) {
                Protocols.SHADOWSOCKS -> {
                    put("method", profile.field(FieldKeys.METHOD).trim().lowercase())
                    put("password", profile.field(FieldKeys.PASSWORD).trim())
                    if (profile.field(FieldKeys.PLUGIN).isNotBlank()) {
                        put("plugin", profile.field(FieldKeys.PLUGIN))
                        if (profile.field(FieldKeys.PLUGIN_OPTS).isNotBlank()) put("plugin_opts", profile.field(FieldKeys.PLUGIN_OPTS))
                    }
                    udpOverTcp(profile)?.let { put("udp_over_tcp", it) }
                    multiplex(profile)?.let { put("multiplex", it) }
                }
                Protocols.VMESS -> {
                    put("uuid", profile.field(FieldKeys.UUID).trim())
                    put("security", vmessCipher(profile))
                    profile.field(FieldKeys.ALTER_ID).toIntOrNull()?.takeIf { it > 0 }?.let { put("alter_id", it) }
                    val tls = buildTlsObject(profile, path = "profiles[${profileIndexById[profile.id] ?: -1}]", enabled = v2rayTlsEnabled(profile))
                    if (tls != null) put("tls", tls)
                    v2rayTransport(profile)?.let { put("transport", it) }
                    multiplex(profile)?.let { put("multiplex", it) }
                    profile.field(FieldKeys.PACKET_ENCODING).trim().takeIf { it.isNotBlank() }?.let { put("packet_encoding", it) }
                }
                Protocols.VLESS -> {
                    put("uuid", profile.field(FieldKeys.UUID).trim())
                    val flowValue = profile.field(FieldKeys.FLOW).trim()
                    if (flowValue.isNotBlank()) put("flow", flowValue)
                    val tls = buildTlsObject(profile, path = "profiles[${profileIndexById[profile.id] ?: -1}]", enabled = v2rayTlsEnabled(profile))
                    if (tls != null) put("tls", tls)
                    v2rayTransport(profile)?.let { put("transport", it) }
                    if (flowValue == "xtls-rprx-vision") {
                        // VLESS Vision 必须关闭 mux（sing-box 会拒绝 Vision + multiplex）。
                        if (normalizeMux(profile.field(FieldKeys.MUX)) != null) {
                            addWarning(
                                "VLESS_VISION_MUX_IGNORED",
                                "profiles[${profileIndexById[profile.id] ?: -1}].fields.${FieldKeys.MUX}",
                                "VLESS Vision（xtls-rprx-vision）不支持 mux，已忽略 mux 配置",
                                "清空 mux 字段",
                            )
                        }
                    } else {
                        multiplex(profile)?.let { put("multiplex", it) }
                    }
                    profile.field(FieldKeys.PACKET_ENCODING).trim().takeIf { it.isNotBlank() }?.let { put("packet_encoding", it) }
                }
                Protocols.TROJAN -> {
                    put("password", profile.field(FieldKeys.PASSWORD).trim())
                    val tlsEnabled = trojanTlsEnabled(profile)
                    if (tlsEnabled) {
                        buildTlsObject(profile, path = "profiles[${profileIndexById[profile.id] ?: -1}]", enabled = true)?.let { put("tls", it) }
                    }
                    v2rayTransport(profile)?.let { put("transport", it) }
                    multiplex(profile)?.let { put("multiplex", it) }
                }
                Protocols.HYSTERIA -> {
                    if (serverPorts != null) {
                        putJsonArray("server_ports") { serverPorts.forEach { add(JsonPrimitive(it)) } }
                        normalizeHopInterval(profile.field(FieldKeys.HOP_INTERVAL))?.let { put("hop_interval", it) }
                    }
                    val password = profile.field(FieldKeys.PASSWORD)
                    val auth = profile.field(FieldKeys.AUTH)
                    put("auth_str", password.ifBlank { auth }.trim())
                    put("up_mbps", profile.field(FieldKeys.UP_MBPS).toIntOrNull()?.takeIf { it > 0 } ?: 100)
                    put("down_mbps", profile.field(FieldKeys.DOWN_MBPS).toIntOrNull()?.takeIf { it > 0 } ?: 100)
                    if (profile.field(FieldKeys.OBFS).isNotBlank()) put("obfs", profile.field(FieldKeys.OBFS).trim().lowercase())
                    buildTlsObject(profile, path = "", enabled = true)?.let { put("tls", it) }
                }
                Protocols.HYSTERIA2 -> {
                    if (serverPorts != null) {
                        putJsonArray("server_ports") { serverPorts.forEach { add(JsonPrimitive(it)) } }
                        normalizeHopInterval(profile.field(FieldKeys.HOP_INTERVAL))?.let { put("hop_interval", it) }
                    }
                    put("password", profile.field(FieldKeys.PASSWORD).trim())
                    profile.field(FieldKeys.UP_MBPS).toIntOrNull()?.takeIf { it > 0 }?.let { put("up_mbps", it) }
                    profile.field(FieldKeys.DOWN_MBPS).toIntOrNull()?.takeIf { it > 0 }?.let { put("down_mbps", it) }
                    if (profile.field(FieldKeys.OBFS).isNotBlank()) {
                        putJsonObject("obfs") {
                            put("type", profile.field(FieldKeys.OBFS).trim().lowercase())
                            put("password", profile.field(FieldKeys.OBFS_PASSWORD).trim())
                        }
                    }
                    profile.field(FieldKeys.BBR_PROFILE).takeIf { it.isNotBlank() }?.let { put("bbr_profile", it) }
                    buildTlsObject(profile, path = "", enabled = true)?.let { put("tls", it) }
                }
                Protocols.TUIC -> {
                    put("uuid", profile.field(FieldKeys.UUID).trim())
                    put("password", profile.field(FieldKeys.PASSWORD).trim())
                    profile.field(FieldKeys.CONGESTION_CONTROL).trim().takeIf { it.isNotBlank() }?.let {
                        put("congestion_control", it.lowercase())
                    }
                    profile.field(FieldKeys.UDP_RELAY_MODE).trim().takeIf { it.isNotBlank() }?.let {
                        put("udp_relay_mode", it.lowercase())
                    }
                    if (profile.fieldBool(FieldKeys.ZERO_RTT)) put("zero_rtt_handshake", true)
                    normalizeHopInterval(profile.field(FieldKeys.HEARTBEAT))?.let { put("heartbeat", it) }
                    buildTlsObject(profile, path = "", enabled = true)?.let { put("tls", it) }
                }
                Protocols.ANYTLS -> {
                    put("password", profile.field(FieldKeys.PASSWORD).trim())
                    normalizeHopInterval(profile.field(FieldKeys.IDLE_SESSION_TIMEOUT))?.let { put("idle_session_timeout", it) }
                    normalizeHopInterval(profile.field(FieldKeys.IDLE_SESSION_CHECK_INTERVAL))?.let { put("idle_session_check_interval", it) }
                    profile.field(FieldKeys.MIN_IDLE_SESSION).toIntOrNull()?.takeIf { it > 0 }?.let { put("min_idle_session", it) }
                    buildTlsObject(profile, path = "", enabled = true)?.let { put("tls", it) }
                }
                Protocols.NAIVE -> {
                    put("username", profile.field(FieldKeys.USERNAME).trim())
                    put("password", profile.field(FieldKeys.PASSWORD).trim())
                    // 矩阵 feature.udp_over_tcp：sing-box 的 Naive 出站支持 udp_over_tcp，不能静默丢弃。
                    udpOverTcp(profile)?.let { put("udp_over_tcp", it) }
                    val quicOn = profile.fieldBool(FieldKeys.QUIC)
                    if (quicOn) {
                        put("quic", true)
                        if (profile.field(FieldKeys.QUIC_CONGESTION_CONTROL).isNotBlank()) {
                            put("quic_congestion_control", profile.field(FieldKeys.QUIC_CONGESTION_CONTROL))
                        }
                    }
                    // 三处统一：链接 naive+http = 明文；naive+https / naive+quic 或 TLS=true 才生成 tls。
                    val tlsOn = profile.fieldBool(FieldKeys.TLS) || quicOn
                    if (tlsOn) buildTlsObject(profile, path = "", enabled = true)?.let { put("tls", it) }
                }
                Protocols.SSH -> {
                    put("user", profile.field(FieldKeys.USERNAME).trim())
                    profile.field(FieldKeys.PASSWORD).trim().takeIf { it.isNotBlank() }?.let { put("password", it) }
                    profile.field(FieldKeys.SSH_PRIVATE_KEY).trim().takeIf { it.isNotBlank() }?.let { key ->
                        putJsonArray("private_key") { add(JsonPrimitive(key)) }
                        profile.field(FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE).trim().takeIf { it.isNotBlank() }?.let { put("private_key_passphrase", it) }
                    }
                    // host_key 按行拆分（多行公钥各自作为数组元素），不能整段塞成一个元素。
                    val hostKeys = profile.field(FieldKeys.HOST_KEY).lines().map { it.trim() }.filter { it.isNotEmpty() }
                    if (hostKeys.isNotEmpty()) {
                        putJsonArray("host_key") { hostKeys.forEach { add(JsonPrimitive(it)) } }
                    }
                    profile.field(FieldKeys.CLIENT_VERSION).takeIf { it.isNotBlank() }?.let { put("client_version", it) }
                }
                Protocols.SOCKS -> {
                    val version = profile.field(FieldKeys.SOCKS_VERSION).trim().lowercase().ifEmpty { "5" }
                    put("version", version)
                    profile.field(FieldKeys.USERNAME).trim().takeIf { it.isNotBlank() }?.let { put("username", it) }
                    profile.field(FieldKeys.PASSWORD).trim().takeIf { it.isNotBlank() }?.let { put("password", it) }
                    udpOverTcp(profile)?.let { put("udp_over_tcp", it) }
                }
                Protocols.HTTP -> {
                    profile.field(FieldKeys.USERNAME).trim().takeIf { it.isNotBlank() }?.let { put("username", it) }
                    profile.field(FieldKeys.PASSWORD).trim().takeIf { it.isNotBlank() }?.let { put("password", it) }
                    if (profile.fieldBool(FieldKeys.TLS)) {
                        buildTlsObject(profile, path = "", enabled = true)?.let { put("tls", it) }
                    }
                    if (profile.field(FieldKeys.PATH).isNotBlank()) put("path", profile.field(FieldKeys.PATH))
                    val headers = parseHeaderLines(profile.field(FieldKeys.EXTRA_HEADERS))
                    if (headers.isNotEmpty()) {
                        putJsonObject("headers") { headers.forEach { (k, v) -> put(k, v) } }
                    }
                }
            }
        }
    }

    private fun v2rayTlsEnabled(profile: ProxyProfile): Boolean {
        val security = profile.field(FieldKeys.SECURITY).trim().lowercase()
        if (profile.fieldBool(FieldKeys.TLS)) return true
        if (security == "tls" || security == "reality") return true
        // 显式 reality 开关启用 TLS；publicKey 残留不再强制开启 REALITY/TLS。
        return profile.fieldBool(FieldKeys.REALITY)
    }

    /** Trojan 默认 TLS；tls=false 或 security=none 显式关闭；reality 强制 TLS（tls=false 冲突由校验报错）。 */
    private fun trojanTlsEnabled(profile: ProxyProfile): Boolean {
        val tlsFlag = profile.field(FieldKeys.TLS).trim().lowercase()
        val security = profile.field(FieldKeys.SECURITY).trim().lowercase()
        if (tlsFlag in setOf("false", "0", "no", "off")) return false
        if (security == "none") return false
        if (profile.fieldBool(FieldKeys.REALITY) || security == "reality") return true
        if (tlsFlag in setOf("true", "1", "yes", "on")) return true
        if (security == "tls") return true
        return true
    }

    /**
     * VMess 加密方式（sing-box 出站 `security`）：
     * - 显式 `cipher` 字段优先；
     * - 没有 cipher 时，`fields.security` 只有在是合法 VMess 加密方式时才作为回退；
     * - `security=tls/reality/none` 是传输安全，不是 cipher，按 `auto` 处理。
     */
    private fun vmessCipher(profile: ProxyProfile): String {
        val explicitCipher = profile.field("cipher").trim().lowercase()
        if (explicitCipher.isNotEmpty()) {
            return explicitCipher.takeIf { it in VMESS_SECURITY } ?: "auto"
        }
        val security = profile.field(FieldKeys.SECURITY).trim().lowercase()
        return security.takeIf { it in VMESS_SECURITY } ?: "auto"
    }

    /** 生成时是否会真正输出该协议的 TLS 对象；用于拦截“设置了证书 pin 但 TLS 未启用而被静默丢弃”。 */
    private fun isTlsActiveForPin(profile: ProxyProfile, type: String): Boolean = when (type) {
        Protocols.VMESS, Protocols.VLESS -> v2rayTlsEnabled(profile)
        Protocols.TROJAN -> trojanTlsEnabled(profile)
        Protocols.HTTP, Protocols.NAIVE -> profile.fieldBool(FieldKeys.TLS) || profile.fieldBool(FieldKeys.QUIC)
        else -> Protocols.supportsTls(type)
    }

    private fun buildTlsObject(profile: ProxyProfile, path: String, enabled: Boolean): JsonObject? {
        if (!enabled) return null
        // REALITY 仅由显式开关（reality=true 或 security=reality）启用；publicKey 残留不强制开启。
        val reality = profile.fieldBool(FieldKeys.REALITY) ||
            profile.field(FieldKeys.SECURITY).trim().equals("reality", ignoreCase = true)
        var fingerprint = profile.field(FieldKeys.FINGERPRINT).trim().lowercase()
        if (reality && fingerprint.isBlank()) fingerprint = "chrome"
        val serverName = profile.field(FieldKeys.SNI).ifBlank {
            if (isIpLiteral(profile.server)) "" else profile.server.trim().removePrefix("[").removeSuffix("]")
        }
        val alpn = splitValues(profile.field(FieldKeys.ALPN))
        return buildJsonObject {
            put("enabled", true)
            if (serverName.isNotBlank()) put("server_name", serverName)
            if (profile.fieldBool(FieldKeys.INSECURE) || profile.fieldBool(FieldKeys.ALLOW_INSECURE)) put("insecure", true)
            if (profile.fieldBool("disableSni")) put("disable_sni", true)
            if (alpn.isNotEmpty()) putJsonArray("alpn") { alpn.forEach { add(JsonPrimitive(it)) } }
            // 证书 pin 是 TLS 层证书校验，与 uTLS 指纹是两回事：certPinSha256 写入
            // certificate_public_key_sha256，不能再被误写成 utls.fingerprint。
            val certPin = profile.field(FieldKeys.CERT_PIN_SHA256).trim()
            if (certPin.isNotBlank()) {
                putJsonArray("certificate_public_key_sha256") {
                    certPin.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(JsonPrimitive(it)) }
                }
            }
            if (fingerprint.isNotBlank()) {
                putJsonObject("utls") {
                    put("enabled", true)
                    put("fingerprint", fingerprint)
                }
            }
            if (reality) {
                val publicKey = profile.field(FieldKeys.PUBLIC_KEY)
                if (publicKey.isNotBlank()) {
                    putJsonObject("reality") {
                        put("enabled", true)
                        put("public_key", publicKey)
                        val shortId = profile.field(FieldKeys.SHORT_ID)
                        if (shortId.isNotBlank()) put("short_id", shortId)
                    }
                }
            }
            val ech = profile.field(FieldKeys.ECH_CONFIG)
            if (ech.isNotBlank()) {
                putJsonObject("ech") {
                    put("enabled", true)
                    putJsonArray("config") { echPemLines(ech).forEach { add(JsonPrimitive(it)) } }
                    val queryName = profile.field(FieldKeys.ECH_QUERY_SERVER_NAME)
                    if (queryName.isNotBlank()) put("query_server_name", queryName)
                }
            }
        }
    }

    /** sing-box 1.14.12 的 ECH config 必须是 PEM 行数组；裸 base64 会被包装成 ECH CONFIGS PEM。 */
    private fun echPemLines(value: String): List<String> {
        if (value.contains("-----BEGIN")) {
            return value.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }
        val body = value.filterNot { it.isWhitespace() }
        val lines = ArrayList<String>()
        lines += "-----BEGIN ECH CONFIGS-----"
        body.chunked(64).forEach { lines += it }
        lines += "-----END ECH CONFIGS-----"
        return lines
    }

    private fun v2rayTransport(profile: ProxyProfile): JsonObject? {
        val network = normalizeNetwork(profile.field(FieldKeys.NETWORK))
        val host = profile.field(FieldKeys.HOST)
        val path = profile.field(FieldKeys.PATH).ifBlank { "/" }
        return when (network) {
            "", "tcp", "raw" -> null
            "ws", "websocket" -> buildJsonObject {
                put("type", "ws")
                put("path", path)
                if (host.isNotBlank()) {
                    putJsonObject("headers") { put("Host", host) }
                }
            }
            "grpc", "gun" -> buildJsonObject {
                put("type", "grpc")
                put("service_name", profile.field(FieldKeys.SERVICE_NAME))
            }
            "httpupgrade" -> buildJsonObject {
                put("type", "httpupgrade")
                put("path", path)
                if (host.isNotBlank()) put("host", host)
            }
            "http", "h2" -> buildJsonObject {
                put("type", "http")
                put("method", "GET")
                put("path", path)
                if (host.isNotBlank()) putJsonArray("host") { add(JsonPrimitive(host)) }
            }
            "quic" -> buildJsonObject { put("type", "quic") }
            else -> null
        }
    }

    private fun normalizeNetwork(raw: String): String {
        return when (raw.trim().lowercase()) {
            "", "tcp", "raw" -> if (raw.isBlank()) "" else "tcp"
            "ws", "websocket" -> "ws"
            "grpc", "gun" -> "grpc"
            "http", "h2" -> "http"
            "httpupgrade" -> "httpupgrade"
            "quic" -> "quic"
            "xhttp", "splithttp" -> "xhttp"
            else -> raw.trim().lowercase()
        }
    }

    private fun normalizeMux(raw: String): String? {
        val value = raw.trim().lowercase()
        return when (value) {
            "", "none", "off", "false", "0" -> null
            "true", "1" -> "smux"
            "smux", "yamux", "h2mux" -> value
            else -> INVALID_MUX
        }
    }

    private fun multiplex(profile: ProxyProfile): JsonObject? {
        val protocol = normalizeMux(profile.field(FieldKeys.MUX)) ?: return null
        if (protocol == INVALID_MUX) return null
        return buildJsonObject {
            put("enabled", true)
            put("protocol", protocol)
            profile.field(FieldKeys.MUX_MAX_STREAMS).toIntOrNull()?.takeIf { it > 0 }?.let { put("max_streams", it) }
            profile.field(FieldKeys.MUX_MIN_STREAMS).toIntOrNull()?.takeIf { it > 0 }?.let { put("min_streams", it) }
            if (profile.fieldBool(FieldKeys.MUX_PADDING)) put("padding", true)
        }
    }

    private fun udpOverTcp(profile: ProxyProfile): JsonObject? {
        if (!profile.fieldBool(FieldKeys.UDP_OVER_TCP)) return null
        val version = profile.field(FieldKeys.UDP_OVER_TCP_VERSION).toIntOrNull()?.takeIf { it in 1..2 } ?: 1
        return buildJsonObject {
            put("enabled", true)
            put("version", version)
        }
    }

    private fun parseHeaderLines(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val idx = trimmed.indexOf(':')
            if (idx <= 0) continue
            result[trimmed.substring(0, idx).trim()] = trimmed.substring(idx + 1).trim()
        }
        return result
    }

    private fun buildExperimental(): JsonObject? {
        val dns = settings.dns
        val fakeIpActive = dns.fakeIp
        // cache_file 只承载两类持久化：DNS 缓存（store_dns=dns.cache）与 FakeIP 映射（store_fakeip=fakeIpActive）。
        // cache=false 且无 FakeIP 时不生成 cache_file；cache=false + FakeIP 时仍生成但 store_dns=false，语义对齐。
        if (!dns.cache && !fakeIpActive) return null
        val cachePath = if (request.workingDir.isBlank()) "cache.db" else File(request.workingDir, "cache.db").path
        return buildJsonObject {
            putJsonObject("cache_file") {
                put("enabled", true)
                put("path", cachePath)
                put("store_fakeip", fakeIpActive)
                put("store_dns", dns.cache)
            }
        }
    }

    // ------------------------------------------------------------------ 各类合法性校验
    private fun parseStrictBoolean(raw: String): Boolean? = when (raw.trim().lowercase()) {
        "true", "1", "yes", "on" -> true
        "false", "0", "no", "off" -> false
        else -> null
    }

    /** 宽松 base64 解码：接受标准/base64url、可省略填充；非法返回 null。 */
    private fun decodeBase64Lenient(raw: String): ByteArray? {
        val compact = raw.trim().filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return null
        val normalized = compact.replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            0 -> normalized
            2 -> "$normalized=="
            3 -> "$normalized="
            else -> return null
        }
        return try {
            Base64.getDecoder().decode(padded)
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun isValidCertPinList(raw: String): Boolean {
        val parts = raw.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return false
        return parts.all { part -> decodeBase64Lenient(part)?.size == 32 }
    }

    private fun isValidEchConfig(raw: String): Boolean {
        val v = raw.trim()
        if (v.isEmpty()) return false
        if (v.contains("-----BEGIN")) {
            val lines = v.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.size < 3) return false
            if (lines.first() != "-----BEGIN ECH CONFIGS-----") return false
            if (lines.last() != "-----END ECH CONFIGS-----") return false
            val body = lines.subList(1, lines.size - 1).joinToString("")
            return body.isNotEmpty() && decodeBase64Lenient(body)?.isNotEmpty() == true
        }
        return decodeBase64Lenient(v)?.isNotEmpty() == true
    }

    private fun isValidHttpUrl(raw: String): Boolean {
        val v = raw.trim()
        if (v.isEmpty() || v.any { it.isWhitespace() }) return false
        return try {
            val uri = URI(v)
            val scheme = uri.scheme?.lowercase()
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        } catch (e: Exception) {
            false
        }
    }

    private fun isValidSshHostKey(raw: String): Boolean {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return false
        return lines.all { line ->
            val tokens = line.split(Regex("\\s+"))
            val typeIndex = tokens.indexOfFirst { it.startsWith("ssh-") || it.startsWith("ecdsa-") || it.startsWith("sk-") }
            if (typeIndex < 0 || typeIndex + 1 >= tokens.size) return@all false
            decodeBase64Lenient(tokens[typeIndex + 1])?.isNotEmpty() == true
        }
    }

    private fun isValidSshClientVersion(raw: String): Boolean {
        val v = raw.trim()
        return v.isNotEmpty() && v.length <= 255 && v.none { it.isWhitespace() || it.isISOControl() }
    }

    private fun isValidCidrOrIp(value: String): Boolean {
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

    private fun isValidCidr(value: String): Boolean = value.trim().contains('/') && isValidCidrOrIp(value)

    /** 裸 IP 补全为 /32（IPv4）或 /128（IPv6），已有 CIDR 原样返回。 */
    private fun normalizeCidr(value: String): String {
        val v = value.trim()
        if (v.contains('/')) return v
        val family = ipFamily(v) ?: return v
        return "$v/" + if (family == 4) "32" else "128"
    }

    /** 域名或 IP（可带方括号）合法性：拒绝空白、斜杠、逗号与非法标签。 */
    private fun isValidHostName(raw: String): Boolean {
        val v = raw.trim().removePrefix("[").removeSuffix("]")
        if (v.isEmpty()) return false
        if (ipFamily(v) != null) return true
        if (v.length > 253 || v.any { it.isWhitespace() || it == '/' || it == ',' || it == '@' }) return false
        return v.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 &&
                !label.startsWith("-") && !label.endsWith("-") &&
                label.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        }
    }

    /** SSH 私钥必须是 PEM（-----BEGIN ... PRIVATE KEY----- ... -----END ... PRIVATE KEY-----）。 */
    private fun isValidPemPrivateKey(raw: String): Boolean {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size < 3) return false
        val first = lines.first()
        val last = lines.last()
        return first.startsWith("-----BEGIN ") && first.contains("PRIVATE KEY") &&
            last.startsWith("-----END ") && last.contains("PRIVATE KEY")
    }

    private fun isIpLiteral(value: String): Boolean {
        val v = value.trim().removePrefix("[").removeSuffix("]")
        return ipFamily(v) != null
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
            if (bytes.size == 16) 6 else if (bytes.size == 4) 4 else null
        } catch (t: Throwable) {
            null
        }
    }

    companion object {
        private const val AUTO_TEST_GROUP_TAG = "yuy_auto"
        private const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"
        private const val MAX_URL_TEST_INTERVAL_SECONDS = 86_400
        private const val MAX_URL_TEST_TOLERANCE_MS = 60_000
        private const val INVALID_MUX = "__invalid__"
        private val RESERVED_TAGS = setOf("direct", "direct-lan", "block", "dns", AUTO_TEST_GROUP_TAG)
        private val V2RAY_TRANSPORT_PROTOCOLS = setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)
        private val V2RAY_NETWORKS = setOf("", "tcp", "ws", "grpc", "http", "httpupgrade", "quic")
        private val VMESS_SECURITY = setOf("auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305", "aes-128-cfb")
        private val VMESS_TRANSPORT_SECURITY = setOf("tls", "reality")
        private val UUID_REGEX =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private val SHORT_ID_REGEX = Regex("^[0-9a-fA-F]{1,16}$")
        private val UTLS_FINGERPRINTS = setOf(
            "chrome", "firefox", "safari", "edge", "ios", "android", "random", "randomized", "360", "qq",
        )
        private val SS_METHODS = setOf(
            "none",
            "2022-blake3-aes-128-gcm",
            "2022-blake3-aes-256-gcm",
            "2022-blake3-chacha20-poly1305",
            "aes-128-gcm",
            "aes-192-gcm",
            "aes-256-gcm",
            "chacha20-ietf-poly1305",
            "xchacha20-ietf-poly1305",
            "aes-128-ctr",
            "aes-192-ctr",
            "aes-256-ctr",
            "aes-128-cfb",
            "aes-192-cfb",
            "aes-256-cfb",
            "rc4-md5",
            "chacha20-ietf",
            "xchacha20",
            "chacha20",
            "salsa20",
        )
        private val SS_2022_KEY_BYTES = mapOf(
            "2022-blake3-aes-128-gcm" to 16,
            "2022-blake3-aes-256-gcm" to 32,
            "2022-blake3-chacha20-poly1305" to 32,
        )
        private val TUIC_CONGESTION_CONTROL = setOf("cubic", "new_reno", "bbr")
        private val TUIC_UDP_RELAY_MODES = setOf("native", "quic")
        private val SOCKS_VERSIONS = setOf("4", "4a", "5")
        /** 矩阵里已由 validateProfile 逐字段给出更具体诊断的节点字段特性（不重复报）。 */
        private val SING_BOX_MATRIX_HANDLED = setOf("feature.vless_encryption")
        private val HTTP_HEADER_NAME_REGEX = Regex("^[!#%&'*+\\-.^_`|~0-9A-Za-z\\x24]+$")
        private val BOOLEAN_FIELD_KEYS = listOf(
            FieldKeys.TLS,
            FieldKeys.INSECURE,
            FieldKeys.ALLOW_INSECURE,
            FieldKeys.REALITY,
            FieldKeys.ZERO_RTT,
            FieldKeys.QUIC,
            FieldKeys.UDP_OVER_TCP,
            FieldKeys.MUX_PADDING,
            "disableSni",
        )
        private val SNIFF_PROTOCOLS = setOf("tls", "http", "quic", "dns", "stun", "bittorrent", "dtls", "ssh", "rdp", "ntp")
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val IPV6_CHARS_REGEX = Regex("""^[0-9a-fA-F:.]+$""")
    }
}

/**
 * 1.0.16：sing-box final 出站一致性判定（与 [Generator] 的 finalTag 解析共用）。
 *
 * 生成结果绝不允许把 `route.final` 指向不存在的出站 tag：被跳过的未引用坏参数分组、
 * 未生成的链等都会让 final 悬空，内核加载时直接拒绝（或行为不可预期）。
 */
internal object FinalTagGuard {
    /** finalTag 非空且不在已生成出站 tag 集合内 → 悬空。 */
    fun danglingFinal(finalTag: String, knownTags: Set<String>): Boolean =
        finalTag.isNotBlank() && finalTag !in knownTags
}
