package com.yuybox.app.engine.xray

import android.content.Context
import android.util.Log
import com.yuybox.app.engine.Engine
import com.yuybox.app.engine.EngineFactory
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Xray-core v26.9.30（与 EngineCapabilities.XRAY_VERSION 去掉前缀 v 对齐）。 */
internal const val XRAY_DEFAULT_VERSION: String = "26.9.30"

internal fun normalizeXrayVersion(raw: String): String = raw.trim().removePrefix("v")

/**
 * Xray 工厂：运行时加载 libxray（AAR 由打包线提供），编译期不依赖 AAR。
 * 初始化失败只写入 [initError]，不抛出到进程顶层；sing-box 等其他内核不受影响。
 */
object XrayFactory : EngineFactory {
    private const val TAG = "XrayFactory"

    override val id: KernelEngine = KernelEngine.XRAY
    override val format: ConfigFormat = ConfigFormat.XRAY_JSON
    override val displayName: String = "Xray"

    @Volatile
    private var initialized = false

    @Volatile
    private var failure: String? = null

    @Volatile
    private var reportedVersion: String = ""

    override val version: String
        get() = reportedVersion.ifBlank { XRAY_DEFAULT_VERSION }

    override val initError: String?
        get() = failure

    override fun initialize(context: Context) {
        initializeProbe { XrayNative.version() }
    }

    /**
     * 版本探测与错误隔离的实际实现。单测经此注入会抛错的 probe，不触碰真实 JNI。
     * 幂等：已初始化或已失败后直接返回。
     */
    @Synchronized
    internal fun initializeProbe(probe: () -> String) {
        if (initialized || failure != null) return
        try {
            val normalized = normalizeXrayVersion(probe())
            if (normalized.isEmpty()) {
                throw IllegalStateException("Xray 原生库返回空版本")
            }
            reportedVersion = normalized
            initialized = true
            if (!normalized.startsWith(XRAY_DEFAULT_VERSION)) {
                failure = "Xray 内核版本不匹配：预期 $XRAY_DEFAULT_VERSION，实际 $normalized"
            }
        } catch (t: Throwable) {
            // 1.0.16 第三轮：内核初始化错误原文进 UI/logcat 前统一脱敏。
            val reason = com.yuybox.core.config.LogRedactor.redact(t.message ?: t.javaClass.simpleName)
            failure = "Xray 内核初始化失败：$reason"
            runCatching { Log.e(TAG, com.yuybox.core.config.LogRedactor.redact("xray native init failed: $reason")) }
        }
    }

    override fun create(): Engine {
        failure?.let { throw IllegalStateException(it) }
        if (!initialized) throw IllegalStateException("Xray 内核尚未初始化")
        return XrayEngine()
    }

    /**
     * Xray 没有离线配置校验 API（无 checkConfig 等价物），这里只做不依赖原生库的
     * JSON 语法/顶层类型校验；更完整的语义校验由 core-config 的生成前校验负责。
     */
    override fun validateConfig(config: String): String? {
        failure?.let { return it }
        val text = config.trim()
        if (text.isEmpty()) return "Xray 配置为空"
        val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            ?: return "Xray 配置不是有效的 JSON"
        if (parsed !is JsonObject) return "Xray 配置顶层必须是 JSON 对象"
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
