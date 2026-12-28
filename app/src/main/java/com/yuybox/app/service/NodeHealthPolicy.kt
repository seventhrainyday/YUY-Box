package com.yuybox.app.service

import com.yuybox.core.config.EngineSelection
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode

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

    /** 其它环境原因被跳过（如探测期间连接/内核变化）。 */
    SKIPPED;

    val countsAsNodeFailure: Boolean get() = this == NODE_FAILURE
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
    ): HealthProbeAttribution? = when {
        !serviceStarted || (vpnMode && !vpnTunActive) -> HealthProbeAttribution.VPN_NOT_CONNECTED
        !hasUnderlyingNetwork -> HealthProbeAttribution.NO_UNDERLYING_NETWORK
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
     * 是否允许健康检查接管。selectedProfileId 可能直接指向 CHAIN 组 id（链式代理按组选中），
     * 或者当前节点属于 URL_TEST/CHAIN 组，这些情况都不接管。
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
    private val nowMs: () -> Long = { System.currentTimeMillis() },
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
