package com.yuybox.app.engine.xray

import androidx.annotation.Keep
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.routePackage

/** 来源只取当前 VpnService 的实际 socket owner，禁止从请求头或节点凭据推断。 */
class XrayOwnerCallback internal constructor(
    private val host: EngineHost,
    private val log: (EngineLogLevel, String) -> Unit,
) {
    internal fun lookup(protocol: Int, source: String, sourcePort: Int, destination: String, destinationPort: Int): Int =
        runCatching { host.findConnectionOwner(protocol, source, sourcePort, destination, destinationPort)?.userId }
            .getOrNull()?.takeIf { it > 0 } ?: -1

    internal fun report(uid: Int, rule: String, outbound: String, domain: Boolean) {
        val level = if (outbound == "reject") EngineLogLevel.ERROR else EngineLogLevel.INFO
        val matched = rule.removePrefix("yuy-app-").ifEmpty { "other" }
        val target = if (domain) " destination=domain" else ""
        log(level, "[app-route] engine=xray package=${host.routePackage(uid)} uid=$uid rule=$matched outbound=$outbound$target")
    }
}

/**
 * libxray AAR 的 JNI 入口（由 F 线打包脚本构建）。
 *
 * 契约：
 * - [start]/[stop] 返回 null 表示成功，非 null 为错误信息；
 * - [version] 返回内核版本（正常为 "26.12.22"）；
 * - [queryStats] 返回 `{"<outboundTag>":{"uplink":N,"downlink":M}}`，未启动/无统计返回 `{}`。
 *
 * 原生层在 [start] 时把 tunFd 写入环境变量 `xray.tun.fd`，供 Xray 的 TUN 入站读取；
 * Kotlin 侧只 loan fd，不 close（fd 归 EngineHost/VpnService 所有）。
 *
 * 注意：本对象只在运行时加载 `libxray.so`，编译期不依赖 AAR；
 * 单元测试不要直接触碰它，使用 [XrayBridge] seam。
 */
@Keep
object XrayNative {
    init {
        System.loadLibrary("xray")
    }

    // 回调和实例一一绑定。旧实例的 worker 可能晚于 stop 退出，不得查询新宿主或写入新连接日志。
    private data class Binding(val generation: Long, val owner: XrayOwnerCallback)

    @Volatile private var active: Binding? = null
    private var generation = 0L

    @Synchronized
    fun start(configJson: String, tunFd: Int, homeDir: String, owner: XrayOwnerCallback): String? {
        val binding = Binding(++generation, owner)
        active = binding
        var success = false
        try {
            return nativeStart(configJson, tunFd, homeDir, binding.generation).also { success = it == null }
        } finally {
            if (!success) active = null
        }
    }

    @Synchronized
    fun stop(): String? {
        active = null
        return nativeStop()
    }

    // JNI 线程不能拿启动/停止锁，避免与关闭中的 TUN 栈抢锁。
    @JvmStatic
    fun lookupUid(
        token: Long,
        protocol: Int,
        source: String,
        sourcePort: Int,
        destination: String,
        destinationPort: Int,
    ): Int {
        val binding = active?.takeIf { it.generation == token } ?: return -1
        val uid = binding.owner.lookup(protocol, source, sourcePort, destination, destinationPort)
        return if (active === binding) uid else -1
    }

    @JvmStatic
    fun reportRoute(token: Long, uid: Int, rule: String, outbound: String, domain: Boolean) {
        active?.takeIf { it.generation == token }?.owner?.report(uid, rule, outbound, domain)
    }

    private external fun nativeStart(configJson: String, tunFd: Int, homeDir: String, generation: Long): String?
    private external fun nativeStop(): String?

    external fun version(): String

    external fun queryStats(): String
}
