package com.yuybox.app.engine.mihomo

import android.content.Context
import android.util.Log
import com.yuybox.app.engine.Engine
import com.yuybox.app.engine.EngineFactory
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine

/** Mihomo v1.19.36（与 EngineCapabilities.MIHOMO_VERSION 去掉前缀 v / BuildConfig.MIHOMO_VERSION 对齐）。 */
internal const val MIHOMO_DEFAULT_VERSION: String = "1.19.36"

internal fun normalizeMihomoVersion(raw: String): String = raw.trim().removePrefix("v")

/**
 * Mihomo 工厂：负责加载自建 JNI 库 `libmihomo.so`（libmihomo.aar）并隔离初始化失败。
 * 某个内核初始化失败只写入 [initError]，不抛到进程顶层拖垮 App 或其它内核。
 */
object MihomoFactory : EngineFactory {
    private const val TAG = "MihomoFactory"

    override val id: KernelEngine = KernelEngine.MIHOMO
    override val format: ConfigFormat = ConfigFormat.MIHOMO_YAML
    override val displayName: String = "Mihomo"

    @Volatile
    private var initialized = false

    @Volatile
    private var failure: String? = null

    @Volatile
    private var reportedVersion: String = ""

    override val version: String
        get() = reportedVersion.ifBlank { MIHOMO_DEFAULT_VERSION }

    override val initError: String?
        get() = failure

    override fun initialize(context: Context) {
        initializeProbe { RealMihomoNativeBridge.version() }
    }

    /**
     * 版本探测与错误隔离的实际实现。单测经此注入会抛错的 probe，不触碰真实 JNI。
     * 幂等：已初始化或已失败后直接返回。
     */
    @Synchronized
    internal fun initializeProbe(probe: () -> String) {
        if (initialized || failure != null) return
        try {
            val normalized = normalizeMihomoVersion(probe())
            if (normalized.isEmpty()) {
                throw IllegalStateException("Mihomo 原生库返回空版本")
            }
            reportedVersion = normalized
            initialized = true
            if (!normalized.startsWith(MIHOMO_DEFAULT_VERSION)) {
                failure = "Mihomo 内核版本不匹配：预期 $MIHOMO_DEFAULT_VERSION，实际 $normalized"
            }
        } catch (t: Throwable) {
            // 1.0.16 第三轮：内核初始化错误原文进 UI/logcat 前统一脱敏。
            val reason = com.yuybox.core.config.LogRedactor.redact(t.message ?: t.javaClass.simpleName)
            failure = "Mihomo 内核初始化失败：$reason"
            runCatching { Log.e(TAG, com.yuybox.core.config.LogRedactor.redact("mihomo native init failed: $reason")) }
        }
    }

    override fun create(): Engine {
        failure?.let { throw IllegalStateException(it) }
        if (!initialized) throw IllegalStateException("Mihomo 内核尚未初始化")
        return MihomoEngine()
    }

    /**
     * JNI 封装没有独立的「仅校验」入口，完整语义校验由内核启动解析完成；
     * 这里只做轻量结构检查，拦截空配置或明显不是 Mihomo YAML 的输入。
     */
    override fun validateConfig(config: String): String? {
        failure?.let { return it }
        val text = config.trim()
        if (text.isEmpty()) return "Mihomo 配置为空"
        val hasRoot = listOf("proxies:", "proxy-groups:", "rules:", "tun:", "dns:", "mixed-port:", "mode:")
            .any { text.contains(it) }
        if (!hasRoot) return "配置缺少 Mihomo 顶层字段（proxies / proxy-groups / rules / tun / dns / mode 等）"
        return null
    }

    /** 仅供单测复位单例状态，避免失败注入污染其他用例。 */
    @Synchronized
    internal fun resetForTest() {
        initialized = false
        failure = null
        reportedVersion = ""
    }
}
