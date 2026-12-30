package com.yuybox.app.ui.state

import com.yuybox.app.YuyBoxApp
import com.yuybox.app.data.RepoSnapshot
import com.yuybox.app.service.AppRouteHost
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.NodeHealthPolicy
import com.yuybox.app.system.availableGeoTags
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.config.RoutingPlan
import com.yuybox.core.config.TemplatePolicy
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import java.net.URI
import java.util.BitSet

internal data class RoutingAssets(val geoTags: Set<String>, val cachedSrs: Set<String>)

internal fun UiState.routingSnapshot() = RepoSnapshot(profiles, groups, rules, subscriptions)

internal fun RepoSnapshot.enabledProfiles(): List<ProxyProfile> {
    val disabled = subscriptions.filterNot { it.enabled }.mapTo(hashSetOf()) { it.id }
    return profiles.map { if (it.subscriptionId != null && it.subscriptionId in disabled) it.copy(enabled = false) else it }
}

/** No mutable references to the editor or to repository state. A changed input requires a new preview. */
internal class RoutingBatch private constructor(
    val expected: RepoSnapshot,
    val settings: AppSettings,
    val after: List<RouteRule>,
    val plan: RoutingPlan?,
) {
    val restore get() = plan == null
    private val addedTags = plan?.requiredTags.orEmpty()
    val addedIds = plan?.added.orEmpty().mapTo(hashSetOf()) { it.id }
    val overlaps = RoutingPlan.geoTags(after.filterNot { it.id in addedIds }).map { it.lowercase() }.intersect(addedTags)
    private val request = ConfigRequest(
        profiles = expected.enabledProfiles(), groups = expected.groups, rules = after,
        selectedProfileId = settings.selectedProfileId, settings = settings.copy(routeMode = RouteMode.RULE),
    )
    val engine = EngineSelection.resolve(request)
    // Every new category must work in both formats. Retained user rules, DNS and bypasses
    // only require the active engine's format, exactly as when connecting.
    private val activeTags = if (restore) emptySet() else RuleSets.requiredTags(request.settings, after)
    val requiredSrs = if (engine == KernelEngine.SING_BOX) activeTags else addedTags
    val requiredGeo = if (engine == KernelEngine.SING_BOX) addedTags else activeTags.mapTo(linkedSetOf()) {
        // The .dat index stores the base GeoSite code. Attributes filter entries within it.
        if (it.startsWith("geosite-")) it.substringBefore('@').lowercase() else it.lowercase()
    }
    val active = request.profiles.firstOrNull { it.id == settings.selectedProfileId && it.usable }
    val activeGroup = expected.groups.firstOrNull { it.id == active?.groupId || it.id == settings.selectedProfileId }
    val needsHealth = when (plan?.template?.policy) {
        TemplatePolicy.FAILOVER -> true
        TemplatePolicy.NO_PROBES -> false
        else -> null
    }

    fun policyError(): String? {
        if (expected.rules.any { it.unreadable }) return "有规则无法解密，请先恢复数据"
        if (restore) return null
        if (active == null && activeGroup?.type != GroupType.CHAIN) return "请先在节点页选择可用节点或链路"
        if (shadowedByPortRules()) return "已有端口规则会覆盖全部端口，部分新增规则无法命中。请调整插入位置，或先修改冲突的规则"
        val policy = plan?.template?.policy
        if (policy == TemplatePolicy.MULTI_MODE && plan?.added?.lastOrNull()?.type != RuleType.PORT) {
            return "请选择自动测速组或手动节点"
        }
        if (policy == TemplatePolicy.NO_PROBES || policy == TemplatePolicy.MANUAL_ONLY) {
            if (usesAutomaticGroup()) {
                return "当前出站、链式组或保留规则引用了自动测速组，请先改用手动节点"
            }
        }
        if (needsHealth != null && settings.nodeHealthCheckEnabled != needsHealth) {
            return if (needsHealth) "故障转移需要先开启节点健康检查" else "无测速模式需要先关闭节点健康检查"
        }
        if (policy == TemplatePolicy.FAILOVER) {
            val candidates = request.profiles
            if (active == null || !NodeHealthPolicy.isEnabled(true, active.id, candidates, expected.groups, RouteMode.RULE)) {
                return "请选用未加入链路或自动测速组的单节点"
            }
            val peers = NodeHealthPolicy.candidates(candidates, active, expected.groups)
            if (NodeHealthPolicy.engineCompatibleCandidates(peers, settings, engine).isEmpty()) {
                return "同订阅或分组中没有可用的同内核备用节点"
            }
            if (engine == KernelEngine.XRAY) {
                if (!settings.localMixedEnabled) return "Xray 健康检查需要先在设置中开启回环混合入站"
                val host = runCatching { URI(settings.testUrl).host }.getOrNull()
                if (host.isNullOrBlank() || NodeHealthPolicy.xrayProbeRouteRisk(RouteMode.RULE, settings.bypassCn, after, host)) {
                    return "Xray 健康检查地址无效或被规则分配到其他出站，请检查测速设置"
                }
            }
        }
        return null
    }

    /** A retained catch-all can shadow just the final HOME, GFW or MULTI rule after AFTER_APPS. */
    private fun shadowedByPortRules(): Boolean {
        val covered = BitSet()
        for (rule in after) {
            if (rule.id in addedIds) {
                if (covered.nextClearBit(1) > 65535) return true
                continue
            }
            if (!rule.enabled || rule.type != RuleType.PORT) continue
            val tokens = RuleValues.split(RuleType.PORT, rule.value)
            if (tokens.isEmpty() || tokens.any { RuleValues.portError(it) != null }) continue
            val ports = if (rule.invert) BitSet() else covered
            for (token in tokens) {
                val range = token.split('-', ':')
                ports.set(range.first().trim().toInt(), range.last().trim().toInt() + 1)
            }
            if (rule.invert) {
                ports.flip(1, 65536)
                covered.or(ports)
            }
        }
        return false
    }

    private fun usesAutomaticGroup(): Boolean {
        val auto = expected.groups.filter { it.type == GroupType.URL_TEST }.mapTo(hashSetOf()) { it.id }
        if (auto.isEmpty()) return false
        if (activeGroup?.id in auto || after.any {
                it.enabled && OutboundRefs.isGroup(it.outbound) && OutboundRefs.groupId(it.outbound) in auto
            }) return true
        // sing-box emits groups used by chain hops even if that chain isn't the final outbound.
        // A bare ID shared by a profile and group means the profile, as in the chain builder.
        if (engine != KernelEngine.SING_BOX) return false
        val profileIds = expected.profiles.mapTo(hashSetOf()) { it.id }
        return expected.groups.any { group ->
            group.type == GroupType.CHAIN && group.members.any { raw ->
                val ref = raw.trim()
                when {
                    OutboundRefs.isProfile(ref) -> false
                    OutboundRefs.isGroup(ref) -> OutboundRefs.groupId(ref) in auto
                    else -> ref !in profileIds && ref in auto
                }
            }
        }
    }

    /** Run on IO. Use real caches and the same profile, package-owner and LAN context as connection. */
    suspend fun apply(app: YuyBoxApp, current: () -> UiState) {
        fun valid(): Boolean {
            val ui = current()
            return !ui.locked && ui.settingsLoaded && !ui.settingsUnreadable && ui.settings == settings
        }
        check(valid()) { "应用已锁定或设置已更改，请重新预览" }
        policyError()?.let { error(it) }
        if (!restore) {
            // A template must work with both .dat readers and sing-box. Never omit a failed tag.
            val failed = app.ruleSetUpdater.ensureAvailable(requiredSrs)
            val cached = app.ruleSetUpdater.cachedTags()
            val unavailable = (requiredSrs - cached) + failed
            check(unavailable.isEmpty()) { "sing-box 规则集不可用：" + unavailable.joinToString() }
            // Re-read after potentially lengthy downloads. The data may have changed since preview.
            val missing = requiredGeo - availableGeoTags(app.filesDir)
            check(missing.isEmpty()) { "Geo 数据缺少规则集：" + missing.joinToString() }
            val host = AppRouteHost.read(app, after, request.settings, excludeSelf = engine != KernelEngine.SING_BOX)
            val actual = request.copy(
                availableRuleSets = cached, ruleSetDir = app.ruleSetUpdater.directoryPath(), workingDir = app.filesDir.absolutePath,
                platform = host.platform.copy(ipv6Available = ConnectionManager.hasGlobalIpv6(app), lanDnsServers = ConnectionManager.lanDnsServers(app)),
                packageUidMap = host.packageUids,
            )
            val result = EngineConfigs.generate(actual, engine)
            if (result is EngineConfigResult.Failure) {
                error(engine.wire + " 配置预检失败：" + result.errors.take(3).joinToString(" · ") { it.message })
            }
        }
        // Restore recovers the exact data even if a former node is now missing. Connection still
        // validates the result normally; never rewrite a missing outbound to the active proxy.
        check(app.settingsRepository.current() == settings) { "设置已更改，请重新预览" }
        app.repository.commitRuleBatch(expected, after, restore, ::valid)
    }

    companion object {
        fun preview(ui: UiState, plan: RoutingPlan): RoutingBatch {
            check(ui.rules.sortedWith(compareBy({ it.sortOrder }, { it.id })) == plan.before) { "规则已变化，请重新预览" }
            return RoutingBatch(ui.routingSnapshot(), ui.settings, plan.after, plan)
        }

        fun undo(ui: UiState, snapshot: List<RouteRule>) = RoutingBatch(ui.routingSnapshot(), ui.settings, snapshot, null)
    }
}
