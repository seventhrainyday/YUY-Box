package com.yuybox.app.service

import com.yuybox.core.model.RouteMode

/**
 * 引擎会话启动/重载时，服务按路由模式确认的“已知零值”数据源基线。
 * 只表示这些出站在本代引擎中确实存在（或按模式确定不会被路由到）且计数器从 0 开始，
 * 不表示该边以后一直为 0；后续 OutboundTraffic 仍按正增量累加。
 */
data class TrafficSourceHints(
    val directKnown: Boolean = false,
    val proxyKnown: Boolean = false,
)

/**
 * 按出站类型（direct vs 其它=代理链路）汇总会话拆分流量。
 * 依赖三引擎将 OutboundTraffic 作为「本进程内该出站累计值」上报；只累加正增量，
 * 计数器归零/引擎重启时新增量从 0 重新累计，不把已累计总量清零、不重复计。
 *
 * 可用性按数据源分别判定：
 * - [TrafficSplit.directKnown]：本代引擎上报过 direct 出站事件，或服务按路由模式确认了
 *   direct 出站的零值基线；
 * - [TrafficSplit.proxyKnown]：本代引擎上报过非 direct 出站事件，或服务按路由模式/
 *   会话 finalTag 确认了代理出站的零值基线；
 * - [TrafficSplit.available]：总流量可用且 direct/proxy 数据源都已知。
 * 零值基线只在本代引擎启动/重载时按可信的模式依据注入，绝不在快照时凭“缺少 direct 事件”
 * 把总量全部算作代理；有 direct 数据时仍从总量中扣除，proxy = total - direct 并钳制。
 *
 * 规则模式另做直连上报自检：零值基线预置 direct known 后，若总流量持续增长而 direct
 * 在本代/本次基线以来没有新增数据（恒为 0），说明直连上报可能静默失效。持续超过时间/采样窗口后主动降级
 * （available=false，通知退回一行总速度）并限频输出 WARN 告警；直连后续有数据即恢复。
 * global/direct 模式不做该判定，仍按已知零值显示两行。降级只影响通知拆分显示，
 * 不影响节点累计与总流量统计。
 */
class TrafficSplitTracker {
    private val lastDirect = LinkedHashMap<String, Pair<Long, Long>>()
    private var directUpload = 0L
    private var directDownload = 0L
    private var seenDirect = false
    private var seenProxy = false
    private var lastSampleAt = 0L
    private var lastSampleDirectUpload = 0L
    private var lastSampleDirectDownload = 0L
    /** 自检当前绑定的路由模式；null 表示尚未注入模式基线。 */
    private var selfCheckMode: RouteMode? = null
    /** 总流量开始增长后的首个采样时刻；-1 表示尚未开始计时。 */
    private var selfCheckActiveSinceMs = -1L
    private var selfCheckActiveSamples = 0
    private var selfCheckDirectBaseUpload = 0L
    private var selfCheckDirectBaseDownload = 0L
    private var directSilenceDegraded = false
    private var lastSelfCheckWarnAtMs = -1L

    @Synchronized
    fun reset() {
        lastDirect.clear()
        directUpload = 0L
        directDownload = 0L
        seenDirect = false
        seenProxy = false
        lastSampleAt = 0L
        lastSampleDirectUpload = 0L
        lastSampleDirectDownload = 0L
        selfCheckMode = null
        selfCheckActiveSinceMs = -1L
        selfCheckActiveSamples = 0
        selfCheckDirectBaseUpload = 0L
        selfCheckDirectBaseDownload = 0L
        directSilenceDegraded = false
        lastSelfCheckWarnAtMs = -1L
    }

    /**
     * 新引擎从 0 计数（冷启动/切内核）：清空上一代 per-tag 基线与数据源标记，
     * 但保留会话已累计的直连总量；新代 direct/proxy 事件出现后重新判定可用性。
     */
    @Synchronized
    fun resetBaseline() {
        lastDirect.clear()
        seenDirect = false
        seenProxy = false
        lastSampleAt = 0L
        lastSampleDirectUpload = directUpload
        lastSampleDirectDownload = directDownload
        // 新引擎代次重新观察直连上报，窗口与告警状态从头开始。
        selfCheckMode = null
        selfCheckActiveSinceMs = -1L
        selfCheckActiveSamples = 0
        selfCheckDirectBaseUpload = directUpload
        selfCheckDirectBaseDownload = directDownload
        directSilenceDegraded = false
        lastSelfCheckWarnAtMs = -1L
    }

    @Synchronized
    fun onOutbound(tag: String, uploadTotal: Long, downloadTotal: Long) {
        if (tag.isBlank()) return
        if (!isDirectTag(tag)) {
            seenProxy = true
            return
        }
        seenDirect = true
        val up = uploadTotal.coerceAtLeast(0L)
        val down = downloadTotal.coerceAtLeast(0L)
        val prev = lastDirect[tag]
        val du = when {
            prev == null -> up
            up >= prev.first -> up - prev.first
            else -> up // 计数器归零（reload/重启）：只加正增量
        }
        val dd = when {
            prev == null -> down
            down >= prev.second -> down - prev.second
            else -> down
        }
        lastDirect[tag] = Pair(up, down)
        directUpload += du
        directDownload += dd
    }

    /**
     * 记录本代引擎会话的已知零值数据源（服务在引擎启动/重载时按 routeMode/finalTag 调用）。
     *
     * 只置 known 标记，不改 per-tag 基线与会话累计的直连总量：sing-box/Mihomo 同引擎 reload
     * 后 per-tag 累计值连续，若用 0 值 OutboundTraffic 事件重置基线，下一次累计值事件会把
     * 旧累计重复计入。切内核/冷启动时由 [resetBaseline] 先清标记，再由这里重新标记。
     */
    @Synchronized
    fun markKnownSources(hints: TrafficSourceHints) {
        if (hints.directKnown) seenDirect = true
        if (hints.proxyKnown) seenProxy = true
    }

    @Synchronized
    fun markKnownSources(routeMode: RouteMode, finalTag: String) {
        markKnownSources(knownSourcesFor(routeMode, finalTag))
        // 自检只看本次基线之后 direct 是否仍有数据；会话累计保留用于总量归因。
        selfCheckDirectBaseUpload = directUpload
        selfCheckDirectBaseDownload = directDownload
        // 仅模式变化时重启自检窗口：同引擎 reload 保留已有观察进度。
        if (selfCheckMode != routeMode) {
            selfCheckMode = routeMode
            selfCheckActiveSinceMs = -1L
            selfCheckActiveSamples = 0
            directSilenceDegraded = false
            lastSelfCheckWarnAtMs = -1L
        }
    }

    @Synchronized
    fun snapshot(total: TrafficStats, nowMs: Long): TrafficSplit {
        val hasRateBaseline = lastSampleAt > 0
        val dtMs = if (hasRateBaseline) (nowMs - lastSampleAt).coerceAtLeast(1L) else 0L
        val directUpBps = if (dtMs > 0) {
            ((directUpload - lastSampleDirectUpload).coerceAtLeast(0L) * 1000L / dtMs)
        } else 0L
        val directDownBps = if (dtMs > 0) {
            ((directDownload - lastSampleDirectDownload).coerceAtLeast(0L) * 1000L / dtMs)
        } else 0L
        lastSampleAt = nowMs
        lastSampleDirectUpload = directUpload
        lastSampleDirectDownload = directDownload
        evaluateRuleDirectSilence(total, nowMs)
        val warning = selfCheckWarning(total, nowMs)
        val directKnown = seenDirect && !directSilenceDegraded
        val proxyKnown = seenProxy
        val available = total.available && directKnown && proxyKnown
        if (!available) {
            // 数据源不完整或总流量不可用：不输出任何拆分值，避免把缺失的直连算进代理。
            return TrafficSplit(
                available = false,
                directKnown = directKnown,
                proxyKnown = proxyKnown,
                directSilenceDegraded = directSilenceDegraded,
                selfCheckWarning = warning,
            )
        }
        val totalUpBps = total.uplinkBps.coerceAtLeast(0L)
        val totalDownBps = total.downlinkBps.coerceAtLeast(0L)
        val totalUp = total.uploadTotal.coerceAtLeast(0L)
        val totalDown = total.downloadTotal.coerceAtLeast(0L)
        // direct 累计来自独立的 per-tag 上报，可能瞬时领先于总流量采样（跨 reload/事件顺序）。
        // 以总流量为上界钳制 direct，保证 proxy = total - direct 非负，且 proxy+direct 不超过总量。
        val directUpBpsClamped = directUpBps.coerceAtMost(totalUpBps)
        val directDownBpsClamped = directDownBps.coerceAtMost(totalDownBps)
        val directUpTotalClamped = directUpload.coerceAtMost(totalUp)
        val directDownTotalClamped = directDownload.coerceAtMost(totalDown)
        // 首次采样只建立速率基线：没有上一采样就无法得到直连速率增量，
        // 此时若把总速度直接当作代理速度，会在仅直连有流量时把总量错算给代理（恰好是审计禁止的归因）。
        // 速率先报 0，下一次采样（有 dt 与直连增量）再输出真实拆分；总量不受影响。
        val proxyUpBps = if (hasRateBaseline) totalUpBps - directUpBpsClamped else 0L
        val proxyDownBps = if (hasRateBaseline) totalDownBps - directDownBpsClamped else 0L
        return TrafficSplit(
            available = true,
            directKnown = directKnown,
            proxyKnown = proxyKnown,
            proxyUpBps = proxyUpBps,
            proxyDownBps = proxyDownBps,
            directUpBps = directUpBpsClamped,
            directDownBps = directDownBpsClamped,
            proxyUploadTotal = totalUp - directUpTotalClamped,
            proxyDownloadTotal = totalDown - directDownTotalClamped,
            directUploadTotal = directUpTotalClamped,
            directDownloadTotal = directDownTotalClamped,
            directSilenceDegraded = false,
            selfCheckWarning = warning,
        )
    }

    /**
     * 规则模式直连上报静默自检。
     *
     * 只在本代 direct/proxy 两侧都已确认时观察；从总流量首次 > 0 的采样开始计时，
     * 需同时满足时间窗口与最小采样数，且本次基线以来 direct 始终没有新增才降级。
     * 这样启动初期或完全无流量时不会误降级；direct 一旦有数据立即恢复正常拆分。
     * global/direct 模式按模式已知零值处理，不参与判定。
     */
    private fun evaluateRuleDirectSilence(total: TrafficStats, nowMs: Long) {
        if (selfCheckMode != RouteMode.RULE) return
        val directHasData = directUpload > selfCheckDirectBaseUpload ||
            directDownload > selfCheckDirectBaseDownload
        if (directSilenceDegraded) {
            if (directHasData) {
                directSilenceDegraded = false
                selfCheckActiveSinceMs = -1L
                selfCheckActiveSamples = 0
                lastSelfCheckWarnAtMs = -1L
            }
            return
        }
        if (directHasData) {
            selfCheckActiveSinceMs = -1L
            selfCheckActiveSamples = 0
            return
        }
        if (!seenDirect || !seenProxy) return
        if (!total.available) return
        if (total.uploadTotal <= 0L && total.downloadTotal <= 0L) return
        if (selfCheckActiveSinceMs < 0L) selfCheckActiveSinceMs = nowMs
        selfCheckActiveSamples += 1
        if (nowMs - selfCheckActiveSinceMs < RULE_DIRECT_SILENCE_WINDOW_MS) return
        if (selfCheckActiveSamples < RULE_DIRECT_SILENCE_MIN_SAMPLES) return
        directSilenceDegraded = true
        lastSelfCheckWarnAtMs = -1L
    }

    /** 降级期间按固定间隔生成一次 WARN 文案，避免 1s 刷新刷屏。 */
    private fun selfCheckWarning(total: TrafficStats, nowMs: Long): String? {
        if (!directSilenceDegraded) return null
        if (lastSelfCheckWarnAtMs >= 0L &&
            nowMs - lastSelfCheckWarnAtMs < RULE_DIRECT_SILENCE_WARN_INTERVAL_MS
        ) {
            return null
        }
        lastSelfCheckWarnAtMs = nowMs
        val activeMs = (nowMs - selfCheckActiveSinceMs).coerceAtLeast(0L)
        val totalUp = total.uploadTotal.coerceAtLeast(0L)
        val totalDown = total.downloadTotal.coerceAtLeast(0L)
        return "traffic split degraded: rule mode direct outbound stayed 0 for ${activeMs / 1000}s " +
            "(samples=$selfCheckActiveSamples, totalUp=${totalUp}B, totalDown=${totalDown}B); " +
            "notification shows total speed only; node and traffic totals are unaffected"
    }

    companion object {
        /** 规则模式直连上报静默自检窗口：总流量开始增长后需持续观察到该时长。 */
        const val RULE_DIRECT_SILENCE_WINDOW_MS = 30_000L
        /** 窗口内至少需要的有效采样数，避免单次抖动误判。 */
        const val RULE_DIRECT_SILENCE_MIN_SAMPLES = 3
        /** 同一降级告警的最小日志间隔（限频，避免 1s 刷新刷屏）。 */
        const val RULE_DIRECT_SILENCE_WARN_INTERVAL_MS = 5 * 60_000L

        fun isDirectTag(tag: String): Boolean = tag.trim().equals("direct", ignoreCase = true)

        /**
         * 按当前会话的路由模式与最终出站生成可信的数据源基线：
         * - GLOBAL/RULE：三引擎生成器固定生成 direct 出站；非直连模式的最终出站由 finalTag 指定。
         *   finalTag 为空/损坏或就是 direct 时无法确认代理出站，代理边保持未知（不冒充两行）。
         * - DIRECT：路由终态是 direct，生成器不会把流量交给代理出站，代理边按模式确定为 0。
         */
        fun knownSourcesFor(routeMode: RouteMode, finalTag: String): TrafficSourceHints = when (routeMode) {
            RouteMode.GLOBAL, RouteMode.RULE -> TrafficSourceHints(
                directKnown = true,
                proxyKnown = finalTag.isNotBlank() && !isDirectTag(finalTag),
            )
            RouteMode.DIRECT -> TrafficSourceHints(directKnown = true, proxyKnown = true)
        }
    }
}
