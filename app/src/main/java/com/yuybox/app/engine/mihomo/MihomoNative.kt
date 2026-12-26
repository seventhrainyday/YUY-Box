package com.yuybox.app.engine.mihomo

import androidx.annotation.Keep

/**
 * Mihomo 内核 JNI 入口（自建 c-shared 库 `libmihomo.so`，不是 gomobile 绑定）。
 *
 * 说明：libbox.aar 已内含 gomobile 的 `go.Seq` 类，不能再引入第二个 gomobile AAR；
 * 因此 Mihomo 走自建 Go c-shared + JNI shim，Kotlin 侧只声明这些 external 方法。
 * 方法签名必须与仓库 `mihomo-jni/` 的 jni.c 保持一致。
 *
 * - [start] 返回 null 表示成功，否则返回可读错误文本；
 * - [stop] 停止内核并释放监听/TUN；返回 null 表示成功，否则返回错误文本；
 * - [version] 返回构建时注入的版本号（v1.19.0）。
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
    ): String?

    @Keep
    external fun stop(): String?

    @Keep
    external fun version(): String
}

/** 可替换的 JNI 桥（便于 JVM 单测注入替身；生产实现直接转发 [MihomoNative]）。 */
internal interface MihomoNativeBridge {
    fun start(configYaml: String, tunFd: Int, homeDir: String, controllerAddr: String, secret: String): String?

    fun stop(): String?

    fun version(): String
}

/**
 * 延迟触碰 [MihomoNative]，避免仅引用本对象就触发 System.loadLibrary；
 * 初始化失败由 [MihomoFactory] 隔离成 initError，不拖垮其它内核。
 */
internal object RealMihomoNativeBridge : MihomoNativeBridge {
    override fun start(
        configYaml: String,
        tunFd: Int,
        homeDir: String,
        controllerAddr: String,
        secret: String,
    ): String? = MihomoNative.start(configYaml, tunFd, homeDir, controllerAddr, secret)

    override fun stop(): String? = MihomoNative.stop()

    override fun version(): String = MihomoNative.version()
}
