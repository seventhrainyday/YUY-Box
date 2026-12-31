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
 * OutboundTraffic 带引擎代次 token：非当前代次的事件直接丢弃，避免 stop/start/reload
 * 后旧代次累计值串入新会话。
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
 * 规则模式另做直连上报自检：使用 30s 滑动窗口 + 静默观察起点计时。每次采样把「距上次采样的
 * 总流量增量」和「距上次采样的 direct 增量」记入窗口；窗口滚动丢弃超过 30s 的旧采样。
 * 仅当窗口内 direct 增量 == 0、窗口总流量增量 > [RULE_DIRECT_SILENCE_MIN_TRAFFIC_BYTES]、
 * 观察覆盖时长达到 [RULE_DIRECT_SILENCE_WINDOW_MS]（= max(保留样本跨度, 自首个有流量采样起
 * 的静默时长)）且窗口采样数达到 [RULE_DIRECT_SILENCE_MIN_SAMPLES] 时降级
 * （available=false，通知退回一行总速度）并限频输出 WARN。
 *
 * 观察覆盖时长引入静默时长的原因：样本按 30s 滑动淘汰，采样周期只要略大于名义间隔
 * （1.1s/1.9s 抖动、息屏 10s 刷新），保留样本跨度就恒小于 30s（亮屏约 29s、息屏约 20s），
 * 只要求跨度 >= 30s 时自检永远无法降级（1.0.14 遗留 #1）。空闲/无流量（总增量为 0 的采样）
 * 不开启也不需要静默计时，不会降级。
 *
 * 窗口滚动续期语义：direct 在当前窗口内有任何增量时不降级，并立即恢复两行；
 * direct 停止上报后，旧 direct 采样会随窗口滑出，之后新的 30s 窗口再次满足
 * direct==0/总流量>阈值的条件仍会降级——不会因为历史上出现过 1 字节 direct 就永久解除自检。
 * global/direct 模式按已知零值显示两行，不参与该判定。降级只影响通知拆分显示，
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
    /** 当前接受的引擎代次 token；与事件 generation 不一致的事件直接丢弃。 */
    private var activeGeneration = 0L

    /** 自检当前绑定的路由模式；null 表示尚未注入模式基线。 */
    private var selfCheckMode: RouteMode? = null
    /** 滑动窗口内的采样，按时间升序；仅在规则模式且两侧数据源已确认时追加。 */
    private val selfCheckSamples = ArrayDeque<SelfCheckSample>()
    /** 上一次自检采样看到的总流量累计值；null 表示下一次采样只建立基线（增量为 0）。 */
    private var selfCheckLastTotalUpload: Long? = null
    private var selfCheckLastTotalDownload: Long? = null
    private var selfCheckWindowStartMs = -1L
    private var selfCheckWindowTotalBytes = 0L
    private var selfCheckWindowDirectBytes = 0L
    private var selfCheckWindowSamples = 0
    /**
     * 静默观察起点（单调时钟毫秒）：首个「总流量有增量、direct 增量为 0」的采样时刻；
     * 某次采样 direct 有增量时重置为该采样时刻（direct 并未静默）。
     * -1 表示尚未开始计时（空闲/无流量会一直保持 -1）。
     * 降级判定的观察覆盖时长取它和「保留样本跨度」的较大值——后者在抖动/息屏采样下恒小于 30s。
     */
    private var selfCheckSilenceSinceMs = -1L
    private var directSilenceDegraded = false
    private var lastSelfCheckWarnAtMs = -1L
    private var lastSelfCheckDiagAtMs = -1L

    private data class SelfCheckSample(
        val atMs: Long,
        val totalBytes: Long,
        val directBytes: Long,
    )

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
        activeGeneration = 0L
        selfCheckMode = null
        clearSelfCheckWindow()
        directSilenceDegraded = false
        lastSelfCheckWarnAtMs = -1L
        lastSelfCheckDiagAtMs = -1L
    }

    /**
     * 新引擎从 0 计数（冷启动/切内核）：清空上一代 per-tag 基线与数据源标记，
     * 但保留会话已累计的直连总量；新代 direct/proxy 事件出现后重新判定可用性。
     * 同时重置自检滑动窗口，使新引擎代次从零观察。
     */
    @Synchronized
    fun resetBaseline() {
        resetBaselineInternal()
    }

    /** 新引擎代次 + 指定的代次 token（新引擎/切内核）。 */
    @Synchronized
    fun resetBaseline(generation: Long) {
        activeGeneration = generation
        resetBaselineInternal()
    }

    private fun resetBaselineInternal() {
        lastDirect.clear()
        seenDirect = false
        seenProxy = false
        lastSampleAt = 0L
        lastSampleDirectUpload = directUpload
        lastSampleDirectDownload = directDownload
        // 新引擎代次重新观察直连上报，窗口与告警状态从头开始。
        selfCheckMode = null
        clearSelfCheckWindow()
        directSilenceDegraded = false
        lastSelfCheckWarnAtMs = -1L
        lastSelfCheckDiagAtMs = -1L
    }

    /**
     * 同引擎 reload 的新代次：只更新 token，不重置 per-tag 基线与会话累计，
     * 因为 sing-box/Mihomo 的累计值在 reload 后可能连续；自检窗口也连续观察。
     */
    @Synchronized
    fun beginGeneration(generation: Long) {
        activeGeneration = generation
    }

    @Synchronized
    fun onOutbound(
        tag: String,
        uploadTotal: Long,
        downloadTotal: Long,
        generation: Long = 0L,
    ) {
        if (tag.isBlank() || generation != activeGeneration) return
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
        // 仅模式变化时重启自检窗口：同引擎 reload 保留已有滑动窗口进度。
        if (selfCheckMode != routeMode) {
            selfCheckMode = routeMode
            clearSelfCheckWindow()
            directSilenceDegraded = false
            lastSelfCheckWarnAtMs = -1L
            lastSelfCheckDiagAtMs = -1L
        }
    }

    @Synchronized
    fun snapshot(total: TrafficStats, nowMs: Long): TrafficSplit {
        val hasRateBaseline = lastSampleAt > 0
        val dtMs = if (hasRateBaseline) (nowMs - lastSampleAt).coerceAtLeast(1L) else 0L
        val directUpDelta = (directUpload - lastSampleDirectUpload).coerceAtLeast(0L)
        val directDownDelta = (directDownload - lastSampleDirectDownload).coerceAtLeast(0L)
        val directUpBps = if (dtMs > 0) (directUpDelta * 1000L / dtMs) else 0L
        val directDownBps = if (dtMs > 0) (directDownDelta * 1000L / dtMs) else 0L
        lastSampleAt = nowMs
        lastSampleDirectUpload = directUpload
        lastSampleDirectDownload = directDownload
        evaluateRuleDirectSilence(total, nowMs, directUpDelta + directDownDelta)
        val warning = selfCheckWarning(nowMs)
        val diagnostic = selfCheckDiagnostic(nowMs)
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
                selfCheckDiagnostic = diagnostic,
                selfCheckWindowStartMs = selfCheckWindowStartMs,
                selfCheckWindowTotalBytes = selfCheckWindowTotalBytes,
                selfCheckWindowDirectBytes = selfCheckWindowDirectBytes,
                selfCheckWindowSamples = selfCheckWindowSamples,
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
            selfCheckDiagnostic = diagnostic,
            selfCheckWindowStartMs = selfCheckWindowStartMs,
            selfCheckWindowTotalBytes = selfCheckWindowTotalBytes,
            selfCheckWindowDirectBytes = selfCheckWindowDirectBytes,
            selfCheckWindowSamples = selfCheckWindowSamples,
        )
    }

    /**
     * 规则模式直连上报静默自检（30s 滑动窗口 + 静默观察起点计时）。
     *
     * 每次采样记录（总流量增量，direct 增量）并滑出超过窗口的旧样本。窗口内 direct 有增量
     * 时立即恢复两行（静默计时从该次 direct 观测重新起算）；窗口内 direct 恒 0、窗口总增量
     * > [RULE_DIRECT_SILENCE_MIN_TRAFFIC_BYTES]、采样数 >= [RULE_DIRECT_SILENCE_MIN_SAMPLES]、
     * 且「观察覆盖时长」达到 [RULE_DIRECT_SILENCE_WINDOW_MS] 时降级。
     *
     * 观察覆盖时长 = max(保留样本跨度, 静默时长)：
     * - 静默时长从「首个总流量有增量的采样」起算（空闲/无流量采样不开启计时、不降级）；
     * - 只要求「保留样本跨度 >= 30s」时，采样周期一旦略大于名义间隔（1s 抖动、1.1s/1.9s、
     *   息屏 10s 刷新），淘汰 30s 前样本后跨度就恒小于 30s（亮屏约 29s、息屏约 20s），
     *   自检永远无法降级（1.0.14 遗留 #1）。静默时长按真实经过的时间计时，与采样周期无关，
     *   作为跨度判定的兜底；两者取大，不改变原有 1s 采样下的降级时机。
     * direct 短暂有数据不会让自检永久失效（旧 direct 样本滑出且静默重新满 30s 后再次判定）。
     * global/direct 模式按模式已知零值处理，不参与判定。
     */
    private fun evaluateRuleDirectSilence(total: TrafficStats, nowMs: Long, directDeltaBytes: Long) {
        if (selfCheckMode != RouteMode.RULE) return
        val totalUp = total.uploadTotal.coerceAtLeast(0L)
        val totalDown = total.downloadTotal.coerceAtLeast(0L)
        if (!total.available) {
            // 总流量不可用期间的累计值不可信：下一次可用采样重新建立基线，不把不可用区间算进窗口，
            // 也不把不可用区间计入静默时长。
            clearSelfCheckWindow()
            return
        }
        // A gap longer than the entire window gives no evidence of recent activity.
        val previous = selfCheckSamples.lastOrNull()
        if (previous != null && nowMs - previous.atMs > RULE_DIRECT_SILENCE_WINDOW_MS) {
            clearSelfCheckWindow()
        }
        val prevUpload = selfCheckLastTotalUpload
        val prevDownload = selfCheckLastTotalDownload
        val totalDeltaBytes = if (prevUpload != null && prevDownload != null) {
            (totalUp - prevUpload).coerceAtLeast(0L) + (totalDown - prevDownload).coerceAtLeast(0L)
        } else {
            0L
        }
        selfCheckLastTotalUpload = totalUp
        selfCheckLastTotalDownload = totalDown
        if (!seenDirect || !seenProxy) return

        selfCheckSamples.addLast(
            SelfCheckSample(atMs = nowMs, totalBytes = totalDeltaBytes, directBytes = directDeltaBytes),
        )
        val windowStartThreshold = nowMs - RULE_DIRECT_SILENCE_WINDOW_MS
        while (selfCheckSamples.isNotEmpty() && selfCheckSamples.first().atMs < windowStartThreshold) {
            selfCheckSamples.removeFirst()
        }
        var windowTotal = 0L
        var windowDirect = 0L
        for (sample in selfCheckSamples) {
            windowTotal += sample.totalBytes
            windowDirect += sample.directBytes
        }
        val windowStart = selfCheckSamples.firstOrNull()?.atMs ?: -1L
        selfCheckWindowStartMs = windowStart
        selfCheckWindowTotalBytes = windowTotal
        selfCheckWindowDirectBytes = windowDirect
        selfCheckWindowSamples = selfCheckSamples.size

        if (directDeltaBytes > 0L) {
            // 本次采样 direct 有增量：direct 并未静默，静默计时从这次观测重新起算。
            selfCheckSilenceSinceMs = nowMs
        }
        if (windowDirect > 0L) {
            if (directSilenceDegraded) {
                directSilenceDegraded = false
                lastSelfCheckWarnAtMs = -1L
            }
            return
        }
        if (selfCheckSilenceSinceMs < 0L && totalDeltaBytes > 0L) {
            // 首个「总流量有增量且 direct 增量为 0」的采样开启静默计时；
            // 空闲/无流量（总增量 0）既不开启计时，也不累计降级依据。
            selfCheckSilenceSinceMs = nowMs
        }
        val silenceMs = if (selfCheckSilenceSinceMs >= 0L) {
            (nowMs - selfCheckSilenceSinceMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val windowSpanMs = if (windowStart >= 0L) (nowMs - windowStart).coerceAtLeast(0L) else 0L
        // 观察覆盖时长取「保留样本跨度」与「静默时长」的较大值：
        // 采样周期抖动/息屏 10s 时保留样本跨度恒 < 30s，由静默时长兜底达到降级条件。
        val observedMs = maxOf(windowSpanMs, silenceMs)
        val windowReady = selfCheckSamples.size >= RULE_DIRECT_SILENCE_MIN_SAMPLES &&
            observedMs >= RULE_DIRECT_SILENCE_WINDOW_MS &&
            windowTotal > RULE_DIRECT_SILENCE_MIN_TRAFFIC_BYTES
        if (windowReady && !directSilenceDegraded) {
            directSilenceDegraded = true
            lastSelfCheckWarnAtMs = -1L
        }
    }

    /** 降级期间按固定间隔生成一次 WARN 文案，避免 1s 刷新刷屏。 */
    private fun selfCheckWarning(nowMs: Long): String? {
        // Keep the total-only display until direct resumes, but never repeat stale idle warnings.
        if (!directSilenceDegraded || selfCheckWindowTotalBytes <= RULE_DIRECT_SILENCE_MIN_TRAFFIC_BYTES ||
            selfCheckWindowSamples < RULE_DIRECT_SILENCE_MIN_SAMPLES
        ) return null
        if (lastSelfCheckWarnAtMs >= 0L &&
            nowMs - lastSelfCheckWarnAtMs < RULE_DIRECT_SILENCE_WARN_INTERVAL_MS
        ) {
            return null
        }
        lastSelfCheckWarnAtMs = nowMs
        val spanMs = if (selfCheckWindowStartMs >= 0L) {
            (nowMs - selfCheckWindowStartMs).coerceAtLeast(0L)
        } else {
            0L
        }
        return "traffic split degraded: rule mode direct outbound delta stayed 0 in " +
            "${spanMs / 1000}s sliding window (windowTotal=${selfCheckWindowTotalBytes}B, " +
            "directDelta=${selfCheckWindowDirectBytes}B, samples=$selfCheckWindowSamples, " +
            "windowStartMs=$selfCheckWindowStartMs, silenceSinceMs=$selfCheckSilenceSinceMs); " +
            "notification shows total speed only; node and traffic totals are unaffected"
    }

    /**
     * 诊断日志（限频）：给出当前滑动窗口的总增量 / direct 增量 / 采样数 / 窗口起点，
     * 便于真机核对自检为何降级或未降级。只有规则模式且已有窗口采样（或已降级）时输出。
     */
    private fun selfCheckDiagnostic(nowMs: Long): String? {
        if (selfCheckMode != RouteMode.RULE) return null
        if (selfCheckWindowSamples <= 0 && !directSilenceDegraded) return null
        if (lastSelfCheckDiagAtMs >= 0L &&
            nowMs - lastSelfCheckDiagAtMs < RULE_DIRECT_SILENCE_DIAG_INTERVAL_MS
        ) {
            return null
        }
        lastSelfCheckDiagAtMs = nowMs
        val spanMs = if (selfCheckWindowStartMs >= 0L) {
            (nowMs - selfCheckWindowStartMs).coerceAtLeast(0L)
        } else {
            0L
        }
        return "traffic split selfcheck: mode=rule windowStartMs=$selfCheckWindowStartMs " +
            "windowSpanMs=$spanMs windowTotal=${selfCheckWindowTotalBytes}B " +
            "windowDirect=${selfCheckWindowDirectBytes}B samples=$selfCheckWindowSamples " +
            "silenceSinceMs=$selfCheckSilenceSinceMs " +
            "degraded=$directSilenceDegraded"
    }

    private fun clearSelfCheckWindow() {
        selfCheckSamples.clear()
        selfCheckLastTotalUpload = null
        selfCheckLastTotalDownload = null
        selfCheckWindowStartMs = -1L
        selfCheckWindowTotalBytes = 0L
        selfCheckWindowDirectBytes = 0L
        selfCheckWindowSamples = 0
        selfCheckSilenceSinceMs = -1L
    }

    companion object {
        /**
         * 规则模式直连上报静默自检的滑动窗口时长，也是「direct 连续无增量」的静默时长要求
         * （按静默观察起点计时，不要求保留样本跨度达到该值）。
         */
        const val RULE_DIRECT_SILENCE_WINDOW_MS = 30_000L
        /** 窗口内至少需要的有效采样数，避免单次抖动误判。 */
        const val RULE_DIRECT_SILENCE_MIN_SAMPLES = 3
        /** 窗口内总流量增量必须超过 1 MiB，避免少量后台流量触发降级。 */
        const val RULE_DIRECT_SILENCE_MIN_TRAFFIC_BYTES = 1024L * 1024L
        /** 同一降级告警的最小日志间隔（限频，避免 1s 刷新刷屏）。 */
        const val RULE_DIRECT_SILENCE_WARN_INTERVAL_MS = 5 * 60_000L
        /** 自检诊断日志的最小输出间隔（限频）。 */
        const val RULE_DIRECT_SILENCE_DIAG_INTERVAL_MS = 60_000L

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
