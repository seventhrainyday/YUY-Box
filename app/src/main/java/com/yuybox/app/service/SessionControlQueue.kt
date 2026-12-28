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
 *
 * 1.0.16 第五轮追加审计：
 *  - stopFlow 与 reload/引擎失败/IPv6 跟随/守卫接管共用同一把 sessionMutex（见 YuyVpnService.stopEverything），
 *    队列消费者执行 STOP 时若 reload 正在挂起，必须等它结束，不能并发停引擎/关 TUN；
 *  - 切模式（ACTION_CYCLE_MODE）也进同一 FIFO 队列，不再 ioScope.launch 绕过队列；
 *  - EngineEvent.StopRequested 必须同时验会话代次与引擎代次（expectedGeneration / expectedEngineGeneration），
 *    只验 expectedEngine 挡不住旧代次/同引擎跨 reload 的迟到事件；
 *  - onDestroy 排空队列必须保留 STOP（见 SessionDestroyDrainPolicy），不能只 drain START 把 STOP 丢掉。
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

    /** 1.0.16 第五轮追加审计：通知栏切模式与 start/reload/stop 同队列串行（不再 ioScope.launch 绕过队列）。 */
    data class CycleMode(
        override val source: String,
        val requestGeneration: Long,
    ) : SessionControlCommand

    data class Stop(
        override val source: String,
        /** null = 执行时再推进 generation（EngineEvent.StopRequested）。 */
        val stopGeneration: Long?,
        val userStop: Boolean = false,
        val stopStartId: Int? = null,
        /** 非空时只在引擎仍为当前引擎时执行（旧引擎在途的 StopRequested 不得停掉新会话）。 */
        val expectedEngine: Any? = null,
        /** 非空时：事件提交时的会话代次；执行时会话已换代 → 旧事件丢弃，不得停新会话。 */
        val expectedGeneration: Long? = null,
        /**
         * 非空时：事件提交时的引擎代次；期间同引擎已 reload → 旧事件丢弃。
         * 1.0.16 第六轮：EngineEvent.StopRequested 的这里取事件在引擎 emit 时盖的戳（event.generation），
         * 不在服务接收时现读 engine.generation。
         */
        val expectedEngineGeneration: Long? = null,
        /** 停止完成（返回 true）后回写 ServiceState.error（onRevoke 原因）。 */
        val postErrorMessage: String? = null,
        /**
         * 1.0.16 第八轮追加审计 (a)：提交停止时的「新会话接受序号」。
         * 新会话（START）不推进 generation（它沿用停止后的代次），所以同一代次下也可能已有一个新会话
         * 被接受；超时收尾必须同时校验该序号，否则旧停止超时会清掉新会话 flag / 覆盖成 FAILED。
         * -1 表示未知（未经过服务入队入口，例如旧事件/测试直接构造），跳过该检查。
         */
        val acceptSeqAtSubmit: Long = -1L,
    ) : SessionControlCommand
}

class SessionControlQueue(
    /** 可注入时钟（单测用虚拟时间）：记录每条命令入队时间，用于 STOP 排队等待上限。 */
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /** 1.0.16 第八轮追加审计 (e)：队列容量上限，超限 [submit] 返回 false 并由调用方写明确错误。 */
    private val maxPending: Int = ControlQueuePolicy.MAX_PENDING,
) {
    private data class Entry(val command: SessionControlCommand, val enqueuedAtMs: Long)

    /** 1.0.16 第八轮追加审计 (d)：排队超时出队的命令连同实际排队时长。 */
    data class ExpiredCommand(val command: SessionControlCommand, val waitedMs: Long)

    private val lock = Any()
    private val pending = ArrayDeque<Entry>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** 返回 false 表示队列已满被拒绝（调用方必须写明确错误，不能静默丢弃）。 */
    fun submit(command: SessionControlCommand): Boolean {
        val accepted = synchronized(lock) {
            if (!ControlQueuePolicy.accepts(pending.size, maxPending)) {
                false
            } else {
                pending.addLast(Entry(command, nowMs()))
                true
            }
        }
        if (!accepted) return false
        wake.trySend(Unit)
        return true
    }

    /** 单消费者循环：严格按 submit 顺序执行（测试里可用可控调度驱动）。 */
    suspend fun consume(handler: suspend (SessionControlCommand) -> Unit) {
        consumeWithAge { command, _ -> handler(command) }
    }

    /**
     * 1.0.16 第七轮追加审计：消费者同时拿到命令在队列里的排队时长（ms）。
     * STOP 的等锁预算必须扣掉排队时间（总等待不超过 MAX_WAIT_MS）。
     */
    suspend fun consumeWithAge(handler: suspend (SessionControlCommand, Long) -> Unit) {
        while (true) {
            val next = synchronized(lock) { pending.removeFirstOrNull() }
            if (next == null) {
                wake.receive()
                continue
            }
            handler(next.command, (nowMs() - next.enqueuedAtMs).coerceAtLeast(0L))
        }
    }

    fun pendingSnapshot(): List<SessionControlCommand> = synchronized(lock) { pending.map { it.command } }

    fun hasPending(): Boolean = synchronized(lock) { pending.isNotEmpty() }

    fun pendingCount(): Int = synchronized(lock) { pending.size }

    /**
     * 1.0.16 第八轮追加审计 (d)：排队等待超过 [maxWaitMs] 仍未执行的任意控制命令出队返回。
     * 消费者的有界等待不能只覆盖 STOP：被前一条命令卡住时，排在后面的 START/RELOAD/CYCLE
     * 也必须按同一上限出队并给出明确结果，不能无限积压。
     */
    fun expirePending(maxWaitMs: Long = StopLockWaitPolicy.MAX_WAIT_MS): List<ExpiredCommand> =
        synchronized(lock) {
            val now = nowMs()
            val expired = mutableListOf<ExpiredCommand>()
            val remaining = ArrayDeque<Entry>()
            while (pending.isNotEmpty()) {
                val entry = pending.removeFirst()
                val age = (now - entry.enqueuedAtMs).coerceAtLeast(0L)
                if (age >= maxWaitMs) {
                    expired += ExpiredCommand(entry.command, age)
                } else {
                    remaining.addLast(entry)
                }
            }
            pending.addAll(remaining)
            expired
        }

    /**
     * 1.0.16 第七轮追加审计：排队等待超过 [maxWaitMs] 仍未执行的 STOP 出队并返回。
     * 消费者被前一条命令（例如挂起的 reload/start）卡住时，STOP 不能无限留在队列里让排在后面
     * 的新 START 永不执行：调用方必须按等锁超时同样写 FAILED + 清卡死标志。
     */
    fun expirePendingStops(maxWaitMs: Long = StopLockWaitPolicy.MAX_WAIT_MS): List<SessionControlCommand.Stop> =
        synchronized(lock) {
            val now = nowMs()
            val expired = mutableListOf<SessionControlCommand.Stop>()
            val remaining = ArrayDeque<Entry>()
            while (pending.isNotEmpty()) {
                val entry = pending.removeFirst()
                val command = entry.command
                if (command is SessionControlCommand.Stop && now - entry.enqueuedAtMs >= maxWaitMs) {
                    expired += command
                } else {
                    remaining.addLast(entry)
                }
            }
            pending.addAll(remaining)
            expired
        }

    /**
     * 1.0.16 第五轮追加审计：onDestroy 按 FIFO 顺序排空全部尚未执行的控制命令。
     * 旧实现 drainPendingStarts 只取 START 并 removeAll(START)，排在其后的 STOP 会被随服务销毁静默丢弃；
     * 由 [SessionDestroyDrainPolicy] 决定哪些 STOP 必须先执行、哪些 START 才允许重派。
     */
    fun drainPending(): List<SessionControlCommand> = synchronized(lock) {
        val all = pending.map { it.command }
        pending.clear()
        all
    }
}

/** 1.0.16 第五轮追加审计：onDestroy 排空控制队列后要按 FIFO 顺序执行的动作。 */
sealed interface SessionDestroyDrainAction {
    data class ExecuteStop(val command: SessionControlCommand.Stop) : SessionDestroyDrainAction
    data class RedispatchStart(val command: SessionControlCommand.Start) : SessionDestroyDrainAction
}

/**
 * 1.0.16 第五轮追加审计：onDestroy 的队列排空顺序。
 * - 队列里没有 STOP：待执行 START 全部重新派发（原第四轮语义）；
 * - 队列里最后一个 STOP 之前（含该 STOP 前面的 START）都已被该 STOP 取代：
 *   [START, STOP] 的终态是「已停止」，绝不能把 START 越过 STOP 重派（否则服务销毁后复活连接），
 *   而 STOP 本身必须保留并先执行（守卫确认/状态终态/错误回写不能随销毁丢失）；
 * - 最后一个 STOP 之后才入队的 START 是用户在停止之后的新连接请求，先执行 STOP 再重新派发这些 START。
 * - 排空时仍在队列中的 Reload/CycleMode 不做重派（服务已销毁，用户停止标记/新代次会让它们失效）。
 */
object SessionDestroyDrainPolicy {
    fun plan(pending: List<SessionControlCommand>): List<SessionDestroyDrainAction> {
        val lastStopIndex = pending.indexOfLast { it is SessionControlCommand.Stop }
        if (lastStopIndex < 0) {
            return pending.filterIsInstance<SessionControlCommand.Start>()
                .map { SessionDestroyDrainAction.RedispatchStart(it) }
        }
        val stops = pending.take(lastStopIndex + 1)
            .filterIsInstance<SessionControlCommand.Stop>()
            .map { SessionDestroyDrainAction.ExecuteStop(it) }
        val trailingStarts = pending.drop(lastStopIndex + 1)
            .filterIsInstance<SessionControlCommand.Start>()
            .map { SessionDestroyDrainAction.RedispatchStart(it) }
        return stops + trailingStarts
    }
}
