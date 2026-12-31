package com.yuybox.app.engine

import com.yuybox.app.logging.LogReplayDeduplicator
import com.yuybox.app.logging.KernelLogSampler

/**
 * 统一日志级别。ordinal 与 ServiceState 的 LEVEL_* 常量一致（0 panic .. 6 trace）。
 */
enum class EngineLogLevel(val wire: String) {
    PANIC("panic"),
    FATAL("fatal"),
    ERROR("error"),
    WARN("warn"),
    INFO("info"),
    DEBUG("debug"),
    TRACE("trace"),
    ;

    companion object {
        fun fromWire(raw: String?): EngineLogLevel {
            val value = raw?.trim()?.lowercase() ?: return INFO
            return entries.firstOrNull { it.wire == value } ?: INFO
        }

        fun fromOrdinal(value: Int): EngineLogLevel = entries.getOrElse(value) { INFO }
    }
}

/**
 * 一条内核日志。[seq] 由引擎在每次 emit 时单调递增赋值；服务端用它做高水位去重
 * （重连重放 / 重复投递不会产生重复行）。0 表示未编号，服务端直接接受。
 */
data class EngineLog(
    val level: EngineLogLevel,
    val message: String,
    val seq: Long = 0L,
    val time: Long = 0L,
    /** 服务生命周期日志（start/reload/tun/重连）：不受日志级别阈值过滤，内核 clearLogs 不清理。 */
    val pinned: Boolean = false,
)

/** 内核上报的流量/连接计数（自本次内核进程启动以来累计）。 */
data class EngineTraffic(
    val uplinkBps: Long = 0L,
    val downlinkBps: Long = 0L,
    val uploadTotal: Long = 0L,
    val downloadTotal: Long = 0L,
    val connectionsIn: Int = 0,
    val connectionsOut: Int = 0,
    val memory: Long = 0L,
    val goroutines: Int = 0,
    val available: Boolean = false,
)

data class EngineGroup(
    val tag: String,
    val type: String = "",
    val selectedTag: String = "",
    val selectable: Boolean = false,
)

data class EngineDelay(
    val tag: String,
    val type: String = "",
    val delayMs: Int = 0,
    val timeSeconds: Long = 0L,
)

data class EngineConnection(
    val id: String,
    val network: String = "",
    val source: String = "",
    val destination: String = "",
    val displayDestination: String = "",
    val domain: String = "",
    val protocol: String = "",
    val inbound: String = "",
    val outbound: String = "",
    val outboundType: String = "",
    val rule: String = "",
    val chain: List<String> = emptyList(),
    val userId: Int = -1,
    val packageName: String = "",
    val uplink: Long = 0L,
    val downlink: Long = 0L,
    val uploadTotal: Long = 0L,
    val downloadTotal: Long = 0L,
    val createdAt: Long = 0L,
    val closedAt: Long = 0L,
)

/**
 * 统一事件流：内核 → 服务。服务把事件映射进 ServiceState，UI 不感知具体内核。
 * 各引擎实例发出的事件只属于该实例（切换内核时服务会停旧引擎、清旧日志、重置高水位）。
 */
sealed interface EngineEvent {
    /** 一批日志（[EngineLog.seq] 单调递增）。 */
    data class Logs(val entries: List<EngineLog>) : EngineEvent

    /** 清空旧日志（内核启动/reload/重连会重放自己的缓冲）；服务保留 pinned 生命周期日志。 */
    data object LogsCleared : EngineEvent

    data class Traffic(val traffic: EngineTraffic) : EngineEvent

    data class Groups(val groups: Map<String, EngineGroup>) : EngineEvent

    /** Capture before requesting data. Buffered responses must not adopt a later generation. */
    data class Delays(
        val delays: Map<String, EngineDelay>,
        val generation: Long = 0L,
        /** Native history can outlive a reload even when the poll itself is current. */
        val history: Boolean = false,
    ) : EngineEvent

    /** [reset] 先清空连接表；[upsert] 新增/更新；[closedIds] 关闭。 */
    data class Connections(
        val reset: Boolean = false,
        val upsert: List<EngineConnection> = emptyList(),
        val closedIds: List<String> = emptyList(),
    ) : EngineEvent

    data class OutboundTraffic(
        val tag: String,
        val uplinkTotal: Long,
        val downloadTotal: Long,
        /**
         * 引擎代次 token。stop/start/reload 后旧代次累计值必须被服务与累计器丢弃，
         * 不能串入新会话。默认 0 兼容未带 token 的旧测试/旧构造方。
         * 引擎侧必须在「取数前」捕获代次快照并在「emit 前」复检同代：不一致（取数期间
         * 代次被推进）就整批丢弃，绝不在这里现读 generation 给旧代次累计盖新戳（1.0.15 #1-B）。
         */
        val generation: Long = 0L,
    ) : EngineEvent

    data class TunRegistered(val name: String) : EngineEvent

    /** 引擎失败（启动失败/无法恢复）；[fatal] 表示会话应终止。 */
    data class Failed(val message: String, val fatal: Boolean = true) : EngineEvent

    /**
     * 1.0.16 第三轮：引擎上报的应用内提示（非致命，但 UI 必须可见，不能只写日志 WARN）。
     * 目前用于 lanShare 通配监听未校验：null 表示清除上一条提示（重新校验通过/关闭 lanShare）。
     */
    data class Warning(val message: String? = null) : EngineEvent

    /**
     * 内核请求停止服务。
     * 1.0.16 第六轮：事件携带引擎在 emit 时捕获的代次（[generation]），服务端用它校验
     * 「同引擎跨 reload 的迟到事件」，不得在服务接收事件时现读引擎当前代次。
     * 默认 0 兼容未盖戳的旧构造方/测试。
     */
    data class StopRequested(val generation: Long = 0L) : EngineEvent

    /** 内核请求（重新）加载当前配置。 */
    data object ReloadRequested : EngineEvent
}

/**
 * 把各引擎上报的「本次内核进程累计流量」换算为跨 reload / 跨内核切换连续的会话总流量。
 * 内核累计值回退（reload 重置或切到新引擎）时，把切换前的累计值计入基线。
 */
class EngineTrafficTracker {
    private var baseUpload = 0L
    private var baseDownload = 0L
    private var lastUpload = 0L
    private var lastDownload = 0L

    @Synchronized
    fun onTraffic(uploadTotal: Long, downloadTotal: Long): TrafficTotals {
        val upload = uploadTotal.coerceAtLeast(0L)
        val download = downloadTotal.coerceAtLeast(0L)
        if (upload < lastUpload) baseUpload += lastUpload
        if (download < lastDownload) baseDownload += lastDownload
        lastUpload = upload
        lastDownload = download
        return TrafficTotals(baseUpload + upload, baseDownload + download)
    }

    @Synchronized
    fun reset() {
        baseUpload = 0L
        baseDownload = 0L
        lastUpload = 0L
        lastDownload = 0L
    }

    data class TrafficTotals(val uploadTotal: Long, val downloadTotal: Long)
}

/**
 * 日志去重：
 * - seq > 0 的条目只有大于当前高水位才放行；seq == 0 直接放行；
 * - 重连重放时即使 seq 被引擎重新编号，只要连接 ID 与正文相同也只放行一次
 *   （见 [LogReplayDeduplicator]；无连接 ID 的日志不受影响）。
 * 收到 LogsCleared 或切换引擎时调用 [reset]。
 */
class EngineLogSeqGate(
    replayDedupMaxEntries: Int = LogReplayDeduplicator.DEFAULT_MAX_ENTRIES,
) {
    private var highWater = 0L
    private val replayDedup = LogReplayDeduplicator(replayDedupMaxEntries)
    private val sampler = KernelLogSampler()

    @Synchronized
    fun filter(
        entries: List<EngineLog>,
        threshold: Int = EngineLogLevel.TRACE.ordinal,
        engine: String = "kernel",
        now: Long = System.currentTimeMillis(),
    ): List<EngineLog> {
        val out = ArrayList<EngineLog>(entries.size)
        out += sampler.drain(now).filter { it.level.ordinal <= threshold }
        for (entry in entries) {
            if (entry.seq > 0L) {
                if (entry.seq <= highWater) continue
                highWater = entry.seq
            }
            // Advance the sequence even for suppressed events, but skip replay parsing
            // and avoid evicting visible lines from the deduplication cache.
            if (!entry.pinned && entry.level.ordinal > threshold) continue
            if (!replayDedup.accept(entry.message)) continue
            out += sampler.sample(entry, engine, now)
        }
        return out
    }

    @Synchronized
    fun flushSamples(
        threshold: Int = EngineLogLevel.TRACE.ordinal,
        now: Long = System.currentTimeMillis(),
    ): List<EngineLog> = sampler.drain(now, force = true).filter { it.level.ordinal <= threshold }

    @Synchronized
    fun reset() {
        highWater = 0L
        replayDedup.reset()
        sampler.reset()
    }
}
