package com.yuybox.app.engine.singbox

import android.content.Context
import android.os.Build
import android.util.Log
import com.yuybox.app.BuildConfig
import com.yuybox.app.engine.Engine
import com.yuybox.app.engine.EngineFactory
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KERNEL_VERSION
import com.yuybox.core.model.KernelEngine
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions

/**
 * sing-box 工厂：接管原先 YuyBoxApp 里的 Libbox.setup 与版本检查。
 * 初始化失败只写入 [initError]，不抛出到进程顶层；其他内核不受影响。
 */
object SingBoxFactory : EngineFactory {
    private const val TAG = "SingBoxFactory"
    override val id: KernelEngine = KernelEngine.SING_BOX
    override val format: ConfigFormat = ConfigFormat.SING_BOX_JSON
    override val displayName: String = "sing-box"

    @Volatile
    private var initialized = false

    @Volatile
    private var failure: String? = null

    @Volatile
    private var reportedVersion: String = ""

    override val version: String
        get() = reportedVersion.ifBlank { KERNEL_VERSION }

    override val initError: String?
        get() = failure

    internal fun acceptsVersion(version: String): Boolean = version == KERNEL_VERSION

    @Synchronized
    override fun initialize(context: Context) {
        if (initialized || failure != null) return
        try {
            val app = context.applicationContext ?: context
            val options = SetupOptions().apply {
                basePath = app.filesDir.path
                workingPath = app.filesDir.path
                tempPath = app.cacheDir.path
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
            reportedVersion = Libbox.version()
            Log.i(
                TAG,
                "YUY-Box ${BuildConfig.VERSION_NAME} core $reportedVersion (expected $KERNEL_VERSION), go ${Libbox.goVersion()}",
            )
            if (!acceptsVersion(reportedVersion)) {
                failure = "内核版本不匹配：预期 $KERNEL_VERSION，实际 $reportedVersion"
            }
            initialized = true
        } catch (t: Throwable) {
            // 1.0.16 第三轮：内核初始化错误原文进 UI/logcat 前统一脱敏。
            val reason = com.yuybox.core.config.LogRedactor.redact(t.message ?: t.javaClass.simpleName)
            failure = "sing-box 内核初始化失败：$reason"
            Log.e(TAG, com.yuybox.core.config.LogRedactor.redact("libbox setup failed: $reason"))
        }
    }

    override fun create(): Engine {
        failure?.let { throw IllegalStateException(it) }
        if (!initialized) throw IllegalStateException("sing-box 内核尚未初始化")
        return SingBoxEngine()
    }

    override fun validateConfig(config: String): String? {
        failure?.let { return it }
        return runCatching {
            Libbox.checkConfig(config)
            null
        }.getOrElse { it.message ?: it.javaClass.simpleName }
    }
}
