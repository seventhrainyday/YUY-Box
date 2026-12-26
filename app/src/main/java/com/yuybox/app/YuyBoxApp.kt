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
import com.yuybox.app.service.YuyNotifications
import com.yuybox.app.sub.RuleSetUpdater
import com.yuybox.app.sub.SubscriptionManager
import com.yuybox.app.sub.SubscriptionScheduler
import com.yuybox.app.test.ExitIpChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class YuyBoxApp : Application() {
    lateinit var cipher: SecretCipher
        private set
    lateinit var database: AppDatabase
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var repository: YuyRepository
        private set
    lateinit var subscriptionManager: SubscriptionManager
        private set
    lateinit var ruleSetUpdater: RuleSetUpdater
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
        instance = this
        cipher = SecretCipher(this)
        database = AppDatabase.build(this)
        settingsRepository = SettingsRepository(this, cipher)
        repository = YuyRepository(database, cipher, settingsRepository)
        subscriptionManager = SubscriptionManager(repository, settingsRepository)
        ruleSetUpdater = RuleSetUpdater(filesDir)
        exitIpChecker = ExitIpChecker()
        YuyNotifications.createChannels(this)
        // Xray 工厂只在运行时加载 libxray.so；AAR 缺失时 initialize 只记录 initError，不影响其他内核。
        EngineRegistry.register(XrayFactory)
        // Mihomo 工厂同样只在运行时加载 libmihomo.so；载库失败只记 initError。
        EngineRegistry.register(MihomoFactory)
        // 内核工厂初始化：每个内核相互隔离，单个失败只记录 initError，不拖垮 App/其他内核。
        EngineRegistry.initializeAll(this)
        SubscriptionScheduler.ensureScheduled(this, 24)
    }

    companion object {
        @Volatile
        lateinit var instance: YuyBoxApp
            private set
    }
}
