package com.yuybox.app.engine.singbox

import android.os.Build
import android.util.Log
import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.Engine
import com.yuybox.app.engine.EngineDelay
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineGenerationSource
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLog
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.HealthProbeResponse
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.HostInterfaceType
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.TunRequest
import com.yuybox.app.engine.healthError
import com.yuybox.app.engine.healthTarget
import com.yuybox.app.engine.withIpv6Capture
import com.yuybox.app.logging.EngineTrace
import com.yuybox.app.logging.NetworkLogClassifier
import com.yuybox.app.service.HealthProbeErrorCode
import com.yuybox.app.sub.RuleSetCache
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.ServiceMode
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Connection
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification as LibboxNotification
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * sing-box 命令服务的最小生命周期接口：生产由 libbox [CommandServer] 实现，
 * JVM 单测可注入 fake（不加载 native 库）验证 start / reload / 全重启回滚。
 */
internal interface SingBoxCommandServer {
    fun start()
    fun startOrReloadService(config: String)
    fun closeService()
    fun close()
    fun updateWIFIState()
    fun probeHealth(tag: String, url: String, timeoutMs: Int): HealthProbeResponse
}

/** 创建 CommandServer 的 seam（生产 = Libbox.newCommandServer，单测 = fake）。 */
internal interface SingBoxBridge {
    fun newCommandServer(handler: CommandServerHandler, platform: PlatformInterface): SingBoxCommandServer
}

private object LibboxSingBoxBridge : SingBoxBridge {
    override fun newCommandServer(
        handler: CommandServerHandler,
        platform: PlatformInterface,
    ): SingBoxCommandServer {
        val server = Libbox.newCommandServer(handler, platform)
        return object : SingBoxCommandServer {
            override fun probeHealth(tag: String, url: String, timeoutMs: Int): HealthProbeResponse {
                val response = server.probeHealth(tag, url, timeoutMs)
                return HealthProbeResponse(response.status, response.delay)
            }

            override fun start() {
                server.start()
            }

            override fun startOrReloadService(config: String) {
                server.startOrReloadService(config, OverrideOptions())
            }

            override fun closeService() {
                server.closeService()
            }

            override fun close() {
                server.close()
            }

            override fun updateWIFIState() {
                server.updateWIFIState()
            }
        }
    }
}

/**
 * sing-box 引擎：把原先 YuyVpnService 里的 libbox 会话/命令/遥测/日志/流量/连接/延迟/TUN 回调
 * 全部迁入本类。Android VpnService 能力通过 [EngineHost] 访问，不直接触碰 ServiceState。
 *
 * 线程约定：
 * - libbox 回调（TUN/protect/接口/日志/连接）来自内核线程，只做轻量转换后 trySend 事件，
 *   绝不调用服务 sessionMutex；
 * - CommandClient 断线只重连遥测（[ensureClientConnectedLocked]），绝不触发内核 reload。
 */
class SingBoxEngine internal constructor(
    private val bridge: SingBoxBridge = LibboxSingBoxBridge,
    /**
     * 本地 mixed 入站后验钩子：null = 生产走 [LocalMixedPostcheck] 真实探测；
     * JVM 单测注入 fake 记录/模拟后验结果（不依赖真实 /proc 与端口）。
     */
    private val localMixedVerify: ((AppSettings, String) -> Unit)? = null,
) : Engine, PlatformInterface, CommandServerHandler {
    override val id: KernelEngine = KernelEngine.SING_BOX

    override val version: String
        get() = SingBoxFactory.version

    override val format: ConfigFormat = ConfigFormat.SING_BOX_JSON

    private val eventChannel = Channel<EngineEvent>(Channel.UNLIMITED)
    override val events: Flow<EngineEvent> = eventChannel.receiveAsFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clientMutex = Mutex()

    @Volatile
    private var host: EngineHost? = null

    @Volatile
    private var session: EngineSession? = null

    @Volatile
    private var currentSettings: AppSettings = AppSettings()

    @Volatile
    private var stopping = false

    @Volatile
    private var commandServer: SingBoxCommandServer? = null

    private val connectionTotals = LinkedHashMap<String, Pair<Long, Long>>()
    private val outboundCumulative = LinkedHashMap<String, Pair<Long, Long>>()
    @Volatile
    private var engineGeneration: Long = 0L

    override val generation: Long get() = engineGeneration

    override fun advanceGeneration(): Long {
        engineGeneration = EngineGenerationSource.next()
        return engineGeneration
    }

    @Volatile
    private var commandClient: CommandClient? = null

    @Volatile
    private var clientConnected = false
    private val clientEpoch = AtomicInteger(0)
    private val logSeq = AtomicLong(0L)

    @Volatile
    private var reconnectJob: Job? = null
    private var telemetryPowerJob: Job? = null
    private val telemetryPower = SingBoxTelemetryPowerPolicy()

    @Volatile
    private var libboxListener: InterfaceUpdateListener? = null

    @Volatile
    private var hostListener: DefaultInterfaceListener? = null


    private fun emit(event: EngineEvent) {
        eventChannel.trySend(event)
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
        RuleSetCache(File(session.workingDir)).checkConfig(session.config)
        stopping = false
        clearTrafficBaselines()
        this.host = host
        this.session = session
        this.currentSettings = session.settings
        EngineTrace.step("singbox", "start begin", "mode=${session.settings.serviceMode}")
        try {
            val server = commandServer ?: run {
                EngineTrace.step("singbox", "native newCommandServer before")
                val created = bridge.newCommandServer(this, this)
                try {
                    EngineTrace.step("singbox", "native commandServer.start before")
                    created.start()
                    EngineTrace.step("singbox", "native commandServer.start ok")
                } catch (t: Throwable) {
                    EngineTrace.error("singbox", "native commandServer.start failed", "reason=${t.message ?: t.javaClass.name}")
                    runCatching { created.close() }
                    throw t
                }
                commandServer = created
                created
            }
            EngineTrace.step("singbox", "native startOrReloadService before")
            // 先启动/重载服务，再订阅 CommandClient；服务未就绪就 connect 会得到
            // "get default log level: invalid argument" 并触发一轮无效重连。
            server.startOrReloadService(session.config)
            EngineTrace.step("singbox", "native startOrReloadService ok")
            // 27：统一本地 mixed 入站监听后验；失败抛错由 catch 回滚，不报已连接。
            // 1.0.16 #7：lanShare + /proc 不可读回退 loopback connect 时写 trace + WARN「通配监听未校验」。
            // 1.0.16 #5c：配置缺失本地入站直接失败（不跳过），见 LocalMixedPostcheck。
            verifyLocalMixed(session.settings, session.config)
            ensureClientConnected()
            startTelemetryPowerMonitor()
        } catch (t: Throwable) {
            EngineTrace.error("singbox", "native startOrReloadService failed", "reason=${t.message ?: t.javaClass.name}")
            // 27：start 失败必须回滚已部分启动的 server / TUN / session，恢复到未启动状态（stop 后可再 start）。
            rollbackFailedStart(host = host, reason = t.message ?: t.javaClass.name)
            throw t
        }
    }

    private fun verifyLocalMixed(settings: AppSettings, config: String?) {
        val hook = localMixedVerify
        if (hook != null) {
            hook(settings, config.orEmpty())
            return
        }
        val outcome = com.yuybox.app.engine.LocalMixedPostcheck.verifyOrThrow("singbox", settings, config) { message ->
            emitPinnedLog(EngineLogLevel.WARN, message)
        }
        // 1.0.16 第三轮：lanShare 通配监听未校验必须显示应用内横幅（不只写日志 WARN）；通过/无需校验时清除。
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

    /** JVM 单测断言用：当前已附加的会话（全重启回滚后应仍为旧会话）。 */
    internal fun attachedSessionForTest(): EngineSession? = session

    /** JVM 单测断言用：当前生效设置（全重启回滚后应恢复到旧设置）。 */
    internal fun currentSettingsForTest(): AppSettings = currentSettings

    /** 27：start 失败回滚（关闭半启动的 service/server，关 TUN，清会话字段）。 */
    private fun rollbackFailedStart(host: EngineHost?, reason: String) {
        telemetryPowerJob?.cancel()
        telemetryPowerJob = null
        telemetryPower.reset()
        runCatching { commandServer?.closeService() }
        runCatching { commandServer?.close() }
        commandServer = null
        retireClient()
        commandClient = null
        clientConnected = false
        clearTrafficBaselines()
        this.host = null
        this.session = null
        this.stopping = true
        runCatching { host?.closeTun() }
        emitPinnedLog(EngineLogLevel.ERROR, "sing-box start failed and rolled back: $reason")
    }

    override suspend fun reload(session: EngineSession) {
        val server = commandServer ?: throw IllegalStateException("sing-box 内核尚未启动")
        EngineTrace.step("singbox", "reload begin")
        val previous = this.session
        try {
            RuleSetCache(File(session.workingDir)).checkConfig(session.config)
        } catch (e: Exception) {
            throw com.yuybox.app.engine.EngineReloadException(
                e.message ?: "规则集校验失败，未重载", e, oldConfigRestored = previous != null,
            )
        }
        if (previous != null) {
            // 27：VPN <-> 仅代理 模式切换必须全重启（关闭旧服务重建内核服务），不能只热换配置。
            if (previous.settings.serviceMode != session.settings.serviceMode) {
                EngineTrace.step(
                    "singbox",
                    "reload full restart (service mode changed)",
                    "${previous.settings.serviceMode} -> ${session.settings.serviceMode}",
                )
                emitPinnedLog(
                    EngineLogLevel.INFO,
                    "sing-box service mode changed (${previous.settings.serviceMode} -> ${session.settings.serviceMode}): full restart",
                )
                retireClient()
                clientConnected = false
                runCatching { server.closeService() }
                clearTrafficBaselines()
                this.session = session
                this.currentSettings = session.settings
                try {
                    server.startOrReloadService(session.config)
                    verifyLocalMixed(session.settings, session.config)
                } catch (t: Throwable) {
                    EngineTrace.error("singbox", "native full restart failed", "reason=${t.message ?: t.javaClass.name}")
                    // 1.0.16 #5d：全重启已经 closeService 掉旧内核；只回滚 session/settings 字段会让
                    // 旧配置实际不在运行（VPN↔代理切换后既无新内核也无旧内核，且服务层误以为已恢复）。
                    // 参照 Xray/Mihomo 的回滚模式：这里必须真正把旧内核重新拉起来（VPN 模式由 libbox
                    // 回调经 host.openTun 重建 TUN），状态与字段一并回滚；恢复失败则明确失败不假成功。
                    val restoreError = runCatching {
                        runCatching { server.closeService() }
                        retireClient()
                        clientConnected = false
                        this.session = previous
                        this.currentSettings = previous.settings
                        RuleSetCache(File(previous.workingDir)).checkConfig(previous.config)
                        server.startOrReloadService(previous.config)
                        // 1.0.16 第三轮：恢复旧内核成功后同样做本地 mixed 入站监听后验；
                        // 失败按「旧配置恢复失败」处理并明确报错，不能只凭 startOrReloadService 未抛错就报已恢复。
                        verifyLocalMixed(previous.settings, previous.config)
                    }.exceptionOrNull()
                    if (restoreError != null) {
                        EngineTrace.error(
                            "singbox",
                            "native full restart restore failed",
                            "reason=${restoreError.message ?: restoreError.javaClass.name}",
                        )
                        // 旧配置也恢复不了：清掉半状态（关闭 commandServer），交给服务层按失败处理，
                        // 绝不再对外表现成「旧配置仍在运行」。
                        runCatching { server.closeService() }
                        runCatching { server.close() }
                        commandServer = null
                        retireClient()
                        clearTrafficBaselines()
                        this.session = null
                        val newReason = t.message ?: t.javaClass.name
                        val restoreReason = restoreError.message ?: restoreError.javaClass.name
                        emitPinnedLog(
                            EngineLogLevel.ERROR,
                            "sing-box 全重启失败且旧配置恢复失败：$newReason；恢复旧配置失败：$restoreReason",
                        )
                        throw IllegalStateException(
                            "sing-box 全重启失败：$newReason；旧配置恢复失败：$restoreReason",
                            t,
                        )
                    }
                    emitPinnedLog(
                        EngineLogLevel.WARN,
                        "sing-box 全重启失败，已重新启动旧内核恢复旧配置：${t.message ?: t.javaClass.name}",
                    )
                    ensureClientConnected()
                    throw com.yuybox.app.engine.EngineReloadException(
                        "sing-box 全重启失败，已恢复旧配置：${t.message ?: t.javaClass.name}",
                        t,
                        oldConfigRestored = true,
                    )
                }
                ensureClientConnected()
                return
            }
            if (previous.settings.serviceMode == ServiceMode.VPN && session.settings.serviceMode == ServiceMode.VPN &&
                com.yuybox.app.engine.TunFingerprint.singBox(previous.settings) !=
                    com.yuybox.app.engine.TunFingerprint.singBox(session.settings)
            ) {
                val msg = "TUN 参数已变化（MTU/IPv6/分应用/DNS/路由等），保留旧 TUN 无法生效；本次 reload 已拒绝，旧配置继续运行。请断开后重新连接以重建 TUN"
                emitPinnedLog(EngineLogLevel.ERROR, msg)
                throw com.yuybox.app.engine.EngineReloadException(msg, oldConfigRestored = true)
            }
        }
        this.session = session
        this.currentSettings = session.settings
        // 主动 retire 旧 client（递增 epoch），旧 client 的 disconnected 回调不会再触发重连。
        retireClient()
        clientConnected = false
        try {
            EngineTrace.step("singbox", "native reload startOrReloadService before")
            server.startOrReloadService(session.config)
            EngineTrace.step("singbox", "native reload startOrReloadService ok")
            // 内核 reload/重启后连接与出站累计从 0 重新开始；清掉旧会话累计避免重复计入。
            clearTrafficBaselines()
            // 27：reload 后同样做本地 mixed 入站监听后验，失败抛错由服务层回滚旧配置。
            verifyLocalMixed(session.settings, session.config)
        } catch (t: Throwable) {
            EngineTrace.error("singbox", "native reload failed", "reason=${t.message ?: t.javaClass.name}")
            // 失败时本引擎状态回到旧会话；由服务决定是否调用 reload(old) 恢复旧配置。
            this.session = previous
            previous?.let { this.currentSettings = it.settings }
            ensureClientConnected()
            throw t
        }
        // 服务已就绪：重新建立 CommandClient 遥测（服务 reload 后旧 client 已失效）。
        ensureClientConnected()
    }

    override suspend fun stop() {
        EngineTrace.step("singbox", "stop begin")
        stopping = true
        telemetryPowerJob?.cancel()
        telemetryPowerJob = null
        telemetryPower.reset()
        reconnectJob?.cancel()
        reconnectJob = null
        clientConnected = false
        libboxListener?.let { _ ->
            hostListener?.let { adapter -> runCatching { host?.closeDefaultInterfaceMonitor(adapter) } }
        }
        libboxListener = null
        hostListener = null
        EngineTrace.step("singbox", "native closeService before")
        val closeServiceError = runCatching { commandServer?.closeService() }.exceptionOrNull()
        EngineTrace.step("singbox", "native closeService after", "error=${closeServiceError?.message ?: "null"}")
        retireClient()
        EngineTrace.step("singbox", "native commandServer.close before")
        val closeError = runCatching { commandServer?.close() }.exceptionOrNull()
        EngineTrace.step("singbox", "native commandServer.close after", "error=${closeError?.message ?: "null"}")
        commandClient = null
        commandServer = null
        clearTrafficBaselines()
        val h = host
        host = null
        session = null
        runCatching { h?.closeTun() }
        // 27：stop 后可再 start：不关闭事件通道/协程作用域（仅在服务销毁时整体丢弃本引擎实例）。
        EngineTrace.step("singbox", "stop ok")
    }

    override suspend fun selectOutbound(groupTag: String, outboundTag: String) {
        withContext(Dispatchers.IO) { requireClient().selectOutbound(groupTag, outboundTag) }
    }

    override suspend fun urlTestForHealth(targetTag: String, url: String?, timeoutMs: Int?): Int {
        val snapshot = generation
        val server = commandServer ?: throw healthError(HealthProbeErrorCode.ENGINE_NOT_RUNNING, "sing-box 未连接")
        val active = session
        if (active == null || targetTag !in active.profileTags.values) {
            throw healthError(HealthProbeErrorCode.UNSUPPORTED, "当前配置没有对应的单节点探活目标")
        }
        val target = healthTarget(url ?: active.settings.testUrl)
        val timeout = (timeoutMs ?: active.settings.testTimeoutMs).coerceIn(1000, 30000)
        val response = withContext(Dispatchers.IO) {
            try {
                server.probeHealth(targetTag, target, timeout)
            } catch (_: Exception) {
                throw healthError(HealthProbeErrorCode.ENGINE_API_ERROR, "sing-box 探活接口异常")
            }
        }
        if (stopping || commandServer !== server || session !== active || generation != snapshot) {
            throw healthError(HealthProbeErrorCode.PROBE_REQUEST_SUPERSEDED, "探活期间连接发生变化")
        }
        val delay = response.checkedDelay()
        val sample = EngineDelay(targetTag, delayMs = delay, timeSeconds = System.currentTimeMillis() / 1000)
        emit(EngineEvent.Delays(mapOf(targetTag to sample), snapshot))
        return delay
    }

    override suspend fun urlTest(targetTag: String, url: String?, timeoutMs: Int?) {
        // sing-box 1.14.12 的 CommandClient 只支持按 tag 触发（测试 URL 由配置决定），url/timeout 参数忽略。
        withContext(Dispatchers.IO) { requireClient().urlTest(targetTag) }
    }

    override suspend fun closeConnection(id: String) {
        withContext(Dispatchers.IO) { requireClient().closeConnection(id) }
    }

    override suspend fun closeConnections() {
        withContext(Dispatchers.IO) { requireClient().closeConnections() }
    }

    override suspend fun clearLogs() {
        withContext(Dispatchers.IO) { requireClient().clearLogs() }
    }

    private fun requireClient(): CommandClient =
        commandClient ?: throw IllegalStateException("sing-box 命令桥未连接")

    // ===================== CommandClient 生命周期 =====================

    /** 关闭旧 CommandClient 并递增 epoch：旧 client 触发的 disconnected 回调因 epoch 不匹配被忽略。 */
    private fun retireClient() {
        clientEpoch.incrementAndGet()
        clientConnected = false
        val old = commandClient
        commandClient = null
        if (old != null) runCatching { old.disconnect() }
    }

    /** 新内核会话/重载/停止：清空连接与出站累计基线，避免旧会话累计串入新会话。 */
    private fun clearTrafficBaselines() {
        connectionTotals.clear()
        outboundCumulative.clear()
    }

    private suspend fun createCommandClient(intervalNanos: Long): CommandClient {
        val options = CommandClientOptions()
        options.addCommand(Libbox.CommandStatus)
        options.addCommand(Libbox.CommandGroup)
        options.addCommand(Libbox.CommandLog)
        options.addCommand(Libbox.CommandConnections)
        options.addCommand(Libbox.CommandOutbounds)
        options.setStatusInterval(intervalNanos)
        val epoch = clientEpoch.incrementAndGet()
        val client = Libbox.newCommandClient(ClientHandler(epoch, session?.settings?.routeMode), options)
        try {
            client.connect()
        } catch (t: Throwable) {
            runCatching { client.disconnect() }
            throw t
        }
        return client
    }

    private suspend fun ensureClientConnected() {
        clientMutex.withLock { ensureClientConnectedLocked() }
    }

    /**
     * 重新建立 CommandClient（不触碰隧道），由 clientMutex 保护。
     * 重连前发 LogsCleared（服务保留 pinned 日志）：新 client 会重放内核缓冲，避免导出日志重复。
     * 重连失败只降级遥测，隧道继续运行。
     */
    private suspend fun ensureClientConnectedLocked(
        intervalNanos: Long = telemetryPower.intervalNanos(host?.isInteractive() != false),
    ) {
        if (commandServer == null) return
        if (clientConnected && commandClient != null) return
        val old = commandClient
        clientConnected = false
        if (old != null) {
            clientEpoch.incrementAndGet()
            runCatching { old.disconnect() }
            commandClient = null
        }
        emit(EngineEvent.LogsCleared)
        runCatching { createCommandClient(intervalNanos) }.onSuccess { client ->
            commandClient = client
            clientConnected = true
            telemetryPower.connected(intervalNanos)
            emitPinnedLog(EngineLogLevel.INFO, "command client reconnected (telemetry only; tunnel untouched)")
        }.onFailure {
            emitPinnedLog(EngineLogLevel.WARN, "command client reconnect failed: telemetry degraded, tunnel kept")
        }
    }

    /** Reconnect only the telemetry streams on a power transition; the TUN and kernel stay intact. */
    private fun startTelemetryPowerMonitor() {
        telemetryPowerJob?.cancel()
        telemetryPowerJob = scope.launch {
            while (!stopping) {
                delay(SingBoxTelemetryPowerPolicy.POWER_CHECK_INTERVAL_MS)
                clientMutex.withLock {
                    if (stopping || commandServer == null) return@withLock
                    telemetryPower.refresh(host?.isInteractive() != false, clientConnected) { interval ->
                        retireClient()
                        ensureClientConnectedLocked(interval)
                        clientConnected
                    }
                }
            }
        }
    }

    /**
     * CommandClient 断线后的自动重连。
     * 关键：这里只重连 CommandClient，绝不调用 startOrReloadService（否则 disconnected→reload 自激循环）。
     */
    private fun scheduleReconnect(message: String) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            emitPinnedLog(
                EngineLogLevel.INFO,
                "reconnect scheduled: source=disconnected, reason=${LogRedactor.redact(message).take(160)}",
            )
            var delayMs = 1000L
            repeat(MAX_RECONNECT_ATTEMPTS) {
                delay(delayMs)
                if (stopping) return@launch
                val reconnected = clientMutex.withLock {
                    if (commandServer == null) return@withLock false
                    ensureClientConnectedLocked()
                    clientConnected
                }
                if (reconnected) return@launch
                delayMs = (delayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            }
            if (!stopping) {
                emitPinnedLog(EngineLogLevel.WARN, "command client reconnect failed; telemetry degraded, tunnel kept")
            }
        }
    }

    // ===================== CommandServerHandler =====================

    override fun serviceStop() {
        if (!stopping) {
            // 1.0.16 第六轮：在 emit 时盖戳当前引擎代次（事件构造时捕获，不在服务接收时现读）。
            emit(EngineEvent.StopRequested(generation = engineGeneration))
        }
    }

    override fun serviceReload() {
        if (!stopping) emit(EngineEvent.ReloadRequested)
    }

    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()

    override fun setSystemProxyEnabled(enabled: Boolean) {
        // Android VPN 服务模式不使用系统 HTTP 代理。
    }

    override fun triggerNativeCrash() {
        // 调试接口，不对外暴露。
    }

    override fun writeDebugMessage(message: String) {
        Log.d(TAG, LogRedactor.redact(message))
    }

    override fun connectSSHAgent(): Int = -1

    // ===================== CommandClientHandler =====================

    private inner class ClientHandler(private val epoch: Int, private val routeMode: RouteMode?) : CommandClientHandler {
        override fun connected() {
            if (epoch != clientEpoch.get()) return
            clientConnected = true
            reconnectJob?.cancel()
            reconnectJob = null
            Log.i(TAG, "command client connected")
        }

        override fun disconnected(message: String) {
            val currentEpoch = clientEpoch.get()
            // 旧 client（被主动替换/重连/停止）的回调直接忽略，不打印误导性的 disconnected 告警。
            if (!CommandClientPolicy.isCurrent(epoch, currentEpoch)) {
                Log.d(TAG, "stale command client disconnected ignored: epoch=$epoch current=$currentEpoch")
                return
            }
            // 同一 epoch 的多个 stream 回调只处理一次：首个回调会把 clientConnected 置 false。
            if (!CommandClientPolicy.shouldHandleDisconnect(epoch, currentEpoch, stopping, clientConnected)) return
            clientConnected = false
            val safeMessage = LogRedactor.redact(message)
            emitPinnedLog(EngineLogLevel.WARN, "command client disconnected: message=$safeMessage")
            scheduleReconnect(safeMessage)
        }

        override fun setDefaultLogLevel(level: Int) {
            // 配置里的 log.level 已决定内核级别；本地显示阈值由设置控制。
        }

        override fun clearLogs() {
            if (epoch != clientEpoch.get()) return
            // 内核启动/reload 时会发 clearLogs 清掉它自己的旧日志；服务收到 LogsCleared 后只清非 pinned 行。
            emit(EngineEvent.LogsCleared)
        }

        override fun writeLogs(messageList: LogIterator) {
            // 27：旧 CommandClient 回调 epoch 门控（reload/stop 后旧 client 的日志不得串入新会话）。
            if (epoch != clientEpoch.get()) return
            if (!messageList.hasNext()) return
            val now = System.currentTimeMillis()
            val entries = ArrayList<EngineLog>(messageList.len().coerceAtLeast(0))
            while (messageList.hasNext()) {
                val entry = messageList.next() ?: continue
                entries += EngineLog(
                    level = EngineLogLevel.fromOrdinal(entry.getLevel()),
                    message = LogRedactor.redact(NetworkLogClassifier.classify(entry.getMessage(), routeMode)),
                    seq = logSeq.incrementAndGet(),
                    time = now,
                )
            }
            if (entries.isNotEmpty()) emit(EngineEvent.Logs(entries))
        }

        override fun writeStatus(message: StatusMessage) {
            if (epoch != clientEpoch.get()) return
            emit(
                EngineEvent.Traffic(
                    com.yuybox.app.engine.EngineTraffic(
                        uplinkBps = message.getUplink(),
                        downlinkBps = message.getDownlink(),
                        uploadTotal = message.getUplinkTotal(),
                        downloadTotal = message.getDownlinkTotal(),
                        connectionsIn = message.getConnectionsIn(),
                        connectionsOut = message.getConnectionsOut(),
                        memory = message.getMemory(),
                        goroutines = message.getGoroutines(),
                        available = message.getTrafficAvailable(),
                    ),
                ),
            )
        }

        override fun writeGroups(message: OutboundGroupIterator) {
            if (epoch != clientEpoch.get()) return
            val map = LinkedHashMap<String, com.yuybox.app.engine.EngineGroup>()
            while (message.hasNext()) {
                val group = message.next() ?: continue
                val tag = group.getTag() ?: continue
                map[tag] = com.yuybox.app.engine.EngineGroup(
                    tag = tag,
                    type = group.getType() ?: "",
                    selectedTag = group.getSelected() ?: "",
                    selectable = group.getSelectable(),
                )
            }
            emit(EngineEvent.Groups(map))
        }

        override fun writeOutbounds(message: OutboundGroupItemIterator) {
            val generationSnapshot = engineGeneration
            if (epoch != clientEpoch.get()) return
            val delays = LinkedHashMap<String, com.yuybox.app.engine.EngineDelay>()
            while (message.hasNext()) {
                val item = message.next() ?: continue
                val tag = item.getTag() ?: continue
                val time = item.getURLTestTime()
                if (time > 0) {
                    delays[tag] = com.yuybox.app.engine.EngineDelay(
                        tag = tag,
                        type = item.getType() ?: "",
                        delayMs = item.getURLTestDelay(),
                        timeSeconds = time,
                    )
                }
            }
            if (epoch != clientEpoch.get() || generationSnapshot != engineGeneration) return
            emit(EngineEvent.Delays(delays, generationSnapshot, history = true))
        }

        override fun initializeClashMode(modeList: StringIterator, currentMode: String) = Unit
        override fun updateClashMode(newMode: String) = Unit

        override fun writeConnectionEvents(events: ConnectionEvents) {
            // 旧 client（已 retire）的回调不得污染新会话的累计。
            if (epoch != clientEpoch.get()) return
            // 1.0.15 #1-B：取数（本批内核连接回调）前捕获代次快照，本批累计只属于该代次。
            // emit 前复检同代，不一致（reload/stop 推进了代次）整批丢弃——
            // 绝不在 emit 时现读 generation 给旧代次累计盖新戳。
            val generationSnapshot = engineGeneration
            val upsert = ArrayList<com.yuybox.app.engine.EngineConnection>()
            val closedIds = ArrayList<String>()
            val changedTags = LinkedHashSet<String>()
            fun account(conn: Connection) {
                // 处理期间代次被推进：旧代次字节不得写入新一代累计。
                if (generationSnapshot != engineGeneration) return
                val id = conn.getID() ?: return
                val view = conn.toView()
                val targets = (if (view.chain.isEmpty()) listOf(view.outbound) else view.chain)
                    .filter { it.isNotBlank() }
                if (targets.isEmpty()) return
                val up = view.uploadTotal.coerceAtLeast(0L)
                val down = view.downloadTotal.coerceAtLeast(0L)
                val prev = connectionTotals[id]
                val du = when {
                    prev == null -> up
                    up >= prev.first -> up - prev.first
                    else -> up // 连接计数归零/重建
                }
                val dd = when {
                    prev == null -> down
                    down >= prev.second -> down - prev.second
                    else -> down
                }
                connectionTotals[id] = Pair(up, down)
                if (du == 0L && dd == 0L) return
                for (tag in targets) {
                    val old = outboundCumulative[tag] ?: Pair(0L, 0L)
                    outboundCumulative[tag] = Pair(old.first + du, old.second + dd)
                    changedTags += tag
                }
            }
            val reset = events.getReset()
            val iterator = events.iterator()
            while (iterator.hasNext()) {
                val event = iterator.next() ?: continue
                // 处理期间代次被推进：本批已属旧代次，停止处理并整批丢弃。
                if (generationSnapshot != engineGeneration) return
                val type = event.getType()
                val connection = event.getConnection()
                if (type.toLong() == Libbox.ConnectionEventNew || type.toLong() == Libbox.ConnectionEventUpdate) {
                    if (connection != null) {
                        upsert += connection.toView()
                        account(connection)
                    }
                } else if (type.toLong() == Libbox.ConnectionEventClosed) {
                    val id = event.getID()
                    if (connection != null) {
                        account(connection)
                        connectionTotals.remove(connection.getID())
                    }
                    if (!id.isNullOrEmpty()) closedIds += id
                }
            }
            // emit 前复检同代：不一致则整批丢弃（既不 emit Connections 也不 emit OutboundTraffic）。
            if (generationSnapshot != engineGeneration) return
            emit(EngineEvent.Connections(reset = reset, upsert = upsert, closedIds = closedIds))
            for (tag in changedTags) {
                val total = outboundCumulative[tag] ?: continue
                emit(
                    EngineEvent.OutboundTraffic(
                        tag = tag,
                        uplinkTotal = total.first,
                        downloadTotal = total.second,
                        generation = generationSnapshot,
                    ),
                )
            }
        }
    }

    private fun Connection.toView(): com.yuybox.app.engine.EngineConnection {
        val process = runCatching { getProcessInfo() }.getOrNull()
        val packages = runCatching {
            process?.packageNames()?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val chain = runCatching { chain()?.toList().orEmpty() }.getOrDefault(emptyList())
        val dest = runCatching { displayDestination() }.getOrNull().orEmpty()
        return com.yuybox.app.engine.EngineConnection(
            id = getID() ?: "",
            network = getNetwork() ?: "",
            source = getSource() ?: "",
            destination = getDestination() ?: "",
            displayDestination = dest.ifBlank { getDomain() ?: getDestination() ?: "" },
            domain = getDomain() ?: "",
            protocol = getProtocol() ?: "",
            inbound = getInbound() ?: "",
            outbound = getOutbound() ?: "",
            outboundType = getOutboundType() ?: "",
            rule = getRule() ?: "",
            chain = chain,
            userId = process?.getUserID() ?: -1,
            packageName = packages.firstOrNull() ?: process?.getProcessPath() ?: "",
            uplink = getUplink(),
            downlink = getDownlink(),
            uploadTotal = getUplinkTotal(),
            downloadTotal = getDownlinkTotal(),
            createdAt = getCreatedAt(),
            closedAt = getClosedAt(),
        )
    }

    // ===================== PlatformInterface =====================

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        val protected = runCatching { host?.protectSocket(fd) == true }.getOrDefault(false)
        SingBoxTunPolicy.requireProtected(fd, protected) { failure ->
            Log.e(TAG, LogRedactor.redact(failure.message))
            emitPinnedLog(EngineLogLevel.ERROR, failure.message)
            emit(failure)
        }
    }

    override fun openTun(options: TunOptions): Int {
        val host = host ?: throw IllegalStateException("sing-box 引擎尚未附加 EngineHost")
        val settings = currentSettings
        val inet4 = options.getInet4Address().toList()
        val inet6 = options.getInet6Address().toList()
        val autoRoute = options.getAutoRoute()
        val dnsModeResult = runCatching { options.getDNSMode() }
        val dnsModeDisabled = dnsModeResult.getOrNull()?.value == Libbox.DNSModeDisabled
        val dnsModeError = dnsModeResult.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
        val optionsMtu = options.getMTU()
        // Android < 13 不能 excludeRoute：统计内核请求的排除路由，非零必须报错而不是静默忽略。
        val requestedExcludeRouteCount = runCatching {
            options.getInet4RouteExcludeAddress().toList().size +
                options.getInet6RouteExcludeAddress().toList().size
        }.getOrDefault(0)
        val inputs = SingBoxTunPolicy.Inputs(
            ipv4AddressCount = inet4.size,
            ipv6AddressCount = inet6.size,
            autoRoute = autoRoute,
            requestedExcludeRouteCount = requestedExcludeRouteCount,
            sdkInt = Build.VERSION.SDK_INT,
            optionsMtu = optionsMtu,
            settingsMtu = settings.tunMtu,
            dnsModeError = dnsModeError,
        )
        when (val check = SingBoxTunPolicy.validateBuilderInputs(inputs)) {
            is SingBoxTunPolicy.Check.Ok -> Unit
            is SingBoxTunPolicy.Check.Error -> {
                // 27：空名单 / autoRoute=false / Android<13 exclude / MTU 不一致 / getDNSMode 异常
                // 一律 error，不静默降级成另一个 TUN。
                emitPinnedLog(EngineLogLevel.ERROR, check.message)
                emit(EngineEvent.Failed(check.message, fatal = true))
                throw IllegalStateException(check.message)
            }
        }
        val dnsServers = if (autoRoute) {
            runCatching { options.getDNSServerAddress().toList() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val routes4: List<RoutePrefix>
        val routes6: List<RoutePrefix>
        val exclude4: List<RoutePrefix>
        val exclude6: List<RoutePrefix>
        if (autoRoute && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            routes4 = options.getInet4RouteAddress().toList()
            routes6 = options.getInet6RouteAddress().toList()
            exclude4 = options.getInet4RouteExcludeAddress().toList()
            exclude6 = options.getInet6RouteExcludeAddress().toList()
        } else if (autoRoute) {
            routes4 = options.getInet4RouteRange().toList()
            routes6 = options.getInet6RouteRange().toList()
            exclude4 = emptyList()
            exclude6 = emptyList()
        } else {
            routes4 = emptyList()
            routes6 = emptyList()
            exclude4 = emptyList()
            exclude6 = emptyList()
        }
        // 分应用策略与 autoRoute 解耦：autoRoute=false 时也不能静默忽略用户配置的分应用过滤。
        val perApp = PerAppPolicy.from(settings)
        val request = TunRequest(
            sessionName = "YUY-Box",
            mtu = optionsMtu.coerceIn(1280, 65535),
            ipv4Addresses = inet4.map { Cidr(it.address(), it.prefix()) },
            ipv6Addresses = inet6.map { Cidr(it.address(), it.prefix()) },
            dnsServers = dnsServers,
            addDnsServers = !dnsModeDisabled,
            autoRoute = autoRoute,
            ipv4Routes = routes4.map { Cidr(it.address(), it.prefix()) },
            ipv6Routes = routes6.map { Cidr(it.address(), it.prefix()) },
            ipv4ExcludeRoutes = exclude4.map { Cidr(it.address(), it.prefix()) },
            ipv6ExcludeRoutes = exclude6.map { Cidr(it.address(), it.prefix()) },
            allowBypass = settings.allowBypass,
            metered = false,
            perApp = perApp,
        ).withIpv6Capture(settings.ipv6Mode)
        val fd = host.openTun(request)
        when (val fdCheck = SingBoxTunPolicy.validateFd(fd)) {
            is SingBoxTunPolicy.Check.Ok -> Unit
            is SingBoxTunPolicy.Check.Error -> {
                emitPinnedLog(EngineLogLevel.ERROR, fdCheck.message)
                emit(EngineEvent.Failed(fdCheck.message, fatal = true))
                throw IllegalStateException(fdCheck.message)
            }
        }
        return fd
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner {
        val adapter = host
        val owner = adapter?.findConnectionOwner(
            ipProtocol,
            sourceAddress,
            sourcePort,
            destinationAddress,
            destinationPort,
        )
        if (owner != null) {
            val result = ConnectionOwner()
            result.setUserId(owner.userId)
            result.setUserName(owner.userName)
            result.setProcessPath(owner.processPath)
            result.setAndroidPackageNames(StringListIterator(owner.packages))
            return result
        }
        // 各 API 版本统一由 EngineHost 查询 UID 和包名。负值交给 TUN 路由守卫，
        // 启用按应用规则时在匹配前拒绝连接，避免取反规则或默认出站误放行。
        val result = ConnectionOwner()
        result.setUserId(-1)
        result.setUserName("")
        result.setProcessPath("")
        result.setAndroidPackageNames(StringListIterator(emptyList()))
        return result
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val result = ArrayList<LibboxNetworkInterface>()
        val list = runCatching { host?.interfaces() }.getOrNull().orEmpty()
        for (iface in list) {
            result += iface.toLibbox()
        }
        return NetworkInterfaceListIterator(result)
    }

    private fun HostInterface.toLibbox(): LibboxNetworkInterface {
        val item = LibboxNetworkInterface()
        item.setIndex(index)
        item.setMTU(mtu)
        item.setName(name)
        item.setAddresses(StringListIterator(addresses))
        item.setFlags(flags)
        item.setType(
            when (type) {
                HostInterfaceType.WIFI -> Libbox.InterfaceTypeWIFI
                HostInterfaceType.CELLULAR -> Libbox.InterfaceTypeCellular
                HostInterfaceType.ETHERNET -> Libbox.InterfaceTypeEthernet
                HostInterfaceType.OTHER -> Libbox.InterfaceTypeOther
            },
        )
        item.setDNSServer(StringListIterator(dnsServers))
        item.setGateway(StringListIterator(gateways))
        item.setMetered(metered)
        return item
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        libboxListener = listener
        val adapter = object : DefaultInterfaceListener {
            override fun onDefaultInterfaceChanged(network: HostNetwork) {
                runCatching { listener.updateDefaultInterface(network.name, network.index, network.expensive, network.constrained) }
                runCatching { commandServer?.updateWIFIState() }
            }

            override fun onNoDefaultInterface() {
                runCatching { listener.updateDefaultInterface("", -1, false, false) }
            }
        }
        hostListener = adapter
        host?.startDefaultInterfaceMonitor(adapter)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        if (libboxListener === listener) {
            libboxListener = null
            val adapter = hostListener
            hostListener = null
            if (adapter != null) host?.closeDefaultInterfaceMonitor(adapter)
        }
    }

    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() = throw UnsupportedOperationException("platform shell not supported")
    override fun openShellSession(
        user: PlatformUser?,
        command: String?,
        environ: StringIterator?,
        term: String?,
        rows: Int,
        cols: Int,
    ): ShellSession = throw UnsupportedOperationException("platform shell not supported")

    override fun lookupUser(username: String?): PlatformUser? = null
    override fun lookupSFTPServer(): String? = null
    override fun readSystemSSHHostKey(): String? = null
    override fun tailscaleHostname(): String = ""
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession? = null
    override fun underNetworkExtension(): Boolean = false
    override fun underAppStore(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun clearDNSCache() {
        runCatching { host?.clearDnsCache() }
    }
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun readWIFIState(): WIFIState? = null

    override fun registerMyInterface(name: String?) {
        if (!name.isNullOrBlank()) {
            runCatching { host?.registerTunInterface(name) }
            emit(EngineEvent.TunRegistered(name))
        }
    }

    override fun sendNotification(notification: LibboxNotification?) = Unit
    override fun cancelNotification(identifier: String?, typeID: Int) = Unit
    override fun startNeighborMonitor(listener: NeighborUpdateListener?) = Unit
    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) = Unit

    // ===================== helpers =====================

    private fun RoutePrefixIterator?.toList(): List<RoutePrefix> {
        val iterator = this ?: return emptyList()
        val out = ArrayList<RoutePrefix>()
        while (iterator.hasNext()) out += iterator.next()
        return out
    }

    private fun StringIterator.toList(): List<String> {
        val out = ArrayList<String>()
        while (hasNext()) out += next()
        return out
    }

    private class StringListIterator(private val values: List<String>) : StringIterator {
        private var index = 0
        override fun hasNext(): Boolean = index < values.size
        override fun len(): Int = values.size
        override fun next(): String = values[index++]
    }

    private class NetworkInterfaceListIterator(
        private val values: List<LibboxNetworkInterface>,
    ) : NetworkInterfaceIterator {
        private var index = 0
        override fun hasNext(): Boolean = index < values.size
        override fun next(): LibboxNetworkInterface = values[index++]
    }

    companion object {
        private const val TAG = "SingBoxEngine"
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val MAX_RECONNECT_DELAY_MS = 15_000L
    }
}
