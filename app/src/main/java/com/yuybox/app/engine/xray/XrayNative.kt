package com.yuybox.app.engine.xray

/**
 * libxray AAR 的 JNI 入口（由 F 线打包脚本构建）。
 *
 * 契约：
 * - [start]/[stop] 返回 null 表示成功，非 null 为错误信息；
 * - [version] 返回内核版本（正常为 "26.9.30"）；
 * - [queryStats] 返回 `{"<outboundTag>":{"uplink":N,"downlink":M}}`，未启动/无统计返回 `{}`。
 *
 * 原生层在 [start] 时把 tunFd 写入环境变量 `xray.tun.fd`，供 Xray 的 TUN 入站读取；
 * Kotlin 侧只 loan fd，不 close（fd 归 EngineHost/VpnService 所有）。
 *
 * 注意：本对象只在运行时加载 `libxray.so`，编译期不依赖 AAR；
 * 单元测试不要直接触碰它，使用 [XrayBridge] seam。
 */
object XrayNative {
    init {
        System.loadLibrary("xray")
    }

    external fun start(configJson: String, tunFd: Int, homeDir: String): String?

    external fun stop(): String?

    external fun version(): String

    external fun queryStats(): String
}
