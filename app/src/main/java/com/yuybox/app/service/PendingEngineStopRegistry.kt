package com.yuybox.app.service

import com.yuybox.app.engine.Engine

/**
 * 1.0.16 第九轮追加审计：停止未确认（超时/异常）的引擎引用登记表。
 *
 * engine.stop 超时后工作线程可能仍在 native 调用里，引擎也可能仍在运行。必须保留引擎引用，
 * 让下一次断开（包括服务销毁后新起的服务实例）继续有界重试停止；只有确认停止后才移除。
 * 进程死亡时内核随进程消失，因此这里只做进程内登记，不需要持久化。
 */
internal object PendingEngineStopRegistry {
    private val lock = Any()
    private var pending: List<Any> = emptyList()

    fun snapshot(): List<Any> = synchronized(lock) { pending }

    fun retain(engine: Any) {
        synchronized(lock) {
            if (pending.none { it === engine }) pending = pending + engine
        }
    }

    fun remove(engine: Any) {
        synchronized(lock) {
            pending = pending.filterNot { it === engine }
        }
    }

    fun clear() {
        synchronized(lock) { pending = emptyList() }
    }

    fun size(): Int = synchronized(lock) { pending.size }

    /** 1.0.16 第十轮追加审计：新会话启动/重载前的门禁查询。 */
    fun hasPending(): Boolean = synchronized(lock) { pending.isNotEmpty() }

    fun engines(): List<Engine> = snapshot().filterIsInstance<Engine>()
}
