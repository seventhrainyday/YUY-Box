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
    private var lastDefaultInterface: String = ""
    @Volatile
    private var clientConnected = false
    /**
     * 主动调用 commandClient.disconnect() 前设为 true，其触发的 disconnected 回调直接忽略，
     * 避免「关闭 client -> 回调 disconnected -> 自动重连」的自激循环。
     */
    @Volatile
    private var intentionalClientDisconnect = false
    /** 正在执行内核 reload（ACTION_RELOAD / serviceReload）时断开 client 属于预期行为，不重连。 */
    @Volatile
    private var reloadInProgress = false

    private val connectivity: ConnectivityManager by lazy {
        getSystemService(ConnectivityManager::class.java)
    }
    private val notificationManager: NotificationManager by lazy {
        getSystemService(NotificationManager::class.java)
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = notifyBestDefaultInterface()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            notifyBestDefaultInterface()

        override fun onLost(network: Network) {
            // 失去的可能是 VPN 自身或底层网络：重新挑选非 VPN 的底层网络并通知内核。
            notifyBestDefaultInterface()
        }
    }

    override fun onCreate() {
        super.onCreate()
        YuyNotifications.createChannels(this)
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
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
                serviceLog(ServiceState.LEVEL_INFO, "reload requested: source=ACTION_RELOAD")
                ioScope.launch { launchSession(reloadFirst = true, source = "ACTION_RELOAD") }
            }
            null -> {
                // 系统重建服务（START_STICKY）：有上次配置则尝试恢复连接。
                startForegroundNow()
                ioScope.launch { launchSession(reloadFirst = false, source = "SYSTEM_RESTART") }
            }
            else -> {
                startForegroundNow()
                ioScope.launch { launchSession(reloadFirst = false, source = "ACTION_${intent?.action}") }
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
        )
    }

    private fun levelToLogcat(level: Int): Int = when (level) {
        ServiceState.LEVEL_ERROR, ServiceState.LEVEL_FATAL, ServiceState.LEVEL_PANIC -> android.util.Log.ERROR
        ServiceState.LEVEL_WARN -> android.util.Log.WARN
        ServiceState.LEVEL_DEBUG, ServiceState.LEVEL_TRACE -> android.util.Log.DEBUG
        else -> android.util.Log.INFO
    }

    /** 主动断开 CommandClient：在此期间到来的 disconnected 回调会被忽略（不触发自动重连）。 */
    private fun disconnectClientIntentionally(client: CommandClient?) {
        if (client == null) return
        intentionalClientDisconnect = true
        runCatching { client.disconnect() }
    }

    private suspend fun launchSession(reloadFirst: Boolean, source: String) {
        val app = application as YuyBoxApp
        val settings = app.settingsRepository.current()
        val config = readActiveFile(ACTIVE_CONFIG)
        if (config.isNullOrBlank()) {
            onSessionFailure("没有可用的配置，请先在节点列表选择一个节点并连接。")
            return
        }
        ServiceState.configureLogs(settings.logMaxLines, logLevelThreshold(settings))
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
        if (reloadFirst && commandServer != null) {
            reloadSession(config, settings, source = source)
        } else {
            startSession(config, settings, source = source)
        }
    }

    private suspend fun startSession(config: String, settings: AppSettings, source: String) {
        sessionMutex.withLock {
            if (stopping) return
            ServiceState.status.value = ConnectionStatus.STARTING
            ServiceState.error.value = null
            currentConfig = config
            currentSettings = settings
            try {
                ensureServerAndClient()
                val server = checkNotNull(commandServer)
                serviceLog(ServiceState.LEVEL_INFO, "sing-box started: source=$source")
                // openTun() 会在这一步被内核回调；必须在后台线程执行。只有 ACTION_START / 系统重建等入口会走到这里。
                server.startOrReloadService(config, OverrideOptions())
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
        sessionMutex.withLock {
            if (stopping) return
            val oldConfig = currentConfig
            val server = commandServer
            if (server == null) {
                startSession(newConfig, settings, source)
                return
            }
            ServiceState.status.value = ConnectionStatus.STARTING
            currentSettings = settings
            reloadInProgress = true
            serviceLog(ServiceState.LEVEL_INFO, "sing-box reload: source=$source")
            try {
                server.startOrReloadService(newConfig, OverrideOptions())
                currentConfig = newConfig
                ServiceState.status.value = ConnectionStatus.STARTED
                ServiceState.startedAt.value = System.currentTimeMillis()
                ServiceState.error.value = null
                notifyStatusNow()
                serviceLog(ServiceState.LEVEL_INFO, "sing-box reload finished: source=$source, tunnel=(${tunnelNameNow()})")
            } catch (t: Throwable) {
                Log.e(TAG, "reload failed", t)
                serviceLog(ServiceState.LEVEL_WARN, "sing-box reload failed: source=$source, reason=${t.javaClass.simpleName}")
                val message = humanizeError(t)
                // 新配置失败时恢复旧配置，避免丢失已有连接。
                val restored = oldConfig.isNotBlank() &&
                    runCatching { server.startOrReloadService(oldConfig, OverrideOptions()) }.isSuccess
                if (restored) {
                    ServiceState.status.value = ConnectionStatus.STARTED
                    ServiceState.error.value = "新配置启动失败，已恢复上一个配置：$message"
                    notifyStatusNow()
                } else {
                    onSessionFailure("新配置启动失败，且旧配置无法恢复：$message")
                }
            } finally {
                reloadInProgress = false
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
            val options = CommandClientOptions()
            options.addCommand(Libbox.CommandStatus)
            options.addCommand(Libbox.CommandGroup)
            options.addCommand(Libbox.CommandLog)
            options.addCommand(Libbox.CommandConnections)
            options.addCommand(Libbox.CommandOutbounds)
            options.setStatusInterval(STATUS_INTERVAL_NANOS)
            val client = Libbox.newCommandClient(ClientHandler(), options)
            try {
                client.connect()
            } catch (t: Throwable) {
                runCatching { client.disconnect() }
                throw t
            }
            commandClient = client
            BoxCommands.client = client
            clientConnected = true
            intentionalClientDisconnect = false
        }
    }

    private suspend fun cleanupSession() {
        reconnectJob?.cancel()
        reconnectJob = null
        clientConnected = false
        runCatching { commandServer?.closeService() }
        disconnectClientIntentionally(commandClient)
        runCatching { commandServer?.close() }
        commandClient = null
        commandServer = null
        BoxCommands.client = null
        BoxCommands.server = null
        synchronized(tunLock) {
            runCatching { tunPfd?.close() }
            tunPfd = null
        }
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

    private fun logLevelThreshold(settings: AppSettings): Int = when (settings.logLevel.wire) {
        "error" -> ServiceState.LEVEL_ERROR
        "warn" -> ServiceState.LEVEL_WARN
        "info" -> ServiceState.LEVEL_INFO
        else -> ServiceState.LEVEL_DEBUG
    }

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
        disconnectClientIntentionally(commandClient)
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
            serviceLog(ServiceState.LEVEL_INFO, "reload requested: source=serviceReload callback")
            ioScope.launch {
                val settings = (application as YuyBoxApp).settingsRepository.current()
                val config = readActiveFile(ACTIVE_CONFIG)
                if (!config.isNullOrBlank()) reloadSession(config, settings, source = "serviceReload")
            }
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

    private inner class ClientHandler : CommandClientHandler {
        override fun connected() {
            clientConnected = true
            Log.i(TAG, "command client connected")
        }

        override fun disconnected(message: String) {
            val safeMessage = LogRedactor.redact(message)
            serviceLog(ServiceState.LEVEL_WARN, "command client disconnected: message=$safeMessage")
            if (intentionalClientDisconnect) {
                serviceLog(ServiceState.LEVEL_DEBUG, "command client disconnected ignored: intentional disconnect")
                return
            }
            if (reloadInProgress) {
                serviceLog(ServiceState.LEVEL_DEBUG, "command client disconnected ignored: reload in progress")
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
            ServiceState.clearLogs()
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
            ServiceState.status.value = ConnectionStatus.STARTING
            ServiceState.error.value = "内核连接中断，正在自动重连：${LogRedactor.redact(message).take(160)}"
            var delayMs = 1000L
            repeat(MAX_RECONNECT_ATTEMPTS) {
                delay(delayMs)
                if (stopping) return@launch
                val client = commandClient
                if (client == null) {
                    onSessionFailure("内核会话已丢失，请重新连接")
                    return@launch
                }
                // 重连前先主动断开旧连接，并忽略这次 disconnect 触发的 disconnected 回调。
                intentionalClientDisconnect = true
                val reconnected = runCatching {
                    runCatching { client.disconnect() }
                    client.connect()
                }.isSuccess
                intentionalClientDisconnect = false
                if (reconnected) {
                    clientConnected = true
                    ServiceState.status.value = ConnectionStatus.STARTED
                    ServiceState.startedAt.value = System.currentTimeMillis()
                    ServiceState.error.value = null
                    notifyStatusNow()
                    serviceLog(ServiceState.LEVEL_INFO, "command client reconnected (service not reloaded)")
                    return@launch
                }
                delayMs = (delayMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            }
            if (!stopping) onSessionFailure("自动重连失败，请检查网络后手动重新连接。")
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
                dnsServers.forEach { runCatching { builder.addDnsServer(it) } }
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
        return pfd.fd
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
        val active = runCatching { connectivity.activeNetwork }.getOrNull()
        val network = pickUnderlyingNetwork(active)
        if (network == null) {
            notifyNoDefaultInterface()
            return
        }
        val link = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: return
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return
        val name = link.interfaceName ?: return
        val index = runCatching { JavaNetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
        val expensive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val constrained = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        val changed = lastDefaultInterface.isNotEmpty() && lastDefaultInterface != name
        lastDefaultInterface = name
        runCatching { listener.updateDefaultInterface(name, index, expensive, constrained) }
        if (changed) {
            runCatching { commandServer?.updateWIFIState() }
        }
    }

    private fun pickUnderlyingNetwork(preferred: Network?): Network? {
        if (isUnderlyingNetwork(preferred)) return preferred
        val all = runCatching { connectivity.allNetworks }.getOrDefault(emptyArray())
        val candidates = all.filter { isUnderlyingNetwork(it) }
        fun capsOf(network: Network) = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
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
    }
}
