package com.yuybox.app

import android.app.Application
import android.os.Build
import android.util.Log
import com.yuybox.app.data.AppDatabase
import com.yuybox.app.data.SecretCipher
import com.yuybox.app.data.SettingsRepository
import com.yuybox.app.data.YuyRepository
import com.yuybox.app.service.YuyNotifications
import com.yuybox.app.sub.RuleSetUpdater
import com.yuybox.app.sub.SubscriptionManager
import com.yuybox.app.sub.SubscriptionScheduler
import com.yuybox.app.test.ExitIpChecker
import com.yuybox.core.model.KERNEL_VERSION
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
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

    /** libbox 初始化失败时的可读原因（关于页、连接流程都会展示）。 */
    @Volatile
    var libboxInitError: String? = null
        private set

    /** 内核实际报告的版本字符串（正常应与 [KERNEL_VERSION] 一致）。 */
    @Volatile
    var libboxReportedVersion: String = ""
        private set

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
        initLibbox()
        SubscriptionScheduler.ensureScheduled(this, 24)
    }

    private fun initLibbox() {
        try {
            val options = SetupOptions().apply {
                basePath = filesDir.path
                workingPath = filesDir.path
                tempPath = cacheDir.path
                // 与官方 SFA 对齐：Android P(API 28)+ 启用栈修复（signal stack），避免部分机型上内核崩溃/异常退出。
                fixAndroidStack = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                commandServerListenPort = 0
                commandServerSecret = ""
                logMaxLines = 2000L
                debug = BuildConfig.DEBUG
                crashReportSource = "YUY-Box"
                appVersion = BuildConfig.VERSION_CODE.toString()
                appMarketingVersion = BuildConfig.VERSION_NAME
                oomKillerEnabled = false
                powerReportEnabled = false
            }
            Libbox.setup(options)
            libboxReportedVersion = Libbox.version()
            Log.i(
                TAG,
                "YUY-Box ${BuildConfig.VERSION_NAME} core ${Libbox.version()} (expected $KERNEL_VERSION), go ${Libbox.goVersion()}",
            )
            if (!libboxReportedVersion.startsWith("1.14.11")) {
                libboxInitError = "内核版本不匹配：预期 $KERNEL_VERSION，实际 ${libboxReportedVersion}"
            }
        } catch (t: Throwable) {
            libboxInitError = "sing-box 内核初始化失败：${t.message ?: t.javaClass.simpleName}"
            Log.e(TAG, "libbox setup failed", t)
        }
    }

    companion object {
        private const val TAG = "YuyBoxApp"

        @Volatile
        lateinit var instance: YuyBoxApp
            private set
    }
}
