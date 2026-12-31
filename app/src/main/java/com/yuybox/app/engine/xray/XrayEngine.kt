package com.yuybox.app.engine.xray

import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.Engine
import com.yuybox.app.engine.EngineGenerationSource
import com.yuybox.app.engine.AdaptivePollPolicy
import com.yuybox.app.logging.EngineTrace
import com.yuybox.app.logging.LogReplayDeduplicator
import com.yuybox.app.logging.NetworkLogClassifier
import com.yuybox.app.engine.EngineException
import com.yuybox.app.engine.EngineDelay
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLog
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.tunFingerprint
import com.yuybox.app.engine.EngineTraffic
import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.TunRequest
import com.yuybox.app.engine.withIpv6Capture
import com.yuybox.app.engine.localIpv6ExclusionsWithoutFakeIp
import com.yuybox.app.service.HealthProbeErrorCode
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.ServiceMode
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * JNI 调用的可替换 seam：生产用 [JniXrayBridge]（libxray），JVM 单测用 fake。
 * 方法语义与 [XrayNative] 完全一致。
 */
interface XrayBridge {
    fun start(configJson: String, tunFd: Int, homeDir: String, owner: XrayOwnerCallback): String?
    fun stop(): String?
    fun version(): String
    fun queryStats(): String
}

private object JniXrayBridge : XrayBridge {
    override fun start(configJson: String, tunFd: Int, homeDir: String, owner: XrayOwnerCallback): String? =
        XrayNative.start(configJson, tunFd, homeDir, owner)

    override fun stop(): String? = XrayNative.stop()

    override fun version(): String = XrayNative.version()

    override fun queryStats(): String = XrayNative.queryStats()
}

/**
 * Xray 引擎（Xray-core v26.12.22）。
 *
 * 与 sing-box 的差异：
 * - Xray 无 CommandServer/CommandClient，没有分组选择、连接列表、内核 URL 测速；
 *   出站切换/连接列表明确抛 [EngineException]；URL 测速走应用层 HEAD（经本地 mixed 入口），
 *   未连接或非当前链路明确失败，绝不伪造成功或假数据；
 * - 应用路由决策由 JNI 回传。access/error 日志由 Xray 写入配置指定的文件，本引擎除少量生命周期日志外，
 *   还 tail 这两个源文件（不含 DNS 查询明细，Xray access/error 不记录每次 DNS 解析）；
 * - 流量统计靠周期 [XrayBridge.queryStats]（依赖配置里的 stats/policy），
 *   轮询失败只降级遥测，不停止/重启内核，也不发 [EngineEvent.Failed]；
 * - 同引擎 reload 采用 JNI stop + start：保留 host 与已有 TUN fd（仅在需要在无 TUN 与
 *   VPN 模式之间切换时才 openTun/closeTun），失败抛错由服务层 reload(旧配置) 恢复。
 */
class XrayEngine internal constructor(
    private val bridge: XrayBridge = JniXrayBridge,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val appUrlTester: XrayAppUrlTester = HttpHeadLatencyTester,
    private val verifyProbePeer: (java.net.Socket) -> Boolean = com.yuybox.app.test.ProbePeer::acceptedHere,
    /** 本地 mixed 入站监听后验探测（JVM 单测注入，默认走真实 /proc + loopback connect）。 */
    private val localMixedProbe: (
        port: Int,
        requireWildcard: Boolean,
        timeoutMs: Long,
    ) -> com.yuybox.app.engine.mihomo.ListenVerifyResult = { p, w, t ->
        com.yuybox.app.engine.mihomo.LocalListenVerifier().verify(p, w, t)
    },
) : Engine {
    override val id: KernelEngine = KernelEngine.XRAY
    override val format: ConfigFormat = ConfigFormat.XRAY_JSON

    override val version: String by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        runCatching { bridge.version() }.getOrNull()
            ?.let { normalizeXrayVersion(it) }
            ?.takeIf { it.isNotEmpty() }
            ?: XRAY_DEFAULT_VERSION
    }

    private val eventChannel = Channel<EngineEvent>(Channel.UNLIMITED)
    override val events: Flow<EngineEvent> = eventChannel.receiveAsFlow()

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val logSeq = AtomicLong(0L)
    /** Xray 源日志行重放去重：相同连接 ID + 相同正文只记一次，容量有上限。 */
    private val logReplayDedup = LogReplayDeduplicator()
    private val pollMutex = Mutex()
    private val statsAccumulator = XrayStatsAccumulator()
    /** 省电：无流量增量时 stats 轮询逐次退避到 10s，有流量/失败立即回 1s（基础间隔）。 */
    private val pollPolicy = AdaptivePollPolicy(baseIntervalMs = pollIntervalMs)
    @Volatile
    private var pollBackoffLoggedMax: Boolean = false
    @Volatile
    private var engineGeneration: Long = 0L

    override val generation: Long get() = engineGeneration

    override fun advanceGeneration(): Long {
        engineGeneration = EngineGenerationSource.next()
        return engineGeneration
    }

    @Volatile
    private var host: EngineHost? = null

    @Volatile
    private var session: EngineSession? = null

    @Volatile
    private var tunFd: Int = NO_TUN_FD

    @Volatile
    private var running = false

    @Volatile
    private var stopping = false

    @Volatile
    private var nativeRunning = false

    @Volatile
    private var statsConfigured = false

    @Volatile
    private var statsWarned = false

    @Volatile
    private var lastTotals = XrayStatsTotals()

    @Volatile
    private var pollJob: Job? = null

    @Volatile
    private var logTailJob: Job? = null

    @Volatile
    private var logTailDir: String? = null

    /** The source file reader keeps its own context until that kernel has stopped and drained. */
    private var logTailRouteMode: RouteMode? = null

    /** 最近一次挂过 tail 的日志目录：停止后 session 已清空，清空日志仍可截断遗留源文件。 */
    @Volatile
    private var lastLogDir: String? = null

    /** tail 代次：清空/停止/失败启动/切换目录后递增，使旧循环在下一轮直接退出。 */
    @Volatile
    private var logTailGeneration: Long = 0L

    @Volatile
    private var accessOffset: Long = 0L

    @Volatile
    private var errorOffset: Long = 0L

    /** 源日志保护：access/error 每个文件上限 1 MiB，tail 在完整消费后原地截断（Xray 以 O_APPEND 写文件）。 */
    private val logFileLock = Any()

    private fun emit(event: EngineEvent) {
        eventChannel.trySend(event)
    }

    private fun ownerCallback(host: EngineHost) = XrayOwnerCallback(host, ::emitLog)

    private fun emitLog(level: EngineLogLevel, message: String) {
        val log = EngineLog(level, LogRedactor.redact(message), logSeq.incrementAndGet(), clock())
        emit(EngineEvent.Logs(listOf(log)))
    }

    private fun emitPinnedLog(level: EngineLogLevel, message: String) {
        emit(
            EngineEvent.Logs(
                listOf(
                    EngineLog(
                        level = level,
                        message = LogRedactor.redact(message),
                        seq = logSeq.incrementAndGet(),
                        time = System.currentTimeMillis(),
                        pinned = true,
                    ),
                ),
            ),
        )
    }

    // ===================== Engine =====================

    override suspend fun start(session: EngineSession, host: EngineHost) {
        if (this.host != null || running || nativeRunning) {
            throw EngineException("Xray 内核已在运行，不能重复 start")
        }
        stopping = false
        var fd = NO_TUN_FD
        var opened = false
        // 1.0.16 #4：原生 Xray 是否已成功 start。后验/后续步骤失败时必须 bridge.stop() 关内核，
        // 绝不能「UI 已标失败/未连接而 Xray 内核仍在跑」（假状态 + 本地端口继续被占）。
        var nativeStarted = false
        EngineTrace.step("xray", "start begin", "mode=${session.settings.serviceMode}")
        try {
            withContext(ioDispatcher) {
                if (session.settings.serviceMode == ServiceMode.VPN) {
                    fd = host.openTun(buildXrayTunRequest(session.settings))
                    opened = true
                }
                EngineTrace.step("xray", "openTun done", "fd=$fd opened=$opened")
                emitPinnedLog(
                    EngineLogLevel.INFO,
                    "Xray 内核启动中（${if (opened) "TUN fd=$fd" else "无 TUN，仅本地代理"}，home=${session.workingDir}）",
                )
                // 启动前先清空源日志并从 offset=0 挂 tail，避免 Xray 启动最初几行在 tail 建立前写入而丢失。
                prepareFreshLogTail(session)
                EngineTrace.step("xray", "native start before", "fd=$fd home=${session.workingDir}")
                val error = bridge.start(session.config, fd, session.workingDir, ownerCallback(host))
                EngineTrace.step("xray", "native start after", "error=${error ?: "null"}")
                if (error != null) throw EngineException(classifyStartError(error))
                nativeStarted = true
                // 27：统一本地 mixed 入站监听后验；失败抛错由 catch 清理并上报，不报已连接。
                // 1.0.16 #7：lanShare + /proc 不可读回退 loopback connect 时写 trace + WARN「通配监听未校验」。
                verifyLocalMixed(session.settings, session.config)
                this@XrayEngine.host = host
                this@XrayEngine.session = session
                tunFd = fd
                nativeRunning = true
                running = true
                statsConfigured = StatsParser.hasStatsConfiguration(session.config)
                statsAccumulator.reset()
                lastTotals = XrayStatsTotals()
                statsWarned = false
                if (!statsConfigured) {
                    emitPinnedLog(
                        EngineLogLevel.WARN,
                        "Xray 配置缺少 stats/policy.system.statsOutboundUplink+statsOutboundDownlink，流量遥测不可用",
                    )
                }
                emitPinnedLog(
                    EngineLogLevel.INFO,
                    "Xray $version 内核已启动（${if (opened) "TUN fd=$fd" else "未启用 TUN"}；" +
                        "不支持出站切换/连接列表；URL 测速走应用层 HEAD 经当前链路端到端）",
                )
                // 立即采样一次基线，随后按 pollIntervalMs 周期查询。
                pollStatsOnce()
                startPollLoop()
                startLogTail(session)
            }
        } catch (t: Throwable) {
            EngineTrace.error("xray", "start failed", "reason=${t.message ?: t.javaClass.name}")
            // 1.0.16 #4：本地 mixed 后验（或后续步骤）失败但原生内核已起来 → 先关内核再清状态。
            if (nativeStarted) stopNativeAfterPostcheckFailure("start")
            // 启动失败必须撤掉本次启动前挂好的 tail job 并复位 offset/代次，
            // 否则遗留 job 会在同一 engine 重试 start 后继续读旧目录/旧 offset。
            stopLogTail()
            if (opened) runCatching { host.closeTun() }
            this.host = null
            this.session = null
            tunFd = NO_TUN_FD
            running = false
            nativeRunning = false
            statsConfigured = false
            statsAccumulator.reset()
            lastTotals = XrayStatsTotals()
            emitPinnedLog(EngineLogLevel.ERROR, startFailureMessage(t))
            throw t
        }
    }

    override suspend fun reload(session: EngineSession) {
        val attachedHost = host ?: throw IllegalStateException("Xray 内核尚未启动")
        if (stopping) throw IllegalStateException("Xray 内核正在停止，无法重载")
        val oldSettings = this.session?.settings
        if (oldSettings != null) {
            val oldTun = buildXrayTunRequest(oldSettings)
            val newTun = buildXrayTunRequest(session.settings)
            if (oldSettings.serviceMode == ServiceMode.VPN && session.settings.serviceMode == ServiceMode.VPN &&
                oldTun.tunFingerprint() != newTun.tunFingerprint()
            ) {
                val msg = "TUN 参数已变化（MTU/IPv6/分应用/DNS/路由等），保留旧 TUN 无法生效；本次 reload 已拒绝，旧配置继续运行。请断开后重新连接以重建 TUN"
                emitPinnedLog(EngineLogLevel.ERROR, msg)
                throw com.yuybox.app.engine.EngineReloadException(msg, oldConfigRestored = true)
            }
        }
        pollJob?.cancelAndJoin()
        pollJob = null
        withContext(ioDispatcher) {
            if (nativeRunning) {
                val stopError = runCatching { bridge.stop() }.getOrNull()
                nativeRunning = false
                if (stopError != null) {
                    emitPinnedLog(EngineLogLevel.WARN, "Xray 旧内核停止返回错误（继续加载新配置）：$stopError")
                }
            }
            running = false
            pauseLogTailForReload()
            var fd = tunFd
            // 1.0.16 #4：新内核是否已 start；后验失败必须 bridge.stop() 关掉它再抛错，
            // 否则旧会话恢复时会出现「两个 Xray 内核同时在跑」/ 失败内核继续占端口。
            var nativeStarted = false
            try {
                if (session.settings.serviceMode == ServiceMode.VPN) {
                    if (fd < 0) {
                        fd = attachedHost.openTun(buildXrayTunRequest(session.settings))
                        tunFd = fd
                    }
                } else if (fd >= 0) {
                    runCatching { attachedHost.closeTun() }
                    fd = NO_TUN_FD
                    tunFd = NO_TUN_FD
                }
                emitPinnedLog(
                    EngineLogLevel.INFO,
                    "Xray 配置重新加载中（${if (fd >= 0) "复用 TUN fd=$fd" else "无 TUN"}，home=${session.workingDir}）",
                )
                // 新内核实例的连接 ID 可能从 1 重新计数：清掉上一次实例的重放去重表，
                // 避免把新连接的同 ID/同内容日志误判为旧日志重放。
                synchronized(logFileLock) { logReplayDedup.reset() }
                startLogTail(session)
                val error = bridge.start(session.config, fd, session.workingDir, ownerCallback(attachedHost))
                if (error != null) throw EngineException("Xray 配置重载失败：$error")
                nativeStarted = true
                // 27：reload 后同样做本地 mixed 入站监听后验，失败抛错由服务层回滚旧配置。
                verifyLocalMixed(session.settings, session.config)
                this@XrayEngine.session = session
                this@XrayEngine.host = attachedHost
                nativeRunning = true
                running = true
                statsConfigured = StatsParser.hasStatsConfiguration(session.config)
                statsAccumulator.reset()
                lastTotals = XrayStatsTotals()
                statsWarned = false
                if (!statsConfigured) {
                    emitPinnedLog(
                        EngineLogLevel.WARN,
                        "Xray 配置缺少 stats/policy.system.statsOutboundUplink+statsOutboundDownlink，流量遥测不可用",
                    )
                }
                emitPinnedLog(
                    EngineLogLevel.INFO,
                    "Xray 配置已重新加载（home=${session.workingDir}）",
                )
                pollStatsOnce()
                startPollLoop()
                startLogTail(session)
            } catch (t: Throwable) {
                // 保留 host/tunFd 供服务层 reload(oldSession) 恢复；JNI 必须已停（后验失败也关内核）。
                if (nativeStarted) stopNativeAfterPostcheckFailure("reload")
                running = false
                nativeRunning = false
                emitPinnedLog(EngineLogLevel.ERROR, reloadFailureMessage(t))
                throw t
            }
        }
    }

    override suspend fun stop() {
        stopping = true
        EngineTrace.step("xray", "stop begin", "nativeRunning=$nativeRunning tunFd=$tunFd")
        stopLogTail()
        running = false
        pollJob?.cancelAndJoin()
        pollJob = null
        val wasAttached = host != null || nativeRunning
        if (nativeRunning) {
            EngineTrace.step("xray", "native stop before")
            val stopError = withContext(ioDispatcher) {
                runCatching { bridge.stop() }.getOrNull()
            }
            EngineTrace.step("xray", "native stop after", "error=${stopError ?: "null"}")
            nativeRunning = false
            if (stopError != null) {
                emitPinnedLog(EngineLogLevel.WARN, "Xray 内核停止返回错误：$stopError")
            }
        }
        val h = host
        host = null
        session = null
        tunFd = NO_TUN_FD
        statsConfigured = false
        statsAccumulator.reset()
        lastTotals = XrayStatsTotals()
        if (tunFd >= 0 || wasAttached) {
            EngineTrace.step("xray", "closeTun before", "tunFd=$tunFd")
            runCatching { h?.closeTun() }
            EngineTrace.step("xray", "closeTun after")
        }
        if (wasAttached) emitPinnedLog(EngineLogLevel.INFO, "Xray 内核已停止")
        scope.cancel()
        eventChannel.close()
    }

    override suspend fun selectOutbound(groupTag: String, outboundTag: String) {
        throw EngineException(
            "Xray 不支持运行时切换出站（selectOutbound：$groupTag -> $outboundTag）；" +
                "Xray 没有 CommandServer，请切换节点/分组后重载配置",
        )
    }

    /** Health checks must never use mixed-in or follow a user rule into another exit. */
    override suspend fun urlTestForHealth(targetTag: String, url: String?, timeoutMs: Int?): Int {
        val generationSnapshot = generation
        val active = session
        if (!running || !nativeRunning || active == null) {
            throw EngineException(HealthProbeErrorCode.encode(HealthProbeErrorCode.ENGINE_NOT_RUNNING, "Xray 未连接"))
        }
        if (targetTag != active.finalTag || targetTag !in active.profileTags.values || targetTag == "direct") {
            throw EngineException(HealthProbeErrorCode.encode(HealthProbeErrorCode.UNSUPPORTED, "Xray 探活节点与当前出站不一致"))
        }
        val listener = active.routeProbe ?: throw EngineException(HealthProbeErrorCode.encode(
            HealthProbeErrorCode.LOCAL_INBOUND_UNAVAILABLE, "当前连接缺少独立探活通道，请重新连接",
        ))
        fun current() = running && nativeRunning && !stopping && generationSnapshot == generation && session === active
        val timeout = (timeoutMs ?: active.settings.testTimeoutMs).coerceIn(1_000, 30_000)
        val delayMs = withContext(ioDispatcher) {
            XrayHealthProbe.measure(listener, url ?: active.settings.testUrl, timeout, verifyProbePeer, ::current)
        }
        if (!current()) throw EngineException(HealthProbeErrorCode.encode(
            HealthProbeErrorCode.PROBE_REQUEST_SUPERSEDED, "探活期间连接发生变化",
        ))
        emitAppDelay(targetTag, delayMs, generationSnapshot)
        emitLog(EngineLogLevel.INFO, "health: Xray 独立通道 HTTPS 探活成功，$delayMs ms")
        return delayMs
    }

    /**
     * Xray 无内核 URL 测速 API：经已启动的本地 mixed 入口发 HEAD，走当前链路（链式=端到端），
     * 延迟事件带 type="app" 进入同一延迟历史/曲线。未连接或非当前链路时明确失败，绝不报假延迟。
     */
    override suspend fun urlTest(targetTag: String, url: String?, timeoutMs: Int?) {
        val generationSnapshot = generation
        val active = session
        if (!running || !nativeRunning || active == null) {
            throw EngineException("Xray 请先连接后测速（未连接时不会返回假延迟）")
        }
        if (targetTag != active.finalTag) {
            throw EngineException("Xray 已连接时只能测当前链路，请先切换到该节点/整链再测速")
        }
        val settings = active.settings
        if (!settings.localMixedEnabled) {
            throw EngineException("Xray 需要开启本地混合入站后才能进行应用层 URL 测速")
        }
        val testUrl = url?.takeIf { it.isNotBlank() } ?: settings.testUrl.ifBlank { DEFAULT_TEST_URL }
        val timeout = (timeoutMs ?: settings.testTimeoutMs).coerceIn(1000, 30000)
        val endpoint = LocalMixedEndpoint(
            host = "127.0.0.1",
            port = settings.localSocksPort,
            username = settings.lanUsername.takeIf { settings.lanShareEnabled && it.isNotBlank() },
            password = settings.lanPassword.takeIf { settings.lanShareEnabled && it.isNotBlank() },
        )
        val delayMs = try {
            withContext(ioDispatcher) { appUrlTester.measure(testUrl, endpoint, timeout) }
        } catch (t: Throwable) {
            val reason = humanUrlTestReason(t)
            emitPinnedLog(EngineLogLevel.WARN, "Xray 应用层 URL 测速失败：$reason")
            throw EngineException("应用层 URL 测速失败：$reason")
        }
        if (generationSnapshot != generation || session !== active) return
        emitAppDelay(targetTag, delayMs, generationSnapshot)
        emitPinnedLog(EngineLogLevel.INFO, "Xray 应用层 URL 测速完成：${delayMs}ms（HEAD 经当前链路端到端）")
    }

    private fun emitAppDelay(targetTag: String, delayMs: Int, generationSnapshot: Long) {
        emit(
            EngineEvent.Delays(
                mapOf(
                    targetTag to EngineDelay(
                        tag = targetTag,
                        type = "app",
                        delayMs = delayMs,
                        timeSeconds = clock() / 1000,
                    ),
                ),
                generationSnapshot,
            ),
        )
    }

    private fun humanUrlTestReason(t: Throwable): String = when (t) {
        is java.net.SocketTimeoutException -> "请求超时"
        is java.net.UnknownHostException -> "测速地址无法解析"
        is java.io.IOException -> t.message?.takeIf { it.isNotBlank() } ?: "连接失败"
        else -> "测速失败"
    }

    override suspend fun closeConnection(id: String) {
        throw EngineException(
            "Xray 不支持按连接关闭（closeConnection：$id）；Xray 没有连接列表 API",
        )
    }

    override suspend fun closeConnections() {
        throw EngineException("Xray 不支持连接列表/批量关闭（closeConnections）；Xray 没有连接列表 API")
    }

    override suspend fun clearLogs() {
        synchronized(logFileLock) {
            val dir = session?.workingDir ?: lastLogDir
            if (dir != null) {
                val access = File(dir, "xray-access.log")
                val error = File(dir, "xray-error.log")
                XrayLogFiles.clear(access)
                XrayLogFiles.clear(error)
                accessOffset = 0L
                errorOffset = 0L
                logReplayDedup.reset()
            }
            // 与 tail 的读取+发送共用同一把锁，保证清空后不会再有清空前的旧行冒出来。
            emit(EngineEvent.LogsCleared)
        }
    }

    // ===================== 遥测 =====================

    private fun startPollLoop() {
        pollJob?.cancel()
        // 新会话：退避状态归零（首次失败即可能恢复 1s 快轮询）。
        pollPolicy.reset()
        pollBackoffLoggedMax = false
        pollJob = scope.launch {
            while (isActive) {
                delay(pollPolicy.intervalForPower(host?.isInteractive() ?: false).coerceAtLeast(1L))
                // 1.0.15 #1-B：取数前捕获代次快照（传参给 pollStatsOnce，emit 时只用该快照盖戳，
                // 不在 emit 时现读 generation）。每轮重新读取：reload 被拒绝（旧内核继续运行）时
                // 旧轮询仍以新代次上报，不会被永久丢弃。
                pollStatsOnce(generation)
            }
        }
    }

    /**
     * 查询一次 stats 并发出 Traffic / OutboundTraffic。生产由轮询 job 调用；
     * 单测可显式调用以控制采样时刻。任何异常都只降级遥测，不重试重启内核、不发 Failed。
     */
    internal suspend fun pollStatsOnce() {
        pollStatsOnce(generation)
    }

    private suspend fun pollStatsOnce(gen: Long) {
        if (!running || stopping) return
        pollMutex.withLock {
            if (!running || stopping || gen != generation) return
            val raw: String? = try {
                withContext(ioDispatcher) { bridge.queryStats() }
            } catch (t: Throwable) {
                handleStatsFailure("查询失败：${errorText(t)}")
                return
            }
            if (!running || stopping || gen != generation) return
            val stats = StatsParser.parseOrNull(raw)
            if (stats == null) {
                handleStatsFailure("统计返回内容不是有效 JSON 对象")
                return
            }
            // emit 前复检同代：取数/解析期间代次被推进（reload/stop）时，本批 stats 属于旧代次，
            // 整批丢弃（不更新速率状态，也不 emit Traffic / OutboundTraffic）。
            if (gen != generation) return
            statsWarned = false
            val totals = StatsParser.total(stats)
            val previousTotals = lastTotals
            val rates = statsAccumulator.next(totals.uplink, totals.downlink, clock())
            lastTotals = totals
            // 流量累计值有增量：立即恢复 1s 基础轮询；无增量：逐步退避到 5–10s。
            val trafficChanged = totals.uplink != previousTotals.uplink || totals.downlink != previousTotals.downlink
            if (trafficChanged) pollPolicy.onActivity() else pollPolicy.onIdle()
            logPollBackoff(pollPolicy.currentIntervalMs)
            emit(
                EngineEvent.Traffic(
                    EngineTraffic(
                        uplinkBps = rates.uplinkBps,
                        downlinkBps = rates.downlinkBps,
                        uploadTotal = totals.uplink,
                        downloadTotal = totals.downlink,
                        available = statsConfigured,
                    ),
                ),
            )
            val currentSession = session
            for ((rawTag, entry) in stats) {
                emit(
                    EngineEvent.OutboundTraffic(
                        tag = XrayTagMapper.resolve(rawTag, currentSession),
                        uplinkTotal = entry.uplink,
                        downloadTotal = entry.downlink,
                        generation = gen,
                    ),
                )
            }
        }
    }

    /**
     * 接入 Xray 原生 access/error 日志文件：连接目标与 direct/proxy 路由命中（inbound >> outbound）
     * 实时进入落盘日志。注意：不含 DNS 查询明细（Xray access/error 日志不记录每次 DNS 解析）。
     * 源文件每个上限 [XrayLogFiles.MAX_BYTES]（1 MiB），tail 在完整消费后原地截断（Xray O_APPEND 写入）。
     */
    private fun startLogTail(session: EngineSession) {
        val dir = session.workingDir
        synchronized(logFileLock) {
            lastLogDir = dir
            val existing = logTailJob
            if (existing != null && existing.isActive && logTailDir == dir && logTailRouteMode == session.settings.routeMode) return
            // 上一次 job 已结束、或 reload 换了 workingDir：先让旧循环失效，避免它继续读旧目录。
            logTailGeneration++
            existing?.cancel()
            logTailJob = null
            if (logTailDir != dir) {
                // 新目录的源日志尚未读过：从 0 开始，确保内核启动最初的行不被跳过。
                logTailDir = dir
                accessOffset = 0L
                errorOffset = 0L
                logReplayDedup.reset()
            }
            logTailRouteMode = session.settings.routeMode
            val generation = logTailGeneration
            logTailJob = scope.launch { logTailLoop(dir, generation, session.settings.routeMode) }
        }
    }

    /** 取消当前 tail job 并递增代次，使仍在跑的一轮读到代次不匹配后直接退出。 */
    private fun stopLogTail() {
        synchronized(logFileLock) {
            logTailGeneration++
            logTailJob?.cancel()
            logTailJob = null
            logTailDir = null
            logTailRouteMode = null
            accessOffset = 0L
            errorOffset = 0L
            logReplayDedup.reset()
        }
    }

    private suspend fun CoroutineScope.logTailLoop(dir: String, generation: Long, routeMode: RouteMode) {
        while (isActive && !stopping) {
            delay(500L)
            if (!running) continue
            val now = System.currentTimeMillis()
            synchronized(logFileLock) {
                if (generation != logTailGeneration || !running || stopping) return
                val entries = ArrayList<EngineLog>()
                try {
                    readLogTailBatch(dir, routeMode, now, entries)
                } catch (_: Throwable) {
                    // 日志文件可能暂时不存在/被截断：下一轮重试，不影响内核。
                }
                // 在锁内发送：与 clearLogs 的 LogsCleared 严格有序，清空后才不会冒出清空前的旧行。
                if (entries.isNotEmpty() && generation == logTailGeneration) {
                    emit(EngineEvent.Logs(entries))
                }
            }
        }
    }

    /** Stop the old reader and consume its final complete lines before another kernel can append. */
    private fun pauseLogTailForReload() {
        synchronized(logFileLock) {
            logTailGeneration++
            logTailJob?.cancel()
            logTailJob = null
            val dir = logTailDir ?: return
            val routeMode = logTailRouteMode ?: return
            val entries = ArrayList<EngineLog>()
            try {
                var before: Pair<Long, Long>
                do {
                    before = accessOffset to errorOffset
                    readLogTailBatch(dir, routeMode, System.currentTimeMillis(), entries)
                } while (before != (accessOffset to errorOffset))
            } catch (_: Exception) {
                emitPinnedLog(EngineLogLevel.WARN, "Xray 重载前日志读取失败，未读取内容不归因于新会话")
            }
            // Any incomplete last line has no reliable generation after the next append.
            val accessLength = File(dir, "xray-access.log").length()
            val errorLength = File(dir, "xray-error.log").length()
            val unread = (accessLength - accessOffset).coerceAtLeast(0L) + (errorLength - errorOffset).coerceAtLeast(0L)
            if (unread > 0L) emitPinnedLog(EngineLogLevel.WARN, "Xray 重载边界保留未解析源日志 $unread bytes，跳过其会话归因")
            accessOffset = accessLength
            errorOffset = errorLength
            if (entries.isNotEmpty()) emit(EngineEvent.Logs(entries))
        }
    }

    /** Called with logFileLock held, both by the periodic reader and the stopped-kernel drain. */
    private fun readLogTailBatch(dir: String, routeMode: RouteMode, now: Long, entries: MutableList<EngineLog>) {
        val access = File(dir, "xray-access.log")
        val error = File(dir, "xray-error.log")
        // 每轮最多 4×256KiB，快速追上并触发轮转。
        repeat(4) {
            readNewLines(access, accessOffset, now, EngineLogLevel.INFO, routeMode, entries) { accessOffset = it }
            readNewLines(error, errorOffset, now, EngineLogLevel.WARN, routeMode, entries) { errorOffset = it }
            val accessRot = XrayLogFiles.rotateIfNeeded(access, accessOffset)
            accessOffset = accessRot.offset
            if (accessRot.droppedBytes > 0L) {
                entries += EngineLog(
                    level = EngineLogLevel.WARN,
                    message = "Xray access 源日志超过 1 MiB 硬上限，已截断并丢弃未读尾部 ${accessRot.droppedBytes} bytes",
                    seq = logSeq.incrementAndGet(), time = now, pinned = true,
                )
            }
            val errorRot = XrayLogFiles.rotateIfNeeded(error, errorOffset)
            errorOffset = errorRot.offset
            if (errorRot.droppedBytes > 0L) {
                entries += EngineLog(
                    level = EngineLogLevel.WARN,
                    message = "Xray error 源日志超过 1 MiB 硬上限，已截断并丢弃未读尾部 ${errorRot.droppedBytes} bytes",
                    seq = logSeq.incrementAndGet(), time = now, pinned = true,
                )
            }
        }
    }

    /** 首次启动前清空源日志并先启动 tail（offset=0），保证启动最初几行不丢。 */
    private fun prepareFreshLogTail(session: EngineSession) {
        val dir = session.workingDir
        synchronized(logFileLock) {
            lastLogDir = dir
            // 同一 engine 若上次启动失败遗留 tail job，必须先使其失效并复位 offset。
            logTailGeneration++
            logTailJob?.cancel()
            logTailJob = null
            logTailDir = dir
            val access = File(dir, "xray-access.log")
            val error = File(dir, "xray-error.log")
            XrayLogFiles.clear(access)
            XrayLogFiles.clear(error)
            accessOffset = 0L
            errorOffset = 0L
            logReplayDedup.reset()
        }
        startLogTail(session)
    }

    private fun readNewLines(
        file: File,
        startOffset: Long,
        now: Long,
        defaultLevel: EngineLogLevel,
        routeMode: RouteMode,
        out: MutableList<EngineLog>,
        onOffset: (Long) -> Unit,
    ) {
        if (!file.isFile) return
        val length = file.length()
        var offset = if (startOffset > length) 0L else startOffset
        if (length <= offset) return
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val toRead = (length - offset).coerceAtMost(256 * 1024L).toInt()
            if (toRead <= 0) return
            val bytes = ByteArray(toRead)
            val read = raf.read(bytes)
            if (read <= 0) return
            // 只消费完整行，最后未换行的部分留到下一轮继续读（不移动偏移）。
            var lastNl = -1
            for (i in 0 until read) {
                if (bytes[i] == '\n'.code.toByte()) lastNl = i
            }
            if (lastNl < 0) return
            val end = lastNl + 1
            val text = String(bytes, 0, end, Charsets.UTF_8)
            for (line in text.split('\n')) {
                val trimmed = line.trimEnd('\r')
                if (trimmed.isBlank()) continue
                if (!logReplayDedup.accept(trimmed)) continue
                val level = XrayLogParser.level(trimmed, defaultLevel)
                out += EngineLog(
                    level = level,
                    message = LogRedactor.redact(NetworkLogClassifier.classify(trimmed, routeMode)),
                    seq = logSeq.incrementAndGet(),
                    time = now,
                    pinned = false,
                )
            }
            offset += end
            onOffset(offset)
        }
    }

    private fun handleStatsFailure(reason: String) {
        // 失败按「状态变化」处理：保持/恢复基础间隔轮询，尽快发现 stats 恢复，不影响停止与失败检测时效。
        pollPolicy.onActivity()
        if (statsWarned) return
        statsWarned = true
        emitPinnedLog(
            EngineLogLevel.WARN,
            "Xray 流量统计暂不可用：$reason（仅遥测降级，内核保持运行）",
        )
        val totals = lastTotals
        emit(
            EngineEvent.Traffic(
                EngineTraffic(
                    uploadTotal = totals.uplink,
                    downloadTotal = totals.downlink,
                    available = false,
                ),
            ),
        )
    }

    // ===================== helpers =====================

    /**
     * 1.0.16 #4：本地 mixed 入站后验（或后续步骤）失败后的内核清理。
     * 原生 Xray 已经 start 成功时，必须先 bridge.stop() 关内核——绝不允许「引擎在跑而 UI 显示未连接/失败」，
     * 也避免下次 start/旧配置恢复时两个内核同时占端口。停止异常如实写 WARN，不掩盖。
     */
    private fun stopNativeAfterPostcheckFailure(stage: String) {
        val stopError = runCatching { bridge.stop() }.getOrNull()
        if (stopError != null) {
            emitPinnedLog(
                EngineLogLevel.WARN,
                "Xray $stage 后验失败后关闭内核返回错误（端口可能仍被占用）：$stopError",
            )
        }
    }

    private fun errorText(t: Throwable): String =
        LogRedactor.redact(t.message ?: t.javaClass.simpleName)

    /**
     * 27 / 1.0.16 第三轮：xray 本地 mixed 入站监听后验。
     * 失败直接抛错（服务层回滚）；lanShare 通配监听未校验时除 WARN 日志外，还发
     * [EngineEvent.Warning] 让主页横幅明示（不能只留在日志里）；通过/无需校验时清除横幅。
     */
    private fun verifyLocalMixed(settings: AppSettings, config: String?) {
        val outcome = com.yuybox.app.engine.LocalMixedPostcheck.verifyOrThrow(
            "xray",
            settings,
            config,
            probe = localMixedProbe,
        ) { message -> emitPinnedLog(EngineLogLevel.WARN, message) }
        emit(
            EngineEvent.Warning(
                if (outcome.wildcardUnverified) {
                    com.yuybox.app.engine.LocalMixedPostcheck.LAN_SHARE_WILDCARD_UNVERIFIED_BANNER
                } else {
                    null
                },
            ),
        )
    }

    private fun logPollBackoff(intervalMs: Long) {
        val capped = pollPolicy.maxIntervalMs > pollIntervalMs && intervalMs >= pollPolicy.maxIntervalMs
        if (capped == pollBackoffLoggedMax) return
        pollBackoffLoggedMax = capped
        EngineTrace.step("xray", "stats poll backoff", "intervalMs=$intervalMs")
    }

    private fun startFailureMessage(t: Throwable): String = when (t) {
        is EngineException -> t.message ?: "Xray 内核启动失败"
        else -> classifyStartError(errorText(t))
    }

    /** 把 Xray 原生/配置错误归类，便于 UI 与日志直接看出失败环节（不只有一个「启动失败」）。 */
    private fun classifyStartError(raw: String): String {
        val text = LogRedactor.redact(raw).trim()
        val lower = text.lowercase()
        val kind = when {
            lower.contains("load config") || lower.contains("json") || lower.contains("unknown field") ||
                lower.contains("failed to build") || lower.contains("invalid fake") || lower.contains("fakedns") ||
                lower.contains("invalid ") -> "配置解析/生成校验失败"
            lower.contains("tun") || lower.contains("xray.tun.fd") -> "TUN 初始化失败"
            lower.contains("address already in use") || lower.contains("bind") -> "端口/监听失败"
            lower.contains("stats") -> "统计配置失败"
            else -> "原生启动失败"
        }
        return "Xray 内核启动失败（$kind）：$text"
    }

    private fun reloadFailureMessage(t: Throwable): String = when (t) {
        is EngineException -> t.message ?: "Xray 配置重载失败"
        else -> "Xray 配置重载失败：${errorText(t)}"
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS: Long = 1000L
        private const val NO_TUN_FD = -1
        private const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"
    }
}

/**
 * 构造 TUN 请求：地址/MTU/IPv6/分应用绕过策略与 sing-box 生成器保持一致。
 * DNS 优先取可用的 IP 字面量；若两项均为域名，用 TEST-NET-1 的虚拟地址交给内核 53 劫持。
 * 不用 172.19.0.2，否则会先命中 Xray 的私网 53 直连规则。
 */
internal fun buildXrayTunRequest(settings: AppSettings): TunRequest {
    val ipv4 = listOf(Cidr("172.19.0.1", 30))
    val ipv6 = listOf(Cidr("fdfe:dcba:9876::1", 126))
    val dnsServers = buildList<String> {
        for (host in listOf(settings.dns.remote.host, settings.dns.direct.host)) {
            val ip = ipLiteralOrNull(host) ?: continue
            if (ip !in this) add(ip)
        }
    }
    val ipv6Exclude = if (settings.ipv6Mode == Ipv6Mode.PROXY_ONLY) {
        localIpv6ExclusionsWithoutFakeIp
    } else {
        emptyList()
    }
    val perApp = PerAppPolicy.from(settings)
    return TunRequest(
        sessionName = "YUY-Box",
        mtu = settings.tunMtu.coerceIn(1280, 65535),
        ipv4Addresses = ipv4,
        ipv6Addresses = ipv6,
        dnsServers = dnsServers,
        addDnsServers = true,
        autoRoute = true,
        ipv4Routes = emptyList(),
        ipv6Routes = emptyList(),
        ipv4ExcludeRoutes = emptyList(),
        ipv6ExcludeRoutes = ipv6Exclude,
        allowBypass = settings.allowBypass,
        metered = false,
        perApp = perApp,
        // Xray JNI 当前没有 VpnService.protect 回调：宿主排除自身包名，避免出站回环。
        excludeSelf = true,
    ).withIpv6Capture(settings.ipv6Mode).let { request ->
        if (request.dnsServers.isEmpty()) request.copy(dnsServers = listOf("192.0.2.53")) else request
    }
}

private fun ipLiteralOrNull(raw: String): String? {
    val text = raw.trim().removePrefix("[").removeSuffix("]")
    if (text.isEmpty()) return null
    if (text.contains(':')) {
        val colonCount = text.count { it == ':' }
        if (colonCount < 2) return null
        val valid = text.all { ch ->
            ch.isDigit() || ch in 'a'..'f' || ch in 'A'..'F' || ch == ':' || ch == '.'
        }
        return if (valid) text else null
    }
    val parts = text.split('.')
    if (parts.size != 4) return null
    for (part in parts) {
        if (part.isEmpty() || part.length > 3) return null
        val value = part.toIntOrNull() ?: return null
        if (value !in 0..255) return null
    }
    return text
}
