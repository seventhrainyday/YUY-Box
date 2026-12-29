package com.yuybox.app.service

import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.engine.TunRequest

/**
 * 1.0.16 第九轮追加审计：按引擎实例隔离的 [EngineHost]。
 *
 * 引擎 stop 可能迟到完成（非协作 native 调用超时后才返回），或旧引擎仍有在途调用：
 * 只有该引擎仍是当前引擎时才允许 openTun/closeTun/registerTunInterface，
 * 避免旧 stop 迟到关闭新引擎建立的 TUN，或把旧接口名写进新会话状态。
 * 其余只读能力直接转发。
 */
internal class EngineScopedHost(
    private val delegate: EngineHost,
    private val isCurrent: () -> Boolean,
) : EngineHost {

    override fun openTun(request: TunRequest): Int {
        if (!isCurrent()) {
            throw IllegalStateException("stale engine openTun refused: engine is no longer current")
        }
        return delegate.openTun(request)
    }

    override fun closeTun() {
        // 旧引擎/迟到的 stop 不得关闭当前（新）TUN。
        if (!isCurrent()) return
        delegate.closeTun()
    }

    override fun protectSocket(fd: Int): Boolean = delegate.protectSocket(fd)

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): SocketOwner? = delegate.findConnectionOwner(
        ipProtocol,
        sourceAddress,
        sourcePort,
        destinationAddress,
        destinationPort,
    )

    override fun interfaces(): List<HostInterface> = delegate.interfaces()

    override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) =
        delegate.startDefaultInterfaceMonitor(listener)

    override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) =
        delegate.closeDefaultInterfaceMonitor(listener)

    override fun registerTunInterface(name: String) {
        if (!isCurrent()) return
        delegate.registerTunInterface(name)
    }

    override fun underlyingNetwork(): HostNetwork? = delegate.underlyingNetwork()

    override fun addUnderlyingNetworkListener(listener: () -> Unit): AutoCloseable =
        delegate.addUnderlyingNetworkListener(listener)

    override fun clearDnsCache() = delegate.clearDnsCache()
}
