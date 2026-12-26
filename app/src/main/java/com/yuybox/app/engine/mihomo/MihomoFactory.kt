package com.yuybox.app.engine.mihomo

import android.content.Context
import android.util.Log
import com.yuybox.app.engine.Engine
import com.yuybox.app.engine.EngineFactory
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine

/**
 * Mihomo 工厂：负责加载自建 JNI 库 `libmihomo.so`（libmihomo.aar）并隔离初始化失败。
 * 某个内核初始化失败只写入 [initError]，不抛到进程顶层拖垮 App 或其它内核。
 */
object MihomoFactory : EngineFactory {
    private const val TAG = "MihomoFactory"

    /** 构建脚本注入的期望版本（Mihomo v1.19.0，scripts/build-mihomo.sh 的 MIHOMO_TAG）。 */
    private const val EXPECTED_VERSION = "v1.19.0"
    private const val EXPECTED_VERSION_SHORT = "1.19.0"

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
        get() = reportedVersion.ifBlank { EXPECTED_VERSION }

    override val initError: String?
        get() = failure

    @Synchronized
    override fun initialize(context: Context) {
        if (initialized || failure != null) return
        try {
            val actual = RealMihomoNativeBridge.version().trim()
            reportedVersion = actual
            if (actual.isEmpty()) {
                failure = "Mihomo 内核版本为空（libmihomo.so 可能未正确打包）"
                return
            }
            if (!actual.contains(EXPECTED_VERSION_SHORT)) {
                failure = "内核版本不匹配：预期 $EXPECTED_VERSION，实际 $actual"
                return
            }
            initialized = true
            Log.i(TAG, "Mihomo core $actual initialized (expected $EXPECTED_VERSION)")
        } catch (t: Throwable) {
            failure = "Mihomo 内核初始化失败：${t.message ?: t.javaClass.simpleName}"
            Log.e(TAG, "libmihomo load/init failed", t)
        }
    }

    override fun create(): Engine {
        failure?.let { throw IllegalStateException(it) }
        if (!initialized) throw IllegalStateException("Mihomo 内核尚未初始化")
        return MihomoEngine()
    }

    /**
     * JNI 封装没有独立的「仅校验」入口，完整校验由内核启动解析完成；
     * 这里只做轻量结构检查，拦截空配置或明显不是 Mihomo YAML 的输入。
     */
    override fun validateConfig(config: String): String? {
        failure?.let { return it }
        if (config.isBlank()) return "Mihomo 配置为空"
        val hasRoot = listOf("proxies:", "proxy-groups:", "rules:", "tun:", "dns:", "mixed-port:", "mode:")
            .any { config.contains(it) }
        if (!hasRoot) return "配置缺少 Mihomo 顶层字段（proxies / proxy-groups / rules / tun / dns / mode 等）"
        return null
    }
}
