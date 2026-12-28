package com.yuybox.app.service

import kotlinx.coroutines.channels.Channel

/**
 * 1.0.16 第四轮追加审计：会话控制命令（start / reload / stop）的 FIFO 串行队列。
 *
 * 取代 onStartCommand/onRevoke/StopRequested 里各自 `ioScope.launch { sessionMutex.withLock }`：
 * 多个 launch 抢锁顺序不确定，会出现
 *  - ACTION_STOP 刚入队、ACTION_START 先拿到锁 → START 被 stopInProgress 拒绝，或被随后 STOP 反杀；
 *  - START 先跑把 stopInProgress/stopping 清掉，pending STOP 反而停掉刚启动的新会话。
 * 现在所有控制命令在调用线程同步入队，单消费者严格按到达顺序逐个执行。
 */
sealed interface SessionControlCommand {
    val source: String

    data class Start(
        override val source: String,
        val requestGeneration: Long,
        val startId: Int = 0,
        val userInitiated: Boolean = true,
    ) : SessionControlCommand

    data class Reload(
        override val source: String,
        val requestGeneration: Long,
        val startId: Int = 0,
    ) : SessionControlCommand

    data class Stop(
        override val source: String,
        /** null = 执行时再推进 generation（EngineEvent.StopRequested）。 */
        val stopGeneration: Long?,
        val userStop: Boolean = false,
        val stopStartId: Int? = null,
        /** 非空时只在引擎仍为当前引擎时执行（旧引擎在途的 StopRequested 不得停掉新会话）。 */
        val expectedEngine: Any? = null,
        /** 停止完成（返回 true）后回写 ServiceState.error（onRevoke 原因）。 */
        val postErrorMessage: String? = null,
    ) : SessionControlCommand
}

class SessionControlQueue {
    private val lock = Any()
    private val pending = ArrayDeque<SessionControlCommand>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    fun submit(command: SessionControlCommand): Boolean {
        synchronized(lock) { pending.addLast(command) }
        wake.trySend(Unit)
        return true
    }

    /** 单消费者循环：严格按 submit 顺序执行（测试里可用可控调度驱动）。 */
    suspend fun consume(handler: suspend (SessionControlCommand) -> Unit) {
        while (true) {
            val next = synchronized(lock) { pending.removeFirstOrNull() }
            if (next == null) {
                wake.receive()
                continue
            }
            handler(next)
        }
    }

    fun pendingSnapshot(): List<SessionControlCommand> = synchronized(lock) { pending.toList() }

    fun hasPending(): Boolean = synchronized(lock) { pending.isNotEmpty() }

    /**
     * 1.0.16 第四轮追加审计：onDestroy 兜底——取出尚未执行的 START 命令（正常已被 stopSelf(startId)
     * 语义挡住；系统杀服务等剩余窗口兜底）供重新派发，绝不静默吞掉启动请求。
     */
    fun drainPendingStarts(): List<SessionControlCommand.Start> = synchronized(lock) {
        val starts = pending.filterIsInstance<SessionControlCommand.Start>()
        if (starts.isNotEmpty()) pending.removeAll { it is SessionControlCommand.Start }
        starts
    }
}
