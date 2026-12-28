package com.yuybox.app.service

import com.yuybox.core.model.ServiceMode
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
class SessionGeneration(initial: Long = 1L) {
    private val value = AtomicLong(initial)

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
 * 1.0.16 第七轮追加审计：普通 onDestroy（无 drained STOP）路径的引擎停止终态。
 * engine.stop 抛错绝不能写 STOPPED（引擎可能仍在跑 = 假状态）：写 FAILED + 错误，
 * 并保留收尾入口（engineStopConfirmed=false）让下次断开/启动继续派发 ACTION_STOP 清理重试。
 */
object SessionDestroyEngineStopPolicy {
    fun terminalStatus(current: ConnectionStatus, engineStopOk: Boolean): ConnectionStatus = when {
        !engineStopOk -> ConnectionStatus.FAILED
        current == ConnectionStatus.FAILED -> ConnectionStatus.FAILED
        else -> ConnectionStatus.STOPPED
    }

    /** 引擎未能确认停止时保留收尾入口（ConnectionManager.stopService 看到 engineStopConfirmed=false 会再派发 ACTION_STOP）。 */
    fun keepsFinalizeEntry(engineStopOk: Boolean): Boolean = !engineStopOk

    fun engineStopFailedMessage(reason: String?): String =
        "服务销毁时引擎停止失败（${reason?.takeIf { it.isNotBlank() } ?: "engine.stop 异常"}）；" +
            "引擎可能仍在运行，已标记失败并保留收尾入口：请重新打开应用再断开/连接以重试清理"
}
