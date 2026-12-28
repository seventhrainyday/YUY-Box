package com.yuybox.app.test

import android.os.ParcelFileDescriptor
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.VpnSocketProtector
import com.yuybox.core.model.ServiceMode
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket

/** 测速用、尚未连接的 TCP 套接字；抽出接口便于 JVM 单测注入，不触碰真实网络。 */
internal interface ProbeSocket : Closeable {
    fun setNoDelay()

    /** 底层 fd（未连接状态即可取得）；无法取得时返回 null。 */
    fun fd(): Int?

    fun connect(address: InetSocketAddress, timeoutMs: Int)
}

/** 每个测速连接新建一个套接字（批量测速逐连接 protect，不复用）。 */
internal fun interface ProbeSocketFactory {
    fun create(): ProbeSocket
}

/**
 * 建连前的 VPN 保护决策。返回 false 时 TcpTester 必须中止本次测速：
 * 关闭 socket，不尝试直连，避免已连接 VPN 时裸 socket 进入 TUN 被本地栈代答。
 */
internal fun interface TcpSocketGuard {
    /** [fd] 延迟读取 fd，只有当前状态确实需要 protect 时才会调用。 */
    fun beforeConnect(fd: () -> Int?): Boolean
}

/**
 * 默认策略：
 * - VPN 模式且服务处于 STARTING/STARTED/STOPPING：必须先对 fd 调
 *   YuyVpnService.protectSocket(fd) 且成功，才允许 connect；
 * - 未连接（STOPPED/FAILED）或仅代理模式（PROXY_ONLY，无 TUN）：无需保护，照常直连；
 * - protect 失败/抛异常/取不到 fd：一律失败（fail-closed）。
 */
internal class VpnSocketGuard(
    private val needsProtection: () -> Boolean,
    private val protect: (Int) -> Boolean,
) : TcpSocketGuard {
    override fun beforeConnect(fd: () -> Int?): Boolean {
        if (!needsProtection()) return true
        val value = runCatching { fd() }.getOrNull() ?: return false
        return runCatching { protect(value) }.getOrDefault(false)
    }

    companion object {
        fun live(): VpnSocketGuard = VpnSocketGuard(
            needsProtection = {
                requiresProtection(ServiceState.status.value, ServiceState.serviceMode.value)
            },
            protect = { fd -> VpnSocketProtector.protect(fd) },
        )

        /** 纯策略函数，便于单测覆盖状态矩阵。 */
        fun requiresProtection(status: ConnectionStatus, mode: ServiceMode): Boolean =
            mode == ServiceMode.VPN && when (status) {
                ConnectionStatus.STARTING, ConnectionStatus.STARTED, ConnectionStatus.STOPPING -> true
                ConnectionStatus.STOPPED, ConnectionStatus.FAILED -> false
            }
    }
}

/**
 * 真实 socket 实现。fd 通过 public API [ParcelFileDescriptor.fromSocket] 取得；
 * API 29+ 该调用会 dup 一个 fd，因此包装对象必须在 [close] 中显式关闭，避免每次测速泄漏 fd。
 * 取不到 fd 时返回 null，由 [VpnSocketGuard] 在 VPN 状态下明确失败。
 */
internal class RealProbeSocket : ProbeSocket {
    private val socket = Socket()
    private var fdWrapper: ParcelFileDescriptor? = null

    override fun setNoDelay() {
        socket.tcpNoDelay = true
    }

    override fun fd(): Int? {
        fdWrapper?.let { return runCatching { it.fd }.getOrNull()?.takeIf { value -> value >= 0 } }
        val wrapper = runCatching { ParcelFileDescriptor.fromSocket(socket) }.getOrNull() ?: return null
        val value = runCatching { wrapper.fd }.getOrNull()?.takeIf { it >= 0 }
        if (value == null) {
            // 取不到有效 fd 时也要关闭刚创建的 dup 包装，否则泄漏（API 29+ fromSocket 会 dup）。
            if (android.os.Build.VERSION.SDK_INT >= 29) runCatching { wrapper.close() }
            return null
        }
        fdWrapper = wrapper
        return value
    }

    override fun connect(address: InetSocketAddress, timeoutMs: Int) {
        socket.connect(address, timeoutMs)
    }

    override fun close() {
        // API 29+：ParcelFileDescriptor.fromSocket 会 dup 出一个新 fd，包装必须显式关闭，
        // 否则每次 VPN 态测速泄漏 1 个 fd。先关包装（dup），再关原 socket。
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            runCatching { fdWrapper?.close() }
            runCatching { socket.close() }
        } else {
            // 旧版本包装与 socket 共享同一 fd：只关 socket，避免二次 close。
            runCatching { socket.close() }
        }
        fdWrapper = null
    }
}
