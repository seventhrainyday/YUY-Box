package com.yuybox.app.engine

import android.content.Context
import android.util.Log
import com.yuybox.app.engine.singbox.SingBoxFactory
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import java.util.concurrent.ConcurrentHashMap

/**
 * 每个内核一个工厂：负责原生库初始化、创建引擎实例与配置校验。
 * 单内核初始化失败只把错误暴露在 [initError]，不得抛到进程顶层拖垮其他内核/App。
 */
interface EngineFactory {
    val id: KernelEngine
    val format: ConfigFormat
    val displayName: String
    val version: String
    val initError: String?

    /** 幂等；失败记录到 [initError] 而不是抛出。 */
    fun initialize(context: Context)

    /** 创建引擎实例；初始化失败时抛 IllegalStateException（带 initError）。 */
    fun create(): Engine

    /** 校验配置文本；通过返回 null，失败返回可读错误（由调用方做进一步人性化）。 */
    fun validateConfig(config: String): String?
}

/**
 * 全局内核工厂注册表（进程内单例）。
 * - B 线启动时自动注册 SingBoxFactory；
 * - 主线集成时注册 MihomoFactory / XrayFactory；
 * - 初始化按需且幂等（启动时全部初始化，某项失败只记录错误）。
 */
object EngineRegistry {
    private const val TAG = "EngineRegistry"
    private val lock = Any()
    private val factories = ConcurrentHashMap<KernelEngine, EngineFactory>()
    private val registryErrors = ConcurrentHashMap<KernelEngine, String>()
    private val initialized = ConcurrentHashMap.newKeySet<KernelEngine>()
    @Volatile
    private var loadedEngine: KernelEngine? = null

    init {
        register(SingBoxFactory)
    }

    fun register(factory: EngineFactory) {
        factories[factory.id] = factory
        // 重新注册（例如测试替身）后允许再次初始化。
        initialized.remove(factory.id)
        registryErrors.remove(factory.id)
    }

    fun registerAll(factories: Iterable<EngineFactory>) {
        factories.forEach { register(it) }
    }

    fun factory(engine: KernelEngine): EngineFactory? = factories[engine]

    fun registered(): List<EngineFactory> = factories.values.sortedBy { it.id.ordinal }

    /** 初始化指定内核（幂等、异常隔离）。返回工厂（未注册时 null）。 */
    fun ensureInitialized(engine: KernelEngine, context: Context): EngineFactory? {
        val factory = factories[engine] ?: return null
        val appContext = context.applicationContext ?: context
        synchronized(lock) {
            // 同一进程只允许加载一个内核原生库：libbox/libmihomo/libxray 各带独立 Go runtime，
            // 真机实测同进程加载两个会在切换/关闭时原生崩溃（1.0.4/1.0.5）。切换内核必须重启进程。
            val loaded = loadedEngine
            if (loaded != null && loaded != engine) {
                registryErrors[engine] =
                    "当前进程已加载 ${engineDisplayName(loaded)} 内核，不能在同一进程加载 ${engineDisplayName(engine)}；需要重启应用进程后再切换内核"
                return factory
            }
            if (initialized.add(engine)) {
                loadedEngine = engine
                try {
                    factory.initialize(appContext)
                } catch (t: Throwable) {
                    // 1.0.16 第三轮：内核初始化错误原文（UI 错误 + logcat）统一脱敏。
                    val reason = com.yuybox.core.config.LogRedactor.redact(t.message ?: t.javaClass.simpleName)
                    registryErrors[engine] = "${factory.displayName} 内核初始化失败：$reason"
                    Log.e(TAG, com.yuybox.core.config.LogRedactor.redact("engine init failed: ${engine.wire}: $reason"))
                }
            }
        }
        factory.initError?.let { registryErrors.putIfAbsent(engine, it) }
        return factory
    }

    /** 当前进程已加载的内核（用于切换内核时判断是否需要重启进程）；未加载返回 null。 */
    fun loadedEngine(): KernelEngine? = loadedEngine

    /** 该内核是否已在当前进程初始化（不触发懒加载）。 */
    fun isInitialized(engine: KernelEngine): Boolean = initialized.contains(engine)

    /** 是否必须重启进程才能安全使用 [target]（该进程已加载了另一个内核的原生库）。 */
    fun requiresProcessRestart(target: KernelEngine): Boolean {
        val loaded = loadedEngine ?: return false
        return loaded != target
    }

    /** 初始化所有已注册内核；每个失败都被隔离，只记录错误。 */
    fun initializeAll(context: Context) {
        for (engine in factories.keys.sortedBy { it.ordinal }) {
            ensureInitialized(engine, context)
        }
    }

    /** 内核当前不可用原因；可用返回 null。未注册也算不可用。 */
    fun initError(engine: KernelEngine): String? {
        val factory = factories[engine]
        if (factory == null) return "${engineDisplayName(engine)} 内核未注册（当前安装不包含该内核）"
        return factory.initError ?: registryErrors[engine]
    }

    fun isAvailable(engine: KernelEngine): Boolean = initError(engine) == null

    fun displayName(engine: KernelEngine): String = factories[engine]?.displayName ?: engineDisplayName(engine)

    fun version(engine: KernelEngine): String = factories[engine]?.version.orEmpty()

    /** 创建引擎；不可用时抛出带可读原因的 IllegalStateException。 */
    fun create(engine: KernelEngine): Engine {
        val factory = factories[engine] ?: throw IllegalStateException(initError(engine))
        initError(engine)?.let { throw IllegalStateException(it) }
        return factory.create()
    }

    /** 用对应内核的工厂校验配置；通过返回 null。 */
    fun validateConfig(engine: KernelEngine, config: String): String? {
        val factory = factories[engine] ?: return initError(engine)
        initError(engine)?.let { return it }
        return runCatching { factory.validateConfig(config) }
            .getOrElse { it.message ?: it.javaClass.simpleName }
    }

    /** 单元测试重置初始化状态（不清除已注册工厂）。 */
    internal fun resetInitializationState() {
        synchronized(lock) {
            initialized.clear()
            registryErrors.clear()
            loadedEngine = null
        }
    }

    /** 单元测试注销某个内核的注册（避免测试替身污染其他用例）。 */
    internal fun unregisterForTest(engine: KernelEngine) {
        synchronized(lock) {
            factories.remove(engine)
            initialized.remove(engine)
            registryErrors.remove(engine)
        }
    }

    private fun engineDisplayName(engine: KernelEngine): String = when (engine) {
        KernelEngine.SING_BOX -> "sing-box"
        KernelEngine.MIHOMO -> "Mihomo"
        KernelEngine.XRAY -> "Xray"
    }
}
