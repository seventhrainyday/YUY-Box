package com.yuybox.app.service

import com.yuybox.core.model.GroupType
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode

/** 一次 URL 探活的结果（应用层成功 / 失败或超时）。 */
enum class HealthProbeOutcome { SUCCESS, FAILURE }

/** 探活计数器的决策：健康、失败累计、达到阈值需要故障转移。 */
sealed interface NodeHealthDecision {
    /** 本次成功：失败计数清零。 */
    data object Healthy : NodeHealthDecision

    /** 本次失败但未到阈值；[consecutiveFailures] 为当前连续失败次数。 */
    data class FailureCounted(val consecutiveFailures: Int) : NodeHealthDecision

    /** 连续失败达到阈值，需要切换节点；[consecutiveFailures] 为触发阈值。 */
    data class Failover(val consecutiveFailures: Int) : NodeHealthDecision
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

    fun normalizeIntervalSeconds(seconds: Int): Int =
        seconds.coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS)

    /** 当前屏幕状态下的探活间隔：亮屏按设置值，息屏拉长（不持 WakeLock，由服务自然休眠唤醒）。 */
    fun probeIntervalMs(intervalSeconds: Int, interactive: Boolean): Long {
        val baseMs = normalizeIntervalSeconds(intervalSeconds) * 1_000L
        return if (interactive) baseMs else baseMs * SCREEN_OFF_MULTIPLIER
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

    /** 无候选：保持旧连接，明确告知不切换。 */
    fun noCandidateNotice(isChinese: Boolean, currentName: String, failures: Int): String =
        if (isChinese) {
            "当前节点「$currentName」连续 $failures 次 URL 探活失败，但同订阅/分组内没有延迟已知、已启用且可用的候选节点；已保持当前连接，请手动检查节点或重新测速。"
        } else {
            "Current node \"$currentName\" failed $failures consecutive URL health checks, but there is no known-latency, enabled and usable candidate in the same group/subscription; the current connection is kept. Check nodes or run a speed test manually."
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
}
