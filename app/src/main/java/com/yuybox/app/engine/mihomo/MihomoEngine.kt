package com.yuybox.app.engine.mihomo

import com.yuybox.app.engine.AdaptivePollPolicy
import com.yuybox.app.engine.Engine
import com.yuybox.app.engine.EngineDelay
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineException
import com.yuybox.app.engine.EngineGenerationSource
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLog
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.EngineTraffic
import com.yuybox.app.engine.HealthProbeResponse
import com.yuybox.app.engine.healthError
import com.yuybox.app.engine.healthTarget
import com.yuybox.app.engine.tunFingerprint
import com.yuybox.app.logging.EngineTrace
import com.yuybox.app.logging.NetworkLogClassifier
import com.yuybox.app.service.HealthProbeErrorCode
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
    /** reload 后本地入站监听后验（/proc 优先，读不到时回退 loopback connect）。测试可注入。 */
    private val listenVerifier: LocalListenVerifier = LocalListenVerifier(),
    private val trafficPowerCheckMs: Long = 5_000L,
    private val monotonicNanos: () -> Long = System::nanoTime,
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
    private var trafficStreamActive = false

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
    private val connectionTotals = LinkedHashMap<String, Pair<Long, Long>>()
    private val outboundCumulative = LinkedHashMap<String, Pair<Long, Long>>()
    @Volatile
    private var engineGeneration: Long = 0L

    override val generation: Long get() = engineGeneration

    override fun advanceGeneration(): Long {
        engineGeneration = EngineGenerationSource.next()
        return engineGeneration
    }

    private var telemetryJob: Job? = null

    /** 省电：connections(1s)/proxies(2s) 无流量增量时逐次退避到 10s，有流量/状态变化立即回基础间隔。 */
    private val connectionsPollPolicy = AdaptivePollPolicy(baseIntervalMs = connectionsPollMs)
    private val proxiesPollPolicy = AdaptivePollPolicy(baseIntervalMs = proxiesPollMs)
    /** /traffic 流报告有流量时立刻唤醒对应轮询，缩短退避（CONFLATED 只保留最后一次信号）。 */
    private val connectionsPollWakeup = Channel<Unit>(Channel.CONFLATED)
    private val proxiesPollWakeup = Channel<Unit>(Channel.CONFLATED)
    @Volatile
    private var connectionsBackoffLoggedMax: Boolean = false
    @Volatile
    private var proxiesBackoffLoggedMax: Boolean = false
    private var lastProxiesSnapshot: ClashApiProxies? = null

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
                // 27：三核 start/reload/restore 统一本地 mixed 入站监听后验；失败抛错由 catch 回滚，不报已连接。
                verifyReloadLocalMixedListening(session)
                EngineTrace.step("mihomo", "start ok", "tunFd=$tunFd")
            } catch (t: Throwable) {
                EngineTrace.error("mihomo", "start failed", "reason=${t.message ?: t.javaClass.name}")
                stopKernelOnly(closeTun = true)
                this@MihomoEngine.host = null
                this@MihomoEngine.session = null
                throw t
            }
        }
    }

    /**
     * 同内核 reload。
     *
     * Mihomo v1.19.36 cmfa 构建禁用 Clash API `/configs`、`/restart`，JNI 只暴露 start/stop，
     * 因此仍是 stop→start；但 **VPN 模式下保留原有 TUN fd**：VpnService 不被关闭/重建，
     * 新内核启动前 TUN 仍在，新连接被丢弃/失败而不会绕过 TUN 直连（失败允许、直连禁止）。
     * 若切到非 VPN 模式才关闭 TUN；启动失败时用同一 fd 恢复旧配置，恢复失败由服务层回滚。
     */
    override suspend fun reload(session: EngineSession) {
        val old = this.session ?: throw IllegalStateException("Mihomo 引擎尚未启动")
        val oldFd = tunFd
        val oldNeedsTun = old.settings.serviceMode == com.yuybox.core.model.ServiceMode.VPN
        val newNeedsTun = session.settings.serviceMode == com.yuybox.core.model.ServiceMode.VPN
        val oldTun = MihomoSession.buildTunRequest(old.settings)
        val newTun = MihomoSession.buildTunRequest(session.settings)
        val oldFp = oldTun?.tunFingerprint() ?: "no-tun"
        val newFp = newTun?.tunFingerprint() ?: "no-tun"
        EngineTrace.step("mihomo", "reload begin", "oldFd=$oldFd oldVpn=$oldNeedsTun newVpn=$newNeedsTun tunParamsSame=${oldFp == newFp}")
        if (oldFd > 0 && oldNeedsTun && newNeedsTun && oldFp != newFp) {
            // 保留 TUN 会让新 MTU/IPv6/per-app/DNS/路由参数静默不生效（假成功），明确拒绝并要求重连。
            val msg = "TUN 参数已变化（MTU/IPv6/分应用/DNS/路由等），保留旧 TUN 无法生效；本次 reload 已拒绝，旧配置继续运行。请断开后重新连接以重建 TUN"
            emitPinned(EngineLogLevel.ERROR, msg)
            throw com.yuybox.app.engine.EngineReloadException(msg, oldConfigRestored = true)
        }
        withContext(Dispatchers.IO) {
            emitPinned(
                EngineLogLevel.WARN,
                if (oldFd > 0 && newNeedsTun) {
                    "Mihomo reload 采用 stop→start（cmfa 构建禁用 Clash API 热重载）；保留 TUN fd，TUN 短暂无内核（新连接失败/丢弃，不直连）"
                } else {
                    "Mihomo reload 采用 stop→start（cmfa 构建禁用 Clash API 热重载），TUN 会短暂关闭；新连接请重试"
                },
            )
            val keepTun = oldFd > 0 && newNeedsTun
            if (!keepTun && oldFd > 0) {
                // 切到非 VPN：有意关闭 TUN。
                stopKernelOnly(closeTun = true)
            } else {
                // VPN→VPN：保留 TUN；stop 只停内核与遥测，不关闭 VpnService TUN。
                stopKernelOnly(closeTun = false)
            }
            val reusedFd = if (keepTun) oldFd else 0
            try {
                this@MihomoEngine.session = session
                this@MihomoEngine.settings = session.settings
                this@MihomoEngine.groupTags = session.groupTags.values.toSet()
                startKernel(session, reuseTunFd = reusedFd)
                // 1.0.14 #3 / 1.0.15 #3、#6：reload 后真实绑定后验。同端口切换 lanShare 时预检会跳过探测，
                // 若新监听（0.0.0.0/回环）实际绑定失败，mihomo 只写自身日志；这里以 /proc 的 LISTEN
                // 记录（含属主）确认配置要求的本地混合入站确实已在监听，/proc 读不到时回退真实 TCP 连接，
                // 确认失败才抛出走回滚（旧会话恢复）——绝不因读不到 /proc 误回滚。
                verifyReloadLocalMixedListening(session)
            } catch (t: Throwable) {
                val newFailure = t.message ?: t.javaClass.simpleName
                val fdStillOpen = tunFd
                stopKernelOnly(closeTun = false)
                // 新配置失败：恢复旧会话，避免隧道丢失；VPN 模式下尽量复用仍打开的 TUN fd。
                try {
                    this@MihomoEngine.session = old
                    this@MihomoEngine.settings = old.settings
                    this@MihomoEngine.groupTags = old.groupTags.values.toSet()
                    val restoreReuse = if (oldNeedsTun && fdStillOpen > 0) fdStillOpen else 0
                    startKernel(old, reuseTunFd = restoreReuse)
                    // 1.0.16 第四轮追加审计 (b)：与 sing-box 对齐 —— 恢复旧配置时 startKernel 成功还不够，
                    // 必须同样跑本地入站后验；旧监听没真正起来时按「旧配置恢复失败」明确报错，
                    // 不能只凭 native start 未抛错就对外报「已恢复旧配置」。
                    verifyReloadLocalMixedListening(old)
                } catch (restore: Throwable) {
                    stopKernelOnly(closeTun = true)
                    this@MihomoEngine.session = null
                    throw IllegalStateException(
                        "Mihomo 重载失败：$newFailure；旧配置恢复失败：${restore.message ?: restore.javaClass.simpleName}",
                        t,
                    )
                }
                throw com.yuybox.app.engine.EngineReloadException("Mihomo 重载失败，已恢复旧配置：$newFailure", t, oldConfigRestored = true)
            }
        }
    }

    override suspend fun stop() {
        val first = stopRequested.compareAndSet(false, true)
        stopping = true
        EngineTrace.step("mihomo", "stop begin", "first=$first")
        if (first) {
            withContext(Dispatchers.IO) { stopKernelOnly(closeTun = true) }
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
        // 节点切换属于状态变化：立即唤醒可能处于退避中的 proxies 轮询，尽快回报新分组/延迟。
        proxiesPollPolicy.onActivity()
        proxiesPollWakeup.trySend(Unit)
    }

    override suspend fun urlTestForHealth(targetTag: String, url: String?, timeoutMs: Int?): Int {
        val snapshot = generation
        val api = client ?: throw healthError(HealthProbeErrorCode.ENGINE_API_ERROR, "Mihomo 控制接口未连接")
        val active = session
        if (active == null || targetTag !in active.profileTags.values || targetTag in groupTags) {
            throw healthError(HealthProbeErrorCode.UNSUPPORTED, "当前配置没有对应的单节点探活目标")
        }
        val target = healthTarget(url ?: active.settings.testUrl)
        val response = withContext(Dispatchers.IO) {
            try {
                api.healthDelay(targetTag, target, timeoutMs ?: active.settings.testTimeoutMs)
            } catch (e: Exception) {
                if (!isDelayTimeoutFailure(e)) throw healthError(HealthProbeErrorCode.ENGINE_API_ERROR, "Mihomo 探活接口异常")
                HealthProbeResponse(0, 0)
            }
        }
        if (stopping || client !== api || session !== active || generation != snapshot) {
            throw healthError(HealthProbeErrorCode.PROBE_REQUEST_SUPERSEDED, "探活期间连接发生变化")
        }
        val delay = response.checkedDelay()
        val sample = EngineDelay(targetTag, delayMs = delay, timeSeconds = System.currentTimeMillis() / 1000)
        emit(EngineEvent.Delays(mapOf(targetTag to sample), snapshot))
        return delay
    }

    override suspend fun urlTest(targetTag: String, url: String?, timeoutMs: Int?) {
        val generationSnapshot = generation
        // 1.0.16 Mihomo API 异常不吞成 delay=0：Clash API 客户端缺失/异常必须抛错（服务层按结构化
        // 错误码归因为环境问题跳过），只有 Clash API 明确返回 504/408（测速超时）才算节点测速失败。
        val api = client ?: throw EngineException(
            HealthProbeErrorCode.encode(HealthProbeErrorCode.ENGINE_API_ERROR, "Mihomo Clash API 客户端未连接，无法 URL 测速"),
        )
        val testUrl = url?.takeIf { it.isNotBlank() } ?: settings.testUrl.ifBlank { DEFAULT_TEST_URL }
        val timeout = (timeoutMs ?: settings.testTimeoutMs).coerceIn(1000, 30000)
        val nowSeconds = System.currentTimeMillis() / 1000
        withContext(Dispatchers.IO) {
            if (targetTag in groupTags) {
                val delays = try {
                    api.groupDelay(targetTag, testUrl, timeout)
                } catch (t: Throwable) {
                    warnTelemetry(t)
                    if (!isDelayTimeoutFailure(t)) throw apiError(t)
                    emptyMap()
                }
                if (generationSnapshot != generation) return@withContext
                if (delays.isNotEmpty()) {
                    emit(
                        EngineEvent.Delays(
                            delays.mapValues { (tag, delayMs) ->
                                EngineDelay(tag = tag, type = "", delayMs = delayMs, timeSeconds = nowSeconds)
                            },
                            generationSnapshot,
                        ),
                    )
                } else {
                    emit(
                        EngineEvent.Delays(
                            mapOf(targetTag to EngineDelay(tag = targetTag, type = "", delayMs = 0, timeSeconds = nowSeconds)),
                            generationSnapshot,
                        ),
                    )
                }
            } else {
                val delayMs = try {
                    api.delay(targetTag, testUrl, timeout)
                } catch (t: Throwable) {
                    warnTelemetry(t)
                    if (!isDelayTimeoutFailure(t)) throw apiError(t)
                    0
                }
                if (generationSnapshot != generation) return@withContext
                emit(
                    EngineEvent.Delays(
                        mapOf(targetTag to EngineDelay(tag = targetTag, type = "", delayMs = delayMs, timeSeconds = nowSeconds)),
                        generationSnapshot,
                    ),
                )
            }
        }
    }

    /** 1.0.16 只有 Clash API 504/408（测速超时/无响应）才算节点测速失败；其它异常都是 API 异常。 */
    private fun isDelayTimeoutFailure(t: Throwable): Boolean =
        t is ClashApiException && (t.status == 504 || t.status == 408)

    private fun apiError(t: Throwable): EngineException = EngineException(
        HealthProbeErrorCode.encode(
            HealthProbeErrorCode.ENGINE_API_ERROR,
            "Mihomo Clash API 异常：${LogRedactor.redact(t.message ?: t.javaClass.simpleName)}",
        ),
        t,
    )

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

    private fun startKernel(newSession: EngineSession, reuseTunFd: Int = 0) {
        val engineHost = host ?: throw IllegalStateException("Mihomo 引擎尚未附加 EngineHost")
        // 每次内核启动都是新会话：清掉上一会话的连接/出站累计，避免 stop 后残留累计到下一次会话。
        connectionTotals.clear()
        outboundCumulative.clear()
        val tunRequest = MihomoSession.buildTunRequest(newSession.settings)
        val reuse = reuseTunFd > 0 && tunRequest != null
        val fd = if (reuse) reuseTunFd else if (tunRequest != null) engineHost.openTun(tunRequest) else 0
        tunFd = fd
        EngineTrace.step("mihomo", if (reuse) "reuseTun" else "openTun done", "fd=$fd")
        if (tunRequest != null && fd <= 0) {
            throw IllegalStateException("Mihomo 创建 TUN 失败（fd=$fd）")
        }
        val controller = MihomoSession.newController(random)
        controllerAddress = controller.address
        val homeDir = File(newSession.workingDir, "mihomo").apply { mkdirs() }.absolutePath
        EngineTrace.step("mihomo", "native start before", "fd=$fd controller=${controller.address}")
        val error = bridge.start(
            newSession.config, fd, homeDir, controller.address, controller.secret,
            MihomoAppRoutes(engineHost, ::emitPinned),
        )
        EngineTrace.step("mihomo", "native start after", "error=${error ?: "null"}")
        if (!error.isNullOrBlank()) {
            val stopError = runCatching { bridge.stop() }.getOrElse { t ->
                t.message ?: t.javaClass.name
            }
            if (!reuse) {
                if (tunRequest != null && fd > 0) runCatching { engineHost.closeTun() }
                tunFd = 0
            }
            val stopDetail = if (!stopError.isNullOrBlank()) "；停止清理未完成（端口可能仍被占用）：${stopError.trim()}" else ""
            throw IllegalStateException("Mihomo 启动失败：${error.trim()}$stopDetail")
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
        } else {
            emitPinned(
                EngineLogLevel.INFO,
                "Mihomo 规则/直连模式已生效：mode=${if (newSession.config.contains(Regex("(?m)^\\s*mode\\s*:\\s*[\"']?direct"))) "direct" else "rule"} finalTag=${newSession.finalTag.ifBlank { "DIRECT" }}",
            )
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
        Regex("""(?m)^\s*mode\s*:\s*["']?global["']?\s*(?:#.*)?$""").containsMatchIn(config) ||
            // 1.0.11：Mihomo 所有模式统一写 mode: rule；global 以安全规则 + MATCH,GLOBAL 表达，
            // 仍需启动时 PUT /proxies/GLOBAL 落地选中节点（显式 GLOBAL 组首项为 finalTag）。
            Regex("""(?m)^\s*-\s*["']?MATCH,GLOBAL["']?\s*(?:#.*)?$""").containsMatchIn(config)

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

    private suspend fun stopKernelOnly(closeTun: Boolean = true) {
        EngineTrace.step("mihomo", "stopKernelOnly begin", "tunFd=$tunFd closeTun=$closeTun")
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
            t.message ?: t.javaClass.name
        }
        EngineTrace.step("mihomo", "native stop after", "error=${stopError ?: "null"}")
        if (!stopError.isNullOrBlank()) {
            // 1.0.12：停机后端口/controller 未全部释放必须显式报错，不能只留在 trace 里。
            EngineTrace.error("mihomo", "native stop incomplete", "error=${stopError.trim()}")
            emitPinned(EngineLogLevel.ERROR, "Mihomo 停止未完成，监听端口可能仍被占用：${stopError.trim()}")
        }
        val engineHost = host
        if (closeTun && tunFd > 0) {
            EngineTrace.step("mihomo", "closeTun before", "tunFd=$tunFd")
            runCatching { engineHost?.closeTun() }
            EngineTrace.step("mihomo", "closeTun after")
            tunFd = 0
        }
        controllerAddress = ""
        connectionTotals.clear()
        outboundCumulative.clear()
        lastUploadBps = 0L
        lastDownloadBps = 0L
        trafficStreamActive = false
        lastUploadTotal = 0L
        lastDownloadTotal = 0L
        lastMemory = 0L
        lastConnectionCount = 0
    }

    // ===================== Clash API 遥测 =====================

    private fun startTelemetry(api: ClashApiClient) {
        telemetryJob?.cancel()
        val logSettings = settings
        // 新会话/新内核实例：轮询退避与事件去重状态归零，避免上一次会话的退避/残留唤醒影响新会话。
        connectionsPollPolicy.reset()
        proxiesPollPolicy.reset()
        connectionsBackoffLoggedMax = false
        proxiesBackoffLoggedMax = false
        lastProxiesSnapshot = null
        telemetryJob = scope.launch {
            launch { trafficLoop(api) }
            launch { logsLoop(api, logSettings) }
            launch { connectionsLoop(api) }
            launch { proxiesLoop(api) }
        }
    }

    private suspend fun trafficLoop(api: ClashApiClient) = coroutineScope {
        while (currentCoroutineContext().isActive && !stopping) {
            if (host?.isInteractive() != true) {
                // Native v1.19.36 always pushes /traffic every second. Unsubscribe while asleep;
                // the existing ten-second /connections snapshots provide totals and average rates.
                delay(trafficPowerCheckMs)
                continue
            }
            val stream = api.trafficStream()
            val reader = launch {
                try {
                    stream.read { line ->
                        val sample = ClashApiParser.parseTrafficLine(line) ?: return@read
                        trafficStreamActive = true
                        lastUploadBps = sample.up
                        lastDownloadBps = sample.down
                        if (sample.up > 0L || sample.down > 0L) {
                            connectionsPollPolicy.onActivity()
                            proxiesPollPolicy.onActivity()
                            connectionsPollWakeup.trySend(Unit)
                            proxiesPollWakeup.trySend(Unit)
                        }
                        emitTraffic()
                    }
                } catch (t: Throwable) {
                    if (!stopping && currentCoroutineContext().isActive && host?.isInteractive() == true) warnTelemetry(t)
                }
            }
            try {
                while (reader.isActive && !stopping && host?.isInteractive() == true) {
                    withTimeoutOrNull(trafficPowerCheckMs) { reader.join() }
                }
            } finally {
                withContext(NonCancellable) {
                    stream.close()
                    reader.cancelAndJoin()
                }
                trafficStreamActive = false
                // Do not retain a one-second pre-sleep speed. The next snapshot supplies an average;
                // on wake that average remains until the first fresh native traffic sample arrives.
                lastUploadBps = 0L
                lastDownloadBps = 0L
            }
            if (stopping) return@coroutineScope
            delay(RECONNECT_DELAY_MS)
        }
    }

    private suspend fun logsLoop(api: ClashApiClient, logSettings: AppSettings) {
        val level = when (logSettings.logLevel) {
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
                                    message = LogRedactor.redact(NetworkLogClassifier.classify(parsed.payload, logSettings.routeMode)),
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
        val averageRate = MihomoSnapshotTrafficRate()
        while (currentCoroutineContext().isActive && !stopping) {
            var nextDelayMs = connectionsPollPolicy.currentIntervalMs
            // 1.0.15 #1-B：取数前捕获代次快照。本批 /connections 累计值只属于该代次；
            // 采样期间代次被推进（reload/stop/切内核）时，整批丢弃——
            // 绝不在 emit 时现读 generation 给旧代次数据盖新戳。
            val generationSnapshot = engineGeneration
            try {
                val previousUploadTotal = lastUploadTotal
                val previousDownloadTotal = lastDownloadTotal
                val previousConnectionCount = lastConnectionCount
                val snapshot = api.connections()
                if (generationSnapshot != engineGeneration) {
                    // 旧代次批次：不更新任何累计/总流量、不 emit；下轮按新代次重新取数。
                    awaitNextConnectionsPoll(nextDelayMs)
                    continue
                }
                lastUploadTotal = snapshot.uploadTotal
                lastDownloadTotal = snapshot.downloadTotal
                lastMemory = snapshot.memory
                lastConnectionCount = snapshot.connections.size
                val average = averageRate.sample(snapshot.uploadTotal, snapshot.downloadTotal, monotonicNanos())
                if (!trafficStreamActive || host?.isInteractive() != true) {
                    lastUploadBps = average.first
                    lastDownloadBps = average.second
                }
                emit(EngineEvent.Connections(reset = true, upsert = snapshot.connections))
                val changedTags = LinkedHashSet<String>()
                val activeIds = HashSet<String>()
                for (connection in snapshot.connections) {
                    val id = connection.id
                    if (id.isBlank()) continue
                    activeIds += id
                    val targets = (if (connection.chain.isEmpty()) listOf(connection.outbound) else connection.chain)
                        .filter { it.isNotBlank() }
                    if (targets.isEmpty()) continue
                    val up = connection.uploadTotal.coerceAtLeast(0L)
                    val down = connection.downloadTotal.coerceAtLeast(0L)
                    val prev = connectionTotals[id]
                    val du = when {
                        prev == null -> up
                        up >= prev.first -> up - prev.first
                        else -> up
                    }
                    val dd = when {
                        prev == null -> down
                        down >= prev.second -> down - prev.second
                        else -> down
                    }
                    connectionTotals[id] = Pair(up, down)
                    if (du == 0L && dd == 0L) continue
                    for (tag in targets) {
                        val old = outboundCumulative[tag] ?: Pair(0L, 0L)
                        outboundCumulative[tag] = Pair(old.first + du, old.second + dd)
                        changedTags += tag
                    }
                }
                // 已消失的连接：保留累计值（最终字节可能在下一次 poll 前丢失，属 /connections 快照语义）。
                connectionTotals.keys.retainAll(activeIds)
                // emit 前复检同代：处理期间代次被推进则整批丢弃，不 emit 任何 OutboundTraffic。
                if (generationSnapshot != engineGeneration) {
                    awaitNextConnectionsPoll(nextDelayMs)
                    continue
                }
                for ((tag, total) in outboundCumulative) {
                    emit(
                        EngineEvent.OutboundTraffic(
                            tag = tag,
                            uplinkTotal = total.first,
                            downloadTotal = total.second,
                            generation = generationSnapshot,
                        ),
                    )
                }
                emitTraffic()
                // 流量增量（会话总量/连接字节变化）或连接数变化：立即恢复基础间隔；否则逐步退避。
                val trafficChanged = snapshot.uploadTotal != previousUploadTotal ||
                    snapshot.downloadTotal != previousDownloadTotal ||
                    changedTags.isNotEmpty()
                val stateChanged = snapshot.connections.size != previousConnectionCount
                if (trafficChanged || stateChanged) {
                    nextDelayMs = connectionsPollPolicy.onActivity()
                    proxiesPollPolicy.onActivity()
                    proxiesPollWakeup.trySend(Unit)
                } else {
                    nextDelayMs = connectionsPollPolicy.onIdle()
                }
            } catch (t: Throwable) {
                if (stopping || !currentCoroutineContext().isActive) return
                warnTelemetry(t)
                // 轮询失败按「状态变化」处理：立刻回基础间隔，尽快发现恢复/内核失败，不被退避拖慢。
                nextDelayMs = connectionsPollPolicy.onActivity()
                proxiesPollPolicy.onActivity()
            }
            if (stopping) return
            awaitNextConnectionsPoll(nextDelayMs)
        }
    }

    /** 连接轮询等待：流量流报告有流量时立即唤醒；否则按退避后的间隔等待（不持 WakeLock）。 */
    private suspend fun awaitNextConnectionsPoll(nextDelayMs: Long) {
        if (stopping) return
        if (host?.isInteractive() != true) {
            delay(connectionsPollPolicy.intervalForPower(false))
            return
        }
        logConnectionsBackoff(nextDelayMs)
        if (withTimeoutOrNull(nextDelayMs) { connectionsPollWakeup.receive() } != null) {
            connectionsPollPolicy.onActivity()
            proxiesPollPolicy.onActivity()
        }
    }

    private suspend fun proxiesLoop(api: ClashApiClient) {
        while (currentCoroutineContext().isActive && !stopping) {
            var nextDelayMs = proxiesPollPolicy.currentIntervalMs
            try {
                val generationSnapshot = generation
                val snapshot = api.proxies()
                if (generationSnapshot != generation || !currentCoroutineContext().isActive) continue
                if (snapshot.groups.isNotEmpty()) emit(EngineEvent.Groups(snapshot.groups))
                if (snapshot.delays.isNotEmpty()) emit(EngineEvent.Delays(snapshot.delays, generationSnapshot, history = true))
                // 分组/节点/延迟有变化算状态变化，立即恢复基础间隔；完全不变才退避。
                val changed = lastProxiesSnapshot != snapshot
                lastProxiesSnapshot = snapshot
                nextDelayMs = if (changed) proxiesPollPolicy.onActivity() else proxiesPollPolicy.onIdle()
            } catch (t: Throwable) {
                if (stopping || !currentCoroutineContext().isActive) return
                warnTelemetry(t)
                nextDelayMs = proxiesPollPolicy.onActivity()
            }
            if (stopping) return
            if (host?.isInteractive() != true) {
                delay(proxiesPollPolicy.intervalForPower(false))
                continue
            }
            logProxiesBackoff(nextDelayMs)
            if (withTimeoutOrNull(nextDelayMs) { proxiesPollWakeup.receive() } != null) {
                proxiesPollPolicy.onActivity()
            }
        }
    }

    private fun logConnectionsBackoff(intervalMs: Long) {
        val capped = connectionsPollPolicy.maxIntervalMs > connectionsPollMs &&
            intervalMs >= connectionsPollPolicy.maxIntervalMs
        if (capped == connectionsBackoffLoggedMax) return
        connectionsBackoffLoggedMax = capped
        EngineTrace.step("mihomo", "connections poll backoff", "intervalMs=$intervalMs")
    }

    private fun logProxiesBackoff(intervalMs: Long) {
        val capped = proxiesPollPolicy.maxIntervalMs > proxiesPollMs &&
            intervalMs >= proxiesPollPolicy.maxIntervalMs
        if (capped == proxiesBackoffLoggedMax) return
        proxiesBackoffLoggedMax = capped
        EngineTrace.step("mihomo", "proxies poll backoff", "intervalMs=$intervalMs")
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

    /**
     * start/reload 后校验配置要求的本地入站端口确实在监听。
     *
     * 同端口切换 lanShare 时预检会跳过探测；若新监听实际绑定失败，mihomo 只写自身日志仍返回成功，
     * 这里做真实后验，失败抛错走回滚恢复旧会话。
     *
     * 1.0.16 #5c：localMixedEnabled=true 时**必须**从配置里解析到 `mixed-port` 且等于
     * `settings.localSocksPort`；配置缺失/不一致直接报失败（不再用「配置里读不到端口就跳过」假报已连接，
     * 也不是子串匹配，而是解析 YAML 顶层字段）。
     *
     * 判定见 [LocalListenVerifier]：/proc/net/tcp(6) 可读时按 LISTEN + 地址范围（lanShare 要求通配）
     * + 属主判定；读不到（Android 权限/格式差异）时回退 loopback TCP connect，不因读不到 /proc
     * 误判绑定失败。1.0.16 #34：lanShare + /proc 不可读的兜底通过**不是**通配已校验
     * （`wildcardVerified=false`），trace 也要如实写 unverified，不得写 "verified"。
     * UDP（mixed 同端口也监听）只做 trace 参考记录，不参与回滚判定。
     */
    private fun verifyReloadLocalMixedListening(session: EngineSession) {
        if (!session.settings.localMixedEnabled) {
            // 1.0.16 第三轮：本地入站关闭时清掉可能残留的「通配监听未校验」横幅。
            emit(EngineEvent.Warning(null))
            return
        }
        val expectedPort = session.settings.localSocksPort
        val declaredPort = configuredLocalPort(session.config)
        if (declaredPort == null || declaredPort != expectedPort) {
            throw IllegalStateException(
                "Mihomo 配置未声明本地 mixed 入站（localMixedEnabled=true，期望端口 $expectedPort，" +
                    "配置解析=${declaredPort ?: "无"}）：本地入站后验失败，不报已连接",
            )
        }
        val port = expectedPort
        // lanShare 开启时内核监听通配地址（Mihomo bind-address="*" / 0.0.0.0），否则仅 127.0.0.1。
        val requireWildcard = session.settings.lanShareEnabled
        val result = listenVerifier.verify(port, requireWildcard, LOCAL_LISTEN_VERIFY_TIMEOUT_MS)
        if (!result.ok) {
            throw IllegalStateException(
                "Mihomo reload 后本地入站${if (requireWildcard) "通配地址" else " 127.0.0.1"}:$port 未在监听" +
                    "（绑定失败，端口可能被占用）：${result.detail}",
            )
        }
        if (requireWildcard && !result.wildcardVerified) {
            // /proc 不可读、回退 loopback connect 通过：不能报告成已校验通配（1.0.16 #34）。
            EngineTrace.step(
                "mihomo",
                "local mixed listener unverified fallback (lanShare wildcard not confirmed)",
                "port=$port requireWildcard=$requireWildcard path=${result.path} detail=${result.detail}",
            )
            // 1.0.16 #7：三核统一明确提示「通配监听未校验」（不只写 trace，还要有可见 WARN）。
            emitPinned(
                EngineLogLevel.WARN,
                "本地混合入站监听后验：/proc 不可读，仅回退 127.0.0.1:$port 连接成功，" +
                    "通配监听未校验（lanShare 要求的 0.0.0.0/:: 未确认，局域网设备可能连不上）",
            )
            // 1.0.16 第三轮：UI 应用内横幅必须明示（不只日志 WARN）。
            emit(EngineEvent.Warning(com.yuybox.app.engine.LocalMixedPostcheck.LAN_SHARE_WILDCARD_UNVERIFIED_BANNER))
        } else {
            EngineTrace.step(
                "mihomo",
                "local mixed listener verified",
                "port=$port requireWildcard=$requireWildcard path=${result.path} detail=${result.detail}",
            )
            // 通配监听已校验/无需通配：清除之前可能显示的「未校验」横幅。
            emit(EngineEvent.Warning(null))
        }
        // UDP 只做参考记录：/proc/net/udp(6) 可能不可读、UDP 无 connect 兜底，失败不触发回滚。
        val wildcardUdp = runCatching { listenVerifier.observeWildcardUdpBound(port) }.getOrNull()
        if (wildcardUdp != null) {
            EngineTrace.step("mihomo", "local mixed udp listener observed", "port=$port wildcardUdp=$wildcardUdp")
        }
    }

    /**
     * 从生成的 YAML 顶层读取 mixed/socks/http 本地监听端口（必须顶格，不能匹配 proxies 条目里
     * 嵌套的 `port: 443`，否则会把节点端口误当成本地入站声明）；未配置返回 null。
     */
    private fun configuredLocalPort(config: String): Int? {
        val patterns = listOf(
            Regex("""(?m)^mixed-port\s*:\s*["']?(\d+)["']?\s*(?:#.*)?$"""),
            Regex("""(?m)^socks-port\s*:\s*["']?(\d+)["']?\s*(?:#.*)?$"""),
            Regex("""(?m)^port\s*:\s*["']?(\d+)["']?\s*(?:#.*)?$"""),
        )
        for (p in patterns) {
            val v = p.find(config)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (v != null && v in 1..65535) return v
        }
        return null
    }

    companion object {
        private const val DEFAULT_TEST_URL = "https://www.gstatic.com/generate_204"
        private const val LOCAL_LISTEN_VERIFY_TIMEOUT_MS = 1_500L

        /**
         * 解析 /proc/net/tcp(6) 行：是否存在监听状态(0A)且本地地址为通配(00000000 / ::)、指定端口的套接字。
         * 纯函数，实现见 [LocalListenProbe.parseWildcardListener]，保留此入口兼容旧调用/测试。
         */
        internal fun parseWildcardListener(lines: List<String>, port: Int): Boolean =
            LocalListenProbe.parseWildcardListener(lines, port)
        private const val API_READY_TIMEOUT_MS = 8000L
        private const val RECONNECT_DELAY_MS = 1000L
        private const val TELEMETRY_WARN_INTERVAL_MS = 30_000L
    }
}

/** Per-session /connections average, using a monotonic clock rather than wall-clock timestamps. */
internal class MihomoSnapshotTrafficRate {
    private var previous: Triple<Long, Long, Long>? = null

    fun sample(upload: Long, download: Long, nowNanos: Long): Pair<Long, Long> {
        val old = previous
        previous = Triple(upload, download, nowNanos)
        if (old == null || nowNanos <= old.third || upload < old.first || download < old.second ||
            upload < 0L || download < 0L || old.first < 0L || old.second < 0L
        ) return 0L to 0L
        val elapsed = nowNanos - old.third
        if (elapsed <= 0L) return 0L to 0L
        fun rate(delta: Long): Long = (delta.toDouble() * 1_000_000_000.0 / elapsed)
            .coerceAtMost(Long.MAX_VALUE.toDouble()).toLong()
        return rate(upload - old.first) to rate(download - old.second)
    }
}
