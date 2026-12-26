package com.yuybox.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.yuybox.app.BuildConfig
import com.yuybox.app.MainActivity
import com.yuybox.app.R
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.util.Hashes
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.PerAppVpnMode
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface as JavaNetworkInterface

/**
 * 代理前台服务：同时承担 VpnService 与 libbox PlatformInterface。
 * 同一进程内创建 CommandServer 与 CommandClient（端口 0 走 unix socket，不暴露本地 TCP）。
 */
class YuyVpnService : VpnService(), PlatformInterface, CommandServerHandler {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionMutex = Mutex()
    private val tunLock = Any()

    @Volatile
    private var stopping = false
    @Volatile
    private var foregroundStarted = false
    @Volatile
    private var commandServer: CommandServer? = null
    @Volatile
    private var commandClient: CommandClient? = null
    @Volatile
    private var currentConfig: String = ""
    @Volatile
    private var currentSettings: AppSettings = AppSettings()
    @Volatile
    private var reconnectJob: Job? = null
    @Volatile
    private var tunPfd: ParcelFileDescriptor? = null
    @Volatile
    private var interfaceListener: InterfaceUpdateListener? = null
    @Volatile
    private var lastDefaultInterfaceKey: String = ""
    /** 通过 registerNetworkCallback(INTERNET & !VPN) 跟踪到的底层网络（按 Network hash 去重）。 */
    private val trackedNetworks = java.util.concurrent.ConcurrentHashMap<Int, Network>()
    private val validatedNetworkKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
    @Volatile
    private var clientConnected = false
    /** 每次主动创建/替换 CommandClient 递增；disconnected 回调携带旧 epoch 时直接忽略（不靠布尔标志）。 */
    private val clientEpoch = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile
    private var currentConfigHash: String = ""
    @Volatile
    private var reloadDebounceJob: Job? = null
    @Volatile
    private var pendingReloadConfig: String? = null
    @Volatile
    private var pendingReloadSettings: AppSettings? = null
    @Volatile
    private var pendingReloadSource: String = ""
    @Volatile
    private var lastReloadRequestedAt: Long = 0L

    private val connectivity: ConnectivityManager by lazy {
        getSystemService(ConnectivityManager::class.java)
    }
    private val notificationManager: NotificationManager by lazy {
        getSystemService(NotificationManager::class.java)
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            trackedNetworks[network.hashCode()] = network
            notifyBestDefaultInterface()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trackedNetworks[network.hashCode()] = network
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                validatedNetworkKeys += network.hashCode()
            } else {
                validatedNetworkKeys -= network.hashCode()
            }
            notifyBestDefaultInterface()
        }

        override fun onLost(network: Network) {
            trackedNetworks.remove(network.hashCode())
            validatedNetworkKeys -= network.hashCode()
            notifyBestDefaultInterface()
        }
    }

    override fun onCreate() {
        super.onCreate()
        YuyNotifications.createChannels(this)
        // 直接监听非 VPN 的 INTERNET 底层网络（而不是默认网络——VPN 下默认网络是 tun 自身）。
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching { connectivity.registerNetworkCallback(request, networkCallback) }
        ioScope.launch {
            combine(
                ServiceState.status,
                ServiceState.traffic,
                ServiceState.connectedProfileName,
            ) { status, traffic, name -> Triple(status, traffic, name) }
                .conflate()
                .collect {
                    delay(1000)
                    if (foregroundStarted && !stopping) {
                        runCatching {
                            notificationManager.notify(
                                YuyNotifications.NOTIFICATION_ID,
                                YuyNotifications.buildStatusNotification(this@YuyVpnService),
                            )
                        }
                    }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ioScope.launch { stopEverything(stopSelf = true) }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForegroundNow()
                ioScope.launch { launchSession(reloadFirst = false, source = "ACTION_START") }
            }
            ACTION_RELOAD -> {
                startForegroundNow()
                ioScope.launch { requestReload(source = "ACTION_RELOAD") }
            }
            null -> {
                // 系统重建服务（START_STICKY）：有上次配置则尝试恢复连接。
                startForegroundNow()
                ioScope.launch { launchSession(reloadFirst = false, source = "SYSTEM_RESTART") }
            }
            else -> {
                // 未知 action 一律忽略，避免被外部/历史广播触发额外会话。
                serviceLog(ServiceState.LEVEL_WARN, "ignored unknown service action: ${intent?.action}")
                return START_STICKY
            }
        }
        return START_STICKY
    }

    private fun startForegroundNow() {
        if (foregroundStarted) return
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(
                this,
                YuyNotifications.NOTIFICATION_ID,
                YuyNotifications.buildStatusNotification(this),
                type,
            )
            foregroundStarted = true
        }.onFailure {
            Log.e(TAG, "startForeground failed", it)
        }
    }

    /** 把关键生命周期事件写入 ServiceState（日志页/导出日志可见），不只写 logcat。 */
    private fun serviceLog(level: Int, message: String) {
        val redacted = LogRedactor.redact(message)
        Log.println(levelToLogcat(level), TAG, redacted)
        ServiceState.appendLogs(
            listOf(
                LogLine(
                    time = System.currentTimeMillis(),
                    level = level,
                    levelName = ServiceState.levelName(level),
                    message = redacted,
                ),
            ),
            // 生命周期日志强制保留，不随内核日志级别阈值被过滤。
            force = true,
        )
    }

    private fun levelToLogcat(level: Int): Int = when (level) {
        ServiceState.LEVEL_ERROR, ServiceState.LEVEL_FATAL, ServiceState.LEVEL_PANIC -> android.util.Log.ERROR
        ServiceState.LEVEL_WARN -> android.util.Log.WARN
        ServiceState.LEVEL_DEBUG, ServiceState.LEVEL_TRACE -> android.util.Log.DEBUG
        else -> android.util.Log.INFO
    }

    /**
     * 关闭旧的 CommandClient 并递增 epoch：旧 client 触发的 disconnected 回调因 epoch 不匹配被忽略。
     * 返回新的 epoch。
     */
    private fun retireClient(client: CommandClient?) {
        clientEpoch.incrementAndGet()
        if (client != null) runCatching { client.disconnect() }
    }

    /** 新建并连接一个 CommandClient；每个 client 绑定独立的递增 epoch，旧 client 的回调会被忽略。 */
    private suspend fun createCommandClient(): CommandClient {
        val options = CommandClientOptions()
        options.addCommand(Libbox.CommandStatus)
        options.addCommand(Libbox.CommandGroup)
        options.addCommand(Libbox.CommandLog)
        options.addCommand(Libbox.CommandConnections)
        options.addCommand(Libbox.CommandOutbounds)
        options.setStatusInterval(STATUS_INTERVAL_NANOS)
        val epoch = clientEpoch.incrementAndGet()
        val client = Libbox.newCommandClient(ClientHandler(epoch), options)
        try {
            client.connect()
        } catch (t: Throwable) {
            runCatching { client.disconnect() }
            throw t
        }
        return client
    }

    /**
     * 重新建立 CommandClient（不触碰隧道/服务），由 sessionMutex 保护。
     * reload 会断开旧 CommandClient：这里无条件新建 client 并以实际连接状态为准，
     * 不再依赖布尔标志吞掉 disconnected。重连失败只降级遥测，隧道继续运行。
     */
    private suspend fun ensureClientConnected() {
        if (commandServer == null) return
        if (clientConnected && commandClient != null) return
        val old = commandClient
        clientConnected = false
        if (old != null) {
            clientEpoch.incrementAndGet()
            runCatching { old.disconnect() }
            commandClient = null
            BoxCommands.client = null
        }
        // 重连前清空非 pinned 日志：新 CommandClient 会重放内核缓冲，避免导出日志重复。
        ServiceState.clearLogs(keepPinned = true)
        runCatching { createCommandClient() }.onSuccess { client ->
            commandClient = client
            BoxCommands.client = client
            clientConnected = true
            serviceLog(ServiceState.LEVEL_INFO, "command client reconnected (telemetry only; tunnel untouched)")
        }.onFailure {
            serviceLog(ServiceState.LEVEL_WARN, "command client reconnect failed: telemetry degraded, tunnel kept")
        }
    }

    private suspend fun launchSession(reloadFirst: Boolean, source: String) {
        val app = application as YuyBoxApp
        val settings = app.settingsRepository.current()
        val config = readActiveFile(ACTIVE_CONFIG)
        if (config.isNullOrBlank()) {
            onSessionFailure("没有可用的配置，请先在节点列表选择一个节点并连接。")
            return
        }
        ServiceState.configureLogs(settings.logMaxLines, ServiceState.thresholdFor(settings.logLevel))
        ServiceState.serviceMode.value = settings.serviceMode
        val meta = readActiveMeta()
        if (meta != null) {
            ServiceState.profileTags.value = meta.profileTags
            ServiceState.tagProfiles.value = meta.tagProfiles
            ServiceState.connectedProfileName.value = meta.profileName
        } else {
            ServiceState.connectedProfileName.value = readActiveFile(ACTIVE_PROFILE_NAME)?.trim().orEmpty()
        }
        currentSettings = settings
        stopping = false
        if (reloadFirst) {
            if (commandServer != null) {
                reloadSession(config, settings, source = source)
            } else {
                startSession(config, settings, source = source)
            }
        } else {
            startSession(config, settings, source = source)
        }
    }

    private fun sha256Hex(text: String): String = Hashes.sha256Hex(text)

    /** 300ms 合并的 reload 入口：同一时间窗口内只执行最后一次请求。 */
    private suspend fun requestReload(source: String) {
        serviceLog(ServiceState.LEVEL_INFO, "reload requested: source=$source")
        val app = application as YuyBoxApp
        val settings = app.settingsRepository.current()
        val config = readActiveFile(ACTIVE_CONFIG)
        if (config.isNullOrBlank()) return
        pendingReloadConfig = config
        pendingReloadSettings = settings
        pendingReloadSource = source
        reloadDebounceJob?.cancel()
        reloadDebounceJob = ioScope.launch {
            delay(RELOAD_DEBOUNCE_MS)
            val cfg = pendingReloadConfig ?: return@launch
            val st = pendingReloadSettings ?: settings
            val src = pendingReloadSource
            pendingReloadConfig = null
            reloadSession(cfg, st, source = src)
        }
    }

    private suspend fun startSession(config: String, settings: AppSettings, source: String) {
        sessionMutex.withLock {
            startSessionLocked(config, settings, source)
        }
    }

    /** 已持有 sessionMutex 时调用，避免 reloadSession 在锁内重入 startSession 造成死锁。 */
    private suspend fun startSessionLocked(config: String, settings: AppSettings, source: String) {
        run {
            if (stopping) return
            // ACTION_START 幂等检查必须在 sessionMutex 锁内复查，避免并发 start/reload 竞态。
            val startHash = sha256Hex(config)
            if (ServiceState.status.value == ConnectionStatus.STARTED && startHash == currentConfigHash) {
                serviceLog(ServiceState.LEVEL_DEBUG, "start ignored: already started with same config (source=$source)")
                return
            }
            ServiceState.status.value = ConnectionStatus.STARTING
            ServiceState.error.value = null
            currentConfig = config
            currentSettings = settings
            try {
                ensureServerAndClient()
                val server = checkNotNull(commandServer)
                // 启动行记录当前内核与版本（engine=<wire> version=<version>）；只在起始时写一次，不随 reload 重复刷。
                serviceLog(ServiceState.LEVEL_INFO, "sing-box started: source=$source, ${ServiceState.engineTag()}")
                // openTun() 会在这一步被内核回调；必须在后台线程执行。只有 ACTION_START / 系统重建等入口会走到这里。
                server.startOrReloadService(config, OverrideOptions())
                currentConfigHash = startHash
                ServiceState.status.value = ConnectionStatus.STARTED
                ServiceState.startedAt.value = System.currentTimeMillis()
                ServiceState.error.value = null
                foregroundStarted = true
                notifyStatusNow()
                serviceLog(ServiceState.LEVEL_INFO, "tunnel started: tun=${tunnelNameNow()}")
            } catch (t: Throwable) {
                Log.e(TAG, "start session failed: ${t.javaClass.simpleName}", t)
                onSessionFailure(humanizeError(t))
            }
        }
    }

    private suspend fun reloadSession(newConfig: String, settings: AppSettings, source: String) {
        if (commandServer == null) {
            startSession(newConfig, settings, source)
            return
        }
        sessionMutex.withLock {
            if (stopping) return
            val oldConfig = currentConfig
            val server = commandServer
            if (server == null) {
                // 已在锁内：直接调用 Locked 版本，绝不能重入 startSession（会死锁）。
                startSessionLocked(newConfig, settings, source)
                return
            }
            val hash = sha256Hex(newConfig)
            // 先判断 hash：此时 status 尚未改为 STARTING，才代表「当前确实已连接且配置相同」。
            if (hash == currentConfigHash && ServiceState.status.value == ConnectionStatus.STARTED) {
                serviceLog(ServiceState.LEVEL_DEBUG, "reload skipped: config hash unchanged (source=$source)")
                return
            }
            ServiceState.status.value = ConnectionStatus.STARTING
            currentSettings = settings
            serviceLog(ServiceState.LEVEL_INFO, "sing-box reload: source=$source")
            try {
                server.startOrReloadService(newConfig, OverrideOptions())
                currentConfig = newConfig
                currentConfigHash = hash
                ServiceState.status.value = ConnectionStatus.STARTED
                ServiceState.startedAt.value = System.currentTimeMillis()
                ServiceState.error.value = null
                notifyStatusNow()
                // reload 会断开 CommandClient：无条件重连 client（只看连接状态，不靠布尔标志）。
                clientConnected = false
                ensureClientConnected()
                serviceLog(ServiceState.LEVEL_INFO, "sing-box reload finished: source=$source, tunnel=(${tunnelNameNow()})")
            } catch (t: Throwable) {
                Log.e(TAG, "reload failed", t)
                serviceLog(ServiceState.LEVEL_WARN, "sing-box reload failed: source=$source, reason=${t.javaClass.simpleName}")
                val message = humanizeError(t)
                // 新配置失败时恢复旧配置，避免丢失已有连接。
                val restored = oldConfig.isNotBlank() &&
                    runCatching { server.startOrReloadService(oldConfig, OverrideOptions()) }.isSuccess
                // 失败时清掉 hash（若恢复旧配置则记录旧配置 hash），确保同样的新配置可以重试。
                currentConfigHash = if (restored) sha256Hex(oldConfig) else ""
                if (restored) {
                    ServiceState.status.value = ConnectionStatus.STARTED
                    ServiceState.error.value = "新配置启动失败，已恢复上一个配置：$message"
                    notifyStatusNow()
                } else {
                    onSessionFailure("新配置启动失败，且旧配置无法恢复：$message")
                }
            } finally {
                // reload 完成后按真实连接状态校正 client（reload 失败恢复旧配置时也执行）。
                ensureClientConnected()
            }
        }
    }

    /** 当前 TUN 接口名（来自 libbox RegisterMyInterface / getInterfaces 的会话名），用于验收日志。 */
    @Volatile
    private var registeredInterfaceName: String = ""
    private fun tunnelNameNow(): String = registeredInterfaceName.ifBlank { "unknown" }

    private suspend fun ensureServerAndClient() {
        if (commandServer == null) {
            val server = Libbox.newCommandServer(this, this)
            try {
                server.start()
            } catch (t: Throwable) {
                runCatching { server.close() }
                throw t
            }
            commandServer = server
            BoxCommands.server = server
        }
        if (commandClient == null) {
            val client = createCommandClient()
            commandClient = client
            BoxCommands.client = client
            clientConnected = true
        }
    }

    private suspend fun cleanupSession() {
        reconnectJob?.cancel()
        reconnectJob = null
        clientConnected = false
        runCatching { commandServer?.closeService() }
        retireClient(commandClient)
        runCatching { commandServer?.close() }
        commandClient = null
        commandServer = null
        BoxCommands.client = null
        BoxCommands.server = null
        synchronized(tunLock) {
            runCatching { tunPfd?.close() }
            tunPfd = null
        }
        currentConfigHash = ""
        ServiceState.resetSession()
    }

    private suspend fun onSessionFailure(message: String) {
        // 先置 stopping，避免 cleanup 里的 closeService/disconnect 回调把状态覆盖成 STOPPED 或触发重连。
        stopping = true
        ServiceState.status.value = ConnectionStatus.FAILED
        ServiceState.error.value = message
        cleanupSession()
        postFailureNotification(message)
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        foregroundStarted = false
        stopSelf()
    }

    private suspend fun stopEverything(stopSelf: Boolean) {
        if (stopping && !stopSelf) return
        stopping = true
        ServiceState.status.value = ConnectionStatus.STOPPING
        cleanupSession()
        ServiceState.status.value = ConnectionStatus.STOPPED
        ServiceState.error.value = null
        ServiceState.connectedProfileName.value = ""
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        foregroundStarted = false
        if (stopSelf) stopSelf()
    }

    private fun readActiveFile(name: String): String? {
        return runCatching {
            val file = File(File(filesDir, ACTIVE_DIR), name)
            if (file.isFile) file.readText() else null
        }.getOrNull()
    }

    private fun readActiveMeta(): ActiveMeta? {
        val raw = readActiveFile(ConnectionManager.ACTIVE_META) ?: return null
        return runCatching { AppJson.decodeFromString(ActiveMeta.serializer(), raw) }.getOrNull()
    }

    private fun postFailureNotification(message: String) {
        runCatching {
            val contentIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(this, YuyNotifications.CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle("YUY-Box")
                .setContentText(message.take(180))
                .setStyle(NotificationCompat.BigTextStyle().bigText(message.take(800)))
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .build()
            notificationManager.notify(FAILURE_NOTIFICATION_ID, notification)
        }
    }

    private fun notifyStatusNow() {
        if (!foregroundStarted) return
        runCatching {
            notificationManager.notify(
                YuyNotifications.NOTIFICATION_ID,
                YuyNotifications.buildStatusNotification(this),
            )
        }
    }

    private fun logLevelThreshold(settings: AppSettings): Int = ServiceState.thresholdFor(settings.logLevel)

    private fun humanizeError(t: Throwable): String {
        val raw = LogRedactor.redact(t.message ?: t.javaClass.simpleName)
        val lower = raw.lowercase()
        return when {
            lower.contains("establish") || lower.contains("missing vpn permission") || lower.contains("prepare") ->
                "无法建立 VPN 隧道：未授予 VPN 权限或 VPN 已被撤销。请回到 YUY-Box 重新点击连接并允许 VPN 请求。（$raw）"
            lower.contains("no such file") && lower.contains("config") ->
                "配置文件缺失或不可读。（$raw）"
            lower.contains("permission") ->
                "权限不足：$raw"
            else -> raw
        }
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN permission revoked by system")
        ioScope.launch {
            ServiceState.error.value = "VPN 权限已被系统或其他应用撤销"
            stopEverything(stopSelf = true)
        }
    }

    override fun onDestroy() {
        stopping = true
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        retireClient(commandClient)
        runCatching {
            commandServer?.closeService()
            commandServer?.close()
        }
        BoxCommands.client = null
        BoxCommands.server = null
        synchronized(tunLock) {
            runCatching { tunPfd?.close() }
            tunPfd = null
        }
        if (ServiceState.status.value != ConnectionStatus.FAILED) {
            ServiceState.status.value = ConnectionStatus.STOPPED
        }
        ioScope.cancel()
        super.onDestroy()
    }

    // ===================== CommandServerHandler =====================

    override fun serviceStop() {
        if (!stopping) ioScope.launch { stopEverything(stopSelf = true) }
    }

    override fun serviceReload() {
        if (!stopping) {
            ioScope.launch { requestReload(source = "serviceReload") }
        }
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

    private inner class ClientHandler(private val epoch: Int) : CommandClientHandler {
        override fun connected() {
            if (epoch != clientEpoch.get()) return
            clientConnected = true
            Log.i(TAG, "command client connected")
        }

        override fun disconnected(message: String) {
            val safeMessage = LogRedactor.redact(message)
            serviceLog(ServiceState.LEVEL_WARN, "command client disconnected: message=$safeMessage")
            // 旧 client（被主动替换/重连）的回调因 epoch 不匹配直接忽略。
            if (epoch != clientEpoch.get()) {
                serviceLog(ServiceState.LEVEL_DEBUG, "command client disconnected ignored: stale epoch=$epoch")
                return
            }
            if (stopping) return
            if (!clientConnected) return
            clientConnected = false
            scheduleReconnect(safeMessage)
        }

        override fun setDefaultLogLevel(level: Int) {
            // 配置里的 log.level 已决定内核级别；本地显示阈值由设置控制。
        }

        override fun clearLogs() {
            // 内核启动/reload 时会发 clearLogs 清掉它自己的旧日志；服务生命周期日志必须保留。
            ServiceState.clearLogs(keepPinned = true)
        }

        override fun writeLogs(messageList: LogIterator) {
            if (!messageList.hasNext()) return
            val now = System.currentTimeMillis()
            val entries = ArrayList<LogLine>(messageList.len().coerceAtLeast(0))
            while (messageList.hasNext()) {
                val entry = messageList.next() ?: continue
                val level = entry.getLevel()
                entries += LogLine(
                    time = now,
                    level = level,
                    levelName = ServiceState.levelName(level),
                    message = LogRedactor.redact(entry.getMessage()),
                )
            }
            ServiceState.appendLogs(entries)
        }

        override fun writeStatus(message: StatusMessage) {
            ServiceState.onStatusMessage(
                uplink = message.getUplink(),
                downlink = message.getDownlink(),
                uploadTotal = message.getUplinkTotal(),
                downloadTotal = message.getDownlinkTotal(),
                connectionsIn = message.getConnectionsIn(),
                connectionsOut = message.getConnectionsOut(),
                memory = message.getMemory(),
                goroutines = message.getGoroutines(),
                trafficAvailable = message.getTrafficAvailable(),
            )
        }

        override fun writeGroups(message: OutboundGroupIterator) {
            val map = LinkedHashMap<String, GroupView>()
            while (message.hasNext()) {
                val group = message.next() ?: continue
                val tag = group.getTag() ?: continue
                map[tag] = GroupView(
                    tag = tag,
                    type = group.getType() ?: "",
                    selectedTag = group.getSelected() ?: "",
                    selectable = group.getSelectable(),
                )
            }
            ServiceState.groups.value = map
        }

        override fun writeOutbounds(message: OutboundGroupItemIterator) {
            val delays = LinkedHashMap<String, DelayInfo>()
            while (message.hasNext()) {
                val item = message.next() ?: continue
                val tag = item.getTag() ?: continue
                val time = item.getURLTestTime()
                if (time > 0) {
                    delays[tag] = DelayInfo(
                        tag = tag,
                        type = item.getType() ?: "",
                        delayMs = item.getURLTestDelay(),
                        timeSeconds = time,
                    )
                }
            }
            ServiceState.outboundDelays.value = delays
        }

        override fun initializeClashMode(modeList: StringIterator, currentMode: String) = Unit
        override fun updateClashMode(newMode: String) = Unit

        override fun writeConnectionEvents(events: ConnectionEvents) {
            if (events.getReset()) {
                ServiceState.connections.value = emptyMap()
            }
            val iterator = events.iterator()
            while (iterator.hasNext()) {
                val event = iterator.next() ?: continue
                val type = event.getType()
                val connection = event.getConnection()
                if (type.toLong() == Libbox.ConnectionEventNew || type.toLong() == Libbox.ConnectionEventUpdate) {
                    if (connection != null) {
                        val view = connection.toView()
                        ServiceState.connections.value = ServiceState.connections.value + (view.id to view)
                        ServiceState.onOutboundTraffic(view.outbound, view.uploadTotal, view.downloadTotal)
                    }
                } else if (type.toLong() == Libbox.ConnectionEventClosed) {
                    val id = event.getID()
                    if (connection != null) {
                        ServiceState.onOutboundTraffic(
                            connection.getOutbound() ?: "",
                            connection.getUplinkTotal(),
                            connection.getDownlinkTotal(),
                        )
                    }
                    if (!id.isNullOrEmpty()) {
                        ServiceState.connections.value = ServiceState.connections.value - id
                    }
                }
            }
        }
    }

    private fun Connection.toView(): ConnectionView {
        val process = runCatching { getProcessInfo() }.getOrNull()
        val packages = runCatching {
            process?.packageNames()?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val chain = runCatching { chain()?.toList().orEmpty() }.getOrDefault(emptyList())
        val dest = runCatching { displayDestination() }.getOrNull().orEmpty()
        return ConnectionView(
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

    /**
     * CommandClient 断线后的自动重连。
     *
     * 关键修复：这里**只重连 CommandClient**，绝不调用 startOrReloadService。
     * reload 会断开 CommandClient 并再次触发 disconnected，若在此处 reload 会形成
     * 「disconnected -> 重连 -> reload -> disconnected」自激循环，导致 tun0/tun1 反复重建、
     * 连接无网。服务 reload 只允许来自 ACTION_RELOAD 与 serviceReload() 回调。
     */
    private fun scheduleReconnect(message: String) {
        reconnectJob?.cancel()
        reconnectJob = ioScope.launch {
            serviceLog(ServiceState.LEVEL_INFO, "reconnect scheduled: source=disconnected, reason=${LogRedactor.redact(message).take(160)}")
            var delayMs = 1000L
            repeat(MAX_RECONNECT_ATTEMPTS) {
                delay(delayMs)
                if (stopping) return@launch
                // 只在 sessionMutex 内重连 CommandClient，绝不调用 startOrReloadService，
                // 也绝不把隧道状态改成失败/停止：重连失败只降级遥测。
                val reconnected = sessionMutex.withLock {
                    if (commandServer == null) return@withLock false
                    ensureClientConnected()
                    clientConnected
                }
                if (reconnected) {
                    ServiceState.error.value = null
                    notifyStatusNow()
                    serviceLog(ServiceState.LEVEL_INFO, "command client reconnected (telemetry only; tunnel untouched)")
                    return@launch
                }
                delayMs = (delayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            }
            if (!stopping) {
                serviceLog(ServiceState.LEVEL_WARN, "command client reconnect failed; telemetry degraded, tunnel kept")
            }
        }
    }

    // ===================== PlatformInterface =====================

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!protect(fd)) {
            Log.w(TAG, "protect(fd) returned false")
        }
    }

    override fun openTun(options: TunOptions): Int {
        val settings = currentSettings
        val builder = Builder()
            .setSession("YUY-Box")
            .setMtu(options.getMTU().coerceIn(1280, 65535))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        if (settings.allowBypass) {
            builder.allowBypass()
        }
        // 已知坑：TUN 地址必须原样加入 VpnService.Builder，libbox 的 MyInterfaceAddress()
        // 取自这些地址；否则进程查找会认为源地址不是本机而跳过，按应用规则永远不命中。
        val inet4 = options.getInet4Address().toList()
        val inet6 = options.getInet6Address().toList()
        inet4.forEach { builder.addAddress(it.address(), it.prefix()) }
        inet6.forEach { builder.addAddress(it.address(), it.prefix()) }

        if (options.getAutoRoute()) {
            val dnsServers = runCatching { options.getDNSServerAddress().toList() }.getOrDefault(emptyList())
            if (dnsServers.isNotEmpty() && !runCatching { options.getDNSMode()?.value == Libbox.DNSModeDisabled }.getOrDefault(false)) {
                dnsServers.forEach { server ->
                    runCatching { builder.addDnsServer(server) }.onFailure {
                        Log.w(TAG, "addDnsServer($server) failed: ${it.javaClass.simpleName}")
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val route4 = options.getInet4RouteAddress().toList()
                val route6 = options.getInet6RouteAddress().toList()
                if (route4.isNotEmpty()) {
                    route4.forEach { builder.addRoute(it.toIpPrefix()) }
                } else if (inet4.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                if (route6.isNotEmpty()) {
                    route6.forEach { builder.addRoute(it.toIpPrefix()) }
                } else if (inet6.isNotEmpty()) {
                    builder.addRoute("::", 0)
                }
                options.getInet4RouteExcludeAddress().toList().forEach { builder.excludeRoute(it.toIpPrefix()) }
                options.getInet6RouteExcludeAddress().toList().forEach { builder.excludeRoute(it.toIpPrefix()) }
            } else {
                val route4 = options.getInet4RouteRange().toList()
                val route6 = options.getInet6RouteRange().toList()
                if (route4.isNotEmpty()) {
                    route4.forEach { builder.addRoute(it.address(), it.prefix()) }
                } else if (inet4.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                if (route6.isNotEmpty()) {
                    route6.forEach { builder.addRoute(it.address(), it.prefix()) }
                } else if (inet6.isNotEmpty()) {
                    builder.addRoute("::", 0)
                }
            }
            applyPerAppPolicy(builder, settings)
        }

        val pfd = builder.establish()
            ?: throw IllegalStateException("android: the application is not prepared or is revoked (VpnService.Builder.establish returned null)")
        synchronized(tunLock) {
            runCatching { tunPfd?.close() }
            tunPfd = pfd
        }
        // 告诉系统本 VPN 的底层网络（优先 VALIDATED），帮助系统路由/计量判断。
        val underlying = runCatching { underlyingNetworks() }.getOrDefault(emptyList())
        runCatching {
            @Suppress("DEPRECATION")
            setUnderlyingNetworks(if (underlying.isEmpty()) null else underlying.toTypedArray())
        }.onFailure { Log.w(TAG, "setUnderlyingNetworks failed: ${it.javaClass.simpleName}") }
        return pfd.fd
    }

    /** 当前跟踪到的底层网络：VALIDATED 优先，其次以太网/Wi-Fi/蜂窝。 */
    private fun underlyingNetworks(): List<Network> {
        val all = trackedNetworks.values.toList()
        if (all.isEmpty()) {
            return runCatching { connectivity.allNetworks.toList() }.getOrDefault(emptyList())
                .filter { isUnderlyingNetwork(it) }
        }
        fun isWifi(n: Network) = connectivity.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        fun isCell(n: Network) = connectivity.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        fun isEth(n: Network) = connectivity.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        val validated = all.filter { it.hashCode() in validatedNetworkKeys }
        val list = if (validated.isNotEmpty()) validated else all
        return list.sortedWith(compareByDescending<Network> { isEth(it) }.thenByDescending { isWifi(it) }.thenByDescending { isCell(it) })
    }

    private fun applyPerAppPolicy(builder: Builder, settings: AppSettings) {
        if (!settings.perAppVpnEnabled) return
        val packages = settings.perAppVpnPackages.filter { it.isNotBlank() }
        if (packages.isEmpty()) return
        when (settings.perAppVpnMode) {
            PerAppVpnMode.ALLOWLIST -> {
                // 仅允许列表中的应用进入 VPN；自家应用必须包含（否则无法做出口检测/订阅更新走代理）。
                (packages + packageName).distinct().forEach { pkg ->
                    runCatching { builder.addAllowedApplication(pkg) }
                        .onFailure { Log.w(TAG, "addAllowedApplication($pkg) failed: ${it.javaClass.simpleName}") }
                }
            }
            PerAppVpnMode.DENYLIST -> {
                // 列表中的应用绕过 VPN；自家应用始终在 VPN 内。
                packages.filter { it != packageName }.forEach { pkg ->
                    runCatching { builder.addDisallowedApplication(pkg) }
                        .onFailure { Log.w(TAG, "addDisallowedApplication($pkg) failed: ${it.javaClass.simpleName}") }
                }
            }
        }
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner {
        val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolved = connectivity.getConnectionOwnerUid(
                ipProtocol,
                InetSocketAddress(sourceAddress, sourcePort),
                InetSocketAddress(destinationAddress, destinationPort),
            )
            if (resolved == android.os.Process.INVALID_UID) {
                throw IllegalStateException("android: connection owner not found")
            }
            resolved
        } else {
            Libbox.findConnectionOwner(
                ipProtocol,
                sourceAddress,
                sourcePort,
                destinationAddress,
                destinationPort,
            ).getUserId()
        }
        val packages = runCatching { packageManager.getPackagesForUid(uid)?.toList().orEmpty() }
            .getOrDefault(emptyList())
        val owner = ConnectionOwner()
        owner.setUserId(uid)
        owner.setUserName(packages.firstOrNull() ?: "")
        owner.setProcessPath("")
        owner.setAndroidPackageNames(StringListIterator(packages))
        return owner
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val result = ArrayList<LibboxNetworkInterface>()
        val javaInterfaces: List<JavaNetworkInterface> = runCatching {
            java.util.Collections.list(JavaNetworkInterface.getNetworkInterfaces())
        }.getOrDefault(emptyList())
        val networkInterfaces: Array<Network> = runCatching { connectivity.allNetworks }.getOrDefault(emptyArray())
        for (network in networkInterfaces) {
            val link = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: continue
            val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: continue
            // 不把自己建立的 VPN(TUN) 当作底层网络接口返回给内核，否则 auto_detect_interface
            // 可能把出站套接字绑定回 TUN，造成流量回环、开启直连/代理后无网。
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val name = link.interfaceName ?: continue
            val javaInterface = javaInterfaces.firstOrNull { it.name == name } ?: continue
            val item = LibboxNetworkInterface()
            item.setIndex(javaInterface.index)
            item.setMTU(runCatching { javaInterface.mtu }.getOrDefault(0))
            item.setName(name)
            item.setAddresses(StringListIterator(
                javaInterface.interfaceAddresses.mapNotNull { addr ->
                    val host = addr.address?.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                    "$host/${addr.networkPrefixLength}"
                },
            ))
            var flags = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags = flags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (javaInterface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (javaInterface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (runCatching { javaInterface.supportsMulticast() }.getOrDefault(false)) flags = flags or OsConstants.IFF_MULTICAST
            item.setFlags(flags)
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            item.setType(type)
            item.setDNSServer(StringListIterator(link.dnsServers.mapNotNull { it.hostAddress }))
            val gateways = link.routes.mapNotNull { route ->
                route.gateway?.takeUnless { it.isAnyLocalAddress }?.hostAddress
            }
            item.setGateway(StringListIterator(gateways))
            item.setMetered(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            result += item
        }
        return NetworkInterfaceListIterator(result)
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        interfaceListener = listener
        lastDefaultInterfaceKey = ""
        notifyBestDefaultInterface()
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        if (interfaceListener === listener) {
            interfaceListener = null
        }
    }

    private fun notifyNoDefaultInterface() {
        val listener = interfaceListener ?: return
        runCatching { listener.updateDefaultInterface("", -1, false, false) }
    }

    /** 是否为可承载真实流量的底层（非 VPN）网络。 */
    private fun isUnderlyingNetwork(network: Network?): Boolean {
        if (network == null) return false
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return false
        return !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * VPN 运行期间系统默认网络会变成 VPN 自身（tun0）。如果直接把 activeNetwork 交给内核，
     * auto_detect_interface 会把出站绑定到自己的 TUN，流量回环导致「连上就没网」。
     * 因此始终优先选择非 VPN 的 Wi-Fi/蜂窝/以太网底层网络。
     */
    private fun notifyBestDefaultInterface() {
        val listener = interfaceListener ?: return
        val network = pickUnderlyingNetwork()
        if (network == null) {
            notifyNoDefaultInterface()
            return
        }
        val link = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: return
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return
        val name = link.interfaceName ?: return
        val index = runCatching { JavaNetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
        val key = "$name:$index"
        if (key == lastDefaultInterfaceKey) return
        val expensive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val constrained = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        lastDefaultInterfaceKey = key
        runCatching { listener.updateDefaultInterface(name, index, expensive, constrained) }
        runCatching { commandServer?.updateWIFIState() }
    }

    private fun pickUnderlyingNetwork(): Network? {
        val tracked = underlyingNetworks().filter { isUnderlyingNetwork(it) }
        if (tracked.isNotEmpty()) return tracked.first()
        // 回退：扫描全部网络（仅当网络回调尚未收到任何网络时）。
        val all = runCatching { connectivity.allNetworks }.getOrDefault(emptyArray()).filter { isUnderlyingNetwork(it) }
        fun capsOf(network: Network) = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
        val validated = all.filter { capsOf(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true }
        val candidates = if (validated.isNotEmpty()) validated else all
        return candidates.firstOrNull { capsOf(it)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true }
            ?: candidates.firstOrNull { capsOf(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            ?: candidates.firstOrNull { capsOf(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true }
            ?: candidates.firstOrNull()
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
    override fun clearDNSCache() = Unit
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun readWIFIState(): WIFIState? = null
    override fun registerMyInterface(name: String?) {
        if (!name.isNullOrBlank()) {
            registeredInterfaceName = name
            serviceLog(ServiceState.LEVEL_INFO, "tun interface registered: $name")
        }
    }
    override fun sendNotification(notification: LibboxNotification?) = Unit
    override fun cancelNotification(identifier: String?, typeID: Int) = Unit
    override fun startNeighborMonitor(listener: NeighborUpdateListener?) = Unit
    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) = Unit

    // ===================== helpers =====================

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun RoutePrefix.toIpPrefix(): IpPrefix = IpPrefix(InetAddress.getByName(address()), prefix())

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

    companion object {
        private const val TAG = "YuyVpnService"
        const val ACTION_START = "com.yuybox.app.action.START"
        const val ACTION_RELOAD = "com.yuybox.app.action.RELOAD"
        const val ACTION_STOP = "com.yuybox.app.action.STOP"
        const val ACTIVE_DIR = "active"
        const val ACTIVE_CONFIG = "config.json"
        const val ACTIVE_PROFILE_NAME = "profile_name.txt"
        private const val STATUS_INTERVAL_NANOS = 500_000_000L
        private const val FAILURE_NOTIFICATION_ID = YuyNotifications.NOTIFICATION_ID + 1
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val MAX_RECONNECT_DELAY_MS = 15_000L
        private const val RELOAD_DEBOUNCE_MS = 300L
    }
}
