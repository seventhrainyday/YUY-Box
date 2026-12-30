package com.yuybox.app.service

import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * 22：会话状态迁移共用的会话代次（session generation）。
 * - 停止（ACTION_STOP / stopEverything / onRevoke）必须先 [next] 递增，使此前已进入队列的
 *   start/reload 在下一阶段或提交前校验失败被丢弃；
 * - start/reload 入口捕获 token，在各阶段与提交前用 [SessionGatePolicy.decideCommit] 校验；
 * - 1.0.16 追加审计：新进程不能恒从 0 开始（守卫 stopAfterNewTunEstablished 会一直判 generation
 *   无效）。默认起始值改为有效值 1，并支持从持久化值恢复；同进程 [next] 递增语义不变。
 */
class SessionGeneration private constructor(private val value: AtomicLong) {
    constructor(initial: Long = 1L) : this(AtomicLong(initial))

    fun current(): Long = value.get()

    fun next(): Long = value.incrementAndGet()

    fun isCurrent(token: Long): Boolean = token == value.get()

    companion object {
        /** 新进程没有持久化记录时的有效起始代次（必须 > 0）。 */
        const val INITIAL_GENERATION = 1L

        /** 持久化值 <= 0/缺失时回退到有效起始值；有值则从该值继续，保持跨进程单调递增。 */
        fun initialFromPersisted(persisted: Long?): Long =
            if (persisted != null && persisted > 0L) persisted else INITIAL_GENERATION

        fun fromPersisted(persisted: Long?): SessionGeneration =
            SessionGeneration(initialFromPersisted(persisted))

        // ===== 1.0.16 第十二轮追加审计：进程级共享会话状态 =====
        // 服务实例重建时旧实例的 onDestroy finalizer 仍在后台运行；若 generation/acceptSeq 是
        // 实例字段，旧 finalizer 永远看不到新实例已推进的会话，会把过期状态当成当前会话。
        // 这里改为进程级静态共享（同进程所有实例读写同一组 AtomicLong），并共享控制状态锁，
        // 使「isCurrent 校验 + 动作」跨实例也不会被新会话接受插入。
        private val sharedLock = Any()
        private val sharedGeneration = AtomicLong(INITIAL_GENERATION)
        private val sharedAcceptSeqValue = AtomicLong(0L)
        private val sharedControlLock = Any()
        private val sharedSessionMutex = Mutex()
        private var sharedInitialized = false

        /**
         * 进程级共享的会话代次视图。首次调用从持久化值恢复；后续实例/旧 finalizer 复用同一值，
         * 持久化值更高时单调提升（绝不回退）。
         */
        fun sharedFromPersisted(persisted: Long?): SessionGeneration = synchronized(sharedLock) {
            val persistedValue = initialFromPersisted(persisted)
            if (!sharedInitialized) {
                sharedGeneration.set(persistedValue)
                sharedInitialized = true
            } else if (persistedValue > sharedGeneration.get()) {
                sharedGeneration.set(persistedValue)
            }
            SessionGeneration(sharedGeneration)
        }

        /** 进程级共享的「新会话接受序号」原子量（与 generation 一样跨服务实例共享）。 */
        fun sharedAcceptSeq(): AtomicLong = sharedAcceptSeqValue

        /** 进程级共享的控制状态锁（generation/acceptSeq 递增与 finalizer 校验共用）。 */
        fun sharedControlStateLock(): Any = sharedControlLock

        /**
         * 进程级共享的会话互斥锁：旧实例 finalizer 的停止执行与新实例的会话接受/启动必须串行，
         * 否则旧 finalizer 通过 isCurrent 检查后、stopFlow 写状态前仍可能被新实例会话插入。
         */
        fun sharedSessionMutex(): Mutex = sharedSessionMutex

        fun currentSharedGeneration(): Long = sharedGeneration.get()

        fun currentSharedAcceptSeq(): Long = sharedAcceptSeqValue.get()

        /** 测试用：重置进程级共享状态，避免用例间相互影响。 */
        fun resetSharedForTest(
            generation: Long = INITIAL_GENERATION,
            acceptSeq: Long = 0L,
        ) {
            synchronized(sharedLock) {
                sharedGeneration.set(generation)
                sharedAcceptSeqValue.set(acceptSeq)
                sharedInitialized = true
            }
        }
    }
}

/** 22/27：start/reload 请求进入会话队列后的明确结果，禁止静默 return。 */
sealed interface SessionRequestResult {
    data class Accepted(val token: Long) : SessionRequestResult
    /** stopping=true：调用方必须写终态（STOPPED）并记录原因/恢复失败状态。 */
    data object RejectedStopping : SessionRequestResult
    /** 入队后 generation 已被停止/新请求推进：旧请求必须丢弃，不得复活会话。 */
    data object DiscardedOldGeneration : SessionRequestResult
}

/** 22/27：提交前 generation 校验失败（会话已被停止/新代次取代），必须丢弃本次提交且不复活会话。 */
class SessionSupersededException(message: String) : Exception(message)

/**
 * 22/27：SessionSupersededException 的统一收尾判定。
 *
 * 关键不变量（1.0.16 审计 #4）：提交前被停止/新代次取代时，引擎可能已经启动/重载完成
 * （startEngine 成功但尚未提交 STARTED）——此时绝不能只把 UI 状态改成 STOPPED 让引擎继续在跑
 * （引擎在跑而 UI 显示已停止 = 假状态）。必须先真的把引擎停掉（或回滚），再写终态。
 */
object SessionSupersededPolicy {
    /** 引擎仍在运行时必须先停引擎/回滚；引擎本来就没起来时才允许只写终态。 */
    fun requiresEngineStop(engineRunning: Boolean): Boolean = engineRunning

    /**
     * 收尾终态：
     * - 引擎没能停下（stop 抛错）→ FAILED（明示异常，绝不当成已停止）；
     * - 当前是 FAILED（守卫 VPN 接管 / 现有 TUN 阻断）→ 保持 FAILED，不得被覆盖成 STOPPED；
     * - 其余（STOPPING/STARTING/STARTED/STOPPED/undefined）→ STOPPED（停止已被请求）。
     */
    fun terminalStatus(current: ConnectionStatus, engineStillRunning: Boolean): ConnectionStatus = when {
        engineStillRunning -> ConnectionStatus.FAILED
        current == ConnectionStatus.FAILED -> ConnectionStatus.FAILED
        else -> ConnectionStatus.STOPPED
    }
}

object SessionGatePolicy {
    enum class CommitDecision { COMMIT, DISCARD_STOPPING, DISCARD_SUPERSEDED }

    fun decideStart(stopping: Boolean, requestGeneration: Long, currentGeneration: Long): SessionRequestResult = when {
        stopping -> SessionRequestResult.RejectedStopping
        requestGeneration != currentGeneration -> SessionRequestResult.DiscardedOldGeneration
        else -> SessionRequestResult.Accepted(requestGeneration)
    }

    /** 提交前校验：返回 COMMIT 才允许写 STARTED/元数据/hash。 */
    fun decideCommit(stopping: Boolean, token: Long, currentGeneration: Long): CommitDecision = when {
        stopping -> CommitDecision.DISCARD_STOPPING
        token != currentGeneration -> CommitDecision.DISCARD_SUPERSEDED
        else -> CommitDecision.COMMIT
    }

    /** stopping=true 时写入的终态状态（不许把服务留在 STARTING/STARTED 假连接）。 */
    fun stoppingTerminalStatus(): ConnectionStatus = ConnectionStatus.STOPPED

    /** stopping=true 的明确拒绝原因（供 serviceLog / restore status failed 文本）。 */
    fun stoppingReason(source: String, generation: Long): String =
        "会话请求被拒绝：服务正在停止（source=$source, generation=$generation），未启动/重载任何引擎"
}

/**
 * 23：同 hash reload 跳过门控。
 * 只有「健康 STARTED + 引擎仍在 + TUN 校验通过 + 守卫未阻断」才允许跳过；
 * 守卫阻断态（黑洞 TUN）下绝不能因为 hash 相同而把状态改写成 STARTED/已连接，必须完整重建。
 */
data class ReloadSkipState(
    val hashMatches: Boolean,
    val status: ConnectionStatus,
    val hasEngine: Boolean,
    val serviceMode: ServiceMode,
    val tunEstablished: Boolean,
    val guardBlocking: Boolean,
)

object ReloadSkipPolicy {
    enum class Decision { SKIP_HEALTHY, REBUILD }

    fun decide(state: ReloadSkipState): Decision {
        if (!state.hashMatches) return Decision.REBUILD
        if (state.status != ConnectionStatus.STARTED) return Decision.REBUILD
        if (!state.hasEngine) return Decision.REBUILD
        if (state.guardBlocking) return Decision.REBUILD
        // VPN 模式必须有本服务建立的 TUN；仅代理模式没有 TUN 才是健康状态。
        if (state.serviceMode == ServiceMode.VPN && !state.tunEstablished) return Decision.REBUILD
        return Decision.SKIP_HEALTHY
    }

    /** 同 hash 跳过时仍必须提交新 meta（节点名/分组名/标签），不能只记 debug 日志。 */
    const val COMMIT_META_ON_SKIP: Boolean = true
}

/** 27：一次 debounce 窗口内的 reload 请求：携带 generation 与全部来源（可合并）。 */
data class PendingReloadRequest(
    val generation: Long,
    val sources: Set<String>,
) {
    fun hasSource(source: String): Boolean = source in sources
}

object ReloadRequestMerger {
    /** 终态回调来源：合并/去抖不能把它们吞掉（IPv6 跟随、通知切模式）。 */
    val TERMINAL_SOURCES: Set<String> = setOf("IPV6_AUTO_FOLLOW", "NOTIFICATION_CYCLE_MODE")

    fun merge(current: PendingReloadRequest?, generation: Long, source: String): PendingReloadRequest {
        if (current == null || current.generation != generation) {
            return PendingReloadRequest(generation, linkedSetOf(source))
        }
        val merged = LinkedHashSet(current.sources)
        merged += source
        return current.copy(sources = merged)
    }

    fun isStale(request: PendingReloadRequest, currentGeneration: Long): Boolean =
        request.generation != currentGeneration

    fun hasTerminalSource(sources: Set<String>): Boolean = sources.any { it in TERMINAL_SOURCES }

    /** 日志/策略分支用来源标签：优先终态来源，其次是最后到达的来源。 */
    fun primarySource(sources: Set<String>): String =
        sources.firstOrNull { it in TERMINAL_SOURCES } ?: sources.lastOrNull().orEmpty()

    /** 合并后请求是否需要通知 IPv6 跟随策略「本次重载成功/失败」。 */
    fun shouldNotifyIpv6Follow(sources: Set<String>): Boolean = "IPV6_AUTO_FOLLOW" in sources
}

/**
 * 1.0.16 第三轮追加审计：停止请求携带发起时 generation。
 * 若执行时当前 generation 已前进（新的停止/onRevoke 已接管清理），旧 stopEverything 只清理
 * 对应旧代次残留，绝不触碰新会话（不写状态、不停引擎/TUN/守卫）。
 */
object StopRequestPolicy {
    enum class Decision { PROCEED, STALE_IGNORE }

    fun decide(stopGeneration: Long, currentGeneration: Long): Decision =
        if (stopGeneration == currentGeneration) Decision.PROCEED else Decision.STALE_IGNORE

    /**
     * 1.0.16 第十一轮追加审计：同一代次下新会话已被接受（acceptSeq 前进）时，旧停止不得执行。
     * [acceptSeqAtSubmit] < 0 表示未知（直接构造的旧事件/测试），跳过该检查。
     * 正常 Stop 执行路径（stopEverything 拿到 sessionMutex 后、stopFlow 之前）与提交前 stale 预检共用。
     */
    fun staleAcceptSeqReason(acceptSeqAtSubmit: Long, currentAcceptSeq: Long): String? =
        if (acceptSeqAtSubmit >= 0L && acceptSeqAtSubmit != currentAcceptSeq) {
            "stale acceptSeq: stop=$acceptSeqAtSubmit current=$currentAcceptSeq（新会话已被接受）"
        } else {
            null
        }

    /**
     * 1.0.16 第五轮追加审计：停止事件（EngineEvent.StopRequested）执行前的完整代次/身份校验。
     * 只验引擎身份（expectedEngine）不够：
     * - 旧代次事件（会话已被新的停止/启动推进 generation）不得停新会话；
     * - 同一引擎跨 reload（引擎代次已前进）的迟到事件也不得停掉新会话。
     * 返回 null 表示可以执行；否则返回丢弃原因（只写日志，不触碰引擎/TUN/状态）。
     */
    fun staleEventReason(
        expectedEngine: Any?,
        currentEngine: Any?,
        expectedGeneration: Long?,
        currentGeneration: Long,
        expectedEngineGeneration: Long?,
        currentEngineGeneration: Long?,
    ): String? = when {
        expectedEngine != null && expectedEngine !== currentEngine -> "engine no longer current"
        expectedGeneration != null && expectedGeneration != currentGeneration ->
            "stale generation: event=$expectedGeneration current=$currentGeneration"
        expectedEngineGeneration != null && expectedEngineGeneration != currentEngineGeneration ->
            "stale engine generation: event=$expectedEngineGeneration current=$currentEngineGeneration"
        else -> null
    }

    /** 旧停止可以清理的残留仅限「与该旧代次绑定」的 pending reload；当前新代次请求不得被旧停止清掉。 */
    fun canClearPendingReload(
        stopGeneration: Long,
        pendingReloadGeneration: Long?,
        currentGeneration: Long,
    ): Boolean = decide(stopGeneration, currentGeneration) == Decision.STALE_IGNORE &&
        pendingReloadGeneration == stopGeneration
}

/**
 * 1.0.16 第三轮追加审计：守卫停止轮询返回后、写 STARTED 前的复查策略。
 * 停止/启动竞态下用户可能已经在轮询期间停止：这时绝不能把 UI 报成 STARTED（假已连接）。
 */
object SessionStartCommitPolicy {
    enum class Decision { COMMIT_STARTED, USER_STOPPED, SUPERSEDED }

    fun decideAfterGuardStop(sessionStillCurrent: Boolean, userStopMarker: Boolean): Decision = when {
        userStopMarker -> Decision.USER_STOPPED
        !sessionStillCurrent -> Decision.SUPERSEDED
        else -> Decision.COMMIT_STARTED
    }

    fun allowsStarted(decision: Decision): Boolean = decision == Decision.COMMIT_STARTED
}

/**
 * 1.0.16 第四轮追加审计：停止请求的用户意图合并。
 * 并发的第二次停止（重复 ACTION_STOP / stop 后 onRevoke / StopRequested）里可能只有一次带 userStop：
 * 只要本次请求带 userStop 或磁盘 user-stop marker 仍在，执行清理的那一次就必须做守卫停止确认，
 * 不能因为「当前这次不是用户停止」或「前一次 stop 已 stale」被吞掉。
 */
object StopIntentPolicy {
    fun effectiveUserStop(requestedByCaller: Boolean, userStopMarker: Boolean): Boolean =
        requestedByCaller || userStopMarker

    /**
     * 停止结束时是否可以清 stopInProgress：只有本次停止仍是当前代次才清。
     * 若期间已有更新的停止/启动推进了 generation，必须保留 stopInProgress=true 给排队中的新停止，
     * 否则后续 START 会在 pending STOP 之前被接受，刚启动的新会话立刻被 STOP 杀掉。
     */
    fun clearsStopInProgress(stopToken: Long, currentGeneration: Long): Boolean =
        StopRequestPolicy.decide(stopToken, currentGeneration) == StopRequestPolicy.Decision.PROCEED
}

/**
 * 1.0.16 第四轮追加审计：stopSelf(startId) 语义。
 * 停止完成时用「发起停止时的 startId」调 stopSelf(startId)：若期间又送达了新的 ACTION_START
 * （latestStartId 前进），系统不会停止服务 → 排队 START 不会被 onDestroy 吞掉。
 */
object StopSelfPolicy {
    fun shouldHonorStopSelf(stopStartId: Int, latestStartId: Int): Boolean = stopStartId == latestStartId
}

/**
 * 1.0.16 第四轮追加审计：用户停止时 ConnectionManager.stopService 是否仍必须派发 ACTION_STOP。
 * 即使 UI 状态已是 STOPPED，只要不能确认引擎已停、守卫仍存在或守卫停止未确认，就必须继续派发收尾
 * （不能因 state==STOPPED 直接 return）。
 */
object StopFinalizePolicy {
    fun mustDispatchActionStop(
        statusStopped: Boolean,
        engineStopConfirmed: Boolean,
        guardStillPresent: Boolean,
        guardStopConfirmed: Boolean,
    ): Boolean = !statusStopped || !engineStopConfirmed || guardStillPresent || !guardStopConfirmed
}

/**
 * 1.0.16 第六轮追加审计：排队 STOP 等待 sessionMutex 的上限。
 * reload/切内核/引擎调用挂在 sessionMutex 内时，STOP 不能无限等待：超过上限就放弃等待并写
 * FAILED + 错误（[timeoutStatus]），保证最终收尾状态，绝不假 STARTED / 假 STOPPED。
 */
object StopLockWaitPolicy {
    /** 等待会话锁的最大时长（毫秒）。只约束「等锁」，不打断已拿到锁的停止体。 */
    const val MAX_WAIT_MS: Long = 10_000L
    /** onDestroy 排空 STOP 的等锁上限：销毁在主线程上跑，必须更短，避免长时间阻塞。 */
    const val DESTROY_WAIT_MS: Long = 2_000L
    /** 1.0.16 第七轮追加审计：STOP 在控制队列里的排队等待也受同一上限约束（消费者被前一条命令卡住时）。 */
    const val QUEUE_WATCH_INTERVAL_MS: Long = 100L
    /** 1.0.16 第七轮追加审计：START 等 sessionMutex 的上限（超时给明确可重试错误，不能无限楔死）。 */
    const val START_LOCK_WAIT_MS: Long = 10_000L
    /** 1.0.16 第七轮追加审计：等锁/排队超时后必须清掉停止卡死标志，下一次 START/STOP 才能进入。 */
    const val CLEAR_BLOCKING_FLAGS_AFTER_TIMEOUT: Boolean = true

    /**
     * 在 [timeoutMs] 内获取 [mutex]：成功返回 true 并由调用方负责 unlock；
     * 超时返回 false（不持有锁，调用方必须写终态，不得继续停引擎/写 STARTED）。
     */
    suspend fun acquireWithin(mutex: Mutex, timeoutMs: Long = MAX_WAIT_MS): Boolean {
        val acquired = java.util.concurrent.atomic.AtomicBoolean(false)
        val completed = withTimeoutOrNull(timeoutMs) {
            mutex.lock()
            acquired.set(true)
        } != null
        if (completed) return true
        // 极端竞态：超时与拿到锁同时发生 → 归还锁并按「未获取」处理，绝不泄漏 sessionMutex。
        if (acquired.get()) mutex.unlock()
        return false
    }

    /** 等锁超时的终态：FAILED（不是 STOPPED，也不是 STARTED）。 */
    fun timeoutStatus(): ConnectionStatus = ConnectionStatus.FAILED

    fun timeoutMessage(source: String, waitMs: Long = MAX_WAIT_MS): String =
        "停止等待会话锁超时（${waitMs}ms, source=$source）：会话仍在重载/清理中，未能确认引擎与守卫已停；" +
            "已标记失败并清除停止中标记，可重试连接或再次断开以完成收尾"

    /** 1.0.16 第七轮追加审计：START 等锁超时的明确可重试错误（不能无限等待 sessionMutex）。 */
    fun startLockTimeoutMessage(source: String, waitMs: Long = START_LOCK_WAIT_MS): String =
        "会话启动等待会话锁超时（${waitMs}ms, source=$source）：上一次重载/清理仍未结束，未能启动新会话；" +
            "已标记失败，可重试连接或手动停止代理"

    /** STOP 已在队列里排了 [queueAgeMs] 后还剩多少等锁预算（总等待不超过 [maxWaitMs]）。 */
    fun remainingWaitMs(queueAgeMs: Long, maxWaitMs: Long = MAX_WAIT_MS): Long =
        (maxWaitMs - queueAgeMs.coerceAtLeast(0L)).coerceAtLeast(0L)

    /** 队列排队是否已超上限（必须出队并按超时收尾，不能继续挡着后面的 START）。 */
    fun isQueueWaitExpired(queueAgeMs: Long, maxWaitMs: Long = MAX_WAIT_MS): Boolean =
        remainingWaitMs(queueAgeMs, maxWaitMs) <= 0L
}

/**
 * 1.0.16 第六轮追加审计：onDestroy 排空执行保留 STOP 之后能否报 STOPPED。
 * 守卫必须实测消失且排空的 STOP 必须真实执行成功；确认不了写 FAILED + 错误（不谎报 STOPPED）。
 */
object SessionDestroyStopPolicy {
    fun canReportStopped(drainedStopExecutedOk: Boolean, guardConfirmed: Boolean): Boolean =
        drainedStopExecutedOk && guardConfirmed

    /**
     * 1.0.16 第七轮追加审计：有界轮询确认守卫真正消失后允许把临时 FAILED 写回 STOPPED 的条件
     * （排空 STOP 执行成功 + 守卫实测消失 + 引擎确认停止）；引擎未确认停止时仍必须保持 FAILED。
     */
    fun canRestoreStoppedAfterGuardConfirmed(
        drainedStopExecutedOk: Boolean,
        guardConfirmed: Boolean,
        engineStopConfirmed: Boolean,
    ): Boolean = drainedStopExecutedOk && guardConfirmed && engineStopConfirmed

    fun unconfirmedMessage(
        drainedStopExecutedOk: Boolean,
        guardBlocking: Boolean,
        guardAlive: Boolean,
    ): String =
        "服务销毁时停止未确认（stopExecuted=$drainedStopExecutedOk, guardBlocking=$guardBlocking, " +
            "guardAlive=$guardAlive）；引擎/守卫可能仍在运行，已标记失败，请重新打开应用确认连接状态"
}

/**
 * 1.0.16 第七轮追加审计：onDestroy 排空 STOP 后守卫停止确认的有界轮询。
 *
 * stopService 是异步的：调用后立刻读 isBlocking/isGuardProcessAlive 往往仍为 true
 * （旧实现因此恒判 FAILED）。必须在有界时间内轮询，直到 :guard 进程/TUN 实测消失；
 * 超过上限仍存在才判未确认（写 FAILED，不谎报 STOPPED）。
 */
object GuardStopConfirmPolicy {
    /** onDestroy 主线程上的确认上限（有界且远低于 ANR 阈值）。 */
    const val DESTROY_CONFIRM_TIMEOUT_MS: Long = 1_000L
    const val POLL_INTERVAL_MS: Long = 50L

    /** 守卫确认消失的判定：既不阻断、进程也不再存活。 */
    fun confirmed(blocking: Boolean, alive: Boolean): Boolean = !blocking && !alive

    /**
     * 1.0.16 第九轮追加审计：守卫探测异常/读不到时不得默认「无残留」。
     * [GuardProbe.known] == false 时即使 blocking/alive 为 false 也不算确认消失；
     * 保守值（true=仍存在）由 [conservativePair] 提供。
     */
    fun confirmed(probe: GuardProbe): Boolean = probe.confirmedGone

    /** 只有探测成功且实测阻断才可把守卫当作「已接管阻断」（用于判断旧 TUN 可安全关闭）。 */
    fun blockingConfirmed(probe: GuardProbe): Boolean = probe.confirmedBlocking

    /** 探测异常/读不到 → 保守视为仍存在/未确认（blocking=true, alive=true）。 */
    fun conservativePair(probe: GuardProbe): Pair<Boolean, Boolean> =
        if (probe.known) probe.blocking to probe.alive else true to true

    /** 有界轮询 [probe] 直到确认；超时返回 false（调用方写 FAILED）。 */
    fun awaitConfirmed(
        timeoutMs: Long = DESTROY_CONFIRM_TIMEOUT_MS,
        pollIntervalMs: Long = POLL_INTERVAL_MS,
        nowMs: () -> Long,
        sleepMs: (Long) -> Unit,
        probe: () -> Boolean,
    ): Boolean {
        val deadline = nowMs() + timeoutMs.coerceAtLeast(0L)
        while (true) {
            if (probe()) return true
            if (nowMs() >= deadline) return false
            sleepMs(pollIntervalMs.coerceAtLeast(1L))
        }
    }
}

/**
 * 1.0.16 第九轮追加审计：守卫探测三态结果。
 * - [known] == false：探测异常/读不到（例如文件系统/锁探测抛错）；调用方必须保守处理，
 *   既不能当作「已确认阻断」（不能据此关旧 TUN/宣告接管成功），也不能当作「已确认消失」
 *   （不能据此写 STOPPED/STARTED），只能按残留未确认处理（写 FAILED 并保留收尾入口）。
 * - [blocking]/[alive]：探测成功时为实测值；探测失败时由 [GuardVpnService.probe] 填保守值 true。
 */
data class GuardProbe(
    val blocking: Boolean,
    val alive: Boolean,
    val known: Boolean,
) {
    /** 已确认守卫 TUN 在阻断（可用于判断旧 TUN 可安全关闭/接管成功）。 */
    val confirmedBlocking: Boolean get() = known && blocking
    /** 已确认守卫 TUN 与进程都消失（才允许报 STOPPED/STARTED）。 */
    val confirmedGone: Boolean get() = known && !blocking && !alive
    /** 保守：未知/阻断/存活都算可能仍有残留。 */
    val residualMaybe: Boolean get() = !known || blocking || alive
}

/**
 * 1.0.16 第九轮追加审计：守卫接管（GuardVpnService.startAndWait）的确认策略。
 * 「已发起启动」不算接管成功；必须在有界时间内实测到守卫 TUN 真建立（probe.known && blocking）。
 */
object GuardTakeoverPolicy {
    fun replacementTunConfirmed(previousTun: Any?, currentTun: Any?): Boolean =
        currentTun != null && currentTun !== previousTun

    /** 守卫接管确认的有界等待上限（含工作线程轮询）。 */
    const val CONFIRM_TIMEOUT_MS: Long = 2_000L
    /** 主线程/调用方 join 工作线程的额外余量。 */
    const val JOIN_GRACE_MS: Long = 200L
    const val POLL_INTERVAL_MS: Long = 50L

    fun takeoverConfirmed(probe: GuardProbe): Boolean = probe.confirmedBlocking

    fun takeoverConfirmed(known: Boolean, blocking: Boolean): Boolean = known && blocking

    /**
     * 1.0.16 收尾轮：守卫接管归属判定。代次或 acceptSeq 任一前进（新停止/新会话被接受）
     * 即视为已被取代；acceptSeq < 0 表示未捕获，只按代次判定。
     */
    fun isSessionCurrent(
        expectedGeneration: Long,
        currentGeneration: Long,
        expectedAcceptSeq: Long,
        currentAcceptSeq: Long,
    ): Boolean = expectedGeneration == currentGeneration &&
        (expectedAcceptSeq < 0L || expectedAcceptSeq == currentAcceptSeq)

    /**
     * 1.0.16 修正轮：守卫启动后的「是否被新会话取代」复检。
     *
     * 守卫接管期间系统会用守卫 VPN 替换旧 TUN，旧服务的 onRevoke 随之触发；这是本次接管的
     * 正常伴随事件（自推进），不是新停止/新会话。代次前进不得被当成取代，
     * 只有同代次 acceptSeq 前进（新会话真正被接受）才需要回滚守卫。
     */
    fun isSupersededByNewSession(
        expectedAcceptSeq: Long,
        currentAcceptSeq: Long,
    ): Boolean = expectedAcceptSeq >= 0L && expectedAcceptSeq != currentAcceptSeq

    /** 1.0.16 收尾轮：守卫接管启动后复检发现被取代时的回滚动作。 */
    enum class TakeoverRollbackAction {
        /** 用户停止/新停止（代次前进或 user-stop marker）：直接停守卫，不重写 user-stop marker。 */
        STOP_GUARD,
        /** 同代次新会话被接受：按 stopAfterSessionEstablished 的 generation+TUN 策略停守卫。 */
        STOP_AFTER_SESSION_ESTABLISHED,
        /** 会话仍当前：不停守卫。 */
        KEEP_GUARD,
    }

    fun rollbackAction(
        expectedGeneration: Long,
        currentGeneration: Long,
        expectedAcceptSeq: Long,
        currentAcceptSeq: Long,
        userStopMarker: Boolean,
    ): TakeoverRollbackAction = when {
        userStopMarker || currentGeneration != expectedGeneration -> TakeoverRollbackAction.STOP_GUARD
        expectedAcceptSeq >= 0L && expectedAcceptSeq != currentAcceptSeq ->
            TakeoverRollbackAction.STOP_AFTER_SESSION_ESTABLISHED
        else -> TakeoverRollbackAction.KEEP_GUARD
    }

    fun message(confirmed: Boolean, probe: GuardProbe, timeoutMs: Long = CONFIRM_TIMEOUT_MS): String =
        if (confirmed) {
            "守卫 VPN 接管已确认：TUN 实测建立（blocking=true）"
        } else {
            "守卫 VPN 接管未确认（timeout=${timeoutMs}ms, known=${probe.known}, blocking=${probe.blocking}, " +
                "alive=${probe.alive}）：只发起启动不算接管，必须等待 TUN 实测建立；已按 fail-closed 保留 TUN 阻断"
        }
}

/**
 * 1.0.16 修正轮：守卫接管回滚的所有权判定。
 *
 * 每次接管生成独立的 ownership token；回滚只允许停止「本次接管启动且当前仍归该 token 所有」的守卫，
 * 绝不能误杀此前已存在的守卫或别的轮次刚启动的守卫。被回滚的 token 会持久化到撤销表，
 * 迟到的 ACTION_START（启动发生在回滚判定之后）必须被拒绝，防止黑洞新会话。
 */
object GuardTakeoverOwnershipPolicy {
    fun tokenFingerprintForLog(token: String?): String =
        com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(token)

    fun ownsGuard(ownershipToken: String?, currentOwnerToken: String?): Boolean =
        !ownershipToken.isNullOrBlank() && !currentOwnerToken.isNullOrBlank() && ownershipToken == currentOwnerToken

    fun startAllowed(ownershipToken: String?, revokedTokens: Collection<String>?): Boolean =
        revokedTokens != null && (ownershipToken == null || ownershipToken !in revokedTokens)

    fun canStopRevokedGuard(
        requestedOwner: String?,
        currentOwner: String?,
        revokedTokens: Collection<String>?,
        userStopped: Boolean,
        replacementTunConfirmed: Boolean = false,
    ): Boolean = (userStopped || replacementTunConfirmed) && requestedOwner != null &&
        revokedTokens?.contains(requestedOwner) == true && ownsGuard(requestedOwner, currentOwner)

    /**
     * 1.0.16 修正轮：带 token 的「取消尚未建立的启动」是否允许执行。
     * 无 token 的旧取消保持原行为；带 token 时只有 owner 明确等于该 token 才可取消：
     * owner 未知（null）可能是别的轮次尚未记录 token 的启动，必须保守不取消。
     */
    fun shouldCancelIdleStart(requestedOwnerToken: String?, currentOwnerToken: String?): Boolean =
        requestedOwnerToken == null || requestedOwnerToken == currentOwnerToken
}

/**
 * 1.0.16 第七/八轮追加审计：普通 onDestroy（无 drained STOP）路径的引擎停止与 TUN 收尾策略。
 *
 * 第八轮：
 * - engine.stop 必须移出主线程且有上限（[ENGINE_STOP_TIMEOUT_MS]）：onDestroy 不可无限阻塞（ANR）；
 * - engine.stop 失败/超时后绝不能关闭 TUN：没有引擎接管路由时关 TUN = 直连窗口，失败分支保留 TUN
 *   （[shouldCloseTun]）或由守卫 VPN 接管阻断（[shouldAttemptGuardTakeover]）；
 * - 只有「守卫实测消失 + 引擎确认停止」才允许报 STOPPED；否则 FAILED + 保留可重试收尾入口。
 */
object SessionDestroyEngineStopPolicy {
    /** 普通销毁路径 engine.stop 的等待上限（ms）：主线程 onDestroy 最多等这么久。 */
    const val ENGINE_STOP_TIMEOUT_MS: Long = 1_500L
    /** 主线程 join 工作线程的额外余量（协程超时已返回，线程收尾可能略慢）。 */
    const val ENGINE_STOP_JOIN_GRACE_MS: Long = 200L

    enum class EngineStopOutcome { STOPPED, FAILED, TIMED_OUT }

    fun stopConfirmed(outcome: EngineStopOutcome): Boolean = outcome == EngineStopOutcome.STOPPED

    /**
     * 1.0.16 第九轮追加审计：多引擎（当前引擎 + 上次未确认停止的待停引擎）停止结果聚合。
     * 任一超时/失败都不能算确认停止；超时优先于失败（超时最需要显式暴露）。
     */
    fun combineOutcomes(outcomes: List<EngineStopOutcome>): EngineStopOutcome = when {
        outcomes.isEmpty() -> EngineStopOutcome.STOPPED
        outcomes.any { it == EngineStopOutcome.TIMED_OUT } -> EngineStopOutcome.TIMED_OUT
        outcomes.any { it == EngineStopOutcome.FAILED } -> EngineStopOutcome.FAILED
        else -> EngineStopOutcome.STOPPED
    }

    /**
     * 有界执行 engine.stop：正常完成 → STOPPED；超过 [timeoutMs] 未完成 → TIMED_OUT；抛错 → FAILED。
     * 调用方必须把它放在 IO/工作线程（onDestroy 主线程只做有界等待），绝不无限阻塞。
     */
    suspend fun stopWithTimeout(
        timeoutMs: Long = ENGINE_STOP_TIMEOUT_MS,
        onFailure: (Throwable) -> Unit = {},
        stop: suspend () -> Unit,
    ): EngineStopOutcome {
        return try {
            val completed = withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
                stop()
                true
            } != null
            if (completed) EngineStopOutcome.STOPPED else EngineStopOutcome.TIMED_OUT
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure(t)
            EngineStopOutcome.FAILED
        }
    }

    fun terminalStatus(
        current: ConnectionStatus,
        engineStopOk: Boolean,
        guardConfirmed: Boolean = true,
    ): ConnectionStatus = when {
        !engineStopOk -> ConnectionStatus.FAILED
        !guardConfirmed -> ConnectionStatus.FAILED
        current == ConnectionStatus.FAILED -> ConnectionStatus.FAILED
        else -> ConnectionStatus.STOPPED
    }

    /** 引擎未确认停止或守卫未确认消失时保留收尾入口（ConnectionManager.stopService 会再派发 ACTION_STOP）。 */
    fun keepsFinalizeEntry(engineStopOk: Boolean, guardConfirmed: Boolean = true): Boolean =
        !engineStopOk || !guardConfirmed

    /**
     * 引擎停止后是否允许关闭本服务 TUN：
     * 只有引擎确认停止，或守卫 VPN 已接管阻断（系统路由在守卫黑洞内）才允许；
     * engine.stop 失败/超时且守卫不在时必须保留 TUN，绝不放行直连。
     */
    fun shouldCloseTun(engineStopOk: Boolean, guardBlocking: Boolean): Boolean = engineStopOk || guardBlocking

    /** 失败分支是否应尝试守卫 VPN 接管：仅 VPN 模式、TUN 仍在、守卫尚未阻断且引擎未确认停止。 */
    fun shouldAttemptGuardTakeover(
        engineStopOk: Boolean,
        vpnMode: Boolean,
        tunStillOpen: Boolean,
        guardBlocking: Boolean,
    ): Boolean = !engineStopOk && vpnMode && tunStillOpen && !guardBlocking

    fun engineStopTimeoutReason(timeoutMs: Long = ENGINE_STOP_TIMEOUT_MS): String =
        "engine.stop 在 ${timeoutMs}ms 内未返回（超时）"

    fun engineStopFailedMessage(reason: String?): String =
        "服务销毁时引擎停止失败（${reason?.takeIf { it.isNotBlank() } ?: "engine.stop 异常"}）；" +
            "引擎可能仍在运行，已保留 TUN 阻断（未关闭，无直连窗口）并标记失败，" +
            "保留收尾入口：请重新打开应用再断开/连接以重试清理"

    fun guardStillPresentMessage(guardBlocking: Boolean, guardAlive: Boolean): String =
        "服务销毁时未确认守卫 VPN 消失（blocking=$guardBlocking, alive=$guardAlive）；" +
            "网络仍处于阻断状态，已标记失败并保留收尾入口：请重新打开应用再断开/连接以重试清理"
}

/**
 * 1.0.16 第九轮追加审计：cleanupSession / stopFlow 内的 engine.stop 有界化 + 迟到完成隔离。
 *
 * - 引擎 stop 可能卡在非协作 native 调用上：必须在独立工作线程执行并在有界时间内 join，
 *   超时按未确认停止（false）处理，不能占满 sessionMutex 导致控制队列全部卡死；
 * - 未确认停止的引擎引用必须保留（PendingEngineStopRegistry），下次断开/销毁继续有界重试；
 * - 旧引擎 stop 迟到完成时若已有新引擎实例或会话代次已前进，其结果只可记日志，
 *   绝不得写新会话状态/关闭新 TUN（EngineScopedHost 同时拦截旧引擎的 closeTun/openTun）。
 */
object EngineStopBoundPolicy {
    /** cleanupSession 内单次 engine.stop 的工作线程超时（与销毁路径同一上限）。 */
    const val CLEANUP_ENGINE_STOP_TIMEOUT_MS: Long = SessionDestroyEngineStopPolicy.ENGINE_STOP_TIMEOUT_MS
    const val CLEANUP_JOIN_GRACE_MS: Long = SessionDestroyEngineStopPolicy.ENGINE_STOP_JOIN_GRACE_MS
    /**
     * 1.0.16 第十一轮追加审计：stopFlow 内守卫停止确认的等待上限。
     * 与 cleanup 一样必须按剩余总预算截断（onDestroy finalizer 的 FINALIZE_BUDGET_MS 是硬上限）。
     */
    const val STOPFLOW_GUARD_STOP_TIMEOUT_MS: Long = 2_000L
    /**
     * stopFlow 对 cleanupEngineAndSession 的协程级兜底超时：必须大于工作线程 join 总时长
     * （否则生产路径会在工作线程尚未返回时被提前取消，丢失待停引擎登记）。
     */
    const val STOPFLOW_CLEANUP_TIMEOUT_MS: Long = 2_000L

    /** 有界执行一次引擎停止（协程超时）；超时/异常都返回 false（未确认停止）。 */
    suspend fun stopWithin(
        timeoutMs: Long = CLEANUP_ENGINE_STOP_TIMEOUT_MS,
        onTimeout: () -> Unit = {},
        onFailure: (Throwable) -> Unit = {},
        stop: suspend () -> Unit,
    ): Boolean {
        return try {
            val completed = withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                stop()
                true
            } != null
            if (!completed) onTimeout()
            completed
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            onFailure(t)
            false
        }
    }

    /** 停止未确认（异常/超时）必须保留引擎引用与收尾入口，供下次断开重试。 */
    fun shouldRetainEngineForRetry(confirmedStopped: Boolean): Boolean = !confirmedStopped

    /**
     * 迟到的 stop 完成是否可以写服务状态：已有新引擎实例或会话代次已前进时一律不可写。
     * 只有「当前无引擎 + 会话代次未变」才允许把本次 stop 结果写进 ServiceState。
     */
    fun shouldApplyStopResult(
        stoppedEngine: Any?,
        currentEngine: Any?,
        stopSessionGeneration: Long,
        currentSessionGeneration: Long,
    ): Boolean = stoppedEngine != null &&
        currentEngine == null &&
        stopSessionGeneration == currentSessionGeneration

    /**
     * 1.0.16 修正轮：迟到 engine.stop 完成的 engineStopConfirmed 写入门禁。
     *
     * 有界等待超时后工作线程才真正结束，此时若本次停止预算已耗尽（deadline 已过）或
     * 会话代次/acceptSeq 已被新停止/新会话取代，不得再写 engineStopConfirmed——
     * 既不写 true（假确认），也不写 false 覆盖已有结论。只有「当前无引擎 + 所属会话
     * 仍未变 + 预算仍有效」才允许把迟到结果写成 true。
     */
    fun shouldApplyLateStopConfirmed(
        stoppedEngine: Any?,
        currentEngine: Any?,
        stopSessionGeneration: Long,
        currentSessionGeneration: Long,
        stopAcceptSeq: Long,
        currentAcceptSeq: Long,
        remainingBudgetMs: Long,
    ): Boolean = shouldApplyStopResult(
        stoppedEngine = stoppedEngine,
        currentEngine = currentEngine,
        stopSessionGeneration = stopSessionGeneration,
        currentSessionGeneration = currentSessionGeneration,
    ) &&
        (stopAcceptSeq < 0L || stopAcceptSeq == currentAcceptSeq) &&
        InnerSideEffectBudgetPolicy.allows(remainingBudgetMs)

    /** 旧 stop 迟到完成时是否已有新引擎实例（旧 stop 不得影响它）。 */
    fun isLateCompletionForNewEngine(stoppedEngine: Any?, currentEngine: Any?): Boolean =
        stoppedEngine != null && currentEngine != null && currentEngine !== stoppedEngine

    fun cleanupTimeoutMessage(source: String, timeoutMs: Long = STOPFLOW_CLEANUP_TIMEOUT_MS): String =
        "停止流程内 engine.stop 超时（${timeoutMs}ms, source=$source）：未能确认引擎已停止；" +
            "已保留 TUN 阻断并标记失败，保留收尾入口，请再次断开重试清理"

    fun engineStopTimeoutMessage(label: String, timeoutMs: Long = CLEANUP_ENGINE_STOP_TIMEOUT_MS): String =
        "engine.stop 在 ${timeoutMs}ms 内未返回（$label，超时）；按未确认停止处理，保留 TUN 与收尾入口供下次重试"

    /** 1.0.16 第十一轮：守卫停止确认预算耗尽（未执行/未确认），必须按守卫未确认处理。 */
    fun guardStopBudgetExhaustedMessage(source: String): String =
        "stopFlow 守卫停止确认预算已耗尽（source=$source）：未确认守卫消失，" +
            "保留收尾入口与阻断，请重新打开应用再断开/连接重试清理"

    /**
     * 1.0.16 第十轮追加审计：旧引擎 stop 迟到完成（有界等待已超时返回之后才结束）必须有观测，
     * 不能静默丢弃结果；调用方据此记录日志/状态并按确认结果清理待停登记。
     */
    fun lateCompletionMessage(
        engineLabel: String,
        outcome: SessionDestroyEngineStopPolicy.EngineStopOutcome,
    ): String = "late engine.stop completion: engine=$engineLabel outcome=$outcome " +
        "(bounded wait already returned; late result observed, never overwrites a newer session)"
}

/**
 * 1.0.16 第九轮追加审计：stopFlow 失败（引擎停失败/守卫确认失败）必须保留可重试收尾入口
 * （ServiceState.engineStopConfirmed=false / 守卫仍存在 → ConnectionManager.stopService 再次派发 ACTION_STOP；
 * 未确认停止的引擎登记在 PendingEngineStopRegistry，下次断开继续有界重试）。
 */
object StopFlowRetryPolicy {
    /** 1.0.16 第十轮追加审计：自动重试的最大次数（不含首次停止）；有界，避免无限重试/耗电。 */
    const val MAX_AUTO_RETRIES: Int = 2
    /** 第 1 次自动重试前的等待（后续每次递增 RETRY_DELAY_STEP_MS）。 */
    const val RETRY_DELAY_MS: Long = 1_000L
    /** 每次自动重试递增的等待步长（退避，避免立即重复打满 stop 流程）。 */
    const val RETRY_DELAY_STEP_MS: Long = 1_000L
    /** 单次自动重试等待 sessionMutex 的上限（有界，不阻塞控制队列/主线程）。 */
    const val RETRY_LOCK_WAIT_MS: Long = 2_000L

    fun retryRequired(engineStopOk: Boolean, guardConfirmed: Boolean): Boolean =
        !engineStopOk || !guardConfirmed

    fun retryMessage(engineStopOk: Boolean, guardConfirmed: Boolean): String = when {
        !engineStopOk && !guardConfirmed ->
            "停止未完成：引擎未确认停止且守卫未确认消失；已保留收尾入口，请再次断开重试清理"
        !engineStopOk ->
            "停止未完成：引擎未确认停止；已保留 TUN 阻断与收尾入口，请再次断开重试清理"
        else ->
            "停止未完成：守卫 VPN 未确认消失；已保留收尾入口，请再次断开重试清理"
    }

    /**
     * 1.0.16 第十轮追加审计：[retryAttempt] 为已执行的自动重试次数（首次停止为 0）。
     * 只有还能再排一次自动重试才返回 true（有界次数）。
     */
    fun canScheduleAutoRetry(retryAttempt: Int): Boolean =
        retryAttempt >= 0 && retryAttempt < MAX_AUTO_RETRIES

    /** 第 [nextAttempt] 次自动重试前的等待（从 1 起算，递增退避）。 */
    fun delayMsForAttempt(nextAttempt: Int): Long =
        RETRY_DELAY_MS + (nextAttempt - 1).coerceAtLeast(0).toLong() * RETRY_DELAY_STEP_MS

    /**
     * 自动重试前复核：会话代次/新会话接受序号未变，且确实仍有引擎或守卫残留才重试。
     * 已确认停止或已有新会话接管时绝不重试（防止重试误停新会话）。
     */
    fun shouldAttemptRetry(
        stopGeneration: Long,
        currentGeneration: Long,
        acceptSeqAtSchedule: Long,
        currentAcceptSeq: Long,
        engineStopConfirmed: Boolean,
        guardResidualMaybe: Boolean,
    ): Boolean = StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
        timeoutGeneration = stopGeneration,
        currentGeneration = currentGeneration,
        acceptSeqAtSchedule = acceptSeqAtSchedule,
        currentAcceptSeq = currentAcceptSeq,
    ) && (!engineStopConfirmed || guardResidualMaybe)

    fun retryScheduledMessage(source: String, stopGeneration: Long, nextAttempt: Int, scheduled: Boolean): String =
        if (scheduled) {
            "stop auto retry scheduled: source=$source generation=$stopGeneration " +
                "attempt=$nextAttempt/${MAX_AUTO_RETRIES} delay=${delayMsForAttempt(nextAttempt)}ms"
        } else {
            "stop auto retry not scheduled (dedup/in-flight): source=$source generation=$stopGeneration " +
                "attempt=$nextAttempt/${MAX_AUTO_RETRIES}；同代次已有在途重试，不重复调度"
        }

    fun retryDedupedMessage(source: String, stopGeneration: Long): String =
        "stop auto retry deduped: source=$source generation=$stopGeneration 已有在途重试，忽略本次重复调度"

    fun retrySkippedMessage(
        source: String,
        attempt: Int,
        stopGeneration: Long,
        currentGeneration: Long,
        engineStopConfirmed: Boolean,
        guardResidualMaybe: Boolean,
    ): String = "stop auto retry skipped: source=$source attempt=$attempt generation=$stopGeneration " +
        "current=$currentGeneration engineStopConfirmed=$engineStopConfirmed guardResidual=$guardResidualMaybe " +
        "（会话已换代/新会话接管或已无残留）"

    fun retryAttemptMessage(
        source: String,
        attempt: Int,
        engineStopOk: Boolean,
        guardConfirmed: Boolean,
        pendingRegistrySize: Int,
    ): String = "stop auto retry attempt=$attempt/${MAX_AUTO_RETRIES} finished: source=$source " +
        "engineStopOk=$engineStopOk guardConfirmed=$guardConfirmed pendingRegistry=$pendingRegistrySize" +
        if (retryRequired(engineStopOk, guardConfirmed)) " (retry still required)" else " (stop confirmed)"

    fun retryExhaustedMessage(source: String, attempts: Int): String =
        "停止自动重试已耗尽（source=$source, attempts=$attempts）：引擎/守卫仍未确认停止，" +
            "已保留收尾入口（engineStopConfirmed=false）与 TUN 阻断，请再次断开或重新打开应用重试清理"
}

/**
 * 1.0.16 第十轮追加审计：onDestroy 主线程总等待预算。
 *
 * onDestroy 里的锁等待（STOP 等 sessionMutex）+ stopFlow（engine.stop + 守卫确认）+ onDestroy 自身的
 * 守卫确认轮询 + engine.stop join + 守卫接管确认相加可能超过 Android ANR 5s 阈值。
 * 现在所有可能阻塞的收尾都放到后台收尾线程执行，主线程只在 [MAIN_THREAD_BUDGET_MS]（≤3s）内
 * 有界等待；预算耗尽即转异步收尾并保留收尾入口（engineStopConfirmed=false），绝不阻塞主线程到 ANR。
 */
object ServiceDestroyPolicy {
    /** onDestroy 主线程总等待上限：必须远低于 Android ANR 5s 阈值。 */
    const val MAIN_THREAD_BUDGET_MS: Long = 3_000L
    /** 后台收尾线程的总预算（排空 STOP/守卫确认/engine.stop/守卫接管合计上限）。 */
    const val FINALIZE_BUDGET_MS: Long = 8_000L

    /** 剩余预算（不小于 0）。 */
    fun remainingBudgetMs(deadlineMs: Long, nowMs: Long): Long =
        (deadlineMs - nowMs).coerceAtLeast(0L)

    /**
     * 1.0.16 第十三轮追加审计：把「本次可用预算」换算成绝对 deadline。
     * Long.MAX_VALUE / 2 以上视为无额外限制（旧行为），返回 Long.MAX_VALUE 表示不截断。
     */
    fun budgetDeadlineMs(budgetMs: Long, nowMs: Long): Long =
        if (budgetMs >= Long.MAX_VALUE / 2) Long.MAX_VALUE else nowMs + budgetMs.coerceAtLeast(0L)

    /** 1.0.16 第十三轮：deadline 是否仍有预算（Long.MAX_VALUE 表示无限制）。 */
    fun hasBudgetLeft(deadlineMs: Long, nowMs: Long): Boolean =
        deadlineMs == Long.MAX_VALUE || deadlineMs > nowMs

    /** 主线程预算已耗尽：必须转异步收尾，不能再 join/runBlocking。 */
    fun mustFinalizeAsync(remainingMs: Long): Boolean = remainingMs <= 0L

    fun asyncFinalizeMessage(
        budgetMs: Long,
        pendingStops: Int,
        pendingStarts: Int,
        engines: Int,
    ): String = "服务销毁收尾超过主线程预算（${budgetMs}ms）：已转入后台异步收尾" +
        "（pendingStops=$pendingStops, pendingStarts=$pendingStarts, engines=$engines），主线程不阻塞防 ANR；" +
        "收尾入口已保留（engineStopConfirmed=false），后台完成后会写入最终状态；" +
        "若仍失败请重新打开应用再断开/连接重试清理"

    fun finalizeBudgetExhaustedMessage(stage: String, budgetMs: Long = FINALIZE_BUDGET_MS): String =
        "服务销毁后台收尾预算耗尽（stage=$stage, budget=${budgetMs}ms）：该步骤按未确认处理，" +
            "保留待停引擎/收尾入口，请重新打开应用再断开/连接重试清理"
}

/**
 * 1.0.16 第十一轮追加审计：onDestroy 后台 finalizer 的会话归属守卫 + 总预算硬上限。
 *
 * finalizer 在 onDestroy 时捕获所属会话的 (generation, acceptSeq)。每个有副作用的步骤
 * （写 ServiceState、执行排空 Stop、重派 pending START、清 user-stop marker）执行前都必须
 * 重新校验；期间代次前进（新停止/新会话）或 acceptSeq 前进（同代次新会话被接受）后，
 * 过期 finalizer 只记日志，不得触碰任何共享状态/引擎/TUN/marker。
 *
 * 预算：FINALIZE_BUDGET_MS 是「所有步骤累计」的硬上限，不是每步各自有界再相加。
 * 任何等待（等 sessionMutex、stopFlow 清理、守卫确认、engine.stop join、守卫接管）都必须用
 * [boundedWaitMs] 按剩余总预算截断；剩余预算为 0 时该步骤必须跳过并按未确认处理。
 */
object FinalizeDestroyPolicy {
    enum class Decision { PROCEED, STALE_IGNORE, BUDGET_EXHAUSTED }
    enum class RedispatchDecision { ALLOW, STALE_IGNORE }

    /**
     * finalizer 是否仍属于当前会话。
     * [finalizeAcceptSeq] < 0 表示未捕获（兼容旧路径），只按代次判定。
     */
    fun isCurrent(
        finalizeGeneration: Long,
        currentGeneration: Long,
        finalizeAcceptSeq: Long,
        currentAcceptSeq: Long,
    ): Boolean = finalizeGeneration == currentGeneration &&
        (finalizeAcceptSeq < 0L || finalizeAcceptSeq == currentAcceptSeq)

    /** 步骤门禁：仍为所属会话且总预算未耗尽才允许执行。 */
    fun decideStep(
        finalizeGeneration: Long,
        currentGeneration: Long,
        finalizeAcceptSeq: Long,
        currentAcceptSeq: Long,
        remainingBudgetMs: Long,
    ): Decision = when {
        !isCurrent(
            finalizeGeneration,
            currentGeneration,
            finalizeAcceptSeq,
            currentAcceptSeq,
        ) -> Decision.STALE_IGNORE
        remainingBudgetMs <= 0L -> Decision.BUDGET_EXHAUSTED
        else -> Decision.PROCEED
    }

    fun shouldRunStep(
        finalizeGeneration: Long,
        currentGeneration: Long,
        finalizeAcceptSeq: Long,
        currentAcceptSeq: Long,
        remainingBudgetMs: Long,
    ): Boolean = decideStep(
        finalizeGeneration,
        currentGeneration,
        finalizeAcceptSeq,
        currentAcceptSeq,
        remainingBudgetMs,
    ) == Decision.PROCEED

    /** 将某一步的等待时长按剩余总预算截断；返回 0 表示预算耗尽，必须跳过该步骤。 */
    fun boundedWaitMs(requestedMs: Long, remainingBudgetMs: Long): Long =
        minOf(requestedMs.coerceAtLeast(0L), remainingBudgetMs.coerceAtLeast(0L))

    /**
     * 清 user-stop marker 前的统一门禁：只有仍属于所属会话的 finalizer 才允许清 marker。
     * 过期 finalizer 不得清掉用户停止标记（否则新会话/跳板会被误判成可自动恢复）。
     */
    fun shouldClearUserStopMarker(
        finalizeGeneration: Long,
        currentGeneration: Long,
        finalizeAcceptSeq: Long,
        currentAcceptSeq: Long,
    ): Boolean = isCurrent(
        finalizeGeneration,
        currentGeneration,
        finalizeAcceptSeq,
        currentAcceptSeq,
    )

    /**
     * 1.0.16 修正轮：onDestroy 排空出的排队 START 是否允许重派。
     *
     * 只按 finalizer 所属会话是否仍当前判定——预算耗尽（BUDGET_EXHAUSTED）不得
     * 吞掉已排队的 START：队列命令属于用户的新连接请求，重派后由新服务实例按正常
     * 门禁处理。只有新代次/同代次新会话已接受（STALE_IGNORE）才允许丢弃。
     */
    fun shouldRedispatchStart(
        finalizeGeneration: Long,
        currentGeneration: Long,
        finalizeAcceptSeq: Long,
        currentAcceptSeq: Long,
    ): Boolean = isCurrent(
        finalizeGeneration,
        currentGeneration,
        finalizeAcceptSeq,
        currentAcceptSeq,
    )

    /** Redispatch is guarded by ownership only; budget exhaustion must not swallow a queued START. */
    fun redispatchDecision(
        finalizeGeneration: Long,
        currentGeneration: Long,
        finalizeAcceptSeq: Long,
        currentAcceptSeq: Long,
    ): RedispatchDecision = if (
        shouldRedispatchStart(finalizeGeneration, currentGeneration, finalizeAcceptSeq, currentAcceptSeq)
    ) RedispatchDecision.ALLOW else RedispatchDecision.STALE_IGNORE

    /**
     * 1.0.16 第十二轮追加审计：onDestroy finalizer 排空 StopRequested（stopGeneration == null）时，
     * 不得再推进会话代次（否则会把 finalizer 自己判成过期，后续 staleAbort 吞掉守卫确认/引擎收尾/
     * 尾随 START 重派）。这里直接沿用命令提交时的 expectedGeneration（缺省为当前代次）。
     * 返回 null 表示 expectedGeneration 已不是当前代次，该 StopRequested 已 stale，必须丢弃。
     */
    fun drainedStopGeneration(expectedGeneration: Long?, currentGeneration: Long): Long? = when {
        expectedGeneration != null && expectedGeneration != currentGeneration -> null
        else -> expectedGeneration ?: currentGeneration
    }

    /**
     * 排空 STOP 的 stopFlow 等待预算：等锁 + cleanup engine.stop + 守卫停止确认共用同一剩余预算，
     * 绝不各自再给一份完整超时（否则多步相加突破 FINALIZE_BUDGET_MS）。
     */
    fun stopFlowBudgetMs(requestedMs: Long, remainingBudgetMs: Long): Long =
        boundedWaitMs(requestedMs, remainingBudgetMs)

    fun staleSkipMessage(
        stage: String,
        finalizeGeneration: Long,
        currentGeneration: Long,
        finalizeAcceptSeq: Long,
        currentAcceptSeq: Long,
    ): String = "stale onDestroy finalize step skipped: stage=$stage " +
        "finalizeGeneration=$finalizeGeneration currentGeneration=$currentGeneration " +
        "finalizeAcceptSeq=$finalizeAcceptSeq currentAcceptSeq=$currentAcceptSeq" +
        "（finalizer 所属会话已被新停止/新会话取代：不写状态/不停旧会话/不重派 START/不清 marker）"

    fun budgetExhaustedMessage(stage: String, budgetMs: Long = ServiceDestroyPolicy.FINALIZE_BUDGET_MS): String =
        ServiceDestroyPolicy.finalizeBudgetExhaustedMessage(stage, budgetMs)
}

/**
 * 1.0.16 第十三轮追加审计：预算耗尽后的内层副作用门禁。
 *
 * 外层步骤有预算门禁不代表内层安全：stopFlow 的 commitStopped/commitEngineStopFailed/
 * commitGuardStillBlocking、cleanupSession/stopEngineInternal 的 closeTun 与状态写入、
 * executeStopCommand 的 postError 回写、onDestroy finalizer 异常 catch 写 FAILED 都发生在
 * 外层检查之后；预算在等待/清理期间耗尽时，这些内层副作用一律不得执行（保留收尾入口）。
 */
object InnerSideEffectBudgetPolicy {
    /** 预算是否仍允许执行内层副作用（remaining <= 0 即耗尽）。 */
    fun allows(remainingBudgetMs: Long): Boolean = remainingBudgetMs > 0L

    /**
     * 是否允许关闭 TUN：策略本身允许（引擎确认停止或守卫已接管阻断）且预算未耗尽。
     * 预算耗尽时保留 TUN（fail-closed，不制造直连窗口）。
     */
    fun allowsCloseTun(remainingBudgetMs: Long, policyAllows: Boolean): Boolean =
        allows(remainingBudgetMs) && policyAllows

    /** executeStopCommand 回写 postError 的门禁：已处理 + 有文案 + 仍属当前会话 + 预算未耗尽。 */
    fun shouldWritePostError(
        handled: Boolean,
        hasPostError: Boolean,
        stillCurrent: Boolean,
        remainingBudgetMs: Long,
    ): Boolean = handled && hasPostError && stillCurrent && allows(remainingBudgetMs)

    /**
     * onDestroy finalizer 异常 catch 写 FAILED 的门禁：代次 + acceptSeq 仍属当前会话且预算未耗尽。
     * 预算耗尽时只记日志，保留收尾入口，不得改写共享状态。
     */
    fun shouldWriteFailureOnException(
        finalizeGeneration: Long,
        currentGeneration: Long,
        finalizeAcceptSeq: Long,
        currentAcceptSeq: Long,
        remainingBudgetMs: Long,
    ): Boolean = FinalizeDestroyPolicy.decideStep(
        finalizeGeneration = finalizeGeneration,
        currentGeneration = currentGeneration,
        finalizeAcceptSeq = finalizeAcceptSeq,
        currentAcceptSeq = currentAcceptSeq,
        remainingBudgetMs = remainingBudgetMs,
    ) == FinalizeDestroyPolicy.Decision.PROCEED
}

/**
 * 1.0.16 第十一轮追加审计：finalizer 步骤守卫（生产 finalizeDestroy 与测试 fake 共用）。
 *
 * 捕获所属会话 (generation, acceptSeq) 与总预算 deadline；所有有副作用的步骤执行前调用
 * [allowsStep]，需要等待的步骤用 [boundedWaitMs] 按剩余总预算截断。
 */
class FinalizeDestroyGuard(
    val finalizeGeneration: Long,
    val finalizeAcceptSeq: Long,
    private val currentGeneration: () -> Long,
    private val currentAcceptSeq: () -> Long,
    private val nowMs: () -> Long,
    budgetMs: Long = ServiceDestroyPolicy.FINALIZE_BUDGET_MS,
    /**
     * 1.0.16 第十三轮：可由调用方传入共享 deadline（onDestroy 异常 catch 与 finalizeDestroy
     * 共用同一硬上限）；null 表示按 [budgetMs] 从 nowMs() 起算。
     */
    sharedDeadlineMs: Long? = null,
) {
    val budgetMs: Long = budgetMs.coerceAtLeast(0L)
    val deadlineMs: Long = sharedDeadlineMs ?: (nowMs() + this.budgetMs)

    fun remainingBudgetMs(): Long = ServiceDestroyPolicy.remainingBudgetMs(deadlineMs, nowMs())

    fun isCurrent(): Boolean = FinalizeDestroyPolicy.isCurrent(
        finalizeGeneration,
        currentGeneration(),
        finalizeAcceptSeq,
        currentAcceptSeq(),
    )

    fun decideStep(): FinalizeDestroyPolicy.Decision = FinalizeDestroyPolicy.decideStep(
        finalizeGeneration = finalizeGeneration,
        currentGeneration = currentGeneration(),
        finalizeAcceptSeq = finalizeAcceptSeq,
        currentAcceptSeq = currentAcceptSeq(),
        remainingBudgetMs = remainingBudgetMs(),
    )

    /** 当前步骤是否允许执行（仍属于所属会话 + 总预算未耗尽）。 */
    fun allowsStep(): Boolean = decideStep() == FinalizeDestroyPolicy.Decision.PROCEED

    /** 将等待时长按剩余总预算截断（0 = 预算耗尽，必须跳过该步骤）。 */
    fun boundedWaitMs(requestedMs: Long): Long =
        FinalizeDestroyPolicy.boundedWaitMs(requestedMs, remainingBudgetMs())

    fun staleSkipMessage(stage: String): String = FinalizeDestroyPolicy.staleSkipMessage(
        stage = stage,
        finalizeGeneration = finalizeGeneration,
        currentGeneration = currentGeneration(),
        finalizeAcceptSeq = finalizeAcceptSeq,
        currentAcceptSeq = currentAcceptSeq(),
    )

    fun budgetExhaustedMessage(stage: String): String =
        FinalizeDestroyPolicy.budgetExhaustedMessage(stage, budgetMs)
}

// ===== 1.0.16 第八轮追加审计：停止超时/等锁/队列有界 =====

/**
 * 1.0.16 第八轮追加审计 (a)：停止等锁/排队超时的收尾只能作用于「超时请求所属代次」。
 * 旧代次停止超时不得清掉新停止/新会话的 stopInProgress/stopping，也不得覆盖新会话状态
 * （否则新会话会被错误标记 FAILED 或停止中标记被提前清掉导致 START 越过 pending STOP）。
 */
object StopTimeoutPolicy {
    enum class Decision { APPLY_TIMEOUT, STALE_IGNORE }

    fun decide(timeoutGeneration: Long, currentGeneration: Long): Decision =
        if (timeoutGeneration == currentGeneration) Decision.APPLY_TIMEOUT else Decision.STALE_IGNORE

    /** 只有当前代次的超时才能清 stopInProgress/stopping 卡死标志。 */
    fun shouldClearBlockingFlags(timeoutGeneration: Long, currentGeneration: Long): Boolean =
        decide(timeoutGeneration, currentGeneration) == Decision.APPLY_TIMEOUT

    /** 只有当前代次的超时才能写 FAILED + 超时错误（旧代次超时不得覆盖新会话状态）。 */
    fun shouldWriteTimeoutStatus(timeoutGeneration: Long, currentGeneration: Long): Boolean =
        decide(timeoutGeneration, currentGeneration) == Decision.APPLY_TIMEOUT

    /**
     * 1.0.16 第八轮追加审计 (a)：除代次外还要校验「新会话接受序号」。
     * 新会话 START 沿用停止后的 generation（不推进代次），所以同一代次下也可能已有新会话被接受；
     * 旧停止超时若只看代次会清掉新会话 flags / 覆盖成 FAILED。
     * [acceptSeqAtSubmit] < 0 表示未知（旧事件/直接构造命令），跳过该检查。
     */
    fun decideWithAcceptSeq(
        timeoutGeneration: Long,
        currentGeneration: Long,
        acceptSeqAtSubmit: Long,
        currentAcceptSeq: Long,
    ): Decision = when {
        decide(timeoutGeneration, currentGeneration) != Decision.APPLY_TIMEOUT -> Decision.STALE_IGNORE
        acceptSeqAtSubmit >= 0L && acceptSeqAtSubmit != currentAcceptSeq -> Decision.STALE_IGNORE
        else -> Decision.APPLY_TIMEOUT
    }

    fun shouldClearBlockingFlagsWithAcceptSeq(
        timeoutGeneration: Long,
        currentGeneration: Long,
        acceptSeqAtSubmit: Long,
        currentAcceptSeq: Long,
    ): Boolean = decideWithAcceptSeq(
        timeoutGeneration,
        currentGeneration,
        acceptSeqAtSubmit,
        currentAcceptSeq,
    ) == Decision.APPLY_TIMEOUT

    fun staleAcceptSeqMessage(source: String, acceptSeqAtSubmit: Long, currentAcceptSeq: Long): String =
        "stale stop wait timeout ignored: source=$source acceptSeqAtSubmit=$acceptSeqAtSubmit " +
            "currentAcceptSeq=$currentAcceptSeq（超时判定后已有新会话被接受）"

    fun staleMessage(source: String, timeoutGeneration: Long, currentGeneration: Long): String =
        "stale stop wait timeout ignored: source=$source timeoutGeneration=$timeoutGeneration " +
            "currentGeneration=$currentGeneration（新停止/新会话已接管 flags 与状态）"

    /**
     * 1.0.16 第九轮追加审计：StopRequested（stopGeneration == null）的超时/处理前置校验。
     * stopGeneration == null 表示「执行时再推进 generation」；若超时收尾直接推进，旧超时会让
     * 自己变成当前代次并清掉新停止的 stopInProgress/stopping。必须先在锁内复检提交时的
     * expectedGeneration 与 acceptSeqAtSubmit，任一已前进即丢弃。
     */
    fun shouldApplyNullGenerationTimeout(
        expectedGeneration: Long?,
        currentGeneration: Long,
        acceptSeqAtSubmit: Long,
        currentAcceptSeq: Long,
    ): Boolean = when {
        expectedGeneration != null && expectedGeneration != currentGeneration -> false
        acceptSeqAtSubmit >= 0L && acceptSeqAtSubmit != currentAcceptSeq -> false
        else -> true
    }

    /** 统一超时判定：非 null stopGeneration 按代次+acceptSeq；null 按 expectedGeneration+acceptSeq。 */
    fun decideTimeout(
        stopGeneration: Long?,
        expectedGeneration: Long?,
        currentGeneration: Long,
        acceptSeqAtSubmit: Long,
        currentAcceptSeq: Long,
    ): Decision = if (stopGeneration == null) {
        if (shouldApplyNullGenerationTimeout(
                expectedGeneration,
                currentGeneration,
                acceptSeqAtSubmit,
                currentAcceptSeq,
            )
        ) {
            Decision.APPLY_TIMEOUT
        } else {
            Decision.STALE_IGNORE
        }
    } else {
        decideWithAcceptSeq(stopGeneration, currentGeneration, acceptSeqAtSubmit, currentAcceptSeq)
    }

    /**
     * 1.0.16 第九轮追加审计：在途/健康会话（STARTED/STARTING）的状态与 error 不得被队列拒绝/
     * 超时收尾覆盖（否则会污染正在建立/已连接的新会话）。清 flags 仍按代次+acceptSeq 判定，
     * 避免 in-flight START 被取代后停止标记永久卡死。
     */
    fun mustPreserveActiveSessionStatus(status: ConnectionStatus): Boolean =
        status == ConnectionStatus.STARTED || status == ConnectionStatus.STARTING

    /**
     * 1.0.16 第十轮追加审计：STARTED/STARTING 状态下的停止超时/拒绝收尾必须区分「同一会话」与「新会话」。
     * - acceptSeqAtSubmit 已知且与 currentAcceptSeq 不同 = 停止提交后已有新会话被接受 → 保留新会话；
     * - acceptSeq 相等 = 同一会话 → 必须真实收尾（写 FAILED + 安排真正停引擎），绝不能被跳过/吞掉；
     * - acceptSeqAtSubmit < 0（无法判定）→ 保守按同一会话处理（写 FAILED 并停引擎）。
     */
    enum class ActiveSessionDecision { STOP_SAME_SESSION, PRESERVE_NEW_SESSION }

    fun decideActiveSession(
        acceptSeqAtSubmit: Long,
        currentAcceptSeq: Long,
    ): ActiveSessionDecision =
        if (acceptSeqAtSubmit >= 0L && acceptSeqAtSubmit != currentAcceptSeq) {
            ActiveSessionDecision.PRESERVE_NEW_SESSION
        } else {
            ActiveSessionDecision.STOP_SAME_SESSION
        }

    /** 同一会话（或无法判定）必须真实收尾/停引擎；只有确认的新会话才允许保留。 */
    fun mustStopSameSessionForActiveStatus(
        status: ConnectionStatus,
        acceptSeqAtSubmit: Long,
        currentAcceptSeq: Long,
    ): Boolean = mustPreserveActiveSessionStatus(status) &&
        decideActiveSession(acceptSeqAtSubmit, currentAcceptSeq) == ActiveSessionDecision.STOP_SAME_SESSION
}

/**
 * 1.0.16 第八轮追加审计 (b)：停止超时后不能只把状态改回 FAILED 并清标志就结束——
 * 被超时打断的停止还没有真正停引擎/TUN/守卫，必须安排延迟清理，避免永久残留。
 */
object StopTimeoutRecoveryPolicy {
    /** 超时收尾后延迟多久开始真正清理（给挂起的 reload 一点自愈窗口）。 */
    const val CLEANUP_DELAY_MS: Long = 500L
    /** 延迟清理单次等 sessionMutex 的上限。 */
    const val CLEANUP_WAIT_MS: Long = 2_000L
    /** 最多尝试次数（每次等锁失败后重试，避免一次失败就永久残留）。 */
    const val MAX_CLEANUP_ATTEMPTS: Int = 3
    /** 两次尝试之间的间隔。 */
    const val RETRY_INTERVAL_MS: Long = 500L
    /**
     * 1.0.16 第十二轮追加审计：一轮有界清理耗尽后若仍有残留，最多再跑的有界轮数（总轮数）。
     * 每轮仍为 [MAX_CLEANUP_ATTEMPTS] 次等锁尝试，总次数 = MAX_CLEANUP_ATTEMPTS * MAX_CLEANUP_ROUNDS。
     */
    const val MAX_CLEANUP_ROUNDS: Int = 2

    /** 超时代次仍为当前代次时才允许执行延迟清理（新会话/新停止已接管则不得触碰）。 */
    fun shouldRunCleanup(timeoutGeneration: Long, currentGeneration: Long): Boolean =
        StopTimeoutPolicy.decide(timeoutGeneration, currentGeneration) == StopTimeoutPolicy.Decision.APPLY_TIMEOUT

    /**
     * 1.0.16 第九轮追加审计：延迟清理除代次外还必须比对「调度时在锁内捕获的 acceptSeq」。
     * 同一代次下新会话 START 被接受（acceptSeq 递增）后，旧停止的延迟清理绝不能再停新会话。
     * [acceptSeqAtSchedule] < 0 表示未捕获（兼容旧路径），只按代次判定。
     */
    fun shouldRunCleanupWithAcceptSeq(
        timeoutGeneration: Long,
        currentGeneration: Long,
        acceptSeqAtSchedule: Long,
        currentAcceptSeq: Long,
    ): Boolean = shouldRunCleanup(timeoutGeneration, currentGeneration) &&
        (acceptSeqAtSchedule < 0L || acceptSeqAtSchedule == currentAcceptSeq)

    fun staleAcceptSeqMessage(source: String, acceptSeqAtSchedule: Long, currentAcceptSeq: Long): String =
        "stop timeout delayed cleanup skipped: source=$source acceptSeqAtSchedule=$acceptSeqAtSchedule " +
            "currentAcceptSeq=$currentAcceptSeq（调度后已有新会话被接受）"

    /** 还有引擎/TUN/守卫残留就必须清理；都没有残留则无需动作。 */
    fun hasResidual(
        enginePresent: Boolean,
        tunPresent: Boolean,
        guardBlocking: Boolean,
        guardAlive: Boolean,
    ): Boolean = enginePresent || tunPresent || guardBlocking || guardAlive

    /**
     * 1.0.16 第十轮追加审计：healthy-skip 必须看 acceptSeq。
     * 只有「停止提交后已有新会话被接受（acceptSeq 已知且已前进）」才允许跳过延迟清理；
     * acceptSeq 相等（同一会话）或未知（< 0）时绝不能跳过，否则同一会话的停止会被吞掉
     * （STARTED 时只跳过清理、引擎继续在跑）。
     */
    fun mustSkipHealthyStarted(
        status: ConnectionStatus,
        hasEngine: Boolean,
        stopInProgress: Boolean,
        acceptSeqAtSchedule: Long = -1L,
        currentAcceptSeq: Long = -1L,
    ): Boolean {
        if (StopTimeoutPolicy.decideActiveSession(acceptSeqAtSchedule, currentAcceptSeq) !=
            StopTimeoutPolicy.ActiveSessionDecision.PRESERVE_NEW_SESSION
        ) {
            return false
        }
        return status == ConnectionStatus.STARTED && hasEngine && !stopInProgress
    }

    fun exhaustedMessage(source: String, attempts: Int): String =
        "停止超时后的延迟清理未完成（source=$source, attempts=$attempts）：引擎/守卫可能仍在运行，" +
            "已标记失败并保留收尾入口，请重新打开应用再断开/连接以重试清理"

    /**
     * 1.0.16 第十二轮追加审计：一轮耗尽后是否再调度一轮有界清理。
     * 只有「仍有引擎/TUN/守卫残留」且未达总轮数上限时才继续；无残留或新会话已接管则不再重试。
     */
    fun shouldStartAnotherCleanupRound(completedRounds: Int, residual: Boolean): Boolean =
        residual && completedRounds < MAX_CLEANUP_ROUNDS

    /**
     * 1.0.16 第十二轮追加审计：所有有界清理轮次耗尽且仍有残留时，必须先尝试守卫接管
     * （实测确认守卫 TUN 建立），不能直接放弃让残留永久存在。
     */
    fun shouldAttemptGuardTakeoverOnExhausted(residual: Boolean): Boolean = residual

    /**
     * 1.0.16 第十二轮追加审计：耗尽后的明确错误。守卫接管已确认时写明阻断状态；
     * 未确认时写明引擎/守卫可能仍在运行。两者都保留收尾入口（engineStopConfirmed=false + 重试提示）。
     */
    fun exhaustedMessage(
        source: String,
        attempts: Int,
        guardTakeoverConfirmed: Boolean,
    ): String = if (guardTakeoverConfirmed) {
        "停止超时后的延迟清理未完成（source=$source, attempts=$attempts）：引擎仍未确认停止，" +
            "守卫 VPN 已接管阻断（TUN 实测建立）；已标记失败并保留收尾入口，" +
            "请重新打开应用再断开/连接以重试清理"
    } else {
        exhaustedMessage(source, attempts)
    }
}

/**
 * 1.0.16 第八轮追加审计 (c)：START 等锁/排队超时绝不能把健康 STARTED 会话误写成 FAILED。
 * 只有「确实未启动/不健康」才允许写 FAILED + 可重试错误。
 */
object StartLockWaitPolicy {
    /** 健康已连接：STARTED + 引擎在 + 无守卫阻断 + VPN 模式必须有 TUN（仅代理模式不需要 TUN）。 */
    fun isHealthyStarted(
        status: ConnectionStatus,
        hasEngine: Boolean,
        serviceMode: ServiceMode,
        tunEstablished: Boolean,
        guardBlocking: Boolean,
    ): Boolean = status == ConnectionStatus.STARTED &&
        hasEngine &&
        !guardBlocking &&
        (serviceMode != ServiceMode.VPN || tunEstablished)

    /**
     * 1.0.16 第十轮追加审计：停止清理路径的健康跳过必须同时确认「新会话」（acceptSeq 已前进）。
     * 同一会话（acceptSeq 相等）或无法判定（< 0）时即使健康 STARTED 也不得跳过停止清理。
     */
    fun isHealthyNewSession(
        status: ConnectionStatus,
        hasEngine: Boolean,
        serviceMode: ServiceMode,
        tunEstablished: Boolean,
        guardBlocking: Boolean,
        acceptSeqAtSchedule: Long,
        currentAcceptSeq: Long,
    ): Boolean = StopTimeoutPolicy.decideActiveSession(acceptSeqAtSchedule, currentAcceptSeq) ==
        StopTimeoutPolicy.ActiveSessionDecision.PRESERVE_NEW_SESSION &&
        isHealthyStarted(status, hasEngine, serviceMode, tunEstablished, guardBlocking)

    fun shouldWriteFailure(healthyStarted: Boolean): Boolean = !healthyStarted

    fun terminalStatus(healthyStarted: Boolean): ConnectionStatus =
        if (healthyStarted) ConnectionStatus.STARTED else ConnectionStatus.FAILED

    fun preservedMessage(source: String, waitMs: Long): String =
        "START 等锁/排队超时（${waitMs}ms, source=$source）但会话已是健康 STARTED：保留已连接状态，不改写 FAILED"

    /**
     * 1.0.16 第八轮追加审计 (d)：RELOAD/CYCLE 等非 START 控制命令排队超时、但会话已是健康 STARTED 时，
     * 只出队丢弃该命令并记日志，不得用排队超时错误覆盖健康会话的错误横幅/状态。
     */
    fun preservedHealthySessionMessage(source: String, waitedMs: Long): String =
        "会话控制命令排队超时（waited=${waitedMs}ms, source=$source）但会话已是健康 STARTED：" +
            "已出队丢弃该命令，保留已连接状态"
}

/**
 * 1.0.16 第九轮追加审计：控制队列满拒绝 / 排队超时收尾的副作用门禁。
 *
 * 拒绝/超时发生在看门狗线程或 submit 调用线程，与消费者上的新 START 并发：
 * - 旧代次（或同代次但新会话已被接受，acceptSeq 已前进）的拒绝不得污染当前会话；
 * - STARTED/STARTING 在途/健康会话的状态与 error 不得被拒绝/超时覆盖；
 * - 只有仍为当前代次 + 同 acceptSeq + 非在途/健康会话时才允许写 FAILED/error。
 */
object QueueRejectionSideEffectPolicy {
    fun isStillCurrent(
        requestGeneration: Long?,
        currentGeneration: Long,
        acceptSeqAtSubmit: Long,
        currentAcceptSeq: Long,
    ): Boolean = when {
        requestGeneration != null && requestGeneration != currentGeneration -> false
        acceptSeqAtSubmit >= 0L && acceptSeqAtSubmit != currentAcceptSeq -> false
        else -> true
    }

    fun preservesSessionStatus(status: ConnectionStatus): Boolean =
        StopTimeoutPolicy.mustPreserveActiveSessionStatus(status)

    fun shouldWriteStatusAndError(
        requestGeneration: Long?,
        currentGeneration: Long,
        acceptSeqAtSubmit: Long,
        currentAcceptSeq: Long,
        status: ConnectionStatus,
        /** 1.0.16 第十轮：restore/trampoline START 在入口已把状态写成 STARTING；被拒绝/超时必须写明确终态。 */
        finalizeStarting: Boolean = false,
    ): Boolean = isStillCurrent(
        requestGeneration,
        currentGeneration,
        acceptSeqAtSubmit,
        currentAcceptSeq,
    ) && (!preservesSessionStatus(status) || (finalizeStarting && status == ConnectionStatus.STARTING))

    /**
     * 1.0.16 第十轮追加审计：被队列拒绝/排队超时/等锁超时的 START 终态收尾判定。
     * restore/trampoline START 在 ACTION_START 入口已把状态写成 STARTING；它被拒绝/超时后
     * 绝不能永久停在 STARTING（跳板/UI 永远等不到 started|failed），必须写明确终态 FAILED。
     * 其他来源的 START 被拒绝时若当前是另一会话的 STARTED/STARTING，则保留当前会话。
     */
    enum class StartTerminalAction { WRITE_FAILED, PRESERVE_CURRENT_SESSION }

    fun decideStartTerminal(
        isRestoreStart: Boolean,
        requestGeneration: Long?,
        currentGeneration: Long,
        acceptSeqAtSubmit: Long,
        currentAcceptSeq: Long,
        status: ConnectionStatus,
    ): StartTerminalAction {
        if (!isStillCurrent(requestGeneration, currentGeneration, acceptSeqAtSubmit, currentAcceptSeq)) {
            return StartTerminalAction.PRESERVE_CURRENT_SESSION
        }
        if (status == ConnectionStatus.STARTED) return StartTerminalAction.PRESERVE_CURRENT_SESSION
        if (status == ConnectionStatus.STARTING && !isRestoreStart) {
            return StartTerminalAction.PRESERVE_CURRENT_SESSION
        }
        return StartTerminalAction.WRITE_FAILED
    }

    fun startTerminalStatus(): ConnectionStatus = ConnectionStatus.FAILED

    fun preservedMessage(
        source: String,
        status: ConnectionStatus,
        requestGeneration: Long?,
        currentGeneration: Long,
    ): String = "会话控制命令被拒绝/超时（source=$source）但会话状态为 $status " +
        "(requestGeneration=${requestGeneration ?: "-"} currentGeneration=$currentGeneration)：" +
        "不写 FAILED/error、不覆盖在途/健康会话"
}

/** 1.0.16 第十一轮追加审计：控制命令原子提交结果（盖戳后的命令 + 是否入队成功）。 */
data class ControlSubmitResult(
    val command: SessionControlCommand,
    val accepted: Boolean,
)

/**
 * 1.0.16 第十一轮追加审计：「acceptSeq 盖戳 + 入队」原子提交门。
 *
 * 旧实现先锁外 stamp 再 submit（或先 submit 再 stamp），并发提交与新会话接受（acceptSeq 递增）
 * 交错时会出现队列顺序与盖戳序号不一致；且命令自带 acceptSeqAtSubmit（-1 或调用方预置）会被
 * 直接放行，绕过盖戳。
 *
 * 现在：
 *  - [lock] 必须是服务的 controlStateLock（与 sessionAcceptSeq 递增共用同一把锁）；
 *  - 命令的 acceptSeqAtSubmit 一律在锁内被当前 acceptSeq 覆盖（[withAcceptSeqAtSubmit]）；
 *  - 盖戳与 [enqueue] 在同一临界区内完成，不可能交错。
 */
class ControlCommandStampGate(
    private val lock: Any,
    private val acceptSeq: () -> Long,
    private val enqueue: (SessionControlCommand) -> Boolean,
) {
    fun submit(command: SessionControlCommand): ControlSubmitResult = synchronized(lock) {
        val stamped = command.withAcceptSeqAtSubmit(acceptSeq())
        ControlSubmitResult(stamped, enqueue(stamped))
    }
}

/**
 * 1.0.16 第九轮追加审计：看门狗启动的原子单实例槽。
 * 并发 submit 同时调用 ensureQueueDeadlineWatch 时只能启动一份看门狗；旧任务退出时只清自己的
 * token 引用（不能把新任务的引用清掉），否则会并发启动双份看门狗重复出队/重复收尾。
 */
class SingleInstanceJobSlot {
    private val lock = Any()
    private val token = AtomicLong(0L)
    private var job: Job? = null

    fun isActive(): Boolean = synchronized(lock) { job?.isActive == true }

    /**
     * 原子单实例启动：已有 active 任务返回 false（不启动第二份）；否则在锁内递增 token、
     * 调用 [start] 启动并记录引用。任务 finally 必须调用 [clear] 传入自己的 token。
     */
    fun launchIfIdle(start: (Long) -> Job): Boolean = synchronized(lock) {
        if (job?.isActive == true) {
            false
        } else {
            val t = token.incrementAndGet()
            job = start(t)
            true
        }
    }

    fun clear(t: Long) {
        synchronized(lock) {
            if (token.get() == t) job = null
        }
    }
}

/**
 * 1.0.16 第九轮追加审计：停止超时延迟清理的原子调度槽。
 * - 同代次已有清理在跑 → 复用（返回 false，不启动第二份）；
 * - 旧代次任务 → 取消并在同一把锁内替换为当前代次任务；
 * - 新会话被接受时 [cancel] 原子取消并推进 token，旧任务的 finally 不会清掉新任务引用。
 */
class DelayedCleanupSlot {
    private val lock = Any()
    private val token = AtomicLong(0L)
    private var job: Job? = null
    private var generation: Long = -1L

    fun isActive(): Boolean = synchronized(lock) { job?.isActive == true }

    fun launchIfNeeded(generation: Long, start: (Long) -> Job): Boolean = synchronized(lock) {
        if (job?.isActive == true) {
            if (this.generation == generation) {
                false
            } else {
                job?.cancel()
                job = null
                this.generation = generation
                val t = token.incrementAndGet()
                job = start(t)
                true
            }
        } else {
            this.generation = generation
            val t = token.incrementAndGet()
            job = start(t)
            true
        }
    }

    fun cancel() {
        synchronized(lock) {
            job?.cancel()
            job = null
            generation = -1L
            token.incrementAndGet()
        }
    }

    fun clear(t: Long) {
        synchronized(lock) {
            if (token.get() == t) {
                job = null
                generation = -1L
            }
        }
    }
}

/**
 * 1.0.16 第八轮追加审计 (d)(e)：控制队列容量上限 + 所有控制命令（START/RELOAD/CYCLE/STOP）
 * 的排队等待上限与明确错误文案。超限/超时必须出队丢弃并给出可重试错误，不能无限积压或永久挡道。
 */
object ControlQueuePolicy {
    /** 队列最多积压的控制命令数（超限拒绝并给出明确错误，避免无界增长）。 */
    const val MAX_PENDING: Int = 16
    /** 看门狗检查间隔。 */
    const val WATCH_INTERVAL_MS: Long = 100L

    fun accepts(pendingCount: Int, maxPending: Int = MAX_PENDING): Boolean =
        maxPending > 0 && pendingCount < maxPending

    fun rejectedMessage(source: String, maxPending: Int = MAX_PENDING): String =
        "会话控制队列已满（上限 ${maxPending} 条, source=$source）：已拒绝本次控制命令，请稍后重试"

    fun queueWaitExpiredMessage(
        source: String,
        waitedMs: Long,
        maxWaitMs: Long = StopLockWaitPolicy.MAX_WAIT_MS,
    ): String = "会话控制命令排队超时（waited=${waitedMs}ms 上限=${maxWaitMs}ms, source=$source）：" +
        "已出队丢弃未执行，请重试"
}

/**
 * 1.0.16 第十轮追加审计：新会话启动/重载前的 PendingEngineStopRegistry 门禁。
 *
 * engine.stop 超时/异常后旧引擎可能仍在 native 调用里运行（已登记待停）。
 * 此时绝不允许并行创建/启动新引擎（两个内核会争抢本地入站端口/TUN）：
 * 先做一次有界停止重试；仍未确认停止则明确拒绝本次 start/reload 并写 FAILED + 原因。
 */
object PendingEngineStartPolicy {
    enum class Decision { PROCEED, RETRY_PENDING, REJECT_PENDING }

    /** 入口检查：没有待停引擎才直接放行；否则先做有界停止重试。 */
    fun decide(pendingCount: Int): Decision =
        if (pendingCount <= 0) Decision.PROCEED else Decision.RETRY_PENDING

    /** 有界重试之后：仍有待停引擎就必须明确拒绝，绝不并行启动新内核。 */
    fun decideAfterRetry(pendingCount: Int): Decision =
        if (pendingCount <= 0) Decision.PROCEED else Decision.REJECT_PENDING

    fun canStartNewEngine(pendingCount: Int): Boolean = pendingCount <= 0

    fun rejectedMessage(source: String, phase: String, pendingCount: Int): String =
        "会话启动被拒绝：仍有 ${pendingCount} 个旧引擎未确认停止（source=$source, phase=$phase）；" +
            "为避免两个内核并行占用本地端口/TUN，未启动/重载新引擎；请再次断开/停止重试清理"
}

/**
 * 1.0.16 第十轮追加审计：TUN 归属的原子比较交换。
 *
 * [lock] 必须与 currentEngine 替换、TUN 建立/关闭共用同一把锁（YuyVpnService.tunLock），
 * 这样「检查 currentEngine === engine 后再关 TUN」不再有检查-执行竞态：
 * 旧引擎线程即使先通过了外层 isCurrent() 检查，也只能关闭自己拥有的 TUN；
 * 新引擎已 openTun 绑定归属后，旧引擎的迟到 close 只能得到 false。
 */
internal class TunOwnershipGate(private val lock: Any = Any()) {
    private var owner: Any? = null

    fun owner(): Any? = synchronized(lock) { owner }

    fun isOwnedBy(engine: Any): Boolean = synchronized(lock) { owner === engine }

    /** 新引擎 openTun 成功后绑定 TUN 归属：只有引擎仍是当前引擎才允许。 */
    fun bindIfCurrent(engine: Any, currentEngine: () -> Any?): Boolean = synchronized(lock) {
        if (currentEngine() !== engine) return@synchronized false
        owner = engine
        true
    }

    /**
     * 引擎请求关闭 TUN：只有「仍是当前引擎 + TUN 归属该引擎（或尚无归属）」才清空归属并返回 true。
     * 新引擎已绑定 TUN 后，旧引擎迟到的 close 返回 false（调用方不得关闭新 TUN）。
     */
    fun releaseIfCurrentOwned(engine: Any, currentEngine: () -> Any?): Boolean = synchronized(lock) {
        if (currentEngine() !== engine) return@synchronized false
        val currentOwner = owner
        if (currentOwner != null && currentOwner !== engine) return@synchronized false
        owner = null
        true
    }

    fun clear() {
        synchronized(lock) { owner = null }
    }
}

/** 守卫是否真的回滚与为防直连而保留阻断是不同结果。 */
internal enum class GuardTakeoverRollbackResult { STOPPED, KEPT_BLOCKING, FAILED }

/** 保留已结束尝试的身份以识别迟到 onRevoke；并行尝试各自结束，互不清除。 */
internal class GuardTakeoverAttempts {
    data class Attempt(val generation: Long, val acceptSeq: Long, val inProgress: Boolean)
    private val attempts = mutableMapOf<String, Attempt>()

    @Synchronized
    fun begin(token: String, generation: Long, acceptSeq: Long) {
        attempts.entries.removeAll { (_, attempt) ->
            attempt.generation != generation || attempt.acceptSeq != acceptSeq
        }
        attempts[token] = Attempt(generation, acceptSeq, true)
    }

    @Synchronized
    fun finish(token: String) {
        attempts[token]?.let { attempts[token] = it.copy(inProgress = false) }
    }

    @Synchronized
    fun ownedAttempt(token: String?, generation: Long, acceptSeq: Long): Attempt? =
        attempts[token]?.takeIf { it.generation == generation && it.acceptSeq == acceptSeq }
}

/** UI、ConnectionManager 和服务发起的进程切核共享同一登记入口。 */
internal class GuardTakeoverRegistrar {
    private data class Binding(val owner: Any, val begin: (String) -> Unit, val finish: (String) -> Unit)
    private var binding: Binding? = null

    class Lease(private val finishAttempt: () -> Unit) {
        private val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        fun finish() { if (finished.compareAndSet(false, true)) finishAttempt() }
    }

    @Synchronized
    fun attach(owner: Any, begin: (String) -> Unit, finish: (String) -> Unit) {
        binding = Binding(owner, begin, finish)
    }

    @Synchronized
    fun detach(owner: Any) { if (binding?.owner === owner) binding = null }

    @Synchronized
    fun begin(token: String): Lease? {
        val current = binding ?: return null
        current.begin(token)
        return Lease { current.finish(token) }
    }
}
