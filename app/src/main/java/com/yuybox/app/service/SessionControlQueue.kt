package com.yuybox.app.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
    /**
     * 1.0.16 第十轮追加审计：提交时的「新会话接受序号」（submitControlCommand 锁内盖戳）。
     * 队列拒绝/排队超时/等锁超时收尾必须带它做代次 + acceptSeq 复检，不能硬编码 -1 跳过检查。
     * -1 表示未知（直接构造命令的旧调用/测试），按保守处理。
     * 1.0.16 第十一轮追加审计：服务提交入口在 controlStateLock 内一律覆盖盖戳
     * （见 [withAcceptSeqAtSubmit]），命令自带的值（-1 或调用方预置）不得绕过盖戳。
     */
    val acceptSeqAtSubmit: Long

    /**
     * 1.0.16 第十一轮追加审计：用 [seq] 覆盖命令的 acceptSeqAtSubmit（无论原值是否为 -1/预置值）。
     * 必须在与 sessionAcceptSeq 递增共用的控制状态锁内调用（见 ControlCommandStampGate）。
     */
    fun withAcceptSeqAtSubmit(seq: Long): SessionControlCommand = when (this) {
        is Start -> copy(acceptSeqAtSubmit = seq)
        is Reload -> copy(acceptSeqAtSubmit = seq)
        is CycleMode -> copy(acceptSeqAtSubmit = seq)
        is Stop -> copy(acceptSeqAtSubmit = seq)
    }

    data class Start(
        override val source: String,
        val requestGeneration: Long,
        val startId: Int = 0,
        val userInitiated: Boolean = true,
        override val acceptSeqAtSubmit: Long = -1L,
        /** 1.0.16 第十轮：restore/trampoline START（入口已把状态写成 STARTING），被拒绝必须写终态。 */
        val restore: Boolean = false,
        /**
         * 1.0.16 第十一轮追加审计：restore START 的目标内核与跳板 requestToken。
         * onDestroy 重派时必须原样带回（EXTRA_TARGET_ENGINE / EXTRA_RESTART_GENERATION），
         * 不能让重派后的 START 变成「无目标/无令牌」的另一轮恢复。
         */
        val restoreTarget: String? = null,
        val restartGeneration: String? = null,
    ) : SessionControlCommand

    data class Reload(
        override val source: String,
        val requestGeneration: Long,
        val startId: Int = 0,
        /** 1.0.16 第十轮：提交时的新会话接受序号（见 [Start.acceptSeqAtSubmit]）。 */
        override val acceptSeqAtSubmit: Long = -1L,
    ) : SessionControlCommand

    /** 1.0.16 第五轮追加审计：通知栏切模式与 start/reload/stop 同队列串行（不再 ioScope.launch 绕过队列）。 */
    data class CycleMode(
        override val source: String,
        val requestGeneration: Long,
        /** 1.0.16 第十轮：提交时的新会话接受序号（见 [Start.acceptSeqAtSubmit]）。 */
        override val acceptSeqAtSubmit: Long = -1L,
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
        override val acceptSeqAtSubmit: Long = -1L,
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
    private var submissionSequence = 0L

    /** 返回 false 表示队列已满被拒绝（调用方必须写明确错误，不能静默丢弃）。 */
    fun submit(command: SessionControlCommand): Boolean {
        val accepted = synchronized(lock) {
            if (!ControlQueuePolicy.accepts(pending.size, maxPending)) {
                false
            } else {
                pending.addLast(Entry(command, nowMs()))
                submissionSequence += 1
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

    /** Accepted commands invalidate health plans even before the consumer obtains sessionMutex. */
    internal fun submittedSequence(): Long = synchronized(lock) { submissionSequence }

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
     * 1.0.16 第十一轮追加审计：逐条取出过期命令（FIFO 顺序取第一条已过期的）。
     * 看门狗用它在处理完一条后才取下一条：单条处理抛错/取消不会让同批其它过期命令
     * 随整批出队而丢失（[expirePending] 仍保留给需要整批快照的调用方/测试）。
     */
    fun expireNext(maxWaitMs: Long = StopLockWaitPolicy.MAX_WAIT_MS): ExpiredCommand? =
        synchronized(lock) {
            val now = nowMs()
            val index = pending.indexOfFirst { entry ->
                (now - entry.enqueuedAtMs).coerceAtLeast(0L) >= maxWaitMs
            }
            if (index < 0) {
                null
            } else {
                val entry = pending.removeAt(index)
                ExpiredCommand(entry.command, (now - entry.enqueuedAtMs).coerceAtLeast(0L))
            }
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

    /**
     * 1.0.16 第十一轮追加审计：onDestroy 已为 restore 写出 FAILED 终态（service-destroyed）时，
     * 不得再把 pending 的 restore START 重派给新服务实例——否则新实例会把 FAILED 当未发生，
     * 重新写 STARTING 并复活自动恢复。自动恢复只能由守卫看门狗/跳板以新 generation 重新发起。
     * 非 restore 的用户 START 仍可重派（保留 userInitiated 语义）。
     */
    fun shouldRedispatchStartAfterDestroy(
        start: SessionControlCommand.Start,
        restoreTerminalWritten: Boolean,
    ): Boolean = !(start.restore && restoreTerminalWritten)
}

/**
 * 1.0.16 第十轮追加审计：控制队列排队上限看门狗的「退出瞬间新命令入队」竞态修复。
 *
 * 旧实现：看门狗循环发现队列空 → 退出 try → finally 清槽 → 在 finally 之外补查 hasPending。
 * 存在两个缺口：
 *  - 补查在 finally 之外：处理过期命令抛异常/协程取消时直接跳过补查，队列里残留命令无人超时；
 *  - 退出瞬间新命令入队：submit 触发的 ensure 可能因槽仍被旧任务占用而启动失败，
 *    若旧任务已过补查点，新命令就再也没有看门狗。
 * 现在：先释放单实例槽，再在同一 finally 内补查；有 pending 就补起一份看门狗（异常/取消路径同样执行）。
 * 所有动作都在 finally 内完成，保证「看门狗退出」与「新命令入队」不会留下无人看管的命令。
 */
class QueueDeadlineWatcher(
    private val scope: CoroutineScope,
    private val queue: SessionControlQueue,
    private val maxWaitMs: Long = StopLockWaitPolicy.MAX_WAIT_MS,
    private val intervalMs: Long = ControlQueuePolicy.WATCH_INTERVAL_MS,
    private val onExpired: (SessionControlQueue.ExpiredCommand) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    /**
     * 测试注入：看门狗退出、释放单实例槽之前调用。
     * 用于模拟「退出瞬间新命令入队」（此时槽仍被占用，submit 触发的 ensure 不会启动第二份）。
     */
    private val onBeforeSlotRelease: () -> Unit = {},
) {
    private val slot = SingleInstanceJobSlot()

    fun isActive(): Boolean = slot.isActive()

    /**
     * 原子单实例启动看门狗（已有 active 任务返回 false，不启动第二份）。
     * 任务退出时在 finally 内先释放槽、再补查 pending，有则重新调度一份。
     */
    fun ensure(): Boolean = slot.launchIfIdle { token ->
        scope.launch {
            try {
                while (currentCoroutineContext().isActive) {
                    // 1.0.16 第十一轮追加审计：逐条取出并处理过期命令；单条抛错只上报 onError，
                    // 继续处理剩余命令（整批出队后 forEach 抛错会丢掉同批尚未处理的命令）。
                    while (true) {
                        val expired = queue.expireNext(maxWaitMs) ?: break
                        try {
                            onExpired(expired)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            runCatching { onError(t) }
                        }
                    }
                    if (!queue.hasPending()) break
                    delay(intervalMs.coerceAtLeast(1L))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onError(t)
            } finally {
                // 1) 退出瞬间新命令入队：submit 可能因槽仍被旧任务占用而未能启动看门狗。
                onBeforeSlotRelease()
                // 2) 必须先释放槽，后面的补查/并发 submit 才能启动新看门狗。
                slot.clear(token)
                // 3) 补查：异常/取消/正常退出都执行；有 pending 就补起一份，绝不让命令无人超时。
                if (queue.hasPending() && scope.isActive) {
                    ensure()
                }
            }
        }
    }
}
