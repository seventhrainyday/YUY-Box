package com.yuybox.app.engine.mihomo

import androidx.annotation.Keep
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.routePackage
import java.util.concurrent.atomic.AtomicLong

/**
 * Mihomo 内核 JNI 入口（自建 c-shared 库 `libmihomo.so`，不是 gomobile 绑定）。
 *
 * 说明：libbox.aar 已内含 gomobile 的 `go.Seq` 类，不能再引入第二个 gomobile AAR；
 * 因此 Mihomo 走自建 Go c-shared + JNI shim，Kotlin 侧只声明这些 external 方法。
 * 方法签名必须与仓库 `mihomo-jni/` 的 jni.c 保持一致。
 *
 * - [start] 返回 null 表示成功，否则返回可读错误文本；
 * - [stop] 停止内核并释放监听/TUN；返回 null 表示成功，否则返回错误文本；
 * - [version] 返回构建时注入的版本号（v1.19.36）。
 */
@Keep
object MihomoNative {
    init {
        System.loadLibrary("mihomo")
    }

    @Keep
    external fun start(
        configYaml: String,
        tunFd: Int,
        homeDir: String,
        controllerAddr: String,
        secret: String,
        epoch: Long,
    ): String?

    // Called on arbitrary Go worker threads. Keep both JVM names and descriptors stable.
    @Keep
    @JvmStatic
    fun ownerUid(epoch: Long, protocol: Int, src: String, sport: Int, dst: String, dport: Int): Int =
        RealMihomoNativeBridge.routes(epoch)?.ownerUid(protocol, src, sport, dst, dport) ?: -1

    @Keep
    @JvmStatic
    fun routeResult(epoch: Long, uid: Int, rule: String, outbound: String, failure: Int, domain: Boolean) {
        RealMihomoNativeBridge.routes(epoch)?.record(uid, rule, outbound, failure, domain)
    }

    @Keep
    external fun stop(): String?

    @Keep
    external fun version(): String
}

/** 可替换的 JNI 桥（便于 JVM 单测注入替身；生产实现直接转发 [MihomoNative]）。 */
internal interface MihomoNativeBridge {
    fun start(configYaml: String, tunFd: Int, homeDir: String, controllerAddr: String, secret: String, routes: MihomoAppRoutes): String?

    fun stop(): String?

    fun version(): String
}

/**
 * 延迟触碰 [MihomoNative]，避免仅引用本对象就触发 System.loadLibrary；
 * 初始化失败由 [MihomoFactory] 隔离成 initError，不拖垮其它内核。
 */
internal object RealMihomoNativeBridge : MihomoNativeBridge {
    @Volatile private var current: MihomoAppRoutes? = null

    fun routes(epoch: Long): MihomoAppRoutes? = current?.takeIf { it.epoch == epoch }

    override fun start(
        configYaml: String,
        tunFd: Int,
        homeDir: String,
        controllerAddr: String,
        secret: String,
        routes: MihomoAppRoutes,
    ): String? {
        current = routes
        var started = false
        try {
            val error = MihomoNative.start(configYaml, tunFd, homeDir, controllerAddr, secret, routes.epoch)
            started = error == null
            return error
        } finally {
            if (!started) current = null
        }
    }

    override fun stop(): String? {
        current = null
        return MihomoNative.stop()
    }

    override fun version(): String = MihomoNative.version()
}

/** A fresh epoch for every native start, including rollback to the same config and TUN. */
internal class MihomoAppRoutes(
    private val host: EngineHost,
    private val log: (EngineLogLevel, String) -> Unit,
) {
    val epoch = nextEpoch.incrementAndGet()
    private val recent = LinkedHashMap<String, Long>()

    fun ownerUid(protocol: Int, src: String, sport: Int, dst: String, dport: Int): Int = try {
        host.findConnectionOwner(protocol, src, sport, dst, dport)?.userId?.takeIf { it > 0 } ?: -1
    } catch (_: Exception) {
        // The resolver rejects this flow and reports OWNER_UNAVAILABLE. Never log the tuple.
        -1
    }

    fun record(uid: Int, rule: String, outbound: String, failure: Int = 0, domain: Boolean = false) {
        val suffix = when (failure) {
            0 -> ""
            2 -> " status=dial_failed reason=REALITY_AUTH"
            else -> " status=dial_failed reason=DIAL_ERROR"
        }
        val target = if (domain) " destination=domain" else ""
        val message = "[app-route] engine=mihomo package=${host.routePackage(uid)} uid=$uid rule=$rule outbound=$outbound$target$suffix"
        recordOnce(message, failure != 0 || rule.endsWith("_UNAVAILABLE"))
    }

    @Synchronized
    private fun recordOnce(message: String, failed: Boolean) {
        // Per-datagram lookup failures must not flood the engine's event queue.
        val now = System.nanoTime()
        recent[message]?.let { if (now - it < 1_000_000_000L) return }
        if (recent.size >= 128) recent.remove(recent.keys.first())
        recent[message] = now
        val level = if (failed) EngineLogLevel.ERROR else EngineLogLevel.INFO
        log(level, message)
    }

    private companion object {
        val nextEpoch = AtomicLong()
    }
}
