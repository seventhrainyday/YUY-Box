package com.yuybox.app.service

import com.yuybox.core.config.EngineSelection
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType

/**
 * 一次 URL 探活的结果：
 * - [SUCCESS] 延迟恢复；
 * - [FAILURE] 连接/环境正常但 URL 探活真失败或超时；
 * - [SKIPPED] 环境原因（无网络/未连接/本地入站不可用等）未完成探活，不算节点死、不计数。
 */
enum class HealthProbeOutcome { SUCCESS, FAILURE, SKIPPED }

/**
 * 1.0.15 #6 探活失败归因：只有 [countsAsNodeFailure] 为 true 的 [NODE_FAILURE]
 * 才允许计入节点连续失败；其余都是环境/前置条件问题，不算节点死。
 */
enum class HealthProbeAttribution {
    /** 连接正常且 URL 探活真失败/超时：计入节点连续失败。 */
    NODE_FAILURE,

    /** 服务未 STARTED，或 VPN 模式 TUN 未建立（VPN 未连接）。 */
    VPN_NOT_CONNECTED,

    /** 没有可用的非 VPN 底层网络（无网络 / 底层无网络）。 */
    NO_UNDERLYING_NETWORK,

    /** 本地 mixed 入站不可用（Xray 应用层 URL 探活依赖，或端口/开关不可用）。 */
    LOCAL_INBOUND_UNAVAILABLE,

    /** 节点尚未参与当前配置 / 没有探活 tag，被跳过。 */
    NOT_PROBEABLE,

    /** 1.0.16 底层网络存在但系统尚未 VALIDATED（有链路但可能无互联网出口）。 */
    UNDERLYING_NETWORK_NOT_VALIDATED,

    /** 1.0.16 Xray 应用层探活会命中路由规则且测速 URL 被判直连/阻断，测不到节点真实状态。 */
    XRAY_ROUTE_BYPASSED,

    /** 1.0.16 内核本地 API（如 Mihomo Clash API）异常：不是节点自身 URL 探活失败。 */
    ENGINE_API_ERROR,

    /** 其它环境原因被跳过（如探测期间连接/内核变化）。 */
    SKIPPED;

    val countsAsNodeFailure: Boolean get() = this == NODE_FAILURE
}

/**
 * 1.0.16 探活触发错误的结构化错误码：引擎/命令层在错误文本前缀
 * `[HEALTH_ERR:<CODE>]` 上报，服务层按码归因，不再只靠中文子串匹配。
 */
enum class HealthProbeErrorCode {
    /** 内核本地 API（如 Mihomo Clash API）异常：不是节点自身 URL 探活失败。 */
    ENGINE_API_ERROR,

    /** 本地混合入站不可用/未开启（Xray 应用层 URL 探活依赖）。 */
    LOCAL_INBOUND_UNAVAILABLE,

    /** 内核未运行/未连接/未 STARTED。 */
    ENGINE_NOT_RUNNING,

    /** 引擎不支持该测速目标（非当前链路等）。 */
    UNSUPPORTED,

    /** 健康探活等待期间被手动测速/候选复测抢占（请求身份不匹配），本轮结果作废。 */
    PROBE_REQUEST_SUPERSEDED,

    /** 其它未分类触发失败（按节点失败处理）。 */
    UNKNOWN,
    ;

    companion object {
        fun parse(text: String?): HealthProbeErrorCode? {
            val raw = text?.trim().orEmpty()
            if (raw.isEmpty()) return null
            val marker = "[HEALTH_ERR:"
            val start = raw.indexOf(marker)
            if (start < 0) return null
            val end = raw.indexOf(']', start)
            if (end < 0) return null
            val name = raw.substring(start + marker.length, end).trim().uppercase()
            return entries.firstOrNull { it.name == name }
        }

        fun encode(code: HealthProbeErrorCode, message: String): String = "[HEALTH_ERR:${code.name}] $message"
    }
}

/** 探活计数器的决策：健康、失败累计、达到阈值需要故障转移。 */
sealed interface NodeHealthDecision {
    /** 本次成功：失败计数清零。 */
    data object Healthy : NodeHealthDecision

    /** 本次失败但未到阈值；[consecutiveFailures] 为当前连续失败次数。 */
    data class FailureCounted(val consecutiveFailures: Int) : NodeHealthDecision

    /** 连续失败达到阈值，需要切换节点；[consecutiveFailures] 为触发阈值。 */
    data class Failover(val consecutiveFailures: Int) : NodeHealthDecision

    /** 环境原因被跳过：不累计、也不清零失败计数。 */
    data object Skipped : NodeHealthDecision
}

/**
 * 单节点健康检查的连续失败计数器（纯 JVM，可单测）。
 * 默认连续 3 次失败触发一次故障转移；触发后计数清零，由服务决定是否切换成功/保留旧连接。
 */
class NodeHealthTracker(
    private val failureThreshold: Int = NodeHealthPolicy.DEFAULT_FAILURE_THRESHOLD,
) {
    init {
        require(failureThreshold >= 1) { "failureThreshold must be >= 1" }
    }

    var consecutiveFailures: Int = 0
        private set

    fun onProbe(outcome: HealthProbeOutcome): NodeHealthDecision = when (outcome) {
        HealthProbeOutcome.SUCCESS -> {
            consecutiveFailures = 0
            NodeHealthDecision.Healthy
        }
        HealthProbeOutcome.SKIPPED -> NodeHealthDecision.Skipped
        HealthProbeOutcome.FAILURE -> {
            consecutiveFailures += 1
            if (consecutiveFailures >= failureThreshold) {
                consecutiveFailures = 0
                NodeHealthDecision.Failover(failureThreshold)
            } else {
                NodeHealthDecision.FailureCounted(consecutiveFailures)
            }
        }
    }

    fun reset() {
        consecutiveFailures = 0
    }
}

/**
 * 1.0.15 #1 节点健康检查与自动故障转移策略（纯 JVM，不依赖 Android/时钟，可 JVM 单测）：
 * - 周期探活间隔可调（默认 60s），息屏时拉长为 [SCREEN_OFF_MULTIPLIER] 倍；
 * - 仅「单节点模式」启用：当前选中项是节点（不是 CHAIN/URL_TEST 组），且该节点不属于
 *   URL_TEST/CHAIN 组；URL_TEST 组由内核自动测速挑选节点，这里不重复接管；
 * - 连续失败达到阈值后，只在「同分组（SELECTOR/FOLDER）或同订阅的未分组节点」内找候选，
 *   候选必须启用/可用（[ProxyProfile.usable]），排除当前节点与已失败节点；
 * - 候选必须已知正延迟，取延迟最低者（同样延迟按 sortOrder、name 稳定排序）；
 *   没有候选时保持当前连接，由调用方明确通知，不静默降级；
 * - 直连路由模式没有代理出站，不做探活。
 */
object NodeHealthPolicy {
    const val DEFAULT_INTERVAL_SECONDS = 60
    const val MIN_INTERVAL_SECONDS = 15
    const val MAX_INTERVAL_SECONDS = 600
    const val DEFAULT_FAILURE_THRESHOLD = 3
    const val SCREEN_OFF_MULTIPLIER = 3
    /** 1.0.15 #6 自动切换后的冷却期（秒）：防 A/B 节点振荡与通知刷屏；设置值会被夹紧到上下限。 */
    const val DEFAULT_COOLDOWN_SECONDS = 60
    const val MIN_COOLDOWN_SECONDS = 10
    const val MAX_COOLDOWN_SECONDS = 600
    /** 1.0.15 #6 连续无候选通知限频间隔（秒）：首次立即，之后同一连续无候选每 10 分钟最多一次。 */
    const val NO_CANDIDATE_NOTIFY_INTERVAL_SECONDS = 600
    /** 1.0.16 候选延迟新鲜度窗口（秒）：持久化的旧延迟超过该窗口不再参与候选挑选。 */
    const val CANDIDATE_LATENCY_FRESHNESS_SECONDS = 600
    /** 1.0.16 failedProfileIds 过期时间（秒）：过期后该节点重新参与候选，避免永久拉黑。 */
    const val FAILED_PROFILE_TTL_SECONDS = 1_800
    /** 1.0.16 单次故障转移最多依次尝试的候选数（top-N 复测依次试）。 */
    const val MAX_FAILOVER_ATTEMPTS = 3
    /** 1.0.16 对照探活熔断阈值：连续 N 次被环境原因跳过即放大探活间隔。 */
    const val SKIP_BREAKER_THRESHOLD = 3
    /** 1.0.16 对照探活熔断后的间隔倍数（避免在无网/未 VALIDATED 环境下每轮触发探活与日志刷屏）。 */
    const val SKIP_BREAKER_MULTIPLIER = 3

    fun normalizeIntervalSeconds(seconds: Int): Int =
        seconds.coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS)

    fun normalizeCooldownSeconds(seconds: Int): Int =
        seconds.coerceIn(MIN_COOLDOWN_SECONDS, MAX_COOLDOWN_SECONDS)

    fun cooldownMs(seconds: Int): Long = normalizeCooldownSeconds(seconds) * 1_000L

    /** 当前屏幕状态下的探活间隔：亮屏按设置值，息屏拉长（不持 WakeLock，由服务自然休眠唤醒）。 */
    fun probeIntervalMs(intervalSeconds: Int, interactive: Boolean): Long {
        val baseMs = normalizeIntervalSeconds(intervalSeconds) * 1_000L
        return if (interactive) baseMs else baseMs * SCREEN_OFF_MULTIPLIER
    }

    /**
     * 1.0.15 #6 探活前置检查（纯函数）：返回 null 表示环境正常可以探活；
     * 非 null 为跳过归因，调用方不得把本次探活计入节点失败。
     * 覆盖：VPN 未连接/服务未 STARTED、无网络或底层非 VPN 网络不可用、
     * Xray 应用层探活所需的本地 mixed 入站不可用、节点无探活 tag（被跳过）。
     */
    fun probePrecheck(
        serviceStarted: Boolean,
        vpnMode: Boolean,
        vpnTunActive: Boolean,
        hasUnderlyingNetwork: Boolean,
        engine: KernelEngine,
        localInboundAvailable: Boolean,
        probeTag: String?,
        underlyingNetworkValidated: Boolean = true,
    ): HealthProbeAttribution? = when {
        !serviceStarted || (vpnMode && !vpnTunActive) -> HealthProbeAttribution.VPN_NOT_CONNECTED
        !hasUnderlyingNetwork -> HealthProbeAttribution.NO_UNDERLYING_NETWORK
        // 1.0.16 底层网络存在但系统未 VALIDATED：连得上 Wi-Fi 但没有互联网出口，
        // 不能因此把节点记为失败（探活归因应为环境跳过，等待系统完成连通性校验）。
        !underlyingNetworkValidated -> HealthProbeAttribution.UNDERLYING_NETWORK_NOT_VALIDATED
        engine == KernelEngine.XRAY && !localInboundAvailable ->
            HealthProbeAttribution.LOCAL_INBOUND_UNAVAILABLE
        probeTag.isNullOrBlank() -> HealthProbeAttribution.NOT_PROBEABLE
        else -> null
    }

    /**
     * URL 探活触发错误的归因：内核未运行/未连接、本地混合入站未开启等环境原因返回跳过归因，
     * 返回 null 才表示是节点自身的 URL 探活失败（应计入失败次数）。
     */
    fun skippedAttributionForTriggerError(error: String?): HealthProbeAttribution? {
        if (error.isNullOrBlank()) return null
        // 1.0.16 结构化错误码优先（引擎/命令层显式上报，不依赖文案）。
        when (HealthProbeErrorCode.parse(error)) {
            HealthProbeErrorCode.ENGINE_API_ERROR -> return HealthProbeAttribution.ENGINE_API_ERROR
            HealthProbeErrorCode.LOCAL_INBOUND_UNAVAILABLE -> return HealthProbeAttribution.LOCAL_INBOUND_UNAVAILABLE
            HealthProbeErrorCode.ENGINE_NOT_RUNNING -> return HealthProbeAttribution.VPN_NOT_CONNECTED
            HealthProbeErrorCode.PROBE_REQUEST_SUPERSEDED -> return HealthProbeAttribution.SKIPPED
            HealthProbeErrorCode.UNSUPPORTED -> return HealthProbeAttribution.NOT_PROBEABLE
            else -> Unit
        }
        val text = error.lowercase()
        return when {
            "本地混合入站" in text ||
                "本地入站" in text ||
                "local mixed" in text ||
                "local inbound" in text -> HealthProbeAttribution.LOCAL_INBOUND_UNAVAILABLE
            "未运行" in text ||
                "未连接" in text ||
                "请先连接" in text ||
                "not running" in text ||
                "not connected" in text -> HealthProbeAttribution.VPN_NOT_CONNECTED
            else -> null
        }
    }

    /**
     * 1.0.16 候选延迟取值：live（本次会话内核上报）优先，但 live 明确失败（<=0）时
     * **不得回退**到旧的持久化正延迟；没有 live 记录时才使用持久化延迟，且必须仍在
     * [CANDIDATE_LATENCY_FRESHNESS_SECONDS] 新鲜度窗口内（时间未知视为不新鲜）。
     */
    fun candidateLatencyMs(
        liveDelayMs: Int?,
        storedDelayMs: Int?,
        storedAgeMs: Long?,
        freshnessMs: Long = CANDIDATE_LATENCY_FRESHNESS_SECONDS * 1_000L,
    ): Int? = when {
        liveDelayMs != null -> liveDelayMs.takeIf { it > 0 }
        storedDelayMs != null && storedDelayMs > 0 && storedAgeMs != null && storedAgeMs in 0..freshnessMs -> storedDelayMs
        else -> null
    }

    /**
     * 1.0.16 top-N 复测依次试：按延迟升序取前 [maxAttempts] 个候选，切换/验证失败时顺序尝试下一个。
     * 只包含有已知正延迟的候选（与 [selectLowestLatency] 同口径）。
     */
    fun failoverAttemptOrder(
        candidates: List<ProxyProfile>,
        latencyMs: Map<String, Int>,
        maxAttempts: Int = MAX_FAILOVER_ATTEMPTS,
    ): List<ProxyProfile> {
        if (maxAttempts <= 0) return emptyList()
        return candidates.mapNotNull { profile ->
            val delay = latencyMs[profile.id]?.takeIf { it > 0 } ?: return@mapNotNull null
            profile to delay
        }
            .sortedWith(compareBy<Pair<ProxyProfile, Int>>({ it.second }, { it.first.sortOrder }, { it.first.name }))
            .take(maxAttempts)
            .map { it.first }
    }

    /**
     * 1.0.16 探活结果请求身份：延迟事件只有在「仍是该 tag 最新 URL 测速请求（token 一致）」
     * 且「延迟记录时间不早于本次请求发起时间」时才归本次健康探活，
     * 防止手动测速/候选复测的结果被健康探活冒领（误判成节点健康或死亡）。
     */
    fun healthProbeResultAccepted(
        requestToken: Long,
        latestTokenForTag: Long?,
        delayTimeSeconds: Long,
        requestStartedAtSeconds: Long,
    ): Boolean = latestTokenForTag == requestToken && delayTimeSeconds >= requestStartedAtSeconds

    /**
     * 1.0.16 Xray 探活不经路由规则测直连：Xray 只能经本地 mixed 入站做应用层 HEAD，
     * 会命中当前路由规则。若当前 RULE 模式下已启用规则把测速 URL 判为直连/阻断，
     * 测到的不是节点健康 → 返回 true，调用方应跳过本轮探活（不算节点失败）。
     */
    fun xrayProbeRouteRisk(
        routeMode: RouteMode,
        bypassCn: Boolean,
        rules: List<RouteRule>,
        testUrlHost: String,
    ): Boolean {
        val host = testUrlHost.trim().lowercase().trimEnd('.')
        if (routeMode != RouteMode.RULE || host.isEmpty()) return false
        if (bypassCn && (host == "cn" || host.endsWith(".cn"))) return true
        val ordered = rules.withIndex()
            .filter { it.value.enabled }
            .sortedWith(compareBy({ it.value.sortOrder }, { it.index }))
        for ((_, rule) in ordered) {
            if (!ruleDirectsAway(rule)) continue
            val values = rule.value.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }
            val matched = when (rule.type) {
                RuleType.DOMAIN -> values.any { host == it.lowercase() }
                RuleType.DOMAIN_SUFFIX -> values.any {
                    val suffix = it.lowercase().trimStart('.', '*')
                    host == suffix || host.endsWith(".$suffix")
                }
                RuleType.DOMAIN_KEYWORD -> values.any { it.lowercase() in host }
                RuleType.DOMAIN_REGEX -> values.any { pattern ->
                    runCatching { Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(host) }.getOrDefault(false)
                }
                else -> false
            }
            if (matched) return true
        }
        return false
    }

    private fun ruleDirectsAway(rule: RouteRule): Boolean {
        val outbound = rule.outbound.trim()
        return outbound == OutboundRefs.DIRECT || outbound == OutboundRefs.BLOCK
    }

    /**
     * 是否允许健康检查接管。selectedProfileId 可能直接指向 CHAIN 组 id（链式代理按组选中），
     * 或者当前节点属于 URL_TEST/CHAIN 组，这些情况都不接管。
     * 1.0.16：带 detourProfileId 的 detour 链节点同样不接管（监控范围明示在设置页/日志）。
     */
    fun isEnabled(
        enabled: Boolean,
        selectedId: String?,
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup>,
        routeMode: RouteMode,
    ): Boolean {
        if (!enabled || selectedId == null || routeMode == RouteMode.DIRECT) return false
        // selectedProfileId 直接指向组：CHAIN 组是链式选中；URL_TEST 组由内核自动接管；其他组不是单节点。
        if (groups.any { it.id == selectedId }) return false
        val profile = profiles.firstOrNull { it.id == selectedId } ?: return false
        // 1.0.16 detour 链（节点经另一节点出站）：探活的是整条链，按监控范围明示不接管。
        if (!profile.detourProfileId.isNullOrBlank()) return false
        val group = profile.groupId?.let { gid -> groups.firstOrNull { it.id == gid } }
        return group == null || (group.type != GroupType.URL_TEST && group.type != GroupType.CHAIN)
    }

    /**
     * 解析当前实际承载流量的节点：
     * - 未分组/文件夹：就是 selectedProfileId 指向的节点；
     * - SELECTOR 组：优先取内核回报的组内当前 selectedTag 对应节点（手动组内切换后与设置可能不同），
     *   tag 映射缺失时回退到 selectedProfileId 指向的节点。
     */
    fun currentProfile(
        selectedId: String?,
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup>,
        groupTags: Map<String, String>,
        groupStates: Map<String, GroupView>,
        tagProfiles: Map<String, String>,
    ): ProxyProfile? {
        val selected = profiles.firstOrNull { it.id == selectedId } ?: return null
        val group = selected.groupId?.let { gid -> groups.firstOrNull { it.id == gid } } ?: return selected
        if (group.type != GroupType.SELECTOR) return selected
        val groupTag = groupTags[group.id] ?: return selected
        val selectedTag = groupStates[groupTag]?.selectedTag?.takeIf { it.isNotBlank() } ?: return selected
        val currentId = tagProfiles[selectedTag] ?: return selected
        return profiles.firstOrNull { it.id == currentId } ?: selected
    }

    /**
     * 候选范围：同 SELECTOR/FOLDER 分组成员，或同订阅的未分组节点。URL_TEST/CHAIN 组不接管。
     * 过滤掉当前节点、已失败节点与不可用（禁用/协议不支持/地址不完整）节点。
     */
    fun candidates(
        profiles: List<ProxyProfile>,
        current: ProxyProfile,
        groups: List<ProxyGroup>,
        excludedIds: Set<String> = emptySet(),
    ): List<ProxyProfile> {
        val group = current.groupId?.let { gid -> groups.firstOrNull { it.id == gid } }
        val scope: List<ProxyProfile> = when (group?.type) {
            null -> {
                val subscriptionId = current.subscriptionId ?: return emptyList()
                profiles.filter { it.groupId == null && it.subscriptionId == subscriptionId }
            }
            GroupType.SELECTOR, GroupType.FOLDER -> profiles.filter { it.groupId == group.id }
            GroupType.URL_TEST, GroupType.CHAIN -> return emptyList()
        }
        return scope.filter { it.id != current.id && it.id !in excludedIds && it.usable }
    }

    /**
     * 1.0.15 #6 异内核候选默认不自动切内核：
     * 候选按 [EngineSelection.forProfile]（节点内核覆盖优先，否则默认内核）解析出的内核
     * 必须与当前运行内核一致；需要不同内核的候选默认跳过。
     */
    fun isSameEngineCandidate(
        candidate: ProxyProfile,
        settings: AppSettings,
        currentEngine: KernelEngine,
    ): Boolean = EngineSelection.forProfile(candidate, settings) == currentEngine

    /** 过滤出不需要切换内核的候选；被过滤掉的候选不参与延迟挑选。 */
    fun engineCompatibleCandidates(
        candidates: List<ProxyProfile>,
        settings: AppSettings,
        currentEngine: KernelEngine,
    ): List<ProxyProfile> = candidates.filter { isSameEngineCandidate(it, settings, currentEngine) }

    /** 取已知正延迟最低的候选；延迟相同按排序/名称稳定；没有已知延迟的候选不参与（无候选返回 null）。 */
    fun selectLowestLatency(candidates: List<ProxyProfile>, latencyMs: Map<String, Int>): ProxyProfile? =
        candidates.asSequence()
            .mapNotNull { profile ->
                val delay = latencyMs[profile.id]?.takeIf { it > 0 } ?: return@mapNotNull null
                profile to delay
            }
            .sortedWith(compareBy<Pair<ProxyProfile, Int>>({ it.second }, { it.first.sortOrder }, { it.first.name }))
            .firstOrNull()?.first

    /** 选择组内 selectOutbound 同步成功：明确原因 + 新节点（不静默）。 */
    fun switchNotice(isChinese: Boolean, fromName: String, toName: String, failures: Int): String =
        if (isChinese) {
            "当前节点「$fromName」连续 $failures 次 URL 探活失败，已自动切换到同订阅/分组内延迟最低且可用的节点「$toName」。"
        } else {
            "Current node \"$fromName\" failed $failures consecutive URL health checks; switched to the lowest-latency available node \"$toName\" in the same group/subscription."
        }

    /** 非选择组（或组内切换失败回退）：切换走选节点 + reload，通知说明原因、新节点与仍在重载。 */
    fun switchRequestedNotice(isChinese: Boolean, fromName: String, toName: String, failures: Int): String =
        if (isChinese) {
            "当前节点「$fromName」连续 $failures 次 URL 探活失败，已发起自动切换到同订阅/分组内延迟最低且可用的节点「$toName」，正在重载配置。"
        } else {
            "Current node \"$fromName\" failed $failures consecutive URL health checks; requested a switch to the lowest-latency available node \"$toName\" in the same group/subscription and is reloading the config."
        }

    /** 无候选：保持旧连接，明确告知不切换；[engineSkipped] 为因异内核被默认跳过的候选数量。 */
    fun noCandidateNotice(
        isChinese: Boolean,
        currentName: String,
        failures: Int,
        engineSkipped: Int = 0,
    ): String {
        val engineNoteZh = if (engineSkipped > 0) {
            "另有 $engineSkipped 个候选需要切换内核，已按默认策略跳过（不自动切换内核）。"
        } else {
            ""
        }
        val engineNoteEn = if (engineSkipped > 0) {
            " $engineSkipped candidate(s) require a different kernel and were skipped by default (no automatic kernel switch)."
        } else {
            ""
        }
        return if (isChinese) {
            "当前节点「$currentName」连续 $failures 次 URL 探活失败，但同订阅/分组内没有延迟已知、已启用且可用的候选节点；已保持当前连接，请手动检查节点或重新测速。$engineNoteZh"
        } else {
            "Current node \"$currentName\" failed $failures consecutive URL health checks, but there is no known-latency, enabled and usable candidate in the same group/subscription; the current connection is kept. Check nodes or run a speed test manually.$engineNoteEn"
        }
    }

    /** 冷却期内再次达到失败阈值：说明冷却中未切换及剩余秒数，避免用户误以为“卡住/无提示”。 */
    fun cooldownNotice(
        isChinese: Boolean,
        currentName: String,
        failures: Int,
        remainingSeconds: Int,
        cooldownSeconds: Int,
    ): String = if (isChinese) {
        "当前节点「$currentName」连续 $failures 次 URL 探活失败，但距上次自动切换未满 ${cooldownSeconds}s 冷却期（剩余约 ${remainingSeconds}s），本次暂不自动切换（防振荡）；冷却结束后仍失败会再尝试。"
    } else {
        "Current node \"$currentName\" failed $failures consecutive URL health checks, but it is still within the ${cooldownSeconds}s failover cooldown (~${remainingSeconds}s left); automatic switch is deferred to avoid flapping and will retry after cooldown."
    }

    /** 切换失败：保持旧连接，明确告知原因与目标节点。 */
    fun switchFailedNotice(
        isChinese: Boolean,
        fromName: String,
        toName: String,
        failures: Int,
        error: String,
    ): String =
        if (isChinese) {
            "当前节点「$fromName」连续 $failures 次 URL 探活失败，自动切换到「$toName」失败：$error；已保持当前连接。"
        } else {
            "Current node \"$fromName\" failed $failures consecutive URL health checks; automatic switch to \"$toName\" failed: $error. The current connection is kept."
        }

    /**
     * 1.0.15 #6 selectOutbound 已成功切到候选节点、但 selectedProfileId 落盘失败时的返回 detail（纯逻辑）：
     * - 有旧选中 tag 且回滚失败：如实说明「回滚组内选择失败」；
     * - 有旧选中 tag 且回滚成功：只说明保存失败（内核/设置已回到旧节点）；
     * - 无旧选中 tag：回滚无法执行，必须如实说明「内核已选新节点但无法回滚（无旧选中 tag）」。
     */
    fun persistSelectionFailedDetail(
        saveError: String,
        hasPreviousTag: Boolean,
        rollbackError: String? = null,
    ): String = listOfNotNull(
        "保存选中节点失败：$saveError",
        rollbackError?.let { "回滚组内选择失败：$it" },
        if (!hasPreviousTag) "内核已选新节点但无法回滚（无旧选中 tag）" else null,
    ).joinToString("；")

    /**
     * 1.0.15 #6 保存选中节点失败且无旧选中 tag 可回滚（selectOutbound 已切到新节点）：
     * 通知必须说明内核已选新节点但无法回滚（无旧选中 tag）以及“设置仍是旧节点、重启/重载后可能回退”的实际状态，
     * 不能谎称“已保持当前连接”。
     */
    fun switchRollbackUnavailableNotice(
        isChinese: Boolean,
        fromName: String,
        toName: String,
        failures: Int,
        detail: String,
    ): String = if (isChinese) {
        "当前节点「$fromName」连续 $failures 次 URL 探活失败，已切换组内节点「$toName」；$detail。内核当前实际使用新节点，设置仍指向旧节点，重启/重载后可能回退。"
    } else {
        "Current node \"$fromName\" failed $failures consecutive URL health checks; switched to \"$toName\" in the group; $detail. The kernel now actually uses the new node while settings still point to the old one; it may revert after restart/reload."
    }

    // ===================== 1.0.16 故障转移终态确认 / 复测 / 监控范围 =====================

    /** 1.0.16 切换后立即验证的结果分类：环境跳过视为未验证（不惩罚节点）。 */
    enum class FailoverVerification { VERIFIED, FAILED, UNVERIFIED }

    fun verificationFor(outcome: HealthProbeOutcome): FailoverVerification = when (outcome) {
        HealthProbeOutcome.SUCCESS -> FailoverVerification.VERIFIED
        HealthProbeOutcome.FAILURE -> FailoverVerification.FAILED
        HealthProbeOutcome.SKIPPED -> FailoverVerification.UNVERIFIED
    }

    /** top-N 复测依次试：本次候选验证失败且还有剩余尝试次数时继续试下一个候选。 */
    fun shouldTryNextCandidate(
        verification: FailoverVerification,
        attemptsUsed: Int,
        maxAttempts: Int = MAX_FAILOVER_ATTEMPTS,
    ): Boolean = verification == FailoverVerification.FAILED && attemptsUsed < maxAttempts

    /**
     * 1.0.16 非 SELECTOR 路径的 reload 终态：
     * - [APPLIED] 新配置已生效（STARTED、无错误、currentConfigHash 为新 hash）；
     * - [ROLLED_BACK] 服务已回滚到旧会话（STARTED 且带错误，currentConfigHash 仍是旧 hash）；
     * - [FAILED] 未能恢复旧会话（FAILED/阻断等）。
     * 只有 [APPLIED] 才算切换成功；其余必须先通知再进冷却，不能提前说“已切换”。
     */
    enum class FailoverReloadOutcome { APPLIED, ROLLED_BACK, FAILED }

    fun classifyFailoverReload(
        started: Boolean,
        newConfigApplied: Boolean,
    ): FailoverReloadOutcome = when {
        started && newConfigApplied -> FailoverReloadOutcome.APPLIED
        started -> FailoverReloadOutcome.ROLLED_BACK
        else -> FailoverReloadOutcome.FAILED
    }

    /** 1.0.16 切换后立即复测失败（新节点已生效但未通过复测）：如实说明，不谎称成功。 */
    fun switchPostVerifyFailedNotice(
        isChinese: Boolean,
        fromName: String,
        toName: String,
        failures: Int,
        detail: String,
    ): String = if (isChinese) {
        "当前节点「$fromName」连续 $failures 次 URL 探活失败，已切换到「$toName」，但切换后立即复测失败：$detail；已尝试的候选均未通过复测，请手动检查节点或重新测速。"
    } else {
        "Current node \"$fromName\" failed $failures URL health checks; switched to \"$toName\" but the immediate post-switch probe failed: $detail. No tried candidate passed verification; check nodes or run a speed test manually."
    }

    /** 1.0.16 切换后立即复测通过：通知明确“已复测通过”，不再只是“已发起切换”。 */
    fun switchVerifiedNotice(isChinese: Boolean, fromName: String, toName: String, failures: Int): String =
        if (isChinese) {
            "当前节点「$fromName」连续 $failures 次 URL 探活失败，已自动切换到同订阅/分组内延迟最低且可用的节点「$toName」，并已立即复测通过。"
        } else {
            "Current node \"$fromName\" failed $failures consecutive URL health checks; switched to the lowest-latency available node \"$toName\" in the same group/subscription and the immediate re-probe passed."
        }

    /**
     * 1.0.16 reload 失败且已回滚旧会话：通知必须写明「切换失败已恢复旧节点」，
     * 不能沿用“正在重载/已切换”或谎称切换成功。
     */
    fun switchReloadRolledBackNotice(
        isChinese: Boolean,
        fromName: String,
        toName: String,
        failures: Int,
        detail: String,
    ): String = if (isChinese) {
        "当前节点「$fromName」连续 $failures 次 URL 探活失败，自动切换到「$toName」后重载失败：$detail；切换失败已恢复旧节点「$fromName」，当前连接保持不变。"
    } else {
        "Current node \"$fromName\" failed $failures URL health checks; automatic switch to \"$toName\" failed on reload: $detail. Switch failed and the old node \"$fromName\" has been restored; the current connection is kept."
    }

    /** 1.0.16 reload 失败且旧会话也未能恢复：如实说明，不能声称“已恢复旧节点”。 */
    fun switchReloadFailedNotice(
        isChinese: Boolean,
        fromName: String,
        toName: String,
        failures: Int,
        detail: String,
    ): String = if (isChinese) {
        "当前节点「$fromName」连续 $failures 次 URL 探活失败，自动切换到「$toName」后重载失败：$detail；切换失败且旧节点「$fromName」会话未能恢复，请检查连接状态或手动重连。"
    } else {
        "Current node \"$fromName\" failed $failures URL health checks; automatic switch to \"$toName\" failed on reload: $detail. Switch failed and the old node \"$fromName\" session could not be restored; check the connection or reconnect manually."
    }

    /** 1.0.16 切换后存量长连接处理明示：已建立的连接不会自动迁移到新节点。 */
    fun longLivedConnectionsNote(isChinese: Boolean): String = if (isChinese) {
        "注意：已建立的存量长连接不会自动断开，仍走旧节点，断开/重连后才会迁移到新节点。"
    } else {
        "Note: existing long-lived connections are not closed and keep using the old node until they reconnect."
    }

    /**
     * 1.0.16 SELECTOR 组内切换后同步 active meta：finalTag/profileTags 不变，只把
     * 通知标题节点名（profileName）与分组名（groupName）更新为新选中的节点，
     * 并同步 ServiceState（connectedProfileName/connectedGroupName）避免标题仍显示旧节点。
     */
    fun selectorSwitchedMeta(meta: ActiveMeta, nodeName: String, groupName: String): ActiveMeta =
        meta.copy(
            profileName = nodeName.trim(),
            groupName = groupName.trim(),
        )

    /**
     * 1.0.16 监控范围说明（设置页/日志明示）：
     * 仅单节点（未分组/文件夹节点、SELECTOR 组当前选中节点）被健康检查接管；
     * URL_TEST/CHAIN 组与 detour 链不接管；RULE 模式下 sing-box/Mihomo 按节点 tag 直接测速
     * 不受路由规则影响，Xray 经本地 mixed 应用层 HEAD 会命中路由规则（测速 URL 被判直连则跳过）。
     */
    fun monitorScopeDescription(
        isChinese: Boolean,
        engine: KernelEngine,
        routeMode: RouteMode,
        groupType: GroupType?,
    ): String {
        val groupLabel = when (groupType) {
            GroupType.SELECTOR -> if (isChinese) "SELECTOR 组当前选中节点" else "the SELECTOR group's current node"
            GroupType.FOLDER -> if (isChinese) "文件夹内当前选中节点" else "the selected node inside a folder"
            GroupType.URL_TEST -> if (isChinese) "URL_TEST 组（内核自动测速挑选，不接管）" else "URL_TEST group (kernel-managed, not taken over)"
            GroupType.CHAIN -> if (isChinese) "CHAIN 链式组（不接管）" else "CHAIN group (not taken over)"
            null -> if (isChinese) "未分组单节点" else "ungrouped single node"
        }
        return if (isChinese) {
            "健康检查范围：仅单节点（当前为 $groupLabel）；URL_TEST/CHAIN 组与 detour 链不接管；路由模式=${routeMode.name}。" +
                "sing-box/Mihomo 按节点 tag 直接 URL 测速，不经路由规则；Xray 只能经本地 mixed 应用层 HEAD，" +
                "会命中当前路由规则，若测速 URL 被规则判为直连/阻断则跳过探活（不计节点失败）。"
        } else {
            "Health-check scope: single node only ($groupLabel); URL_TEST/CHAIN groups and detour chains are not taken over; routeMode=${routeMode.name}. " +
                "sing-box/Mihomo URL-test the node tag directly (routing rules bypassed); Xray can only do an app-layer HEAD through the local mixed inbound, " +
                "which follows routing rules — if the test URL is routed direct/blocked the probe is skipped (not counted as a node failure)."
        }
    }
}

/**
 * 1.0.15 #6 故障转移冷却与连续无候选通知限频（纯 JVM，时钟可注入，可单测）：
 * - 一次自动切换（selectOutbound 或 reload）成功后进入冷却期：冷却期内不再自动切换，
 *   避免 A/B 两个节点来回振荡，也避免连续切换通知刷屏；冷却秒数可配置但夹紧到
 *   [NodeHealthPolicy.MIN_COOLDOWN_SECONDS, NodeHealthPolicy.MAX_COOLDOWN_SECONDS]；
 * - 连续无候选只在首次立即通知，之后同一连续无候选每
 *   [NodeHealthPolicy.NO_CANDIDATE_NOTIFY_INTERVAL_SECONDS] 最多通知一次；
 * - 节点恢复健康 / 切换成功 / 连接状态变化时由调用方 resetNoCandidate / reset 清空状态。
 */
class NodeHealthFailoverGuard(
    // 1.0.16 单调时钟计时：默认用 SystemClock.elapsedRealtime（JVM 单测回退 nanoTime），
    // 系统时间被手动调整/回拨都不会缩短或绕过冷却（wall clock 不再参与冷却判定）。
    private val nowMs: () -> Long = { monotonicNowMs() },
) {
    private var lastSwitchAtMs: Long? = null
    private var lastNoCandidateNotifyAtMs: Long? = null
    private var lastCooldownNotifyAtMs: Long? = null

    /** 冷却期剩余毫秒；0 表示当前允许自动切换。 */
    fun cooldownRemainingMs(cooldownSeconds: Int = NodeHealthPolicy.DEFAULT_COOLDOWN_SECONDS): Long {
        val last = lastSwitchAtMs ?: return 0L
        val elapsed = (nowMs() - last).coerceAtLeast(0L)
        return (NodeHealthPolicy.cooldownMs(cooldownSeconds) - elapsed).coerceAtLeast(0L)
    }

    fun canSwitch(cooldownSeconds: Int = NodeHealthPolicy.DEFAULT_COOLDOWN_SECONDS): Boolean =
        cooldownRemainingMs(cooldownSeconds) == 0L

    /** 自动切换成功（内核已接受 selectOutbound 或已发起 reload）后记录冷却起点。 */
    fun onSwitched() {
        lastSwitchAtMs = nowMs()
    }

    /**
     * 1.0.16 冷却不可绕过：提交前原子检查冷却，允许时立即记录本次切换起点。
     * 冷却期内返回 false（调用方不得继续切换）；终态再以 [onSwitched] 落最终时间。
     */
    @Synchronized
    fun tryBeginSwitch(cooldownSeconds: Int = NodeHealthPolicy.DEFAULT_COOLDOWN_SECONDS): Boolean {
        if (cooldownRemainingMs(cooldownSeconds) > 0L) return false
        lastSwitchAtMs = nowMs()
        return true
    }

    /** 连续无候选通知是否允许发出：首次立即，之后按间隔限频。 */
    fun shouldNotifyNoCandidate(): Boolean {
        val last = lastNoCandidateNotifyAtMs ?: return true
        val elapsed = (nowMs() - last).coerceAtLeast(0L)
        return elapsed >= NodeHealthPolicy.NO_CANDIDATE_NOTIFY_INTERVAL_SECONDS * 1_000L
    }

    fun onNoCandidateNotified() {
        lastNoCandidateNotifyAtMs = nowMs()
    }

    /** 当前节点恢复健康或切换成功：结束连续无候选，下次无候选通知立即发出。 */
    fun resetNoCandidate() {
        lastNoCandidateNotifyAtMs = null
    }

    /** 1.0.15 #4：冷却期抑制切换的通知限频（60s 内最多一次，避免探活周期刷屏）。 */
    fun shouldNotifyCooldown(): Boolean {
        val last = lastCooldownNotifyAtMs ?: return true
        return (nowMs() - last).coerceAtLeast(0L) >= COOLDOWN_NOTIFY_INTERVAL_MS
    }

    fun onCooldownNotified() {
        lastCooldownNotifyAtMs = nowMs()
    }

    /** 连接停止/开关关闭等状态变化：冷却与无候选通知状态全部清空。 */
    fun reset() {
        lastSwitchAtMs = null
        lastNoCandidateNotifyAtMs = null
        lastCooldownNotifyAtMs = null
    }

    companion object {
        const val COOLDOWN_NOTIFY_INTERVAL_MS = 60_000L
    }
}

/**
 * 1.0.16 failedProfileIds 过期机制：失败节点只在 TTL 内被排除出候选，
 * 过期后自动重新参与候选挑选（避免一次失败永久拉黑），单调时钟计时。
 */
class FailedProfileRegistry(
    private val ttlMs: Long = NodeHealthPolicy.FAILED_PROFILE_TTL_SECONDS * 1_000L,
    private val nowMs: () -> Long = { monotonicNowMs() },
) {
    private val failedAt = LinkedHashMap<String, Long>()

    fun mark(profileId: String) {
        if (profileId.isNotBlank()) failedAt[profileId] = nowMs()
    }

    fun isFailed(profileId: String): Boolean {
        expire()
        return failedAt.containsKey(profileId)
    }

    /** 当前仍有效的失败节点 id 快照（自动先清理过期项）。 */
    fun snapshot(): Set<String> {
        expire()
        return LinkedHashSet(failedAt.keys)
    }

    fun expire() {
        if (failedAt.isEmpty()) return
        val now = nowMs()
        val iterator = failedAt.entries.iterator()
        while (iterator.hasNext()) {
            val (_, at) = iterator.next()
            if (now - at > ttlMs) iterator.remove()
        }
    }

    fun clear() {
        failedAt.clear()
    }
}

/** 1.0.16 单调时钟（不受系统时间调整影响）；JVM 单测环境回退 System.nanoTime。 */
internal fun monotonicNowMs(): Long =
    runCatching { android.os.SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }

/**
 * 1.0.16 对照探活熔断：连续多次探活被环境原因跳过（无底层网络 / 底层未 VALIDATED / 本地入站不可用 /
 * VPN 未连接等对照前置不满足）后进入熔断退避，调用方按 [NodeHealthPolicy.SKIP_BREAKER_MULTIPLIER]
 * 放大探活间隔，避免每轮都触发探活与日志刷屏；任一真实探活结果（成功/失败）即复位。
 */
class HealthSkipBreaker(
    private val threshold: Int = NodeHealthPolicy.SKIP_BREAKER_THRESHOLD,
) {
    init {
        require(threshold >= 1) { "threshold must be >= 1" }
    }

    var consecutiveSkips: Int = 0
        private set

    val tripped: Boolean get() = consecutiveSkips >= threshold

    /** 记录一次环境跳过；返回是否已触发熔断。 */
    fun onSkipped(): Boolean {
        consecutiveSkips += 1
        return tripped
    }

    /** 得到真实探活结果（成功/失败计数）：复位熔断。 */
    fun onProbed() {
        consecutiveSkips = 0
    }

    fun reset() {
        consecutiveSkips = 0
    }
}
