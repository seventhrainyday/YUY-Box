package com.yuybox.app.engine.mihomo

import com.yuybox.app.engine.Engine
import com.yuybox.app.logging.EngineTrace
import com.yuybox.app.engine.EngineDelay
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLog
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.EngineTraffic
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong

/**
 * Mihomo 引擎：通过自建 JNI（libmihomo.so）+ Clash API 遥测接入。
 *
 * 会话流程：
 * 1. VPN 模式下通过 [EngineHost.openTun] 建立 TUN（地址/路由/分应用由 host 落到 VpnService.Builder）；
 * 2. 每次会话随机生成 `127.0.0.1:<port>` + 32 字节随机 secret（见 [MihomoSession]）；
 * 3. 调 [MihomoNative.start] 启动内核（YAML 里的 tun.file-descriptor: 0 由 Go wrapper 替换为实际 fd）；
 * 4. 通过 Clash API（带 Bearer secret）订阅 /traffic、/logs，并轮询 /connections、/proxies，
 *    映射为 [EngineEvent]；遥测断开只在遥测协程内退避重连，**绝不重启内核会话**。
 *
 * 线程约定：[start]/[reload]/[stop] 由服务在 sessionMutex 内调用；命令方法可并发调用。
 * 所有阻塞 IO（JNI start/stop、Clash API）都切到 Dispatchers.IO。
 */
class MihomoEngine internal constructor(
    private val bridge: MihomoNativeBridge = RealMihomoNativeBridge,
    private val apiFactory: (baseUrl: String, secret: String) -> ClashApiClient = { base, secret ->
        ClashApiClient(base, secret)
    },
    private val random: SecureRandom = SecureRandom(),
    private val connectionsPollMs: Long = 1000L,
    private val proxiesPollMs: Long = 2000L,
) : Engine {
    override val id: KernelEngine = KernelEngine.MIHOMO

    override val version: String
        get() = MihomoFactory.version

    override val format: ConfigFormat = ConfigFormat.MIHOMO_YAML

    private val eventChannel = Channel<EngineEvent>(Channel.UNLIMITED)
    override val events: Flow<EngineEvent> = eventChannel.receiveAsFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logSeq = AtomicLong(0L)

    @Volatile
    private var host: EngineHost? = null

    @Volatile
    private var session: EngineSession? = null

    @Volatile
    private var settings: AppSettings = AppSettings()

    @Volatile
    private var stopping = false

    /** stop 幂等：重复调用只执行一次 native stop/closeTun，避免 double-free/重复关闭 TUN。 */
    private val stopRequested = AtomicBoolean(false)

    @Volatile
    private var client: ClashApiClient? = null

    @Volatile
    private var controllerAddress: String = ""

    @Volatile
    private var tunFd: Int = 0

    @Volatile
    private var groupTags: Set<String> = emptySet()

    @Volatile
    private var lastUploadBps: Long = 0L

    @Volatile
    private var lastDownloadBps: Long = 0L

    @Volatile
    private var lastUploadTotal: Long = 0L

    @Volatile
    private var lastDownloadTotal: Long = 0L

    @Volatile
    private var lastMemory: Long = 0L

    @Volatile
    private var lastConnectionCount: Int = 0

    @Volatile
    private var lastTelemetryWarnAt: Long = 0L

    private var telemetryJob: Job? = null

    private fun emit(event: EngineEvent) {
        eventChannel.trySend(event)
    }

    private fun emitPinned(level: EngineLogLevel, message: String) {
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

    private fun warnTelemetry(throwable: Throwable) {
        if (stopping) return
        val now = System.currentTimeMillis()
        if (now - lastTelemetryWarnAt < TELEMETRY_WARN_INTERVAL_MS) return
        lastTelemetryWarnAt = now
        val reason = LogRedactor.redact(throwable.message ?: throwable.javaClass.simpleName)
        emitPinned(EngineLogLevel.WARN, "mihomo telemetry disconnected, reconnecting (kernel session untouched): $reason")
    }

    // ===================== Engine =====================

    override suspend fun start(session: EngineSession, host: EngineHost) {
        stopping = false
        stopRequested.set(false)
        this.host = host
        this.session = session
        this.settings = session.settings
        this.groupTags = session.groupTags.values.toSet()
        EngineTrace.step("mihomo", "start begin", "mode=${session.settings.serviceMode}")
        withContext(Dispatchers.IO) {
            try {
                startKernel(session)
                EngineTrace.step("mihomo", "start ok", "tunFd=$tunFd")
            } catch (t: Throwable) {
                EngineTrace.error("mihomo", "start failed", "reason=${t.message ?: t.javaClass.name}")
                stopKernelOnly()
                this@MihomoEngine.host = null
                this@MihomoEngine.session = null
                throw t
            }
        }
    }

    /**
     * 同内核 reload。
     *
     * 已知限制（明确标注，未冒充无感热重载）：Mihomo v1.19.0 的 cmfa 构建禁用 Clash API
     * `/configs`、`/restart`，当前 JNI 只暴露 start/stop，因此 reload 只能 stop→start：
     * 旧内核与 TUN 会短暂关闭，期间新连接可能失败（存在短暂直连窗口，不会把流量错误
     * 转发给其他节点）。后续方案：在 mihomo-jni 增加 `reload()` 调用 `hub.Parse` 做
     * 进程内热更新并复用同一 TUN fd；在实现前由服务层回滚/重试兜底，并在日志中提示。
     */
    override suspend fun reload(session: EngineSession) {
        val old = this.session ?: throw IllegalStateException("Mihomo 引擎尚未启动")
        EngineTrace.step("mihomo", "reload begin", "oldFd=$tunFd")
        withContext(Dispatchers.IO) {
            emitPinned(
                EngineLogLevel.WARN,
                "Mihomo reload 采用 stop→start（cmfa 构建禁用 Clash API 热重载），TUN 会短暂关闭；新连接请重试",
            )
            stopKernelOnly()
            try {
                this@MihomoEngine.session = session
                this@MihomoEngine.settings = session.settings
                this@MihomoEngine.groupTags = session.groupTags.values.toSet()
                startKernel(session)
            } catch (t: Throwable) {
                val newFailure = t.message ?: t.javaClass.simpleName
                stopKernelOnly()
                // 新配置失败：恢复旧会话，避免隧道丢失；恢复失败则向上抛出，由服务决定后续处理。
                try {
                    this@MihomoEngine.session = old
                    this@MihomoEngine.settings = old.settings
                    this@MihomoEngine.groupTags = old.groupTags.values.toSet()
                    startKernel(old)
                } catch (restore: Throwable) {
                    stopKernelOnly()
                    this@MihomoEngine.session = null
                    throw IllegalStateException(
                        "Mihomo 重载失败：$newFailure；旧配置恢复失败：${restore.message ?: restore.javaClass.simpleName}",
                        t,
                    )
                }
                throw IllegalStateException("Mihomo 重载失败，已恢复旧配置：$newFailure", t)
            }
        }
    }

    override suspend fun stop() {
        val first = stopRequested.compareAndSet(false, true)
        stopping = true
        EngineTrace.step("mihomo", "stop begin", "first=$first")
        if (first) {
            withContext(Dispatchers.IO) { stopKernelOnly() }
            EngineTrace.step("mihomo", "stop ok")
        }
        host = null
        session = null
        if (first) {
            scope.cancel()
            eventChannel.close()
        }
    }

    override suspend fun selectOutbound(groupTag: String, outboundTag: String) {
        val api = client ?: throw IllegalStateException("Mihomo 引擎尚未启动")
        withContext(Dispatchers.IO) { api.selectProxy(groupTag, outboundTag) }
    }

    override suspend fun urlTest(targetTag: String, url: String?, timeoutMs: Int?) {
        val api = client ?: return
        val testUrl = url?.takeIf { it.isNotBlank() } ?: settings.testUrl.ifBlank { DEFAULT_TEST_URL }
        val timeout = (timeoutMs ?: settings.testTimeoutMs).coerceIn(1000, 30000)
        val nowSeconds = System.currentTimeMillis() / 1000
        withContext(Dispatchers.IO) {
            if (targetTag in groupTags) {
                val delays = runCatching { api.groupDelay(targetTag, testUrl, timeout) }
                    .getOrElse {
                        warnTelemetry(it)
                        emptyMap()
                    }
                if (delays.isNotEmpty()) {
                    emit(
                        EngineEvent.Delays(
                            delays.mapValues { (tag, delayMs) ->
                                EngineDelay(tag = tag, type = "", delayMs = delayMs, timeSeconds = nowSeconds)
                            },
                        ),
                    )
                } else {
                    emit(
                        EngineEvent.Delays(
                            mapOf(targetTag to EngineDelay(tag = targetTag, type = "", delayMs = 0, timeSeconds = nowSeconds)),
                        ),
                    )
                }
            } else {
                val delayMs = runCatching { api.delay(targetTag, testUrl, timeout) }
                    .getOrElse {
                        warnTelemetry(it)
                        0
                    }
                emit(
                    EngineEvent.Delays(
                        mapOf(targetTag to EngineDelay(tag = targetTag, type = "", delayMs = delayMs, timeSeconds = nowSeconds)),
                    ),
                )
            }
        }
    }

    override suspend fun closeConnection(id: String) {
        val api = client ?: return
        withContext(Dispatchers.IO) { api.closeConnection(id) }
    }

    override suspend fun closeConnections() {
        val api = client ?: return
        withContext(Dispatchers.IO) { api.closeConnections() }
    }

    override suspend fun clearLogs() {
        // Mihomo 的 /logs 是实时流，内核没有独立的日志缓冲清空接口；清空由服务端处理 + 本地通知。
        emit(EngineEvent.LogsCleared)
    }

    // ===================== 内核会话 =====================

    private fun startKernel(newSession: EngineSession) {
        val engineHost = host ?: throw IllegalStateException("Mihomo 引擎尚未附加 EngineHost")
        val tunRequest = MihomoSession.buildTunRequest(newSession.settings)
        val fd = if (tunRequest != null) engineHost.openTun(tunRequest) else 0
        tunFd = fd
        EngineTrace.step("mihomo", "openTun done", "fd=$fd")
        if (tunRequest != null && fd <= 0) {
            throw IllegalStateException("Mihomo 创建 TUN 失败（fd=$fd）")
        }
        val controller = MihomoSession.newController(random)
        controllerAddress = controller.address
        val homeDir = File(newSession.workingDir, "mihomo").apply { mkdirs() }.absolutePath
        EngineTrace.step("mihomo", "native start before", "fd=$fd controller=${controller.address}")
        val error = bridge.start(newSession.config, fd, homeDir, controller.address, controller.secret)
        EngineTrace.step("mihomo", "native start after", "error=${error ?: "null"}")
        if (!error.isNullOrBlank()) {
            runCatching { bridge.stop() }
            if (fd > 0) runCatching { engineHost.closeTun() }
            tunFd = 0
            throw IllegalStateException("Mihomo 启动失败：${error.trim()}")
        }
        val api = apiFactory(controller.baseUrl, controller.secret)
        client = api
        awaitApiReady(api)
        // GLOBAL 模式下 Mihomo 实际出站由 GLOBAL 组的选中项决定（不是 YAML 里的第一个 proxy），
        // 必须显式 PUT /proxies/GLOBAL {"name": finalTag}，否则“选中节点”不会生效。
        if (isGlobalMode(newSession.config)) {
            val finalTag = newSession.finalTag.trim()
            if (finalTag.isEmpty()) {
                throw IllegalStateException("Mihomo GLOBAL 模式缺少选中出站（finalTag 为空），拒绝启动")
            }
            try {
                api.selectProxy("GLOBAL", finalTag)
            } catch (t: Throwable) {
                throw IllegalStateException("Mihomo GLOBAL 模式选择出站失败：$finalTag", t)
            }
            emitPinned(EngineLogLevel.INFO, "Mihomo GLOBAL 模式已落地选中出站：$finalTag")
        }
        emit(EngineEvent.LogsCleared)
        MihomoSession.findTunInterfaceName()?.let { name -> emit(EngineEvent.TunRegistered(name)) }
        startTelemetry(api)
        emitPinned(
            EngineLogLevel.INFO,
            "mihomo kernel started: version=$version, controller=${controller.address}, tunFd=$fd",
        )
    }

    private fun isGlobalMode(config: String): Boolean =
        Regex("""(?m)^\s*mode\s*:\s*["']?global["']?\s*(?:#.*)?$""").containsMatchIn(config)

    private fun awaitApiReady(api: ClashApiClient) {
        val deadline = System.currentTimeMillis() + API_READY_TIMEOUT_MS
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                if (api.version() != null) return
            } catch (t: Throwable) {
                lastError = t
            }
            Thread.sleep(100)
        }
        throw IllegalStateException(
            "Mihomo Clash API 未就绪（${API_READY_TIMEOUT_MS}ms）：${lastError?.message ?: "timeout"}",
            lastError,
        )
    }

    private suspend fun stopKernelOnly() {
        EngineTrace.step("mihomo", "stopKernelOnly begin", "tunFd=$tunFd")
        val job = telemetryJob
        telemetryJob = null
        job?.cancel()
        val api = client
        client = null
        // 先断开 Clash API 流，等遥测协程完全退出后再做 native stop，避免 Go 端 route handler 在 teardown 后回调/竞态。
        runCatching { api?.close() }
        runCatching { job?.cancelAndJoin() }
        EngineTrace.step("mihomo", "telemetry stopped")
        EngineTrace.step("mihomo", "native stop before")
        val stopError = runCatching { bridge.stop() }.getOrElse { t ->
            EngineTrace.error("mihomo", "native stop threw", "reason=${t.message ?: t.javaClass.name}")
            null
        }
        EngineTrace.step("mihomo", "native stop after", "error=${stopError ?: "null"}")
        val engineHost = host
        if (tunFd > 0) {
            EngineTrace.step("mihomo", "closeTun before", "tunFd=$tunFd")
            runCatching { engineHost?.closeTun() }
            EngineTrace.step("mihomo", "closeTun after")
        }
        tunFd = 0
        controllerAddress = ""
        lastUploadBps = 0L
        lastDownloadBps = 0L
        lastUploadTotal = 0L
        lastDownloadTotal = 0L
        lastMemory = 0L
        lastConnectionCount = 0
    }

    // ===================== Clash API 遥测 =====================

    private fun startTelemetry(api: ClashApiClient) {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            launch { trafficLoop(api) }
            launch { logsLoop(api) }
            launch { connectionsLoop(api) }
            launch { proxiesLoop(api) }
        }
    }

    private suspend fun trafficLoop(api: ClashApiClient) {
        while (currentCoroutineContext().isActive && !stopping) {
            try {
                api.traffic { line ->
                    val sample = ClashApiParser.parseTrafficLine(line) ?: return@traffic
                    lastUploadBps = sample.up
                    lastDownloadBps = sample.down
                    emitTraffic()
                }
            } catch (t: Throwable) {
                if (stopping || !currentCoroutineContext().isActive) return
                warnTelemetry(t)
            }
            if (stopping) return
            delay(RECONNECT_DELAY_MS)
        }
    }

    private suspend fun logsLoop(api: ClashApiClient) {
        val level = when (settings.logLevel) {
            LogLevel.DEBUG -> "debug"
            LogLevel.INFO -> "info"
            LogLevel.WARN -> "warning"
            LogLevel.ERROR -> "error"
        }
        while (currentCoroutineContext().isActive && !stopping) {
            try {
                api.logs(level) { line ->
                    val parsed = ClashApiParser.parseLogLine(line) ?: return@logs
                    emit(
                        EngineEvent.Logs(
                            listOf(
                                EngineLog(
                                    level = ClashApiParser.engineLogLevel(parsed.type),
                                    message = LogRedactor.redact(parsed.payload),
                                    seq = logSeq.incrementAndGet(),
                                    time = System.currentTimeMillis(),
                                ),
                            ),
                        ),
                    )
                }
            } catch (t: Throwable) {
                if (stopping || !currentCoroutineContext().isActive) return
                warnTelemetry(t)
            }
            if (stopping) return
            delay(RECONNECT_DELAY_MS)
        }
    }

    private suspend fun connectionsLoop(api: ClashApiClient) {
        while (currentCoroutineContext().isActive && !stopping) {
            try {
                val snapshot = api.connections()
                lastUploadTotal = snapshot.uploadTotal
                lastDownloadTotal = snapshot.downloadTotal
                lastMemory = snapshot.memory
                lastConnectionCount = snapshot.connections.size
                emit(EngineEvent.Connections(reset = true, upsert = snapshot.connections))
                val byOutbound = LinkedHashMap<String, Pair<Long, Long>>()
                for (connection in snapshot.connections) {
                    val tag = connection.outbound
                    if (tag.isBlank()) continue
                    val old = byOutbound[tag]
                    byOutbound[tag] = Pair(
                        maxOf(old?.first ?: 0L, connection.uploadTotal),
                        maxOf(old?.second ?: 0L, connection.downloadTotal),
                    )
                }
                for ((tag, totals) in byOutbound) {
                    emit(EngineEvent.OutboundTraffic(tag = tag, uplinkTotal = totals.first, downloadTotal = totals.second))
                }
                emitTraffic()
            } catch (t: Throwable) {
                if (stopping || !currentCoroutineContext().isActive) return
                warnTelemetry(t)
            }
            if (stopping) return
            delay(connectionsPollMs)
        }
    }

    private suspend fun proxiesLoop(api: ClashApiClient) {
        while (currentCoroutineContext().isActive && !stopping) {
            try {
                val snapshot = api.proxies()
                if (snapshot.groups.isNotEmpty()) emit(EngineEvent.Groups(snapshot.groups))
                if (snapshot.delays.isNotEmpty()) emit(EngineEvent.Delays(snapshot.delays))
            } catch (t: Throwable) {
                if (stopping || !currentCoroutineContext().isActive) return
                warnTelemetry(t)
            }
            if (stopping) return
            delay(proxiesPollMs)
        }
    }

    private fun emitTraffic() {
        emit(
            EngineEvent.Traffic(
                EngineTraffic(
                    uplinkBps = lastUploadBps,
                    downlinkBps = lastDownloadBps,
                    uploadTotal = lastUploadTotal,
                    downloadTotal = lastDownloadTotal,
                    connectionsIn = lastConnectionCount,
                    connectionsOut = 0,
                    memory = lastMemory,
                    goroutines = 0,
                    available = true,
                ),
            ),
        )
    }

    companion object {
        private const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"
        private const val API_READY_TIMEOUT_MS = 8000L
        private const val RECONNECT_DELAY_MS = 1000L
        private const val TELEMETRY_WARN_INTERVAL_MS = 30_000L
    }
}
