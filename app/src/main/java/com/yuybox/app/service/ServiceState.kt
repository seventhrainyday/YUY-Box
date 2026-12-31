package com.yuybox.app.service

import com.yuybox.app.BuildConfig
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.system.GeoDataProxyRoute
import com.yuybox.app.system.GeoDataUpdatePolicy
import com.yuybox.core.model.AppSettings
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.LogLevel
import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.model.RouteMode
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
    val generation: Long = 0L,
)

data class OutboundTraffic(
    val outboundTag: String,
    val uplinkTotal: Long = 0L,
    val downlinkTotal: Long = 0L,
)

data class TrafficSplit(
    val available: Boolean = false,
    /** 本代引擎出现过 direct 出站数据，或按模式确认零值基线且通过直连上报自检（直连累计可信）。 */
    val directKnown: Boolean = false,
    /** 本代引擎出现过非 direct 出站数据（代理拆分可信）。 */
    val proxyKnown: Boolean = false,
    val proxyUpBps: Long = 0L,
    val proxyDownBps: Long = 0L,
    val directUpBps: Long = 0L,
    val directDownBps: Long = 0L,
    val proxyUploadTotal: Long = 0L,
    val proxyDownloadTotal: Long = 0L,
    val directUploadTotal: Long = 0L,
    val directDownloadTotal: Long = 0L,
    /**
     * 规则模式直连上报静默自检已降级：direct 长时间恒为 0 而总量持续增长，
     * 不再输出代理/直连拆分，通知只看总速度。只影响通知拆分显示，
     * 不影响 ServiceState.traffic 总量与节点累计统计。
     */
    val directSilenceDegraded: Boolean = false,
    /**
     * 本次采样需要写入 WARN 日志的自检告警（已按限频节流）；无告警为 null。
     * 仅用于服务日志，不参与通知布局。
     */
    val selfCheckWarning: String? = null,
    /** 规则模式自检滑动窗口的起点（采样时刻）；无窗口为 -1。诊断用。 */
    val selfCheckWindowStartMs: Long = -1L,
    /** 当前滑动窗口内累计的总流量增量（字节）。诊断用。 */
    val selfCheckWindowTotalBytes: Long = 0L,
    /** 当前滑动窗口内累计的 direct 流量增量（字节）。诊断用。 */
    val selfCheckWindowDirectBytes: Long = 0L,
    /** 当前滑动窗口内的采样数。诊断用。 */
    val selfCheckWindowSamples: Int = 0,
    /**
     * 本次采样需要写入诊断日志的自检窗口信息（已按限频节流）；无诊断为 null。
     * 仅用于服务日志，不参与通知布局。
     */
    val selfCheckDiagnostic: String? = null,
)

data class GroupView(
    val tag: String,
    val type: String,
    val selectedTag: String,
    val selectable: Boolean,
)

/**
 * 进程内共享的运行时状态。Activity 与前台服务同进程，UI 直接收集这些 StateFlow；
 * 进程被杀后由系统重建 UI，服务仍在时重新绑定即可（STATUS 为 STARTED）。
 */
object ServiceState {
    const val MAX_LOG_LINES = 2000
    const val MAX_PINNED_LINES = 200

    val status = MutableStateFlow(ConnectionStatus.STOPPED)
    val error = MutableStateFlow<String?>(null)
    val warnings = MutableStateFlow<List<String>>(emptyList())
    /**
     * 1.0.16 #34：通知权限关闭/通知渠道被禁用时，健康检查/自动故障转移告警的替代提示
     * （主页应用内横幅）。null=无；由 YuyVpnService 在通知未能送达时写入，用户可关闭。
     */
    val healthAlertBanner = MutableStateFlow<String?>(null)
    val subscriptionAlertBanners = MutableStateFlow<Map<String, String>>(emptyMap())
    /**
     * 1.0.16 第三轮：lanShare 开启但 /proc 不可读、只能回退 127.0.0.1 loopback connect 时，
     * 「通配监听未校验」不能只留在日志 WARN——主页应用内横幅必须明示。null=无提示。
     * 由服务依据引擎 [com.yuybox.app.engine.EngineEvent.Warning] 写入；重新校验通过或会话重置后清空。
     * 1.0.16 第四轮：只接受当前引擎实例的 Warning（见 LanShareBannerTracker），启动/重载成功后
     * 按当前引擎本次结果覆盖或清除，旧引擎遗留/在途事件不得设置新会话 banner。
     */
    val lanShareWildcardBanner = MutableStateFlow<String?>(null)
    val serviceMode = MutableStateFlow(ServiceMode.VPN)
    /** 当前生效的路由模式/绕过大陆（供通知栏展示；由服务在读取设置时同步）。 */
    val routeMode = MutableStateFlow(RouteMode.RULE)
    // Publish the resolver snapshot, listener and UID bindings as one unit. Disk may already
    // hold a pending reload and cannot establish which configuration the engine is running.
    internal class RoutingSession(settings: AppSettings, meta: ActiveMeta) {
        val engine = meta.engine
        val network = meta.network
        val appUids = meta.appRouteUids
        val finalTag = meta.finalTag
        // Downloads and manual URL tests use mixed. Diagnostics and Xray node health
        // have a private endpoint even in a VPN with no local proxy enabled.
        val proxy = GeoDataUpdatePolicy.proxy(settings)
        val routeProbe = meta.routeProbe?.takeIf {
            network != null && RouteProbeListener.needed(settings.routeMode, engine) && it.port != settings.localSocksPort
        }
    }
    @Volatile internal var committedRouting: RoutingSession? = null
    internal val urlSession = MutableStateFlow<UrlTestSession?>(null)

    internal fun activeUrlSession(): UrlTestSession? = urlSession.value?.takeIf {
        status.value == ConnectionStatus.STARTED && it.generation > 0L && it.generation == EngineCommands.engine?.generation
    }

    @Synchronized
    internal fun commitRouting(settings: AppSettings, meta: ActiveMeta) {
        val session = RoutingSession(settings, meta)
        committedRouting = session
        val next = EngineCommands.engine?.takeIf { it.id == meta.engine }?.let {
            UrlTestSession(meta.engine, it.generation, meta.profileTags,
                meta.finalTag.takeIf { session.proxy is GeoDataProxyRoute.Ready }, meta.network?.latencyTargets.orEmpty())
        }
        val previous = urlSession.value
        if (previous != null && previous == next?.copy(startedSeconds = previous.startedSeconds)) return
        outboundDelays.value = emptyMap()
        urlSession.value = next
    }

    @Synchronized
    internal fun publishDelays(samples: Map<String, DelayInfo>, generation: Long, history: Boolean) {
        val session = activeUrlSession()?.takeIf { it.generation == generation } ?: return
        outboundDelays.value = samples.filterValues { session.accepts(it, history) }
    }

    internal fun activeRouting(): RoutingSession? = if (status.value == ConnectionStatus.STARTED) committedRouting else null
    internal fun geoProxyRoute(): GeoDataProxyRoute = activeRouting()?.proxy ?: GeoDataProxyRoute.Disconnected

    val bypassCn = MutableStateFlow(false)
    /** 当前运行内核（默认 sing-box）；由引擎层在启动/切换内核时写入，UI 与日志只读。 */
    val engine = MutableStateFlow(KernelEngine.SING_BOX)
    /** 当前内核报告/写入的版本；为空时按 [engine] 回退到构建期固定版本。 */
    val engineVersion = MutableStateFlow("")
    val connectedProfileName = MutableStateFlow("")
    /** 当前连接的分组名（通知标题「[分组] 节点名」）；无分组或组名即节点名时为空。 */
    val connectedGroupName = MutableStateFlow("")
    val startedAt = MutableStateFlow(0L)
    val traffic = MutableStateFlow(TrafficStats())
    val logs = MutableStateFlow<List<LogLine>>(emptyList())
    val connections = MutableStateFlow<Map<String, ConnectionView>>(emptyMap())
    val outboundDelays = MutableStateFlow<Map<String, DelayInfo>>(emptyMap())
    val groups = MutableStateFlow<Map<String, GroupView>>(emptyMap())
    val outboundTraffic = MutableStateFlow<Map<String, OutboundTraffic>>(emptyMap())
    /**
     * 23：服务确认「已生效」的配置 hash 与会话代次（仅引擎启动/重载成功提交后写入）。
     * ViewModel 只把这里回写的 hash 记为 applied，发送失败/超时不得自行记 applied。
     */
    val appliedConfigHash = MutableStateFlow("")
    val appliedGeneration = MutableStateFlow(0L)
    /**
     * 1.0.16 第四轮追加审计：是否已确认没有任何运行中的引擎（真实 stop 成功，而不是只把 UI 写成 STOPPED）。
     * 初始 true（无引擎）；startEngine 创建引擎时置 false；stopEngineInternal/onDestroy 真正停止后写回结果。
     * ConnectionManager.stopService 据此判断「状态已 STOPPED 但无法确认引擎已停时仍要派发 ACTION_STOP 收尾」。
     */
    val engineStopConfirmed = MutableStateFlow(true)
    val trafficSplit = MutableStateFlow(TrafficSplit())
    internal val exitIpChecks = ExitIpChecks()
    /** profileId -> tag（由生成配置时记录，用于把内核 tag 映射回节点）。 */
    val profileTags = MutableStateFlow<Map<String, String>>(emptyMap())
    val tagProfiles = MutableStateFlow<Map<String, String>>(emptyMap())
    /** groupId -> group tag（生成器输出；选节点走 selectOutbound 时不再手拼 g_ 前缀）。 */
    val groupTags = MutableStateFlow<Map<String, String>>(emptyMap())
    /** CHAIN 组 id -> 各跳出站 tag（首跳…末跳），用于逐跳测速与连接详情。 */
    val chainHopTags = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    private val logLock = Any()
    private val logBuffer = ArrayDeque<LogLine>()
    /** 最近一条已追加日志的时间戳，保证批内/跨批时间戳严格递增、顺序稳定。 */
    private var lastLogTime: Long = 0L
    @Volatile
    private var maxLogLines: Int = MAX_LOG_LINES
    @Volatile
    private var logLevelThreshold: Int = LEVEL_INFO
    /** 生命周期日志（pinned）数量上限，防止长期运行时只增不减。 */
    private val maxPinnedLines: Int = MAX_PINNED_LINES

    fun configureLogs(maxLines: Int, level: Int) {
        synchronized(logLock) {
            maxLogLines = maxLines.coerceIn(100, 10_000)
            logLevelThreshold = level
            enforceBoundsLocked()
            logs.value = logBuffer.toList()
        }
    }

    /** 日志级别配置到显示阈值的映射（服务与运行中设置变更共用）。 */
    fun thresholdFor(level: LogLevel): Int = when (level.wire) {
        "error" -> LEVEL_ERROR
        "warn" -> LEVEL_WARN
        "info" -> LEVEL_INFO
        "debug" -> LEVEL_DEBUG
        else -> LEVEL_INFO
    }

    /** 运行中修改日志级别时立即生效，无需 reload。 */
    fun applyLogLevel(level: LogLevel, maxLines: Int) {
        configureLogs(maxLines, thresholdFor(level))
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
                    // 批内/跨批时间戳严格递增：同一毫秒的多条日志按顺序 +1ms，保证排序稳定。
                    val monotonicTime = if (entry.time <= lastLogTime) lastLogTime + 1 else entry.time
                    lastLogTime = monotonicTime
                    val line = (if (entry.id == 0L) entry.copy(id = logSequence.incrementAndGet()) else entry)
                        .copy(
                            time = monotonicTime,
                            // 1.0.16 第三轮：内存日志（界面显示）与导出共用同一份脱敏文本（同时剥离 ANSI）；
                            // 内核/引擎错误原文中的凭据、链接、UUID 不得原样出现在日志页。
                            message = LogRedactor.redact(entry.message),
                        )
                        .let { if (force) it.copy(pinned = true) else it }
                    logBuffer.addLast(line)
                    enforceBoundsLocked()
                    // 实时落盘（每条 flush）；导出时可包含上一进程日志与进程边界。
                    PersistentLog.append(line.levelName, line.message, line.time)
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
                lastLogTime = 0L
            }
            enforceBoundsLocked()
            logs.value = logBuffer.toList()
        }
    }

    /** 淘汰策略：总行数上限 + pinned 上限；优先淘汰最旧非 pinned 行。 */
    private fun enforceBoundsLocked() {
        while (logBuffer.size > maxLogLines) {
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
        var pinnedCount = logBuffer.count { it.pinned }
        while (pinnedCount > maxPinnedLines) {
            var removed = false
            val iterator = logBuffer.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().pinned) {
                    iterator.remove()
                    removed = true
                    pinnedCount -= 1
                    break
                }
            }
            if (!removed) break
        }
    }

    fun resetSession() {
        trafficSplit.value = TrafficSplit()
        resetEngineSession()
        traffic.value = TrafficStats()
        startedAt.value = 0L
        lanShareWildcardBanner.value = null
    }

    /** 清空会话元数据（连接失败/停止后不留半状态；下一次成功启动再提交）。 */
    fun resetSessionMetadata() {
        committedRouting = null
        urlSession.value = null
        profileTags.value = emptyMap()
        tagProfiles.value = emptyMap()
        groupTags.value = emptyMap()
        chainHopTags.value = emptyMap()
        connectedProfileName.value = ""
        connectedGroupName.value = ""
        engine.value = KernelEngine.SING_BOX
        engineVersion.value = ""
        appliedConfigHash.value = ""
        appliedGeneration.value = 0L
    }

    /** 切换内核/重载时重置内核级状态（连接/延迟/分组/出站流量），保留会话总流量与计时。 */
    fun resetEngineSession() {
        connections.value = emptyMap()
        outboundDelays.value = emptyMap()
        chainHopTags.value = emptyMap()
        groups.value = emptyMap()
        outboundTraffic.value = emptyMap()
        exitIpChecks.clear()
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

    /** 构建期固定的内核版本（BuildConfig 与 core-model 版本常量由 CI 断言一致）。 */
    fun pinnedVersion(engine: KernelEngine): String = when (engine) {
        KernelEngine.SING_BOX -> BuildConfig.LIBBOX_VERSION
        KernelEngine.MIHOMO -> BuildConfig.MIHOMO_VERSION
        KernelEngine.XRAY -> BuildConfig.XRAY_VERSION
    }

    /** 实际版本：优先引擎层写入的报告值，为空时回退到构建期固定版本。 */
    fun versionFor(engine: KernelEngine, reported: String): String =
        reported.ifBlank { pinnedVersion(engine) }

    /** 日志导出头与服务启动行统一的引擎标识：`engine=<wire> version=<version>`。 */
    fun engineTag(
        engine: KernelEngine = ServiceState.engine.value,
        reported: String = ServiceState.engineVersion.value,
    ): String = "engine=${engine.wire} version=${versionFor(engine, reported)}"
}

private inline fun <T> MutableStateFlow<T>.update(transform: (T) -> T) {
    value = transform(value)
}
