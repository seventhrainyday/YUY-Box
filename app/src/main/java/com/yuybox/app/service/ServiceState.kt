package com.yuybox.app.service

import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.ArrayDeque

enum class ConnectionStatus { STOPPED, STARTING, STARTED, STOPPING, FAILED }

data class TrafficStats(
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

data class LogLine(
    val time: Long,
    val level: Int,
    val levelName: String,
    val message: String,
    /** 自增 id：用于 LazyColumn 稳定 key，不再用 time/index 拼接（同毫秒多行不会冲突）。 */
    val id: Long = 0L,
    /** 服务生命周期日志（start/reload/tun/重连）：行数淘汰时优先保留，不会被内核日志挤出。 */
    val pinned: Boolean = false,
)

data class ConnectionView(
    val id: String,
    val network: String,
    val source: String,
    val destination: String,
    val displayDestination: String,
    val domain: String,
    val protocol: String,
    val inbound: String,
    val outbound: String,
    val outboundType: String,
    val rule: String,
    val chain: List<String>,
    val userId: Int,
    val packageName: String,
    val uplink: Long,
    val downlink: Long,
    val uploadTotal: Long,
    val downloadTotal: Long,
    val createdAt: Long,
    val closedAt: Long,
)

data class DelayInfo(
    val tag: String,
    val type: String,
    val delayMs: Int,
    val timeSeconds: Long,
)

data class OutboundTraffic(
    val outboundTag: String,
    val uplinkTotal: Long = 0L,
    val downlinkTotal: Long = 0L,
)

data class GroupView(
    val tag: String,
    val type: String,
    val selectedTag: String,
    val selectable: Boolean,
)

data class ExitIpInfo(
    val ip: String,
    val country: String = "",
    val region: String = "",
    val city: String = "",
    val isp: String = "",
    val checkedAt: Long = 0L,
)

/**
 * 进程内共享的运行时状态。Activity 与前台服务同进程，UI 直接收集这些 StateFlow；
 * 进程被杀后由系统重建 UI，服务仍在时重新绑定即可（STATUS 为 STARTED）。
 */
object ServiceState {
    const val MAX_LOG_LINES = 2000

    val status = MutableStateFlow(ConnectionStatus.STOPPED)
    val error = MutableStateFlow<String?>(null)
    val warnings = MutableStateFlow<List<String>>(emptyList())
    val serviceMode = MutableStateFlow(ServiceMode.VPN)
    val connectedProfileName = MutableStateFlow("")
    val startedAt = MutableStateFlow(0L)
    val traffic = MutableStateFlow(TrafficStats())
    val logs = MutableStateFlow<List<LogLine>>(emptyList())
    val connections = MutableStateFlow<Map<String, ConnectionView>>(emptyMap())
    val outboundDelays = MutableStateFlow<Map<String, DelayInfo>>(emptyMap())
    val groups = MutableStateFlow<Map<String, GroupView>>(emptyMap())
    val outboundTraffic = MutableStateFlow<Map<String, OutboundTraffic>>(emptyMap())
    val exitIp = MutableStateFlow<ExitIpInfo?>(null)
    /** profileId -> tag（由生成配置时记录，用于把内核 tag 映射回节点）。 */
    val profileTags = MutableStateFlow<Map<String, String>>(emptyMap())
    val tagProfiles = MutableStateFlow<Map<String, String>>(emptyMap())

    private val logLock = Any()
    private val logBuffer = ArrayDeque<LogLine>()
    @Volatile
    private var maxLogLines: Int = MAX_LOG_LINES
    @Volatile
    private var logLevelThreshold: Int = LEVEL_INFO

    fun configureLogs(maxLines: Int, level: Int) {
        synchronized(logLock) {
            maxLogLines = maxLines.coerceIn(100, 10_000)
            logLevelThreshold = level
            while (logBuffer.size > maxLogLines) logBuffer.removeFirst()
            logs.value = logBuffer.toList()
        }
    }

    private val logSequence = java.util.concurrent.atomic.AtomicLong(0L)

    fun appendLogs(entries: List<LogLine>, force: Boolean = false) {
        if (entries.isEmpty()) return
        synchronized(logLock) {
            for (entry in entries) {
                // sing-box 级别：0 panic .. 6 trace；阈值越小越严格。
                // force=true 用于服务生命周期日志（start/reload/tun/重连）：不受内核日志级别过滤，
                // 并且淘汰时优先保留，避免被大量内核日志挤出 2000 行缓冲（否则导出日志无法核对
                // “started 只出现一次 / tun 名不变 / reload 次数”）。
                if (force || entry.level <= logLevelThreshold) {
                    val line = (if (entry.id == 0L) entry.copy(id = logSequence.incrementAndGet()) else entry)
                        .let { if (force) it.copy(pinned = true) else it }
                    logBuffer.addLast(line)
                    while (logBuffer.size > maxLogLines) {
                        // 优先淘汰最早的非 pinned 行（java.util.ArrayDeque 没有 removeAt，用迭代器）。
                        var removed = false
                        val iterator = logBuffer.iterator()
                        while (iterator.hasNext()) {
                            if (!iterator.next().pinned) {
                                iterator.remove()
                                removed = true
                                break
                            }
                        }
                        if (!removed) logBuffer.removeFirst()
                    }
                }
            }
            logs.value = logBuffer.toList()
        }
    }

    /**
     * 清空日志。默认清空全部（用户在日志页手动点「清空」）。
     * [keepPinned] = true 用于内核启动/reload 时内核发来的 clearLogs 回调：
     * 只清内核日志，保留服务生命周期行（started/reload 来源/tun/重连），否则导出日志无法核对。
     */
    fun clearLogs(keepPinned: Boolean = false) {
        synchronized(logLock) {
            if (keepPinned) {
                val kept = ArrayList<LogLine>()
                for (line in logBuffer) if (line.pinned) kept += line
                logBuffer.clear()
                logBuffer.addAll(kept)
            } else {
                logBuffer.clear()
            }
            logs.value = logBuffer.toList()
        }
    }

    fun resetSession() {
        connections.value = emptyMap()
        outboundDelays.value = emptyMap()
        groups.value = emptyMap()
        outboundTraffic.value = emptyMap()
        traffic.value = TrafficStats()
        startedAt.value = 0L
        exitIp.value = null
    }

    fun onStatusMessage(
        uplink: Long,
        downlink: Long,
        uploadTotal: Long,
        downloadTotal: Long,
        connectionsIn: Int,
        connectionsOut: Int,
        memory: Long,
        goroutines: Int,
        trafficAvailable: Boolean,
    ) {
        traffic.value = TrafficStats(
            uplinkBps = uplink,
            downlinkBps = downlink,
            uploadTotal = uploadTotal,
            downloadTotal = downloadTotal,
            connectionsIn = connectionsIn,
            connectionsOut = connectionsOut,
            memory = memory,
            goroutines = goroutines,
            available = trafficAvailable,
        )
    }

    fun onOutboundTraffic(tag: String, uplinkTotal: Long, downlinkTotal: Long) {
        if (tag.isEmpty()) return
        outboundTraffic.update { current ->
            val old = current[tag] ?: OutboundTraffic(tag)
            current + (tag to old.copy(
                uplinkTotal = maxOf(old.uplinkTotal, uplinkTotal),
                downlinkTotal = maxOf(old.downlinkTotal, downlinkTotal),
            ))
        }
    }

    const val LEVEL_PANIC = 0
    const val LEVEL_FATAL = 1
    const val LEVEL_ERROR = 2
    const val LEVEL_WARN = 3
    const val LEVEL_INFO = 4
    const val LEVEL_DEBUG = 5
    const val LEVEL_TRACE = 6

    fun levelName(level: Int): String = when (level) {
        0 -> "panic"
        1 -> "fatal"
        2 -> "error"
        3 -> "warn"
        4 -> "info"
        5 -> "debug"
        6 -> "trace"
        else -> "unknown"
    }
}

private inline fun <T> MutableStateFlow<T>.update(transform: (T) -> T) {
    value = transform(value)
}
