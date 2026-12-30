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
import com.yuybox.core.model.RuleType
import java.net.URI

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
    val requiredTags = plan?.requiredTags.orEmpty()
    val addedIds = plan?.added.orEmpty().mapTo(hashSetOf()) { it.id }
    val existingTags = RoutingPlan.geoTags(after.filterNot { it.id in addedIds })
    val overlaps = existingTags.intersect(requiredTags)
    private val request = ConfigRequest(
        profiles = expected.enabledProfiles(), groups = expected.groups, rules = after,
        selectedProfileId = settings.selectedProfileId, settings = settings.copy(routeMode = RouteMode.RULE),
    )
    val engine = EngineSelection.resolve(request)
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
        val firstNew = after.indexOfFirst { it.id in addedIds }
        if (firstNew > 0 && after.take(firstNew).any {
                it.enabled && !it.invert && it.type == RuleType.PORT && it.value.trim() in setOf("1-65535", "1:65535")
            }) return "现有全端口规则会抢先匹配，请在插入位置中选择应用规则之后或替换其他规则"
        val policy = plan?.template?.policy
        if (policy == TemplatePolicy.MULTI_MODE && plan?.added?.lastOrNull()?.type != RuleType.PORT) {
            return "请选择自动测速组或手动节点"
        }
        if (policy == TemplatePolicy.NO_PROBES || policy == TemplatePolicy.MANUAL_ONLY) {
            val autoRefs = expected.groups.filter { it.type == GroupType.URL_TEST }.map { OutboundRefs.group(it.id) }
            if (activeGroup?.type == GroupType.URL_TEST || after.any { it.enabled && it.outbound in autoRefs }) {
                return "当前出站或保留规则引用了自动测速组，请先改用手动节点"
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
            val missing = requiredTags - availableGeoTags(app.filesDir)
            check(missing.isEmpty()) { "Geo 数据缺少规则集：" + missing.joinToString() }
            val failed = app.ruleSetUpdater.ensureAvailable(requiredTags)
            val cached = app.ruleSetUpdater.cachedTags()
            val unavailable = (requiredTags - cached) + failed
            check(unavailable.isEmpty()) { "sing-box 规则集不可用：" + unavailable.joinToString() }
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
