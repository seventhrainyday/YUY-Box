package com.yuybox.app.service

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 1.0.16 第十一轮追加审计：把 YuyVpnService 里「测试曾经复制过」的关键控制流程抽成
 * internal 驱动器，生产与测试共用同一份实现（测试只保留 Android 侧最小桩：引擎/TUN/守卫/状态写入）。
 *
 * 抽取范围（行为与原实现一致）：
 * - [StopTimeoutFinalizer]：停止超时/队列拒绝的统一收尾（代次 + acceptSeq 复检、同会话不吞、清 flags、
 *   写 FAILED/error、StopRequested 的 null 代次在锁内推进）；
 * - [DelayedStopCleanupDriver]：停止超时后的延迟清理（延迟/等锁/重试/跳过/耗尽/真正执行 stopFlow）。
 * - [GuardTakeoverGate]：守卫接管原子门（启动前/后锁内复检会话归属，启动后被取代则回滚停守卫）。
 *
 * 其余第十一轮生产策略（acceptSeq 盖戳原子提交 [ControlCommandStampGate]、Stop 执行 acceptSeq 复检
 * [StopRequestPolicy.staleAcceptSeqReason]、onDestroy finalizer 代次守卫/预算硬上限
 * [FinalizeDestroyGuard]/[FinalizeDestroyPolicy]、restore 终态信号 [RestoreSignalPolicy]）已在
 * SessionGate.kt / SessionControlQueue.kt / YuyVpnService.kt 中实现，测试直接驱动这些生产本体。
 */

/**
 * 1.0.16 第十一轮：停止超时/队列拒绝的统一收尾。
 * 代次 + acceptSeq 复检与 flags/状态写入必须在 [Host.withControlStateLock] 内完成。
 */
internal class StopTimeoutFinalizer(
    private val host: Host,
) {
    interface Host {
        fun <T> withControlStateLock(block: () -> T): T
        fun currentGeneration(): Long
        fun currentAcceptSeq(): Long
        /** 在控制锁内推进代次（StopRequested 的 stopGeneration == null 分支）。 */
        fun advanceGeneration(): Long
        fun currentStatus(): ConnectionStatus
        fun setStatus(status: ConnectionStatus)
        fun setError(message: String)
        fun setStopInProgress(value: Boolean)
        fun setStopping(value: Boolean)
        fun log(level: Int, message: String)
        fun notifyStatus()
        fun stopCommandStaleReason(command: SessionControlCommand.Stop): String?
    }

    sealed interface Outcome {
        /** 提交时的引擎/代次预检已 stale（未进入控制锁）。 */
        data object StalePrecheck : Outcome
        /** 控制锁内复检代次/acceptSeq 已 stale（不得清 flags/覆盖新会话）。 */
        data object StaleTimeout : Outcome
        data class Applied(
            val timeoutGeneration: Long,
            val acceptSeqAtTimeout: Long,
        ) : Outcome
    }

    fun apply(
        command: SessionControlCommand.Stop,
        message: String,
        beforeLock: (() -> Unit)? = null,
    ): Outcome {
        val staleReason = host.stopCommandStaleReason(command)
        if (staleReason != null) {
            host.log(ServiceState.LEVEL_WARN, "stale stop timeout ignored: source=${command.source} reason=$staleReason")
            return Outcome.StalePrecheck
        }
        beforeLock?.invoke()
        return host.withControlStateLock {
            val currentGeneration = host.currentGeneration()
            val currentAcceptSeq = host.currentAcceptSeq()
            if (StopTimeoutPolicy.decideTimeout(
                    stopGeneration = command.stopGeneration,
                    expectedGeneration = command.expectedGeneration,
                    currentGeneration = currentGeneration,
                    acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                    currentAcceptSeq = currentAcceptSeq,
                ) != StopTimeoutPolicy.Decision.APPLY_TIMEOUT
            ) {
                host.log(
                    ServiceState.LEVEL_WARN,
                    StopTimeoutPolicy.staleMessage(
                        command.source,
                        command.stopGeneration ?: (command.expectedGeneration ?: currentGeneration),
                        currentGeneration,
                    ),
                )
                return@withControlStateLock Outcome.StaleTimeout
            }
            val timeoutGeneration = command.stopGeneration ?: host.advanceGeneration()
            if (StopLockWaitPolicy.CLEAR_BLOCKING_FLAGS_AFTER_TIMEOUT) {
                host.setStopInProgress(false)
                host.setStopping(false)
            }
            // 1.0.16 第十二轮：decideTimeout 已在同一把控制锁内复检 acceptSeq——「acceptSeq 已知且已前进」
            // 在这里必然返回 STALE_IGNORE，所以不存在「保留新会话状态」的可达分支。同会话（acceptSeq 相等）
            // 或无法判定（< 0）一律写 FAILED + error，并安排真正停引擎。
            host.log(ServiceState.LEVEL_ERROR, message)
            host.setStatus(StopLockWaitPolicy.timeoutStatus())
            host.setError(message)
            host.notifyStatus()
            Outcome.Applied(timeoutGeneration, currentAcceptSeq)
        }
    }
}

/**
 * 1.0.16 第十一轮：停止超时后的延迟清理驱动器。
 * 调度走生产 [DelayedCleanupSlot]（同代次复用/旧代次取消替换/新会话接受时原子取消）；
 * 清理前/拿到 sessionMutex 后都在控制锁内复检代次 + acceptSeq + 健康会话跳过条件。
 */
internal class DelayedStopCleanupDriver(
    private val scope: CoroutineScope,
    private val slot: DelayedCleanupSlot,
    private val host: Host,
    private val listener: Listener = object : Listener {},
    /** 测试注入：所有轮次耗尽、写 FAILED 前的并发窗口（生产为 null）。 */
    private val beforeExhaustedWrite: (() -> Unit)? = null,
) {
    interface Host {
        fun <T> withControlStateLock(block: () -> T): T
        fun currentGeneration(): Long
        fun currentAcceptSeq(): Long
        fun currentStatus(): ConnectionStatus
        fun isStopInProgress(): Boolean
        fun hasEngine(): Boolean
        fun hasResidual(): Boolean
        suspend fun acquireSessionMutex(timeoutMs: Long): Boolean
        fun releaseSessionMutex()
        suspend fun runStopFlow(
            stopGeneration: Long,
            userStop: Boolean,
            stopSelf: Boolean,
            stopStartId: Int?,
        ): Boolean
        fun setEngineStopConfirmed(confirmed: Boolean)
        fun setStatus(status: ConnectionStatus)
        fun setError(message: String)
        fun log(level: Int, message: String)
        fun notifyStatus()
        /**
         * 1.0.16 第十二轮：耗尽且仍有残留时的守卫接管尝试（有界、必须实测确认守卫 TUN 建立）。
         * 调用前需在锁内复检 [timeoutGeneration] / [acceptSeqAtSchedule] 仍属当前会话。
         * 返回 true 仅当守卫 VPN 已确认阻断。
         */
        fun attemptGuardTakeover(timeoutGeneration: Long, acceptSeqAtSchedule: Long): Boolean
    }

    interface Listener {
        fun onScheduled() {}
        fun onSkipped(staleByAcceptSeq: Boolean, insideLock: Boolean) {}
        fun onNoResidual() {}
        fun onLockFailure(attempt: Int) {}
        fun onRun() {}
        /** 一轮有界清理耗尽且有残留，已再调度一轮。 */
        fun onRoundRetry(completedRounds: Int) {}
        /** 所有轮次耗尽且有残留：守卫接管尝试结果。 */
        fun onRescue(guardTakeoverConfirmed: Boolean) {}
        fun onExhausted(supersededByNewSession: Boolean) {}
    }

    /** 返回 true 表示本次真的调度/替换了一份延迟清理（同代次已有在途任务返回 false）。 */
    fun schedule(
        command: SessionControlCommand.Stop,
        timeoutGeneration: Long,
        acceptSeqAtSchedule: Long,
    ): Boolean = slot.launchIfNeeded(timeoutGeneration) { cleanupToken ->
        listener.onScheduled()
        scope.launch {
            try {
                runCleanup(command, timeoutGeneration, acceptSeqAtSchedule)
            } finally {
                slot.clear(cleanupToken)
            }
        }
    }

    private suspend fun runCleanup(
        command: SessionControlCommand.Stop,
        timeoutGeneration: Long,
        acceptSeqAtSchedule: Long,
    ) {
        delay(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS)
        var completedRounds = 0
        while (true) {
            if (runCleanupRound(command, timeoutGeneration, acceptSeqAtSchedule) != RoundOutcome.EXHAUSTED) {
                return
            }
            completedRounds++
            // 1.0.16 第十二轮：一轮耗尽后仍有残留 → 再调度一轮有界清理，不能直接放弃让残留永久存在。
            val residual = host.withControlStateLock {
                StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                    timeoutGeneration,
                    host.currentGeneration(),
                    acceptSeqAtSchedule,
                    host.currentAcceptSeq(),
                ) && host.hasResidual()
            }
            if (StopTimeoutRecoveryPolicy.shouldStartAnotherCleanupRound(completedRounds, residual)) {
                host.log(
                    ServiceState.LEVEL_WARN,
                    "stop timeout delayed cleanup round=$completedRounds/" +
                        "${StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS} exhausted with residual; " +
                        "scheduling another bounded round (source=${command.source}, " +
                        "timeoutGeneration=$timeoutGeneration)",
                )
                listener.onRoundRetry(completedRounds)
                delay(StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS)
                continue
            }
            finishExhausted(command, timeoutGeneration, acceptSeqAtSchedule)
            return
        }
    }

    private suspend fun runCleanupRound(
        command: SessionControlCommand.Stop,
        timeoutGeneration: Long,
        acceptSeqAtSchedule: Long,
    ): RoundOutcome {
        repeat(StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS) { attempt ->
            val staleSnapshot = host.withControlStateLock {
                val currentGeneration = host.currentGeneration()
                val currentAcceptSeq = host.currentAcceptSeq()
                val stale = !StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                    timeoutGeneration,
                    currentGeneration,
                    acceptSeqAtSchedule,
                    currentAcceptSeq,
                )
                Triple(stale, currentGeneration, currentAcceptSeq)
            }
            if (staleSnapshot.first) {
                host.log(
                    ServiceState.LEVEL_WARN,
                    "stop timeout delayed cleanup skipped: generation/acceptSeq changed " +
                        "(timeoutGeneration=$timeoutGeneration current=${staleSnapshot.second}, " +
                        "acceptSeqAtSchedule=$acceptSeqAtSchedule currentAcceptSeq=${staleSnapshot.third}, " +
                        "source=${command.source})",
                )
                listener.onSkipped(
                    staleByAcceptSeq = acceptSeqAtSchedule >= 0L && acceptSeqAtSchedule != staleSnapshot.third,
                    insideLock = false,
                )
                return RoundOutcome.SKIPPED
            }
            if (!host.hasResidual()) {
                host.log(ServiceState.LEVEL_INFO, "stop timeout delayed cleanup: no residual engine/TUN/guard")
                listener.onNoResidual()
                return RoundOutcome.NO_RESIDUAL
            }
            if (!host.acquireSessionMutex(StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS)) {
                host.log(
                    ServiceState.LEVEL_WARN,
                    "stop timeout delayed cleanup could not acquire sessionMutex (attempt=${attempt + 1}, " +
                        "source=${command.source})",
                )
                listener.onLockFailure(attempt + 1)
                if (attempt < StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS - 1) {
                    delay(StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS)
                }
                return@repeat
            }
            try {
                val skip = host.withControlStateLock {
                    val currentGeneration = host.currentGeneration()
                    val currentAcceptSeq = host.currentAcceptSeq()
                    when {
                        !StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                            timeoutGeneration,
                            currentGeneration,
                            acceptSeqAtSchedule,
                            currentAcceptSeq,
                        ) -> SkipReason.STALE
                        StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                            status = host.currentStatus(),
                            hasEngine = host.hasEngine(),
                            stopInProgress = host.isStopInProgress(),
                            acceptSeqAtSchedule = acceptSeqAtSchedule,
                            currentAcceptSeq = currentAcceptSeq,
                        ) -> SkipReason.HEALTHY
                        else -> null
                    }
                }
                if (skip != null) {
                    val currentGeneration = host.withControlStateLock { host.currentGeneration() }
                    val currentAcceptSeq = host.withControlStateLock { host.currentAcceptSeq() }
                    host.log(
                        ServiceState.LEVEL_WARN,
                        "stop timeout delayed cleanup skipped inside lock: " +
                            "${if (skip == SkipReason.STALE) "generation/acceptSeq changed" else "healthy STARTED session exists"} " +
                            "(timeoutGeneration=$timeoutGeneration current=$currentGeneration, " +
                            "acceptSeqAtSchedule=$acceptSeqAtSchedule currentAcceptSeq=$currentAcceptSeq)",
                    )
                    listener.onSkipped(
                        staleByAcceptSeq = skip == SkipReason.STALE &&
                            acceptSeqAtSchedule >= 0L && acceptSeqAtSchedule != currentAcceptSeq,
                        insideLock = true,
                    )
                    return RoundOutcome.SKIPPED
                }
                listener.onRun()
                val handled = host.runStopFlow(
                    stopGeneration = timeoutGeneration,
                    userStop = command.userStop,
                    stopSelf = true,
                    stopStartId = command.stopStartId,
                )
                host.log(
                    ServiceState.LEVEL_INFO,
                    "stop timeout delayed cleanup executed: handled=$handled generation=$timeoutGeneration " +
                        "source=${command.source}",
                )
                return RoundOutcome.RUN
            } finally {
                host.releaseSessionMutex()
            }
        }
        return RoundOutcome.EXHAUSTED
    }

    private suspend fun finishExhausted(
        command: SessionControlCommand.Stop,
        timeoutGeneration: Long,
        acceptSeqAtSchedule: Long,
    ) {
        beforeExhaustedWrite?.invoke()
        // 1.0.16 第十二轮：控制锁内复检代次 + acceptSeq；同代次新会话被接受（acceptSeq 前进）时
        // 不得写 FAILED 覆盖新会话，也不再尝试守卫接管。
        val residualNow = host.withControlStateLock {
            if (!StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                    timeoutGeneration,
                    host.currentGeneration(),
                    acceptSeqAtSchedule,
                    host.currentAcceptSeq(),
                )
            ) {
                null
            } else {
                host.hasResidual()
            }
        }
        if (residualNow == null) {
            host.log(
                ServiceState.LEVEL_WARN,
                "stop timeout delayed cleanup exhausted but a new session owns state; " +
                    "not overwriting status/error (timeoutGeneration=$timeoutGeneration)",
            )
            listener.onExhausted(supersededByNewSession = true)
            return
        }
        // 1.0.16 第十二轮：耗尽后引擎/守卫仍在跑时，先尝试守卫接管（实测确认），不能直接放弃。
        var guardTakeoverConfirmed = false
        if (StopTimeoutRecoveryPolicy.shouldAttemptGuardTakeoverOnExhausted(residualNow)) {
            guardTakeoverConfirmed = runCatching {
                host.attemptGuardTakeover(timeoutGeneration, acceptSeqAtSchedule)
            }.getOrDefault(false)
            listener.onRescue(guardTakeoverConfirmed)
            host.log(
                if (guardTakeoverConfirmed) ServiceState.LEVEL_WARN else ServiceState.LEVEL_ERROR,
                if (guardTakeoverConfirmed) {
                    "stop timeout delayed cleanup exhausted: guard VPN takeover confirmed " +
                        "(blocking=true, source=${command.source}, timeoutGeneration=$timeoutGeneration)"
                } else {
                    "stop timeout delayed cleanup exhausted: guard VPN takeover not confirmed " +
                        "(source=${command.source}, timeoutGeneration=$timeoutGeneration); " +
                        "keeping FAILED + cleanup entry"
                },
            )
        }
        val message = StopTimeoutRecoveryPolicy.exhaustedMessage(
            command.source,
            StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS * StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS,
            guardTakeoverConfirmed,
        )
        // 1.0.16 第十二轮：写 FAILED/error 与 acceptSeq 复检必须在同一把 controlStateLock 内原子完成；
        // 否则复检通过后同代次新会话被接受（acceptSeq 前进）仍会被 FAILED 覆盖。
        val applied = host.withControlStateLock {
            if (!StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                    timeoutGeneration,
                    host.currentGeneration(),
                    acceptSeqAtSchedule,
                    host.currentAcceptSeq(),
                )
            ) {
                false
            } else {
                host.setEngineStopConfirmed(false)
                host.setStatus(ConnectionStatus.FAILED)
                host.setError(message)
                true
            }
        }
        if (!applied) {
            host.log(
                ServiceState.LEVEL_WARN,
                "stop timeout delayed cleanup exhausted but a new session was accepted before " +
                    "FAILED write; not overwriting status/error (timeoutGeneration=$timeoutGeneration)",
            )
            listener.onExhausted(supersededByNewSession = true)
            return
        }
        host.log(ServiceState.LEVEL_ERROR, message)
        host.notifyStatus()
        listener.onExhausted(supersededByNewSession = false)
    }

    private enum class SkipReason { STALE, HEALTHY }
    private enum class RoundOutcome { RUN, SKIPPED, NO_RESIDUAL, EXHAUSTED }
}

/**
 * 1.0.16 收尾轮：守卫接管原子门。
 *
 * 旧实现在锁内复检会话仍当前后释放锁、再启动守卫；「复检 → 启动」之间新会话被接受
 * （同代次 acceptSeq 前进）或新停止（generation 前进）时，守卫会被误建立并黑洞新会话。
 * 现在：
 * 1) 启动前在锁内复检 (generation, acceptSeq)，已被取代 → 不启动；
 * 2) 启动后在锁内再次复检，发现已被取代 → 立即调用 [rollbackGuard] 停守卫回滚；
 * 3) 只有启动确认且复检仍当前才返回 [Outcome.CONFIRMED]。
 * 4) 启动后复检只认 acceptSeq 前进（新会话被接受）；onRevoke 在守卫接管期间的自推进代次
 *    不是新会话取代，绝不据此回滚守卫（见 [GuardTakeoverPolicy.isSupersededByNewSession]）。
 * 5) 每次接管带独立 ownership token；回滚只停本次接管的守卫，失败不吞（记录 ERROR、有界重试、
 *    保留撤销标记并返回 [Outcome.ROLLBACK_FAILED]）。
 *
 * 启动/回滚本身可能阻塞（等待守卫 TUN 建立/停止确认），因此不在锁内执行；锁只保护两次
 * 会话归属复检与共享状态（generation/acceptSeq）的原子读取。
 */
internal class GuardTakeoverGate(
    private val lock: Any,
    private val currentGeneration: () -> Long,
    private val currentAcceptSeq: () -> Long,
    private val newOwnershipToken: () -> String = { java.util.UUID.randomUUID().toString() },
    private val attemptStarted: (String, Long, Long) -> Unit = { _, _, _ -> },
    private val attemptFinished: (String) -> Unit = {},
    private val confirmGuardOwnership: (String) -> Boolean = { true },
) {
    enum class Outcome {
        /** 启动前复检发现会话已被取代：未启动守卫。 */
        SKIPPED_STALE,
        /** 启动确认且启动后复检会话仍当前。 */
        CONFIRMED,
        /** 启动未确认（会话仍当前）：不得当作接管成功。 */
        NOT_CONFIRMED,
        /** 启动后复检发现会话已被取代：已停守卫回滚（或按策略保留守卫防直连）。 */
        ROLLED_BACK,
        /** 新会话尚未建立替代 TUN，守卫继续阻断；没有完成回滚。 */
        KEPT_BLOCKING,
        /**
         * 启动后复检发现新会话已被接受，但回滚停守卫失败：不得吞掉，调用方必须保留 FAILED/
         * 撤销标记并重试收尾。撤销标记保证迟到的同 token 启动会被拒绝。
         */
        ROLLBACK_FAILED,
    }

    fun takeover(
        expectedGeneration: Long,
        expectedAcceptSeq: Long,
        startGuard: (String) -> Boolean,
        rollbackGuard: (String) -> GuardTakeoverRollbackResult,
        log: (Int, String) -> Unit = { _, _ -> },
    ): Outcome {
        val allowed = synchronized(lock) {
            GuardTakeoverPolicy.isSessionCurrent(
                expectedGeneration = expectedGeneration,
                currentGeneration = currentGeneration(),
                expectedAcceptSeq = expectedAcceptSeq,
                currentAcceptSeq = currentAcceptSeq(),
            )
        }
        if (!allowed) {
            log(
                ServiceState.LEVEL_WARN,
                "guard takeover skipped before start: session superseded " +
                    "(expectedGeneration=$expectedGeneration currentGeneration=${currentGeneration()}, " +
                    "expectedAcceptSeq=$expectedAcceptSeq currentAcceptSeq=${currentAcceptSeq()})",
            )
            return Outcome.SKIPPED_STALE
        }
        val ownershipToken = newOwnershipToken()
        val confirmed = try {
            attemptStarted(ownershipToken, expectedGeneration, expectedAcceptSeq)
            startGuard(ownershipToken)
        } catch (t: Throwable) {
            log(
                ServiceState.LEVEL_ERROR,
                "guard takeover start failed (ownershipToken=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)}): " +
                    "${t.javaClass.simpleName}",
            )
            false
        } finally {
            attemptFinished(ownershipToken)
        }
        // token 匹配的 onRevoke 不推进代次；真实的新停止或新会话都必须触发复核。
        val supersededByNewSession = synchronized(lock) {
            !GuardTakeoverPolicy.isSessionCurrent(
                expectedGeneration, currentGeneration(), expectedAcceptSeq, currentAcceptSeq(),
            )
        }
        if (supersededByNewSession) {
            var rolledBack = false
            var attempt = 0
            while (!rolledBack && attempt < ROLLBACK_MAX_ATTEMPTS) {
                attempt++
                try {
                    when (rollbackGuard(ownershipToken)) {
                        GuardTakeoverRollbackResult.STOPPED -> rolledBack = true
                        GuardTakeoverRollbackResult.KEPT_BLOCKING -> {
                            log(ServiceState.LEVEL_WARN, "guard takeover rollback deferred: replacement TUN not confirmed; guard kept blocking")
                            return Outcome.KEPT_BLOCKING
                        }
                        GuardTakeoverRollbackResult.FAILED -> Unit
                    }
                } catch (t: Throwable) {
                    log(
                        ServiceState.LEVEL_ERROR,
                        "guard takeover rollback threw (attempt=$attempt/$ROLLBACK_MAX_ATTEMPTS, " +
                            "ownershipToken=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)}, expectedAcceptSeq=$expectedAcceptSeq " +
                            "currentAcceptSeq=${currentAcceptSeq()}): ${t.javaClass.simpleName}",
                    )
                }
                if (!rolledBack) {
                    log(
                        ServiceState.LEVEL_ERROR,
                        "guard takeover rollback not confirmed (attempt=$attempt/$ROLLBACK_MAX_ATTEMPTS, " +
                            "ownershipToken=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)}, expectedGeneration=$expectedGeneration " +
                            "currentGeneration=${currentGeneration()}, expectedAcceptSeq=$expectedAcceptSeq " +
                            "currentAcceptSeq=${currentAcceptSeq()}); revocation marker retained, retry required",
                    )
                }
            }
            if (!rolledBack) {
                log(
                    ServiceState.LEVEL_ERROR,
                    "guard takeover superseded after start but rollback FAILED " +
                        "(confirmed=$confirmed, ownershipToken=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)}, " +
                        "expectedGeneration=$expectedGeneration currentGeneration=${currentGeneration()}, " +
                        "expectedAcceptSeq=$expectedAcceptSeq currentAcceptSeq=${currentAcceptSeq()}); " +
                        "guard may still be blocking, revocation marker retained",
                )
                return Outcome.ROLLBACK_FAILED
            }
            log(
                ServiceState.LEVEL_WARN,
                "guard takeover superseded after start: rolledBack=true confirmed=$confirmed " +
                    "ownershipToken=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)} " +
                    "(expectedGeneration=$expectedGeneration currentGeneration=${currentGeneration()}, " +
                    "expectedAcceptSeq=$expectedAcceptSeq currentAcceptSeq=${currentAcceptSeq()})",
            )
            return Outcome.ROLLED_BACK
        }
        return if (confirmed && confirmGuardOwnership(ownershipToken)) Outcome.CONFIRMED else Outcome.NOT_CONFIRMED
    }

    companion object {
        /** 回滚失败时的有界重试次数（生产回滚内部已带停止确认等待，这里只做有限重试）。 */
        const val ROLLBACK_MAX_ATTEMPTS = 2
    }
}

internal enum class StartDispatchOutcome { DISPATCHED, FAILED, STALE }

/** 派发失败保持请求闭包并有界重试；每次由生产派发函数原子复核会话归属。 */
internal class StartDispatchRetryDriver(
    private val schedule: (Long, () -> Unit) -> Boolean,
    private val maxAttempts: Int = 5,
) {
    init { require(maxAttempts > 0) }

    companion object {
        /** Android may reject a service start by returning null without throwing. */
        fun serviceStart(startService: () -> Any?): StartDispatchOutcome =
            if (startService() != null) StartDispatchOutcome.DISPATCHED else StartDispatchOutcome.FAILED
    }

    fun submit(dispatch: () -> StartDispatchOutcome, onExhausted: () -> Unit = {}): StartDispatchOutcome {
        fun attempt(number: Int): StartDispatchOutcome {
            val result = runCatching { dispatch() }.getOrDefault(StartDispatchOutcome.FAILED)
            when (result) {
                StartDispatchOutcome.DISPATCHED, StartDispatchOutcome.STALE -> Unit
                StartDispatchOutcome.FAILED -> {
                    if (number >= maxAttempts) onExhausted()
                    else {
                        val scheduled = runCatching {
                            schedule(250L shl (number - 1).coerceIn(0, 4)) { attempt(number + 1); Unit }
                        }.getOrDefault(false)
                        if (!scheduled) onExhausted()
                    }
                }
            }
            return result
        }
        return attempt(1)
    }
}
