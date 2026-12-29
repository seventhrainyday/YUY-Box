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
            /** true = 已确认是新会话，STARTED/STARTING 状态/error 被保留。 */
            val preservedActive: Boolean,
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
            val currentStatus = host.currentStatus()
            // 1.0.16 第十轮：STARTED/STARTING 只有在确认是新会话（acceptSeq 已前进）时才保留；
            // 同一会话（acceptSeq 相等）或无法判定（< 0）必须写 FAILED + error 并安排真正停引擎。
            val preserveStatus = StopTimeoutPolicy.mustPreserveActiveSessionStatus(currentStatus) &&
                StopTimeoutPolicy.decideActiveSession(command.acceptSeqAtSubmit, currentAcceptSeq) ==
                StopTimeoutPolicy.ActiveSessionDecision.PRESERVE_NEW_SESSION
            val timeoutGeneration = command.stopGeneration ?: host.advanceGeneration()
            if (StopLockWaitPolicy.CLEAR_BLOCKING_FLAGS_AFTER_TIMEOUT) {
                host.setStopInProgress(false)
                host.setStopping(false)
            }
            if (preserveStatus) {
                host.log(
                    ServiceState.LEVEL_WARN,
                    "stop timeout side effects skipped: active session status=$currentStatus " +
                        "(generation=$timeoutGeneration, source=${command.source})",
                )
            } else {
                host.log(ServiceState.LEVEL_ERROR, message)
                host.setStatus(StopLockWaitPolicy.timeoutStatus())
                host.setError(message)
                host.notifyStatus()
            }
            Outcome.Applied(timeoutGeneration, currentAcceptSeq, preserveStatus)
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
    }

    interface Listener {
        fun onScheduled() {}
        fun onSkipped(staleByAcceptSeq: Boolean, insideLock: Boolean) {}
        fun onNoResidual() {}
        fun onLockFailure(attempt: Int) {}
        fun onRun() {}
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
                return
            }
            if (!host.hasResidual()) {
                host.log(ServiceState.LEVEL_INFO, "stop timeout delayed cleanup: no residual engine/TUN/guard")
                listener.onNoResidual()
                return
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
                    return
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
                return
            } finally {
                host.releaseSessionMutex()
            }
        }
        val message = StopTimeoutRecoveryPolicy.exhaustedMessage(
            command.source,
            StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS,
        )
        host.log(ServiceState.LEVEL_ERROR, message)
        // 1.0.16 第十轮：只有「代次/acceptSeq 已前进（新会话接管）」时才不得覆盖状态/错误；
        // 同一会话（acceptSeq 相等）即使状态是 STARTED/STARTING，重试耗尽也必须写 FAILED。
        val supersededByNewSession = host.withControlStateLock {
            !StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                timeoutGeneration,
                host.currentGeneration(),
                acceptSeqAtSchedule,
                host.currentAcceptSeq(),
            )
        }
        if (supersededByNewSession) {
            host.log(
                ServiceState.LEVEL_WARN,
                "stop timeout delayed cleanup exhausted but a new session owns state; " +
                    "not overwriting status/error (timeoutGeneration=$timeoutGeneration)",
            )
            listener.onExhausted(supersededByNewSession = true)
            return
        }
        host.setEngineStopConfirmed(false)
        host.setStatus(ConnectionStatus.FAILED)
        host.setError(message)
        host.notifyStatus()
        listener.onExhausted(supersededByNewSession = false)
    }

    private enum class SkipReason { STALE, HEALTHY }
}
