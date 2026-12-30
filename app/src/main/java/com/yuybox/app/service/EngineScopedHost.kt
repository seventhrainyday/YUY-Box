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
 * 只有该引擎仍是当前引擎时才允许 openTun/closeTun/protectSocket/registerTunInterface，
 * 避免旧 stop 迟到关闭新引擎建立的 TUN，或把旧接口名写进新会话状态。
 * 其余只读能力直接转发。
 *
 * 1.0.16 第十轮追加审计：
 * - protectSocket 也必须按引擎身份拦截：旧引擎迟到的 protect 不得作用于新会话的 socket/fd
 *   （非当前引擎直接返回 false 并记录日志）；
 * - 仅靠这里的 isCurrent() 预检查存在「检查通过后被新引擎替换」的竞态，因此服务侧还传入
 *   [openTunScoped]/[closeTunScoped]/[registerTunScoped]/[protectScoped]，
 *   在 tunLock 内用引擎身份 + TUN 归属做原子比较交换，旧引擎绝不能关闭/替换新 TUN。
 */
internal class EngineScopedHost(
    private val delegate: EngineHost,
    private val engineToken: Any,
    private val isCurrent: () -> Boolean,
    private val onStaleCall: (String) -> Unit = {},
    private val openTunScoped: ((Any, TunRequest) -> Int)? = null,
    private val closeTunScoped: ((Any) -> Boolean)? = null,
    private val registerTunScoped: ((Any, String) -> Boolean)? = null,
    private val protectScoped: ((Any, Int) -> Boolean)? = null,
) : EngineHost {
    override fun isInteractive(): Boolean = delegate.isInteractive()

    override fun openTun(request: TunRequest): Int {
        if (!isCurrent()) {
            onStaleCall("stale engine openTun refused: engine is no longer current")
            throw IllegalStateException("stale engine openTun refused: engine is no longer current")
        }
        val scoped = openTunScoped
        if (scoped != null) {
            // 服务侧在 tunLock 内再次原子校验 currentEngine/tunOwner，消除检查-执行竞态。
            return scoped(engineToken, request)
        }
        return delegate.openTun(request)
    }

    override fun closeTun() {
        val scoped = closeTunScoped
        if (scoped != null) {
            // 服务侧在 tunLock 内按引擎身份 + TUN 归属原子判定，旧引擎绝不可能关闭新 TUN。
            val closed = scoped(engineToken)
            if (!closed && !isCurrent()) {
                onStaleCall("stale engine closeTun ignored: engine is no longer current")
            }
            return
        }
        // 旧引擎/迟到的 stop 不得关闭当前（新）TUN。
        if (!isCurrent()) {
            onStaleCall("stale engine closeTun ignored: engine is no longer current")
            return
        }
        delegate.closeTun()
    }

    override fun protectSocket(fd: Int): Boolean {
        // 1.0.16 第十轮：旧引擎迟到的 protect 不得作用于新会话的 socket/fd。
        if (!isCurrent()) {
            onStaleCall("stale engine protectSocket refused: fd=$fd")
            return false
        }
        val scoped = protectScoped
        if (scoped != null) {
            val protected = scoped(engineToken, fd)
            if (!protected && !isCurrent()) {
                onStaleCall("stale engine protectSocket refused during call: fd=$fd")
            }
            return protected
        }
        return delegate.protectSocket(fd)
    }

    override fun ownerForUid(uid: Int): SocketOwner? = if (isCurrent()) delegate.ownerForUid(uid) else null

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): SocketOwner? = if (!isCurrent()) null else delegate.findConnectionOwner(
        ipProtocol,
        sourceAddress,
        sourcePort,
        destinationAddress,
        destinationPort,
    )?.takeIf { isCurrent() }

    override fun interfaces(): List<HostInterface> = delegate.interfaces()

    override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) =
        delegate.startDefaultInterfaceMonitor(listener)

    override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) =
        delegate.closeDefaultInterfaceMonitor(listener)

    override fun registerTunInterface(name: String) {
        val scoped = registerTunScoped
        if (scoped != null) {
            val registered = scoped(engineToken, name)
            if (!registered && !isCurrent()) {
                onStaleCall("stale engine registerTunInterface ignored: name=$name")
            }
            return
        }
        if (!isCurrent()) {
            onStaleCall("stale engine registerTunInterface ignored: name=$name")
            return
        }
        delegate.registerTunInterface(name)
    }

    override fun underlyingNetwork(): HostNetwork? = delegate.underlyingNetwork()

    override fun addUnderlyingNetworkListener(listener: () -> Unit): AutoCloseable =
        delegate.addUnderlyingNetworkListener(listener)

    override fun clearDnsCache() = delegate.clearDnsCache()
}
