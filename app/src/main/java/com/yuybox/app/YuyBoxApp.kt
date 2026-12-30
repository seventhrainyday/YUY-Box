package com.yuybox.app

import android.app.Application
import com.yuybox.app.data.AppDatabase
import com.yuybox.app.data.SecretCipher
import com.yuybox.app.data.SettingsRepository
import com.yuybox.app.data.YuyRepository
import com.yuybox.app.engine.EngineRegistry
import com.yuybox.app.engine.mihomo.MihomoFactory
import com.yuybox.app.engine.singbox.SingBoxFactory
import com.yuybox.app.engine.xray.XrayFactory
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.NodeTrafficStore
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.LogLine
import com.yuybox.app.service.YuyNotifications
import com.yuybox.app.sub.RuleSetUpdater
import com.yuybox.app.sub.SubscriptionHttpClients
import com.yuybox.app.sub.SubscriptionManager
import com.yuybox.app.sub.SubscriptionScheduler
import com.yuybox.app.sub.SubscriptionNotifier
import com.yuybox.app.sub.SubscriptionUpdateFailureNotifier
import com.yuybox.app.system.GeoDataTransfer
import com.yuybox.app.system.GeoDataUpdater
import com.yuybox.app.system.OkHttpGeoDataTransport
import com.yuybox.app.system.StartupTrace
import com.yuybox.app.test.ExitIpChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class YuyBoxApp : Application() {
    lateinit var cipher: SecretCipher
        private set
    lateinit var database: AppDatabase
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var repository: YuyRepository
        private set
    lateinit var nodeTrafficStore: NodeTrafficStore
        private set
    lateinit var subscriptionManager: SubscriptionManager
        private set
    lateinit var ruleSetUpdater: RuleSetUpdater
        private set
    internal lateinit var geoDataUpdater: GeoDataUpdater
        private set
    lateinit var exitIpChecker: ExitIpChecker
        private set

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** sing-box 初始化失败时的可读原因（关于页、连接流程都会展示）。由 SingBoxFactory 统一持有。 */
    val libboxInitError: String?
        get() = SingBoxFactory.initError

    /** 内核实际报告的版本字符串（正常应与 [KERNEL_VERSION] 一致）。 */
    val libboxReportedVersion: String
        get() = SingBoxFactory.version

    override fun onCreate() {
        super.onCreate()
        // 切内核重启跳板运行在独立 :restart 进程，只做 Activity 跳转，不初始化数据库/日志/内核。
        val processName = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            runCatching { android.app.Application.getProcessName() }.getOrNull().orEmpty()
        } else {
            ""
        }
        if (processName.endsWith(":restart")) return
        if (processName.endsWith(":guard")) {
            // 守卫 VPN 进程只需要日志（用于记录切换期间 fail-closed 状态），不做数据库/内核初始化。
            PersistentLog.init(this)
            PersistentLog.append("INFO", "[guard] YuyBoxApp(guard process) start")
            return
        }
        StartupTrace.mark("app_create")
        instance = this
        // 日志优先初始化：实时落盘 + Java 崩溃堆栈；必须在其它启动逻辑之前。
        PersistentLog.init(this)
        StartupTrace.mark("log_init")
        PersistentLog.installUncaughtExceptionHandler()
        // 1.0.17：脱敏器模式编译失败不得拖崩进程；这里记录错误（脱敏器降级为整段打码）。
        runCatching {
            val redactorErrors = com.yuybox.core.config.ConfigRedactor.patternErrors()
            if (redactorErrors.isNotEmpty()) {
                PersistentLog.append(
                    "ERROR",
                    "[redactor] pattern compile failed (degraded to full mask, count=${redactorErrors.size}): " +
                        redactorErrors.joinToString("; "),
                )
                android.util.Log.e("YUYBox", com.yuybox.core.config.LogRedactor.redact("ConfigRedactor degraded: ${redactorErrors.size} pattern(s) failed to compile"))
            }
        }
        PersistentLog.append("INFO", "[app] YuyBoxApp.onCreate start version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        cipher = SecretCipher(this)
        appScope.launch(Dispatchers.IO) {
            runCatching {
                com.yuybox.app.service.ActiveSessionStore(java.io.File(filesDir, "active"), cipher).migrateLegacyConfigs()
            }.onFailure { PersistentLog.append("WARN", "[active] migration failed: ${it.javaClass.simpleName}") }
            com.yuybox.app.logging.LogExports.cleanup(cacheDir)
        }
        database = AppDatabase.build(this)
        StartupTrace.mark("database")
        settingsRepository = SettingsRepository(this, cipher)
        repository = YuyRepository(database, cipher, settingsRepository)
        nodeTrafficStore = NodeTrafficStore(java.io.File(filesDir, "node-traffic.json"))
        subscriptionManager = SubscriptionManager(
            repository = repository,
            settingsProvider = { settingsRepository.current() },
            http = SubscriptionHttpClients.direct(this),
            proxyConnected = { ServiceState.status.value == ConnectionStatus.STARTED },
            failureNotifier = SubscriptionUpdateFailureNotifier { id, name, reason, path, _ ->
                SubscriptionNotifier.notifyFailure(this, id, name, reason, path)
            },
            successNotifier = { id -> SubscriptionNotifier.clearFailure(this, id) },
            warningNotifier = { id, name, warning, path -> SubscriptionNotifier.notifyWarning(this, id, name, warning, path) },
            logger = { level, message ->
                val numericLevel = when (level) {
                    "ERROR" -> ServiceState.LEVEL_ERROR
                    "WARN" -> ServiceState.LEVEL_WARN
                    "DEBUG" -> ServiceState.LEVEL_DEBUG
                    else -> ServiceState.LEVEL_INFO
                }
                ServiceState.appendLogs(
                    listOf(
                        LogLine(
                            time = System.currentTimeMillis(),
                            level = numericLevel,
                            levelName = level,
                            message = message,
                        ),
                    ),
                    force = level == "ERROR" || level == "WARN",
                )
            },
        )
        ruleSetUpdater = RuleSetUpdater(filesDir, transferFor = { mode ->
            GeoDataTransfer(
                mode = mode,
                system = { RuleSetUpdater.transport(SubscriptionHttpClients.system()) },
                direct = { RuleSetUpdater.transport(SubscriptionHttpClients.direct(this)) },
                proxyRoute = ServiceState::geoProxyRoute,
                proxyTransportFactory = { RuleSetUpdater.transport(SubscriptionHttpClients.viaProxy(it)) },
            )
        }, log = { level, message -> PersistentLog.append(level, message) })
        geoDataUpdater = GeoDataUpdater(
            filesDir = filesDir,
            // Automatic downloads use OkHttp's platform DNS, sockets and proxy selector.
            // Create a non-VPN network binding only for the explicit direct mode.
            directTransportFactory = {
                OkHttpGeoDataTransport.forLargeFiles(SubscriptionHttpClients.direct(this))
            },
            proxyRoute = ServiceState::geoProxyRoute,
            log = { level, message -> PersistentLog.append(level, message) },
        )
        exitIpChecker = ExitIpChecker()
        StartupTrace.mark("storage")
        YuyNotifications.createChannels(this)
        // 只注册工厂，不在 App 启动时加载任何内核原生库：libbox(gomobile)、libxray/libmihomo(c-shared)
        // 各带独立 Go runtime，启动时同时加载会触发原生崩溃（1.0.4 安装后闪退即此原因）。
        // 引擎在连接/预览/选择内核时由 EngineRegistry.ensureInitialized 按需初始化，失败只记录 initError。
        EngineRegistry.register(XrayFactory)
        EngineRegistry.register(MihomoFactory)
        StartupTrace.mark("engines")
        PersistentLog.append("INFO", "[app] engine factories registered (lazy init); scheduling subscription worker")
        appScope.launch {
            runCatching {
                com.yuybox.app.sub.SubscriptionSchedulePolicy.apply(
                    settingsRepository.current(),
                    schedule = { SubscriptionScheduler.ensureScheduled(this@YuyBoxApp, it) },
                    cancel = { SubscriptionScheduler.cancelSubscriptionUpdates(this@YuyBoxApp) },
                )
            }.onFailure { PersistentLog.append("WARN", "[app] cannot schedule updates: settings unavailable (${it.javaClass.simpleName})") }
        }
        StartupTrace.mark("scheduler")
        PersistentLog.append("INFO", "[app] YuyBoxApp.onCreate complete")
        StartupTrace.logApplication()
    }

    companion object {
        @Volatile
        lateinit var instance: YuyBoxApp
            private set
    }
}
