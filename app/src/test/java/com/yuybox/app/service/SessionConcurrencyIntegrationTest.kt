package com.yuybox.app.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.16 第四轮追加审计：停止/启动并发竞态集成测试（不是纯函数真值表）。
 *
 * 直接使用生产代码的 SessionControlQueue（FIFO 串行队列）+ SessionStopFlow（真实停止执行体）+
 * SessionGatePolicy / StopIntentPolicy / StopSelfPolicy / StopFinalizePolicy / SessionSupersededPolicy，
 * 配可控 fake 引擎、TUN、守卫与 stopSelf，用 kotlinx-coroutines-test 调度模拟：
 *  - stop→start 交叉（同一主线程连续两次命令）；
 *  - 双 ACTION_STOP、stop 后 onRevoke、StopRequested 并发；
 *  - stopSelf(startId) 被新 START 拦住 / 没有新 START 时正常生效；
 *  - stopSelf/onDestroy 后队列里残留 START 被 drain 并重新派发；
 *  - 状态已 STOPPED 但引擎停止未确认时仍派发 ACTION_STOP 真实收尾。
 * 断言最终状态与引擎/TUN/守卫调用次数。
 *
 * 1.0.16 第五轮追加审计：新增「reload 中途停止」并发窗口（真实 SessionStopFlow + 队列 + sessionMutex +
 * 可控挂起的 fake 引擎/TUN/守卫），以及 StopRequested 代次校验与 onDestroy 排空保留 STOP。
 * 1.0.16 第六轮追加审计：StopRequested 代次进锁内复检、排队 STOP 等锁上限（超时写 FAILED）、
 * onDestroy 排空 STOP 的守卫确认（确认不了不报 STOPPED）。
 * 1.0.16 第九轮追加审计：fake 的 ACTION_STOP 入口语义对齐生产（只置 stopInProgress，不置 stopping）；
 * cleanupScope + 真 START 复活竞态（延迟清理取消/跳过/旧代次清理不误杀新会话）。
 */
class SessionConcurrencyIntegrationTest {

    /** runTest 的 backgroundScope 协程需要多次让出调度才会全部跑到挂起点（实测 advanceUntilIdle 单独不够）。 */
    private suspend fun TestScope.settleScheduler() {
        repeat(5) {
            yield()
            advanceUntilIdle()
        }
        runCurrent()
    }

    /** 只让出调度、不推进虚拟时间（断言「仍在等 sessionMutex」时用：不能触发 STOP 等锁超时）。 */
    private suspend fun TestScope.settleWithoutAdvancingTime() {
        repeat(5) {
            yield()
            runCurrent()
        }
    }

    /** 可控 fake 引擎：按实例区身份、按 generation 区 reload 代次。 */
    private class FakeEngine {
        var generation: Long = 1L
    }

    /**
     * 模拟 YuyVpnService 控制面 + 运行态（引擎/TUN/守卫），实现 SessionStopFlow.Effects。
     * 控制入口（onActionStop / onActionStart / onRevoke）同步推进 generation/写 marker 后入队，
     * consumeLoop 等价于 YuyVpnService.handleControlCommand 的单消费者循环。
     */
    private class FakeSession(
        val generation: SessionGeneration = SessionGeneration(1L),
        private val reloadScope: CoroutineScope? = null,
        private val cleanupScope: CoroutineScope? = null,
        nowMs: () -> Long = { System.currentTimeMillis() },
    ) : SessionStopFlow.Effects {
        val queue = SessionControlQueue(nowMs = nowMs)
        /** 1.0.16 第十一轮：与生产 controlStateLock 等价（acceptSeq 递增与盖戳入队共用同一把锁）。 */
        private val controlStateLock = Any()
        /** 对应 YuyVpnService.controlCommandStampGate：盖戳 + 入队原子完成，预置 acceptSeq 一律被覆盖。 */
        private val stampGate = ControlCommandStampGate(
            lock = controlStateLock,
            acceptSeq = { acceptSeq },
            enqueue = { queue.submit(it) },
        )
        // 1.0.16 第十一轮：stopFlow 与测试虚拟时钟共用 nowMs（预算截断测试可确定性推进）。
        val stopFlow = SessionStopFlow(generation, this, nowMs)
        /** 与生产代码 YuyVpnService.sessionMutex 等价的串行锁（stopFlow 与 reload 必须共用）。 */
        val sessionMutex = Mutex()

        // --- 运行态 ---
        var status = ConnectionStatus.STOPPED
            set(value) {
                field = value
                statusHistory += value
            }
        val statusHistory = mutableListOf<ConnectionStatus>()
        var error: String? = null
        var currentEngine: FakeEngine? = null
        var engineRunning = false
        var tunOpen = false
        var guardBlocking = false
        var guardAlive = false
        var guardStopSucceeds = true
        /** 1.0.16 第十三轮：守卫停止确认自身耗时（模拟预算在 stopGuard 内耗尽）。 */
        var guardStopDelayMs = 0L
        var engineStopFails = false
        /** 1.0.16 第九轮：模拟非协作 native stop 挂起（超过有界等待）。 */
        var engineStopHangs = false
        /** 1.0.16 第九轮：上次未确认停止的引擎（生产对应 PendingEngineStopRegistry）。 */
        var pendingStopEngine: FakeEngine? = null
        /** 1.0.16 第九轮：守卫探测读不到（生产对应 GuardProbe.known=false，保守 blocking/alive=true）。 */
        var guardProbeKnown = true
        var userStopMarker = false
        var engineStopConfirmed = true

        // --- 调用计数 ---
        var engineStartCalls = 0
        var engineStopCalls = 0
        var tunOpenCalls = 0
        var tunCloseCalls = 0
        var guardStopCalls = 0
        var guardTakeoverAttempts = 0
        var pendingEngineRetried = 0
        var staleCleanupCalls = 0
        var startRejectedWhileStopping = 0
        var startDiscardedStale = 0
        var startRejectedUserStop = 0
        /** 1.0.16 第十轮：旧引擎未确认停止（pendingStopEngine）时拒绝启动/重载新内核的次数。 */
        var startRejectedPendingEngine = 0
        var reloadRejectedPendingEngine = 0
        var foregroundStops = 0
        val stopSelfCalls = mutableListOf<Int?>()
        var stopSelfSkipped = 0
        var persistedGeneration = 0L
        val logs = mutableListOf<String>()

        // --- 1.0.16 第五轮：reload 挂起/代次校验计数 ---
        var reloadStarted = CompletableDeferred<Unit>()
        var reloadGate = CompletableDeferred<Unit>()
        var engineReloadCalls = 0
        var reloadCommitted = 0
        var reloadDiscarded = 0
        var supersededCleanups = 0
        var cycleModeCommands = 0
        var staleStopEngineIgnored = 0
        var staleStopGenerationIgnored = 0
        var staleStopEngineGenerationIgnored = 0
        /** 1.0.16 第六轮：拿到 sessionMutex 后复检代次/身份发现已 stale 的次数。 */
        var staleStopIgnoredInsideLock = 0
        var stopFlowRuns = 0
        var stopLockTimeouts = 0
        /** 1.0.16 第七轮：START 等 sessionMutex 超时次数（有界等待，不能无限楔死）。 */
        var startLockTimeouts = 0
        /** 1.0.16 第八轮：旧代次停止超时被忽略次数（不得清新会话 flags/状态）。 */
        var staleStopTimeouts = 0
        /** 1.0.16 第八轮：START 等锁超时但健康 STARTED 被保留的次数（不得误写 FAILED）。 */
        var healthyStartTimeouts = 0
        /** 1.0.16 第八轮：停止超时后安排/跳过/执行延迟清理的次数。 */
        var delayedCleanupScheduled = 0
        var delayedCleanupSkips = 0
        var delayedCleanupRuns = 0
        /** 1.0.16 第九轮：新会话 START 被接受时取消尚未执行的延迟清理的次数（对应 launchSessionLocked）。 */
        var delayedCleanupCancelled = 0
        /** 1.0.16 第八轮：延迟清理等锁失败次数（有界重试，不能一次失败就永久残留）。 */
        var delayedCleanupLockFailures = 0
        var delayedCleanupExhausted = 0
        /** 1.0.16 第十二轮：清理轮次重试 / 守卫接管 / 耗尽写 FAILED 前并发注入点。 */
        var delayedCleanupRoundRetries = 0
        var delayedCleanupGuardTakeovers = 0
        var delayedCleanupGuardTakeoverConfirmed = 0
        var guardTakeoverSucceeds = true
        var delayedCleanupExhaustedHook: (() -> Unit)? = null
        /** 1.0.16 第八轮 (d)：START/RELOAD/CYCLE 排队超时出队次数与健康会话被保留次数。 */
        var queuedCommandTimeouts = 0
        var queuedCommandHealthyPreserved = 0
        /** 1.0.16 第八轮 (a)：新会话接受序号（对应 YuyVpnService.sessionAcceptSeq）。 */
        private var acceptSeq = 0L
        fun acceptSeqForTest(): Long = acceptSeq
        fun acceptNewSessionForTest() { synchronized(controlStateLock) { acceptSeq++ } }
        private var delayedCleanupJob: Job? = null
        private var delayedCleanupGeneration: Long = -1L
        /** 1.0.16 第九轮：停止超时进入控制锁前的并发注入点（模拟 stale 预检后的窗口）。 */
        var stopTimeoutHook: (() -> Unit)? = null
        /** 1.0.16 第十一轮：自动重试耗尽写状态前的并发注入点（模拟同代次新会话 acceptSeq 前进）。 */
        var stopRetryExhaustedHook: (() -> Unit)? = null
        var activeSessionTimeoutsPreserved = 0
        /** 1.0.16 第九轮：延迟清理因 acceptSeq 已变化（同代次新会话被接受）而跳过的次数。 */
        var delayedCleanupAcceptSeqSkips = 0
        /** 1.0.16 第九轮：队列满拒绝因代次/acceptSeq/健康复检而不写状态/error 的次数。 */
        var queueRejectionsIgnored = 0
        /** 1.0.16 第十轮：restore/trampoline START 被拒绝/超时后写出终态（FAILED）并报恢复失败的次数。 */
        var restoreFailSignals = 0
        /** 1.0.16 第十轮：stopFlow 失败后自动重试的调度/去重/执行/耗尽计数。 */
        var stopRetryScheduled = 0
        var stopRetryDeduped = 0
        var stopRetryRuns = 0
        var stopRetrySkipped = 0
        var stopRetryExhausted = 0
        private var stopRetryInFlight = false
        private var stopRetryGeneration = -1L
        private var stopRetryJob: Job? = null
        private var stopRetryAcceptSeq = -1L

        // --- 控制面状态（对应 YuyVpnService 字段；命名避开 Effects 的 isStopInProgress()/setStopping()）---
        var stopInProgressFlag = false
        var stoppingFlag = false
        var latestStartCommandId = 0
        var sessionStartCommandId = 0

        fun seedRunning(guardBlocking: Boolean = false, guardAlive: Boolean = false) {
            currentEngine = FakeEngine()
            engineRunning = true
            tunOpen = true
            status = ConnectionStatus.STARTED
            this.guardBlocking = guardBlocking
            this.guardAlive = guardAlive
            engineStopConfirmed = false
        }

        // ===== 控制入口（对应 YuyVpnService.onStartCommand / onRevoke）=====

        fun onActionStop(startId: Int) {
            latestStartCommandId = startId
            // 与生产 YuyVpnService.onStartCommand(ACTION_STOP) 一致：入口只置 stopInProgress 并推进代次。
            // stopping 由 stopFlow.run 的 setStopping(true) / 超时收尾 / 新 START(launchSessionLocked) 管理，
            // 入口不得提前置 stopping（否则会掩盖「stopFlow 是否真正执行」的差异）。
            stopInProgressFlag = true
            val stopGeneration = generation.next()
            userStopMarker = true // 入口同步 recordUserStop
            stampGate.submit(
                SessionControlCommand.Stop(
                    source = "ACTION_STOP",
                    stopGeneration = stopGeneration,
                    userStop = true,
                    stopStartId = startId,
                ),
            )
        }

        fun onRevoke() {
            stopInProgressFlag = true
            val revokeGeneration = generation.next()
            userStopMarker = true // 入口同步 recordUserStop
            stampGate.submit(
                SessionControlCommand.Stop(
                    source = "onRevoke",
                    stopGeneration = revokeGeneration,
                    userStop = false,
                    stopStartId = latestStartCommandId,
                    postErrorMessage = "VPN 权限已被系统或其他应用撤销",
                ),
            )
        }

        fun onActionStart(startId: Int, userInitiated: Boolean = true, restore: Boolean = false) {
            latestStartCommandId = startId
            val requestGeneration = generation.current()
            if (userStopMarker) {
                if (userInitiated) {
                    userStopMarker = false // CLEAR_USER_STOP_AND_PROCEED（入口同步清）
                } else {
                    startRejectedUserStop++
                    status = ConnectionStatus.STOPPED
                    return
                }
            }
            if (restore) {
                // 与生产 ACTION_START(restore) 入口一致：先同步置 STARTING 再入队。
                if (status == ConnectionStatus.STOPPED || status == ConnectionStatus.FAILED) {
                    status = ConnectionStatus.STARTING
                    error = null
                }
            }
            stampGate.submit(
                SessionControlCommand.Start(
                    source = "ACTION_START",
                    requestGeneration = requestGeneration,
                    startId = startId,
                    userInitiated = userInitiated,
                    restore = restore,
                ),
            )
        }

        fun submitStopRequested(
            startId: Int,
            expectedGeneration: Long? = generation.current(),
            expectedEngineGeneration: Long? = currentEngine?.generation,
            expectedEngine: Any? = currentEngine,
        ) {
            stampGate.submit(
                SessionControlCommand.Stop(
                    source = "EngineEvent.StopRequested",
                    stopGeneration = null,
                    userStop = false,
                    stopStartId = startId,
                    expectedEngine = expectedEngine,
                    expectedGeneration = expectedGeneration,
                    expectedEngineGeneration = expectedEngineGeneration,
                ),
            )
        }

        // ===== 队列单消费者（对应 YuyVpnService.handleControlCommand）=====

        suspend fun consumeLoop() = queue.consume { handle(it) }

        private fun onQueuedCommandExpired(command: SessionControlCommand, waitedMs: Long) {
            queuedCommandTimeouts++
            when (command) {
                is SessionControlCommand.Stop -> onStopTimeout(command, waitedMs)
                is SessionControlCommand.Start -> onStartTimeout(
                    command.source,
                    waitedMs,
                    command.requestGeneration,
                    command.acceptSeqAtSubmit,
                    command.restore,
                )
                is SessionControlCommand.Reload -> onNonStartTimeout(
                    command.source,
                    waitedMs,
                    command.requestGeneration,
                    command.acceptSeqAtSubmit,
                )
                is SessionControlCommand.CycleMode -> onNonStartTimeout(
                    command.source,
                    waitedMs,
                    command.requestGeneration,
                    command.acceptSeqAtSubmit,
                )
            }
        }

        /** 单测入口：模拟消费者取到已超过排队上限的命令（与看门狗 [onQueuedCommandExpired] 同一语义）。 */
        fun onQueuedCommandExpiredForTest(command: SessionControlCommand, waitedMs: Long) =
            onQueuedCommandExpired(command, waitedMs)

        /**
         * 1.0.16 第九轮：对应 YuyVpnService.onControlQueueRejected（队列满拒绝）。
         * 副作用写 FAILED/error 前必须做代次 + acceptSeq + 健康复检。
         */
        fun onQueueRejectedForTest(command: SessionControlCommand) {
            when (command) {
                is SessionControlCommand.Stop -> {
                    onStopTimeout(command, 0L)
                    // 与生产一致：队列满拒绝时 error 是「队列已满」拒绝文案（不是等锁超时文案）；
                    // 新会话被保留（STARTED/STARTING）时 error 保持为空，不覆盖。
                    if (status == ConnectionStatus.FAILED) {
                        error = ControlQueuePolicy.rejectedMessage(command.source)
                    }
                }
                is SessionControlCommand.Start -> {
                    val action = QueueRejectionSideEffectPolicy.decideStartTerminal(
                        isRestoreStart = command.restore,
                        requestGeneration = command.requestGeneration,
                        currentGeneration = generation.current(),
                        acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                        currentAcceptSeq = acceptSeq,
                        status = status,
                    )
                    if (action == QueueRejectionSideEffectPolicy.StartTerminalAction.WRITE_FAILED) {
                        status = ConnectionStatus.FAILED
                        error = ControlQueuePolicy.rejectedMessage(command.source)
                        if (command.restore) restoreFailSignals++
                    } else {
                        queueRejectionsIgnored++
                        logs += QueueRejectionSideEffectPolicy.preservedMessage(
                            command.source,
                            status,
                            command.requestGeneration,
                            generation.current(),
                        )
                    }
                }
                is SessionControlCommand.Reload, is SessionControlCommand.CycleMode -> {
                    val requestGeneration = when (command) {
                        is SessionControlCommand.Reload -> command.requestGeneration
                        is SessionControlCommand.CycleMode -> command.requestGeneration
                        else -> 0L
                    }
                    if (QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(
                            requestGeneration = requestGeneration,
                            currentGeneration = generation.current(),
                            acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                            currentAcceptSeq = acceptSeq,
                            status = status,
                        )
                    ) {
                        error = ControlQueuePolicy.rejectedMessage(command.source)
                    } else {
                        queueRejectionsIgnored++
                        logs += QueueRejectionSideEffectPolicy.preservedMessage(
                            command.source,
                            status,
                            requestGeneration,
                            generation.current(),
                        )
                    }
                }
            }
        }

        private fun onNonStartTimeout(
            source: String,
            waitedMs: Long,
            requestGeneration: Long?,
            acceptSeqAtSubmit: Long = -1L,
        ) {
            val healthy = StartLockWaitPolicy.isHealthyStarted(
                status = status,
                hasEngine = currentEngine != null,
                serviceMode = com.yuybox.core.model.ServiceMode.VPN,
                tunEstablished = tunOpen,
                guardBlocking = guardBlocking,
            )
            if (healthy) {
                queuedCommandHealthyPreserved++
                logs += StartLockWaitPolicy.preservedHealthySessionMessage(source, waitedMs)
                return
            }
            // 1.0.16 第九轮：代次 + acceptSeq + 健康复检（STARTED/STARTING 不写 error）。
            if (!QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(
                    requestGeneration = requestGeneration,
                    currentGeneration = generation.current(),
                    acceptSeqAtSubmit = acceptSeqAtSubmit,
                    currentAcceptSeq = acceptSeq,
                    status = status,
                )
            ) {
                queueRejectionsIgnored++
                logs += QueueRejectionSideEffectPolicy.preservedMessage(
                    source,
                    status,
                    requestGeneration,
                    generation.current(),
                )
                return
            }
            error = ControlQueuePolicy.queueWaitExpiredMessage(source, waitedMs)
        }

        private fun onStopTimeout(command: SessionControlCommand.Stop, waitMs: Long) {
            val staleReason = stopCommandStaleReason(command)
            if (staleReason != null) {
                logs += "stale stop wait timeout ignored: $staleReason"
                return
            }
            // 1.0.16 第九轮：模拟「stale 预检通过后、进入控制锁前」的并发窗口。
            stopTimeoutHook?.invoke()
            stopTimeoutHook = null
            // 与生产一致：在控制锁内复检代次 + acceptSeq（含 stopGeneration==null 的 StopRequested），
            // 再推进 generation；旧超时不得自己变成当前代次并清新停止 flags。
            val currentGeneration = generation.current()
            val acceptSeqAtTimeout = acceptSeq
            if (StopTimeoutPolicy.decideTimeout(
                    stopGeneration = command.stopGeneration,
                    expectedGeneration = command.expectedGeneration,
                    currentGeneration = currentGeneration,
                    acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                    currentAcceptSeq = acceptSeqAtTimeout,
                ) != StopTimeoutPolicy.Decision.APPLY_TIMEOUT
            ) {
                staleStopTimeouts++
                logs += StopTimeoutPolicy.staleMessage(
                    command.source,
                    command.stopGeneration ?: (command.expectedGeneration ?: currentGeneration),
                    currentGeneration,
                )
                return
            }
            val timeoutGeneration = command.stopGeneration ?: generation.next().also { persistedGeneration = it }
            // 1.0.16 第十二轮：decideTimeout 已在同一临界区复检 acceptSeq——新会话已接受直接 stale 丢弃；
            // 同会话（acceptSeq 相等）或无法判定（< 0）一律写 FAILED + error 并安排真正停引擎。
            if (StopLockWaitPolicy.CLEAR_BLOCKING_FLAGS_AFTER_TIMEOUT) {
                stopInProgressFlag = false
                stoppingFlag = false
            }
            status = StopLockWaitPolicy.timeoutStatus()
            error = StopLockWaitPolicy.timeoutMessage(command.source, waitMs)
            scheduleDelayedStopCleanup(command, timeoutGeneration, acceptSeqAtTimeout)
        }

        private fun onStartTimeout(
            source: String,
            waitMs: Long,
            requestGeneration: Long? = null,
            acceptSeqAtSubmit: Long = -1L,
            restore: Boolean = false,
        ) {
            val healthy = StartLockWaitPolicy.isHealthyStarted(
                status = status,
                hasEngine = currentEngine != null,
                serviceMode = com.yuybox.core.model.ServiceMode.VPN,
                tunEstablished = tunOpen,
                guardBlocking = guardBlocking,
            )
            if (!StartLockWaitPolicy.shouldWriteFailure(healthy)) {
                healthyStartTimeouts++
                logs += StartLockWaitPolicy.preservedMessage(source, waitMs)
                return
            }
            // 1.0.16 第九轮 + 第十轮：代次 + acceptSeq + 健康复检；restore START 在入口已写 STARTING，
            // 超时拒绝必须写明确终态 FAILED（不能永远停在 STARTING）。
            val action = QueueRejectionSideEffectPolicy.decideStartTerminal(
                isRestoreStart = restore,
                requestGeneration = requestGeneration,
                currentGeneration = generation.current(),
                acceptSeqAtSubmit = acceptSeqAtSubmit,
                currentAcceptSeq = acceptSeq,
                status = status,
            )
            if (action != QueueRejectionSideEffectPolicy.StartTerminalAction.WRITE_FAILED) {
                activeSessionTimeoutsPreserved++
                logs += QueueRejectionSideEffectPolicy.preservedMessage(
                    source,
                    status,
                    requestGeneration,
                    generation.current(),
                )
                return
            }
            status = QueueRejectionSideEffectPolicy.startTerminalStatus()
            error = StopLockWaitPolicy.startLockTimeoutMessage(source, waitMs)
            if (restore) restoreFailSignals++
        }

        private suspend fun handle(command: SessionControlCommand) {
            when (command) {
                is SessionControlCommand.Start -> handleStart(command)
                is SessionControlCommand.Reload -> handleReloadCommand(command)
                is SessionControlCommand.CycleMode -> cycleModeCommands++
                is SessionControlCommand.Stop -> handleStop(command)
            }
        }

        /**
         * 对应 YuyVpnService.executeStopCommand：StopRequested 必须同时验引擎身份 + 会话代次 + 引擎代次。
         * 1.0.16 第六轮：拿到 sessionMutex 后再复检一次；等锁有上限（超时写 FAILED，不假 STARTED）。
         * 通过后的 stopFlow 与 reload 共用 sessionMutex（对应 stopEverything 取 sessionMutex）。
         */
        private fun stopCommandStaleReason(command: SessionControlCommand.Stop): String? =
            StopRequestPolicy.staleEventReason(
                expectedEngine = command.expectedEngine,
                currentEngine = currentEngine,
                expectedGeneration = command.expectedGeneration,
                currentGeneration = generation.current(),
                expectedEngineGeneration = command.expectedEngineGeneration,
                currentEngineGeneration = currentEngine?.generation,
            )

        private fun recordStaleStop(command: SessionControlCommand.Stop, staleReason: String) {
            when {
                command.expectedEngine != null && command.expectedEngine !== currentEngine ->
                    staleStopEngineIgnored++
                command.expectedGeneration != null && command.expectedGeneration != generation.current() ->
                    staleStopGenerationIgnored++
                else -> staleStopEngineGenerationIgnored++
            }
            logs += "stale stop ignored: $staleReason"
        }

        private suspend fun handleStop(
            command: SessionControlCommand.Stop,
            advanceNullStopGeneration: Boolean = true,
        ): Boolean {
            val staleReason = stopCommandStaleReason(command)
            if (staleReason != null) {
                recordStaleStop(command, staleReason)
                return false
            }
            // 对应 YuyVpnService.stopEverything：等 sessionMutex 有上限。
            if (!StopLockWaitPolicy.acquireWithin(sessionMutex)) {
                stopLockTimeouts++
                // 1.0.16 第九轮：与生产 applyStopTimeout 一致——代次 + acceptSeq（含 stopGeneration==null
                // 的 StopRequested）+ 健康复检；STARTED/STARTING 不覆盖状态/error。
                val currentGeneration = generation.current()
                val acceptSeqAtTimeout = acceptSeq
                if (StopTimeoutPolicy.decideTimeout(
                        stopGeneration = command.stopGeneration,
                        expectedGeneration = command.expectedGeneration,
                        currentGeneration = currentGeneration,
                        acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                        currentAcceptSeq = acceptSeqAtTimeout,
                    ) != StopTimeoutPolicy.Decision.APPLY_TIMEOUT
                ) {
                    staleStopTimeouts++
                    logs += StopTimeoutPolicy.staleMessage(
                        command.source,
                        command.stopGeneration ?: (command.expectedGeneration ?: currentGeneration),
                        currentGeneration,
                    )
                    return false
                }
                val timeoutGeneration = command.stopGeneration ?: generation.next()
                // 1.0.16 第十二轮：decideTimeout 已在同一临界区复检 acceptSeq——新会话已接受直接 stale 丢弃；
                // 同会话（acceptSeq 相等）或无法判定（< 0）一律写 FAILED + error。
                if (StopLockWaitPolicy.CLEAR_BLOCKING_FLAGS_AFTER_TIMEOUT) {
                    stopInProgressFlag = false
                    stoppingFlag = false
                }
                status = StopLockWaitPolicy.timeoutStatus()
                error = StopLockWaitPolicy.timeoutMessage(command.source)
                // 1.0.16 第八轮 (b)：不能只恢复状态，安排延迟清理真正停引擎/TUN/守卫。
                scheduleDelayedStopCleanup(command, timeoutGeneration, acceptSeqAtTimeout)
                return false
            }
            try {
                // 1.0.16 第六轮：锁内复检代次/引擎身份——提交时通过到真正执行前仍可能被取代。
                val insideStale = stopCommandStaleReason(command)
                if (insideStale != null) {
                    staleStopIgnoredInsideLock++
                    logs += "inside-lock stale stop ignored: $insideStale"
                    return false
                }
                // 1.0.16 第九轮：StopRequested（stopGeneration==null）在锁内复检代次 + acceptSeq 后再推进。
                // 1.0.16 第十一轮：正常 Stop（stopGeneration!=null）同样在锁内复检 acceptSeq：
                // 代次相同但新会话已接受（acceptSeq 前进）时旧 Stop 不得停新会话。
                val resolvedStopGeneration = synchronized(controlStateLock) {
                    val acceptSeqStale = StopRequestPolicy.staleAcceptSeqReason(command.acceptSeqAtSubmit, acceptSeq)
                    if (acceptSeqStale != null) {
                        staleStopIgnoredInsideLock++
                        logs += "inside-lock stale stop ignored: $acceptSeqStale"
                        return false
                    }
                    if (command.stopGeneration == null) {
                        val currentGeneration = generation.current()
                        if (command.expectedGeneration != null && command.expectedGeneration != currentGeneration) {
                            staleStopIgnoredInsideLock++
                            logs += "inside-lock stale stop ignored: StopRequested generation changed"
                            return false
                        }
                        if (advanceNullStopGeneration) {
                            generation.next().also { persistedGeneration = it }
                        } else {
                            // 1.0.16 第十二轮：finalizer 排空 StopRequested 不推进代次（不自我判 stale）。
                            FinalizeDestroyPolicy.drainedStopGeneration(
                                expectedGeneration = command.expectedGeneration,
                                currentGeneration = currentGeneration,
                            ) ?: run {
                                staleStopIgnoredInsideLock++
                                logs += "inside-lock stale stop ignored: StopRequested generation changed"
                                return false
                            }
                        }
                    } else {
                        command.stopGeneration
                    }
                }
                stopFlowRuns++
                val handled = stopFlow.run(
                    stopGeneration = resolvedStopGeneration,
                    userStop = command.userStop,
                    stopSelf = true,
                    stopStartId = command.stopStartId,
                )
                val postError = command.postErrorMessage
                if (handled && postError != null) error = postError
                return handled
            } finally {
                sessionMutex.unlock()
            }
        }

        /**
         * 对应 YuyVpnService.scheduleStopTimeoutCleanup：停止超时后延迟真正停引擎/TUN/守卫；
         * 新会话已健康 STARTED 或代次已前进时跳过（绝不停掉新会话）。
         */
        private fun scheduleDelayedStopCleanup(
            command: SessionControlCommand.Stop,
            timeoutGeneration: Long,
            acceptSeqAtSchedule: Long,
        ) {
            val scope = cleanupScope ?: return
            // 与生产一致：同一代次已有清理任务在跑则复用；旧代次任务先取消再调度当前代次。
            if (delayedCleanupJob?.isActive == true) {
                if (delayedCleanupGeneration == timeoutGeneration) return
                delayedCleanupJob?.cancel()
                delayedCleanupJob = null
            }
            delayedCleanupGeneration = timeoutGeneration
            delayedCleanupScheduled++
            delayedCleanupJob = scope.launch {
                try {
                    delay(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS)
                    var completedRounds = 0
                    while (true) {
                        for (attempt in 0 until StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS) {
                            if (!StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                                    timeoutGeneration,
                                    generation.current(),
                                    acceptSeqAtSchedule,
                                    acceptSeq,
                                )
                            ) {
                                if (acceptSeq != acceptSeqAtSchedule) delayedCleanupAcceptSeqSkips++
                                delayedCleanupSkips++
                                return@launch
                            }
                            if (!StopTimeoutRecoveryPolicy.hasResidual(
                                    enginePresent = currentEngine != null || engineRunning,
                                    tunPresent = tunOpen,
                                    guardBlocking = guardBlocking,
                                    guardAlive = guardAlive,
                                )
                            ) {
                                return@launch
                            }
                            if (!StopLockWaitPolicy.acquireWithin(
                                    sessionMutex,
                                    StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS,
                                )
                            ) {
                                delayedCleanupLockFailures++
                                if (attempt < StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS - 1) {
                                    delay(StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS)
                                }
                                continue
                            }
                            try {
                                // 与生产一致：锁内复检代次、新会话接受序号、健康 STARTED 会话（任一命中都跳过）。
                                if (!StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                                        timeoutGeneration,
                                        generation.current(),
                                        acceptSeqAtSchedule,
                                        acceptSeq,
                                    ) ||
                                    StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                                        status,
                                        currentEngine != null,
                                        stopInProgressFlag,
                                        acceptSeqAtSchedule,
                                        acceptSeq,
                                    )
                                ) {
                                    if (acceptSeq != acceptSeqAtSchedule) delayedCleanupAcceptSeqSkips++
                                    delayedCleanupSkips++
                                    return@launch
                                }
                                delayedCleanupRuns++
                                stopFlow.run(
                                    stopGeneration = timeoutGeneration,
                                    userStop = StopIntentPolicy.effectiveUserStop(command.userStop, userStopMarker),
                                    stopSelf = true,
                                    stopStartId = command.stopStartId,
                                )
                                return@launch
                            } finally {
                                sessionMutex.unlock()
                            }
                        }
                        completedRounds++
                        // 1.0.16 第十二轮：一轮耗尽后仍有残留 → 再调度一轮有界清理。
                        val residual = synchronized(controlStateLock) {
                            StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                                timeoutGeneration,
                                generation.current(),
                                acceptSeqAtSchedule,
                                acceptSeq,
                            ) && StopTimeoutRecoveryPolicy.hasResidual(
                                enginePresent = currentEngine != null || engineRunning,
                                tunPresent = tunOpen,
                                guardBlocking = guardBlocking,
                                guardAlive = guardAlive,
                            )
                        }
                        if (StopTimeoutRecoveryPolicy.shouldStartAnotherCleanupRound(completedRounds, residual)) {
                            delayedCleanupRoundRetries++
                            delay(StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS)
                            continue
                        }
                        break
                    }
                    delayedCleanupExhaustedHook?.invoke()
                    // 1.0.16 第十二轮：耗尽写 FAILED 前在 controlStateLock 内复检 acceptSeq（与生产一致）。
                    val residualNow = synchronized(controlStateLock) {
                        if (!StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                                timeoutGeneration,
                                generation.current(),
                                acceptSeqAtSchedule,
                                acceptSeq,
                            )
                        ) {
                            null
                        } else {
                            StopTimeoutRecoveryPolicy.hasResidual(
                                enginePresent = currentEngine != null || engineRunning,
                                tunPresent = tunOpen,
                                guardBlocking = guardBlocking,
                                guardAlive = guardAlive,
                            )
                        }
                    }
                    if (residualNow == null) {
                        delayedCleanupExhausted++
                        logs += "stop timeout delayed cleanup exhausted but a new session owns state"
                        return@launch
                    }
                    // 1.0.16 第十二轮：耗尽后仍有残留必须尝试守卫接管（实测确认），不能直接放弃。
                    var guardTakeoverConfirmed = false
                    if (StopTimeoutRecoveryPolicy.shouldAttemptGuardTakeoverOnExhausted(residualNow)) {
                        guardTakeoverConfirmed = when {
                            guardBlocking -> true
                            guardTakeoverSucceeds -> {
                                guardBlocking = true
                                guardAlive = true
                                true
                            }
                            else -> false
                        }
                        delayedCleanupGuardTakeovers++
                        if (guardTakeoverConfirmed) delayedCleanupGuardTakeoverConfirmed++
                        logs += if (guardTakeoverConfirmed) {
                            "stop timeout delayed cleanup exhausted: guard VPN takeover confirmed"
                        } else {
                            "stop timeout delayed cleanup exhausted: guard VPN takeover not confirmed"
                        }
                    }
                    val message = StopTimeoutRecoveryPolicy.exhaustedMessage(
                        command.source,
                        StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS * StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS,
                        guardTakeoverConfirmed,
                    )
                    val applied = synchronized(controlStateLock) {
                        if (!StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                                timeoutGeneration,
                                generation.current(),
                                acceptSeqAtSchedule,
                                acceptSeq,
                            )
                        ) {
                            false
                        } else {
                            engineStopConfirmed = false
                            status = ConnectionStatus.FAILED
                            error = message
                            true
                        }
                    }
                    delayedCleanupExhausted++
                    if (!applied) {
                        logs += "stop timeout delayed cleanup exhausted but a new session was accepted before FAILED write"
                    }
                } finally {
                    if (delayedCleanupGeneration == timeoutGeneration) {
                        delayedCleanupJob = null
                        delayedCleanupGeneration = -1L
                    }
                }
            }
        }

        /** 对应 YuyVpnService.launchSessionLocked：新会话被接受即取消尚未执行的停止超时延迟清理。 */
        private fun cancelDelayedStopCleanup() {
            val job = delayedCleanupJob
            if (job != null && job.isActive) {
                job.cancel()
                delayedCleanupCancelled++
            }
            delayedCleanupJob = null
            delayedCleanupGeneration = -1L
        }

        /** onDestroy 排空时执行保留下来的 STOP（与队列消费者同一执行体）。 */
        suspend fun executeDrainedStop(command: SessionControlCommand.Stop): Boolean =
            handleStop(command, advanceNullStopGeneration = false)

        /**
         * 对应 YuyVpnService.onDestroy：执行排空的 STOP 后必须确认守卫 VPN 真消失；
         * 确认不了（或排空 STOP 未执行成功）写 FAILED + 错误，绝不报 STOPPED。
         */
        suspend fun destroyWithDrainedStops(stops: List<SessionControlCommand.Stop>) {
            var stopExecutedOk = true
            for (command in stops) {
                if (!executeDrainedStop(command)) stopExecutedOk = false
            }
            // 1.0.16 第九轮：守卫探测读不到（guardProbeKnown=false）按保守视为仍存在。
            var blocking = guardBlocking || !guardProbeKnown
            var alive = guardAlive || !guardProbeKnown
            if (blocking || alive) {
                guardStopCalls++
                if (guardStopSucceeds) {
                    blocking = false
                    alive = false
                    guardBlocking = false
                    guardAlive = false
                }
            }
            val confirmed = GuardStopConfirmPolicy.confirmed(blocking, alive)
            if (!SessionDestroyStopPolicy.canReportStopped(stopExecutedOk, confirmed)) {
                status = ConnectionStatus.FAILED
                error = SessionDestroyStopPolicy.unconfirmedMessage(stopExecutedOk, blocking, alive)
            } else if (status != ConnectionStatus.FAILED) {
                status = ConnectionStatus.STOPPED
            }
        }

        /**
         * 对应 YuyVpnService.onDestroy 的普通销毁（无 drained STOP）路径：
         * 1.0.16 第八轮：engine.stop 有界；失败/超时后不得关闭 TUN（无直连窗口）；
         * 只有「守卫实测消失 + 引擎确认停止」才允许 STOPPED，否则 FAILED + 保留收尾入口。
         */
        fun destroyPlain(
            engineStopThrows: Boolean = false,
            engineStopTimesOut: Boolean = false,
            guardTakeover: Boolean? = null,
        ) {
            // 1.0.16 第九轮：当前引擎 + 上次未确认停止的待停引擎一起有界重试。
            val engines = mutableListOf<FakeEngine>()
            currentEngine?.let { engines += it }
            pendingStopEngine?.takeIf { p -> engines.none { it === p } }?.let { engines += it }
            currentEngine = null
            pendingStopEngine = null
            var outcome = SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED
            var failed = false
            for (engine in engines) {
                engineStopCalls++
                when {
                    engineStopTimesOut -> {
                        outcome = SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT
                        failed = true
                        pendingStopEngine = engine
                    }
                    engineStopThrows -> {
                        outcome = SessionDestroyEngineStopPolicy.EngineStopOutcome.FAILED
                        failed = true
                        pendingStopEngine = engine
                    }
                    else -> Unit
                }
            }
            if (!failed) outcome = SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED
            engineRunning = failed
            val ok = SessionDestroyEngineStopPolicy.stopConfirmed(outcome)
            engineStopConfirmed = ok
            // 守卫探测读不到：保守视为仍存在；但「已确认阻断」才可据此关旧 TUN。
            val confirmedBlocking = guardBlocking && guardProbeKnown
            // 1.0.16 第八轮：engine.stop 未确认停止且守卫未阻断时绝不关闭 TUN（关 TUN = 直连窗口）。
            if (SessionDestroyEngineStopPolicy.shouldCloseTun(ok, confirmedBlocking)) {
                if (tunOpen) {
                    tunCloseCalls++
                    tunOpen = false
                }
            }
            // 1.0.16 第九轮：接管必须等待确认守卫 TUN 真建立；只发起启动不算接管。
            if (SessionDestroyEngineStopPolicy.shouldAttemptGuardTakeover(
                    engineStopOk = ok,
                    vpnMode = true,
                    tunStillOpen = tunOpen,
                    guardBlocking = confirmedBlocking,
                )
            ) {
                guardTakeoverAttempts++
                if (guardTakeover == true) guardBlocking = true
            }
            // 接管确认后重新评估守卫是否存在（确认接管 → 守卫仍在阻断）。
            val finalBlocking = guardBlocking || !guardProbeKnown
            val finalAlive = guardAlive || !guardProbeKnown
            val guardConfirmed = GuardStopConfirmPolicy.confirmed(finalBlocking, finalAlive)
            if (SessionDestroyEngineStopPolicy.keepsFinalizeEntry(ok, guardConfirmed)) {
                status = SessionDestroyEngineStopPolicy.terminalStatus(
                    status,
                    engineStopOk = ok,
                    guardConfirmed = guardConfirmed,
                )
                error = if (!ok) {
                    SessionDestroyEngineStopPolicy.engineStopFailedMessage(
                        if (outcome == SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT) {
                            SessionDestroyEngineStopPolicy.engineStopTimeoutReason()
                        } else {
                            "IllegalStateException: engine.stop failed"
                        },
                    )
                } else {
                    SessionDestroyEngineStopPolicy.guardStillPresentMessage(finalBlocking, finalAlive)
                }
            } else if (status != ConnectionStatus.FAILED) {
                status = SessionDestroyEngineStopPolicy.terminalStatus(status, engineStopOk = true, guardConfirmed = true)
            }
        }

        /** 对应 YuyVpnService.requestReload：队列只调度 debounce job，实际 reload 在 sessionMutex 内挂起执行。 */
        private fun handleReloadCommand(command: SessionControlCommand.Reload) {
            val scope = reloadScope ?: return
            reloadStarted = CompletableDeferred()
            reloadGate = CompletableDeferred()
            scope.launch { performReload(command) }
        }

        /** 模拟 reloadSessionLocked：挂起在 engine.reload；恢复后复验代次，被取代则真正停引擎/关 TUN，绝不写 STARTED。 */
        private suspend fun performReload(command: SessionControlCommand.Reload) {
            sessionMutex.withLock {
                if (stopInProgressFlag || stoppingFlag || command.requestGeneration != generation.current()) {
                    reloadDiscarded++
                    return@withLock
                }
                val token = generation.current()
                // 1.0.16 第十轮：对应 YuyVpnService.reloadSessionLocked 的待停引擎门禁。
                if (!retryPendingEngineStopsForStart()) {
                    reloadRejectedPendingEngine++
                    rejectForPendingEngine(command.source, "reload")
                    return@withLock
                }
                status = ConnectionStatus.STARTING
                reloadStarted.complete(Unit)
                reloadGate.await()
                if (stopInProgressFlag || stoppingFlag || generation.current() != token) {
                    // settleSupersededSession：引擎/TUN 真实收尾，状态按 SessionSupersededPolicy 写终态。
                    val stopOk = cleanupEngineAndSession(Long.MAX_VALUE)
                    supersededCleanups++
                    status = SessionSupersededPolicy.terminalStatus(status, engineStillRunning = !stopOk)
                    return@withLock
                }
                currentEngine?.let { it.generation += 1 }
                engineReloadCalls++
                reloadCommitted++
                status = ConnectionStatus.STARTED
            }
        }

        /**
         * 1.0.16 第十轮：对应 YuyVpnService.ensureNoPendingEngineStops / retryPendingEngineStops。
         * 有待停引擎时先做一次有界停止重试；仍停不掉返回 false（调用方必须拒绝启动/重载新内核）。
         */
        private fun retryPendingEngineStopsForStart(): Boolean {
            val pending = pendingStopEngine ?: return true
            engineStopCalls++
            pendingEngineRetried++
            if (engineStopHangs || engineStopFails) {
                pendingStopEngine = pending
                return false
            }
            pendingStopEngine = null
            if (currentEngine === pending) {
                currentEngine = null
                engineRunning = false
            } else if (currentEngine == null) {
                // 当前没有运行引擎：待停引擎是唯一残留，确认停止后引擎不再运行。
                engineRunning = false
            }
            return true
        }

        private fun pendingStopEngineCountForTest(): Int = if (pendingStopEngine != null) 1 else 0

        /** 对应 YuyVpnService.rejectSessionRequestForPendingEngineStop：健康 STARTED 会话不被覆盖成 FAILED。 */
        private fun rejectForPendingEngine(source: String, phase: String) {
            val message = PendingEngineStartPolicy.rejectedMessage(
                source,
                phase,
                pendingStopEngineCountForTest().coerceAtLeast(1),
            )
            if (status == ConnectionStatus.STARTED && currentEngine != null) {
                logs += "$message（已有健康 STARTED 会话，保留连接状态）"
                return
            }
            status = ConnectionStatus.FAILED
            error = message
        }

        private suspend fun handleStart(command: SessionControlCommand.Start) {
            sessionStartCommandId = command.startId
            // 对应 YuyVpnService.launchSession（1.0.16 第七轮）：START 等 sessionMutex 有上限。
            if (!StopLockWaitPolicy.acquireWithin(sessionMutex, StopLockWaitPolicy.START_LOCK_WAIT_MS)) {
                startLockTimeouts++
                // 1.0.16 第八轮 (c)：健康 STARTED 会话不得被 START 等锁超时误写 FAILED。
                val healthy = StartLockWaitPolicy.isHealthyStarted(
                    status = status,
                    hasEngine = currentEngine != null,
                    serviceMode = com.yuybox.core.model.ServiceMode.VPN,
                    tunEstablished = tunOpen,
                    guardBlocking = guardBlocking,
                )
                if (!StartLockWaitPolicy.shouldWriteFailure(healthy)) {
                    healthyStartTimeouts++
                    logs += StartLockWaitPolicy.preservedMessage(
                        command.source,
                        StopLockWaitPolicy.START_LOCK_WAIT_MS,
                    )
                    return
                }
                // 1.0.16 第九轮 + 第十轮：STARTED/STARTING 在途会话不得被 START 等锁超时覆盖成
                // FAILED/error；但 restore/trampoline START（入口已写 STARTING）被超时拒绝必须写终态。
                val action = QueueRejectionSideEffectPolicy.decideStartTerminal(
                    isRestoreStart = command.restore,
                    requestGeneration = command.requestGeneration,
                    currentGeneration = generation.current(),
                    acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                    currentAcceptSeq = acceptSeq,
                    status = status,
                )
                if (action != QueueRejectionSideEffectPolicy.StartTerminalAction.WRITE_FAILED) {
                    activeSessionTimeoutsPreserved++
                    logs += QueueRejectionSideEffectPolicy.preservedMessage(
                        command.source,
                        status,
                        command.requestGeneration,
                        generation.current(),
                    )
                    return
                }
                status = QueueRejectionSideEffectPolicy.startTerminalStatus()
                error = StopLockWaitPolicy.startLockTimeoutMessage(command.source)
                if (command.restore) restoreFailSignals++
                return
            }
            try {
                when (SessionGatePolicy.decideStart(stopInProgressFlag, command.requestGeneration, generation.current())) {
                    is SessionRequestResult.RejectedStopping -> {
                        startRejectedWhileStopping++
                        status = ConnectionStatus.STOPPED
                        error = null
                    }
                    is SessionRequestResult.DiscardedOldGeneration -> startDiscardedStale++
                    is SessionRequestResult.Accepted -> {
                        if (userStopMarker) {
                            // launchSession 锁内复查 user-stop：非用户 START 被明确拒绝并写终态
                            startRejectedUserStop++
                            status = ConnectionStatus.STOPPED
                            return
                        }
                        // 1.0.16 第十轮：对应 launchSessionLocked/startSessionLocked/startEngine 的待停引擎门禁。
                        // 旧引擎未确认停止时先有界重试；仍失败则明确拒绝，绝不并行启动新内核（端口/TUN 冲突）。
                        if (!retryPendingEngineStopsForStart()) {
                            startRejectedPendingEngine++
                            rejectForPendingEngine(command.source, "start")
                            return
                        }
                        // 与生产一致：新会话真正被接受 → 取消失效的停止超时延迟清理，避免停掉新会话。
                        cancelDelayedStopCleanup()
                        stopInProgressFlag = false
                        stoppingFlag = false
                        synchronized(controlStateLock) { acceptSeq++ }
                        engineStartCalls++
                        currentEngine = FakeEngine()
                        engineRunning = true
                        engineStopConfirmed = false
                        tunOpen = true
                        tunOpenCalls++
                        status = ConnectionStatus.STARTED
                        error = null
                    }
                }
            } finally {
                sessionMutex.unlock()
            }
        }

        // ===== SessionStopFlow.Effects =====

        override fun isStopInProgress(): Boolean = stopInProgressFlag
        override fun setStopInProgress(value: Boolean) { stopInProgressFlag = value }
        override fun isStopping(): Boolean = stoppingFlag
        override fun setStopping(value: Boolean) { stoppingFlag = value }
        override fun hasUserStopMarker(): Boolean = userStopMarker
        override fun persistGeneration(token: Long) { persistedGeneration = token }

        override fun beginStop() {
            status = ConnectionStatus.STOPPING
        }

        override suspend fun cleanupEngineAndSession(budgetMs: Long): Boolean {
            val primary = currentEngine
            val pending = pendingStopEngine
            currentEngine = null
            pendingStopEngine = null
            val engines = mutableListOf<FakeEngine>()
            if (primary != null) engines += primary
            if (pending != null && engines.none { it === pending }) engines += pending
            var ok = true
            for (engine in engines) {
                engineStopCalls++
                if (engine === pending) pendingEngineRetried++
                if (engineStopHangs) {
                    // 非协作 native stop：挂起超过有界等待；保留待停引用，stopFlow 超时后下次重试。
                    ok = false
                    pendingStopEngine = engine
                    engineRunning = true
                    engineStopConfirmed = false
                    delay(60_000L)
                }
                if (engineStopFails) {
                    ok = false
                    pendingStopEngine = engine
                }
            }
            // 兼容旧用例「状态 STOPPED 但引擎仍在跑（engineStopConfirmed=false）」：生产里这对应
            // PendingEngineStopRegistry 中登记的待停引擎；这里没有引用时按 engineRunning 模拟一次重试。
            if (engines.isEmpty() && engineRunning) {
                engineStopCalls++
                if (engineStopFails) {
                    ok = false
                    engineRunning = true
                } else {
                    engineRunning = false
                }
            }
            engineRunning = !ok
            // 1.0.16 第八轮：engine.stop 未确认停止且守卫未阻断时保留 TUN（关 TUN = 直连窗口）。
            if (tunOpen && SessionDestroyEngineStopPolicy.shouldCloseTun(ok, guardBlocking)) {
                tunCloseCalls++
                tunOpen = false
            }
            engineStopConfirmed = ok
            return ok
        }

        override fun commitStopped() {
            status = ConnectionStatus.STOPPED
            error = null
        }

        override fun commitEngineStopFailed() {
            status = ConnectionStatus.FAILED
            // 与生产 ServiceStopEffects.commitEngineStopFailed 文案一致：明确超时/重试入口。
            error = "engine stop not confirmed（异常或超时）；已保留收尾入口，请重试断开"
        }

        override fun stopForeground() { foregroundStops++ }

        override suspend fun stopGuard(timeoutMs: Long): GuardStopEvidence {
            guardStopCalls++
            if (guardStopDelayMs > 0L) delay(guardStopDelayMs)
            if (guardStopSucceeds) {
                guardBlocking = false
                guardAlive = false
            }
            return GuardStopEvidence(
                stopConfirmed = guardStopSucceeds && !guardBlocking && !guardAlive,
                blocking = guardBlocking,
                alive = guardAlive,
            )
        }

        override fun commitGuardStillBlocking(evidence: GuardStopEvidence) {
            status = ConnectionStatus.FAILED
            error = "guard still present blocking=${evidence.blocking} alive=${evidence.alive}"
        }

        override fun stopSelf(stopStartId: Int?) {
            val id = stopStartId ?: latestStartCommandId
            if (id > 0 && !StopSelfPolicy.shouldHonorStopSelf(id, latestStartCommandId)) {
                stopSelfSkipped++
                return
            }
            stopSelfCalls += id
        }

        override suspend fun cleanupStale(stopGeneration: Long, effectiveUserStop: Boolean) {
            staleCleanupCalls++
            // 对应 YuyVpnService.cleanupStaleStopArtifacts 的用户停止守卫复核分支
            if (effectiveUserStop && !engineRunning &&
                status != ConnectionStatus.STARTED && status != ConnectionStatus.STARTING
            ) {
                guardStopCalls++
                if (guardStopSucceeds) {
                    guardBlocking = false
                    guardAlive = false
                }
                if (guardBlocking || guardAlive) {
                    status = ConnectionStatus.FAILED
                    error = "stale user stop: guard still present"
                }
            }
        }

        /**
         * 1.0.16 第十轮：对应 YuyVpnService.scheduleStopRetry（有界次数/递增退避/同代次 in-flight 去重）。
         * 与生产一致：新代次替换并取消旧重试；每次重试前复核代次/acceptSeq/残留；成功即停止。
         */
        override fun scheduleStopRetry(
            stopGeneration: Long,
            userStop: Boolean,
            stopStartId: Int?,
            nextAttempt: Int,
        ): Boolean {
            val scope = cleanupScope ?: return false
            if (nextAttempt !in 1..StopFlowRetryPolicy.MAX_AUTO_RETRIES) return false
            if (stopRetryInFlight) {
                if (stopRetryGeneration == stopGeneration) {
                    stopRetryDeduped++
                    return false
                }
                stopRetryJob?.cancel()
                stopRetryJob = null
            }
            stopRetryInFlight = true
            stopRetryGeneration = stopGeneration
            stopRetryAcceptSeq = acceptSeq
            stopRetryScheduled++
            stopRetryJob = scope.launch {
                try {
                    var attempt = nextAttempt
                    while (attempt <= StopFlowRetryPolicy.MAX_AUTO_RETRIES) {
                        delay(StopFlowRetryPolicy.delayMsForAttempt(attempt))
                        if (!StopFlowRetryPolicy.shouldAttemptRetry(
                                stopGeneration = stopGeneration,
                                currentGeneration = generation.current(),
                                acceptSeqAtSchedule = stopRetryAcceptSeq,
                                currentAcceptSeq = acceptSeq,
                                engineStopConfirmed = engineStopConfirmed,
                                guardResidualMaybe = guardBlocking || guardAlive,
                            )
                        ) {
                            stopRetrySkipped++
                            return@launch
                        }
                        if (!StopLockWaitPolicy.acquireWithin(
                                sessionMutex,
                                StopFlowRetryPolicy.RETRY_LOCK_WAIT_MS,
                            )
                        ) {
                            attempt++
                            continue
                        }
                        try {
                            if (!StopFlowRetryPolicy.shouldAttemptRetry(
                                    stopGeneration = stopGeneration,
                                    currentGeneration = generation.current(),
                                    acceptSeqAtSchedule = stopRetryAcceptSeq,
                                    currentAcceptSeq = acceptSeq,
                                    engineStopConfirmed = engineStopConfirmed,
                                    guardResidualMaybe = guardBlocking || guardAlive,
                                )
                            ) {
                                stopRetrySkipped++
                                return@launch
                            }
                            stopRetryRuns++
                            val outcome = stopFlow.runDetailed(
                                stopGeneration = stopGeneration,
                                userStop = StopIntentPolicy.effectiveUserStop(userStop, userStopMarker),
                                stopSelf = true,
                                stopStartId = stopStartId,
                                retryAttempt = attempt,
                                autoScheduleRetry = false,
                            )
                            if (!outcome.retryRequired) return@launch
                            attempt++
                        } finally {
                            sessionMutex.unlock()
                        }
                    }
                    stopRetryExhausted++
                    val message = StopFlowRetryPolicy.retryExhaustedMessage(
                        "stopFlow",
                        StopFlowRetryPolicy.MAX_AUTO_RETRIES,
                    )
                    stopRetryExhaustedHook?.invoke()
                    stopRetryExhaustedHook = null
                    // 1.0.16 第十一轮：重试耗尽写状态前除代次外还必须验 acceptSeq：
                    // 同代次下新会话被接受（acceptSeq 前进）时不得覆盖其状态/错误。
                    if (generation.current() == stopGeneration &&
                        (stopRetryAcceptSeq < 0L || acceptSeq == stopRetryAcceptSeq) &&
                        status != ConnectionStatus.STARTED && status != ConnectionStatus.STARTING
                    ) {
                        engineStopConfirmed = false
                        if (status == ConnectionStatus.STOPPED) status = ConnectionStatus.FAILED
                        error = message
                    }
                } finally {
                    if (stopRetryGeneration == stopGeneration) {
                        stopRetryInFlight = false
                        stopRetryGeneration = -1L
                        stopRetryJob = null
                    }
                }
            }
            return true
        }

        fun scheduleStopRetryForTest(
            stopGeneration: Long,
            userStop: Boolean,
            stopStartId: Int?,
            nextAttempt: Int,
        ): Boolean = scheduleStopRetry(stopGeneration, userStop, stopStartId, nextAttempt)

        // ===== 1.0.16 第十一轮：onDestroy 后台 finalizer fake（与 YuyVpnService.finalizeDestroy 同一守卫策略）=====

        data class FinalizerResult(
            var stateWrites: Int = 0,
            var stopExecuted: Int = 0,
            var startsRedispatched: Int = 0,
            var markerCleared: Boolean = false,
            var guardConfirmCalls: Int = 0,
            var tunClosed: Int = 0,
        )

        /**
         * 模拟 YuyVpnService.finalizeDestroy：每个副作用步骤（排空 STOP / 写状态 / 守卫确认 /
         * 重派 START / 清 user-stop marker）前用 FinalizeDestroyGuard 校验所属会话
         * (generation, acceptSeq) 与剩余总预算；过期或预算耗尽则跳过并记日志。
         */
        suspend fun runFinalizerForTest(
            finalizeGeneration: Long,
            finalizeAcceptSeq: Long,
            pendingStops: List<SessionControlCommand.Stop> = emptyList(),
            pendingStarts: List<SessionControlCommand.Start> = emptyList(),
            budgetMs: Long = ServiceDestroyPolicy.FINALIZE_BUDGET_MS,
            nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
            onBeforeStep: (String) -> Unit = {},
        ): FinalizerResult {
            val result = FinalizerResult()
            val guard = FinalizeDestroyGuard(
                finalizeGeneration = finalizeGeneration,
                finalizeAcceptSeq = finalizeAcceptSeq,
                currentGeneration = { generation.current() },
                currentAcceptSeq = { acceptSeq },
                nowMs = nowMs,
                budgetMs = budgetMs,
            )
            fun skipStep(stage: String) {
                when (guard.decideStep()) {
                    FinalizeDestroyPolicy.Decision.PROCEED -> Unit
                    FinalizeDestroyPolicy.Decision.STALE_IGNORE ->
                        logs += guard.staleSkipMessage(stage)
                    FinalizeDestroyPolicy.Decision.BUDGET_EXHAUSTED ->
                        logs += guard.budgetExhaustedMessage(stage)
                }
            }
            for (command in pendingStops) {
                onBeforeStep("pendingStop")
                if (!guard.allowsStep()) {
                    skipStep("pendingStop")
                    continue
                }
                result.stopExecuted++
                executeDrainedStop(command)
            }
            onBeforeStep("closeTun")
            // 1.0.16 第十二轮：预算耗尽/过期后不得 closeTun（检查与动作同一步完成）。
            if (guard.allowsStep()) {
                if (tunOpen) {
                    tunOpen = false
                    result.tunClosed++
                }
            } else {
                skipStep("closeTun")
            }
            onBeforeStep("writeState")
            // 1.0.16 第十二轮：状态写入同样受总预算硬上限约束（预算耗尽不得写状态）。
            if (guard.allowsStep()) {
                result.stateWrites++
                status = ConnectionStatus.STOPPED
                error = null
            } else {
                skipStep("writeState")
            }
            onBeforeStep("guardConfirm")
            if (guard.allowsStep()) {
                result.guardConfirmCalls++
            } else {
                skipStep("guardConfirm")
            }
            for (start in pendingStarts) {
                onBeforeStep("redispatchStart")
                // 1.0.16 修正轮：预算耗尽不得吞掉排队 START——重派只按会话归属判定，不按预算门禁丢弃。
                if (!FinalizeDestroyPolicy.shouldRedispatchStart(
                        finalizeGeneration = finalizeGeneration,
                        currentGeneration = generation.current(),
                        finalizeAcceptSeq = finalizeAcceptSeq,
                        currentAcceptSeq = acceptSeq,
                    )
                ) {
                    skipStep("redispatchStart")
                    continue
                }
                result.startsRedispatched++
            }
            onBeforeStep("clearUserStopMarker")
            if (guard.allowsStep()) {
                result.markerCleared = true
                userStopMarker = false
            } else {
                skipStep("clearUserStopMarker")
            }
            return result
        }

        override fun log(level: Int, message: String) { logs += message }
    }

    // ======================= 测试 =======================

    @Test
    fun fastStopThenStartCrossingRunsStartAfterStopAndStopSelfDoesNotKillIt() = runTest {
        val s = FakeSession()
        s.seedRunning()
        backgroundScope.launch { s.consumeLoop() }

        // 同一主线程连续处理 ACTION_STOP(startId=1) 与 ACTION_START(startId=2)
        s.onActionStop(startId = 1)
        s.onActionStart(startId = 2, userInitiated = true)
        settleScheduler()

        // START 没有被吞：STOP 完成后 START 正常执行并提交 STARTED
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertEquals(1, s.engineStopCalls)
        assertEquals(1, s.tunCloseCalls)
        assertEquals(1, s.engineStartCalls) // 停止后重新启动一次（引擎也真的起了）
        assertEquals(1, s.tunOpenCalls)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertEquals(0, s.startRejectedWhileStopping)
        assertEquals(0, s.startDiscardedStale)
        assertEquals(0, s.startRejectedUserStop)
        // 停止完成时 latestStartId 已是 2：stopSelf(1) 不生效 → 服务不被销毁 → 排队 START 得以执行
        assertEquals(1, s.stopSelfSkipped)
        assertEquals(emptyList<Int?>(), s.stopSelfCalls)
        assertFalse(s.stopInProgressFlag)
        // 与生产一致：stopFlow 执行时置 stopping=true，新 START（launchSessionLocked）提交时清回 false。
        assertFalse(s.stoppingFlag)
        assertFalse(s.userStopMarker) // 用户 START 清的 marker 没被停止体重写回去
    }

    @Test
    fun doubleUserStopStopsEngineOnceAndConfirmsGuardOnce() = runTest {
        val s = FakeSession()
        s.seedRunning(guardBlocking = true, guardAlive = true)
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        s.onActionStop(startId = 2) // 重复停止：generation 再次前进
        settleScheduler()

        assertEquals(1, s.engineStopCalls)
        assertEquals(1, s.tunCloseCalls)
        assertEquals(1, s.guardStopCalls)
        assertEquals(1, s.staleCleanupCalls) // 第一次 stop 代次已 stale，只做有限清理
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertEquals(listOf<Int?>(2), s.stopSelfCalls)
        assertFalse(s.stopInProgressFlag)
    }

    @Test
    fun concurrentUserStopAndRevokeStillConfirmsGuardAndSurfacesBlocking() = runTest {
        val s = FakeSession()
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.guardStopSucceeds = false // 守卫顽固：停不掉
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1) // userStop=true，写 marker
        s.onRevoke() // 系统撤销并发到达：gen 再前进，这次 stop 自身 userStop=false
        settleScheduler()

        // onRevoke 的 stop 抢到当前代次，但 marker 让 effectiveUserStop=true → 守卫确认不能被吞
        assertEquals(1, s.engineStopCalls)
        assertEquals(1, s.guardStopCalls)
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertEquals("VPN 权限已被系统或其他应用撤销", s.error)
        assertFalse(s.stopInProgressFlag)
    }

    @Test
    fun engineStopRequestedBeforeUserStopDoesNotSwallowGuardConfirmation() = runTest {
        val s = FakeSession()
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.guardStopSucceeds = false
        backgroundScope.launch { s.consumeLoop() }

        // 引擎在途 StopRequested 先入队（userStop=false）；用户几乎同时点停止（同步写 marker + 入队）
        s.submitStopRequested(startId = 1)
        s.onActionStop(startId = 2)
        settleScheduler()

        assertEquals(1, s.engineStopCalls)
        assertTrue("stop 自身 userStop=false 也必须按 marker 做守卫确认", s.guardStopCalls >= 1)
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse(s.stopInProgressFlag)
    }

    @Test
    fun nonUserStartAfterUserStopIsExplicitlyRejectedAndNeverStartsEngine() = runTest {
        val s = FakeSession()
        s.seedRunning()
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleScheduler()
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertTrue(s.userStopMarker)

        // 跳板/看门狗/系统重建（非用户发起）迟到 START：明确拒绝写终态，不复活连接
        s.queue.submit(
            SessionControlCommand.Start(
                source = "SYSTEM_RESTART",
                requestGeneration = s.generation.current(),
                startId = 2,
                userInitiated = false,
            ),
        )
        settleScheduler()

        assertEquals(1, s.startRejectedUserStop)
        assertEquals(0, s.engineStartCalls)
        assertEquals(ConnectionStatus.STOPPED, s.status)
    }

    @Test
    fun stopSelfHonoredWhenNoNewerStartArrived() = runTest {
        val s = FakeSession()
        s.seedRunning()
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 7)
        settleScheduler()

        assertEquals(listOf<Int?>(7), s.stopSelfCalls)
        assertEquals(0, s.stopSelfSkipped)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        // 停止本身不重写 marker（入口已写），避免覆盖下一次用户 START 的清除
        assertTrue(s.userStopMarker)
    }

    @Test
    fun startQueuedWhenServiceDestroyedIsDrainedAndRedispatched() = runTest {
        val s = FakeSession()
        s.seedRunning()
        val consumer = backgroundScope.launch { s.consumeLoop() }
        s.onActionStop(startId = 3)
        settleScheduler()
        assertEquals(listOf<Int?>(3), s.stopSelfCalls)
        assertEquals(ConnectionStatus.STOPPED, s.status)

        // stopSelf 后服务销毁（onDestroy 取消消费循环）：停止后立刻点连接，START 入队但尚未执行
        consumer.cancel()
        s.onActionStart(startId = 4, userInitiated = true)
        val drainPlan = SessionDestroyDrainPolicy.plan(s.queue.drainPending())
        val drained = drainPlan.filterIsInstance<SessionDestroyDrainAction.RedispatchStart>().map { it.command }
        assertEquals(1, drained.size)
        assertEquals(4, drained.first().startId)
        assertFalse(s.queue.hasPending())

        // onDestroy 兜底重新派发 → 新实例处理该 START
        s.queue.submit(drained.first())
        backgroundScope.launch { s.consumeLoop() }
        settleScheduler()

        assertEquals(ConnectionStatus.STARTED, s.status)
        assertEquals(1, s.engineStartCalls)
        assertEquals(0, s.startRejectedWhileStopping)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
    }

    @Test
    fun stoppedStateWithUnconfirmedEngineStillDispatchesActionStopAndFinishesCleanup() = runTest {
        val s = FakeSession()
        // 状态已 STOPPED，但引擎其实仍在跑（engineStopConfirmed=false）
        s.status = ConnectionStatus.STOPPED
        s.engineRunning = true
        s.engineStopConfirmed = false
        val mustDispatch = StopFinalizePolicy.mustDispatchActionStop(
            statusStopped = true,
            engineStopConfirmed = false,
            guardStillPresent = false,
            guardStopConfirmed = true,
        )
        assertTrue(mustDispatch)
        // 引擎/守卫全部确认后才不再派发
        assertFalse(
            StopFinalizePolicy.mustDispatchActionStop(
                statusStopped = true,
                engineStopConfirmed = true,
                guardStillPresent = false,
                guardStopConfirmed = true,
            ),
        )
        backgroundScope.launch { s.consumeLoop() }
        if (mustDispatch) s.onActionStop(startId = 11)
        settleScheduler()

        assertEquals(1, s.engineStopCalls)
        assertFalse(s.engineRunning)
        assertTrue(s.engineStopConfirmed)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse(s.stopInProgressFlag)
    }

    @Test
    fun engineStopFailureDuringStopWritesFailedInsteadOfStopped() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.engineStopFails = true
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleScheduler()

        // 不能写成 STOPPED（引擎在跑而 UI 显示已停止 = 假状态）
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse(s.stopInProgressFlag)
        assertEquals(1, s.engineStopCalls)
        // 1.0.16 第八轮：停止流程里 engine.stop 失败同样不得关闭 TUN（无直连窗口）
        assertTrue("engine.stop 失败后 TUN 必须保留", s.tunOpen)
        assertEquals(0, s.tunCloseCalls)
    }

    // ======================= 1.0.16 第五轮追加测试 =======================

    /**
     * 「reload 中途停止」窗口：真实 SessionControlQueue + SessionStopFlow + sessionMutex，
     * fake 引擎 reload 挂在 CompletableDeferred 上；停止在挂起期间插入。
     * - STOP 必须等 sessionMutex（reload 未释放前绝不并发停引擎/TUN/守卫）；
     * - reload 恢复后发现代次已被停止取代：真正停引擎/关 TUN，绝不写 STARTED；
     * - 最终状态/引擎/TUN/守卫调用一致。
     */
    @Test
    fun reloadSuspendedMidwayThenStopSerializesThroughSessionMutexAndNeverReportsStarted() = runTest {
        val s = FakeSession(reloadScope = backgroundScope)
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertTrue("reload 应已进入挂起点", s.reloadStarted.isCompleted)
        assertEquals(ConnectionStatus.STARTING, s.status)
        assertEquals(0, s.engineReloadCalls)

        // reload 挂在 engine.reload 时用户点停止：入口同步推进代次 + 入队 STOP
        s.onActionStop(startId = 2)
        // 不能推进虚拟时间：STOP 正等 sessionMutex，推进时间会触发等锁超时（那是另一个测试）。
        settleWithoutAdvancingTime()

        // STOP 被 sessionMutex 挡住：不得绕过锁并发停引擎/关 TUN/停守卫
        assertEquals(0, s.engineStopCalls)
        assertEquals(0, s.tunCloseCalls)
        assertEquals(0, s.guardStopCalls)
        assertEquals(0, s.supersededCleanups)
        assertEquals(ConnectionStatus.STARTING, s.status)

        // reload 恢复：发现停止代次已推进 → 走被取代收尾，真正停引擎并关闭 TUN
        s.reloadGate.complete(Unit)
        settleScheduler()

        assertEquals(1, s.supersededCleanups)
        assertEquals(0, s.reloadCommitted)
        assertEquals(1, s.engineStopCalls)
        assertEquals(1, s.tunCloseCalls)
        assertEquals(1, s.guardStopCalls) // 用户停止必须确认守卫消失
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse("reload 中途被停止绝不能报 STARTED", s.statusHistory.contains(ConnectionStatus.STARTED))
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertFalse(s.stopInProgressFlag)
        assertEquals(listOf<Int?>(2), s.stopSelfCalls)
    }

    /**
     * StopRequested 必须验代次（会话代次 + 引擎代次），不只验引擎身份：
     * - 提交时捕获代次，执行前会话已换代 → 丢弃（不得停新会话）；
     * - 旧引擎实例事件（即使会话代次是当前值）→ 丢弃（不得停新引擎）。
     */
    @Test
    fun stopRequestedMustVerifyGenerationAndEngineIdentity() = runTest {
        val s = FakeSession()
        s.seedRunning()
        backgroundScope.launch { s.consumeLoop() }
        val engineA = s.currentEngine

        // 1) 旧代次：事件提交时 generation=1/engine A；执行前用户 ACTION_STOP 已同步推进到 generation=2
        s.submitStopRequested(
            startId = 1,
            expectedGeneration = s.generation.current(),
            expectedEngine = engineA,
            expectedEngineGeneration = engineA?.generation,
        )
        s.onActionStop(startId = 1)
        s.onActionStart(startId = 2, userInitiated = true)
        settleScheduler()

        // 旧代次 StopRequested 被丢弃；真正停止由随后的 ACTION_STOP 执行，随后 START 建立新会话
        assertEquals(1, s.staleStopGenerationIgnored)
        assertEquals(1, s.engineStopCalls)
        assertEquals(1, s.engineStartCalls)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertTrue(s.engineRunning)
        assertTrue("新会话必须是新引擎实例", s.currentEngine !== engineA)
        assertEquals(0, s.staleCleanupCalls)

        // 2) 旧引擎事件：会话代次是当前值，但事件来自已不在任的旧引擎实例 → 不得停新会话
        val engineB = s.currentEngine
        s.onActionStop(startId = 3)
        s.onActionStart(startId = 4, userInitiated = true)
        settleScheduler()
        assertEquals(ConnectionStatus.STARTED, s.status)
        val engineC = s.currentEngine
        assertTrue(engineC !== engineB)
        val stopsBefore = s.engineStopCalls

        s.submitStopRequested(
            startId = 4,
            expectedGeneration = s.generation.current(),
            expectedEngine = engineB,
            expectedEngineGeneration = engineB?.generation,
        )
        settleScheduler()

        assertEquals(1, s.staleStopEngineIgnored)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertEquals(stopsBefore, s.engineStopCalls)
        assertTrue(s.engineRunning)
        assertTrue(s.currentEngine === engineC)
        assertFalse(s.stopInProgressFlag)
    }

    /**
     * onDestroy 排队 [START, STOP]：STOP 不能随服务销毁丢失。
     * 旧 drainPendingStarts 只取 START 并清空队列，STOP 被静默丢弃；现在必须保留/先执行 STOP，
     * 且 STOP 之前的 START 不得被重派（否则服务销毁后复活连接）。
     */
    @Test
    fun destroyDrainPreservesQueuedStopAndNeverRedispatchesStartBeforeIt() = runTest {
        val s = FakeSession()
        s.seedRunning()
        val consumer = backgroundScope.launch { s.consumeLoop() }
        s.onActionStop(startId = 1)
        settleScheduler()
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertEquals(listOf<Int?>(1), s.stopSelfCalls)

        // 服务销毁前：用户先点连接（START 入队）又立刻点断开（STOP 入队）→ 队列 [START(2), STOP(3)]
        consumer.cancel()
        s.onActionStart(startId = 2, userInitiated = true)
        s.onActionStop(startId = 3)
        val pending = s.queue.drainPending()
        assertEquals(2, pending.size)
        assertFalse(s.queue.hasPending())

        val plan = SessionDestroyDrainPolicy.plan(pending)
        val stops = plan.filterIsInstance<SessionDestroyDrainAction.ExecuteStop>().map { it.command }
        val starts = plan.filterIsInstance<SessionDestroyDrainAction.RedispatchStart>().map { it.command }
        assertEquals(1, stops.size)
        assertEquals(3, stops.single().stopStartId)
        assertTrue("STOP 之前的 START 不得被重派（否则销毁后复活连接）", starts.isEmpty())

        // 保留下来的 STOP 必须真实执行（SessionStopFlow）：状态/引擎/TUN/守卫/stopSelf 收尾齐全
        val guardStopBefore = s.guardStopCalls
        s.executeDrainedStop(stops.single())
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertEquals(guardStopBefore + 1, s.guardStopCalls)
        assertEquals(0, s.engineStartCalls) // 被 STOP 取代的 START 从未执行
        assertEquals(listOf<Int?>(1, 3), s.stopSelfCalls)
        assertFalse(s.stopInProgressFlag)

        // 顺序策略：[STOP, START] 先执行 STOP 再重派 STOP 之后的 START
        val stopCommand = stops.single()
        val trailingStart = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = s.generation.current(),
            startId = 9,
            userInitiated = true,
        )
        val ordered = SessionDestroyDrainPolicy.plan(listOf(stopCommand, trailingStart))
        assertEquals(2, ordered.size)
        assertTrue(ordered[0] is SessionDestroyDrainAction.ExecuteStop)
        assertTrue(ordered[1] is SessionDestroyDrainAction.RedispatchStart)
        assertEquals(9, (ordered[1] as SessionDestroyDrainAction.RedispatchStart).command.startId)
    }

    // ======================= 1.0.16 第六轮追加测试 =======================

    /**
     * StopRequested 的代次/身份校验必须进 sessionMutex 内复检（不只提交/出队时校验）：
     * reload 占据 sessionMutex 挂起期间，引擎 StopRequested 出队并通过预检后等锁；
     * 等锁期间用户 ACTION_STOP 同步推进 generation（并清理引擎），
     * 拿到锁时必须发现已 stale 并丢弃，绝不能再执行一次 stopFlow 去停新会话。
     */
    @Test
    fun stopRequestedRechecksGenerationInsideSessionMutex() = runTest {
        val s = FakeSession(reloadScope = backgroundScope)
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertTrue(s.reloadStarted.isCompleted)
        val engineA = s.currentEngine

        // reload 挂起期间引擎发出 StopRequested：提交时引擎/代次都还是当前值
        s.submitStopRequested(
            startId = 1,
            expectedGeneration = s.generation.current(),
            expectedEngine = engineA,
            expectedEngineGeneration = engineA?.generation,
        )
        settleWithoutAdvancingTime()
        // 消费者已出队 STOP 并通过预检，正卡在 sessionMutex 上
        assertEquals(0, s.staleStopIgnoredInsideLock)
        assertEquals(0, s.stopFlowRuns)

        // 用户点停止：同步推进 generation（此时 StopRequested 仍卡在等锁）
        s.onActionStop(startId = 2)
        // 释放 reload：reload 发现被取代 → 真实清理；随后 StopRequested 拿到锁 → 锁内复检 stale 丢弃
        s.reloadGate.complete(Unit)
        settleScheduler()

        assertEquals("拿到 sessionMutex 后必须再校验代次/身份并丢弃旧 StopRequested", 1, s.staleStopIgnoredInsideLock)
        assertEquals("只有 ACTION_STOP 真正执行 stopFlow（旧 StopRequested 不得再停一次）", 1, s.stopFlowRuns)
        assertEquals(1, s.supersededCleanups)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse("全程不得报 STARTED", s.statusHistory.contains(ConnectionStatus.STARTED))
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
    }

    /**
     * 排队 STOP 等 sessionMutex 有上限：reload 挂起时 STOP 不能无限等待；
     * 超时写 FAILED + 错误（绝不假 STARTED / 假 STOPPED），之后 reload 恢复也必须按被取代收尾。
     */
    @Test
    fun queuedStopTimeoutOnHeldSessionMutexWritesFailedNeverStarted() = runTest {
        val s = FakeSession(reloadScope = backgroundScope)
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertTrue(s.reloadStarted.isCompleted)

        s.onActionStop(startId = 2)
        settleWithoutAdvancingTime()
        // 未超时：仍在等锁（不推进虚拟时间就不会超时）
        assertEquals(0, s.stopLockTimeouts)
        assertEquals(ConnectionStatus.STARTING, s.status)

        // 超过上限：STOP 放弃等锁 → 清掉 stopInProgress/stopping 卡死标志；
        // 1.0.16 第十轮：当前会话就是该停止目标的同一会话（acceptSeq 相等），STARTING 也必须写
        // FAILED + error（不能只清 flags 让在途 reload/START 无声继续）。
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopLockTimeouts)
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("超时"))
        assertFalse(s.stopInProgressFlag)
        assertFalse(s.stoppingFlag)

        // reload 之后恢复：generation 已因停止推进 → 被取代收尾（真停引擎/关 TUN）；最终不是 STARTED
        s.reloadGate.complete(Unit)
        settleScheduler()
        assertFalse("等锁超时后 reload 恢复也绝不能报 STARTED", s.statusHistory.contains(ConnectionStatus.STARTED))
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
    }

    /**
     * onDestroy 排空执行保留 STOP 后必须确认守卫 VPN 真消失；确认不了不报 STOPPED（写 FAILED + 错误）。
     */
    @Test
    fun destroyDrainedStopWithoutGuardConfirmationWritesFailedNotStopped() = runTest {
        val s = FakeSession()
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.guardStopSucceeds = false
        s.statusHistory.clear()
        s.userStopMarker = true
        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.next(),
            userStop = true,
            stopStartId = 1,
        )
        s.destroyWithDrainedStops(listOf(command))

        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse(s.statusHistory.contains(ConnectionStatus.STARTED))
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
    }

    /**
     * 排空的 StopRequested（userStop=false、无 marker）在 stopFlow 里不做守卫确认，
     * onDestroy 自己必须确认守卫消失：守卫可停 → STOPPED；守卫停不掉 → FAILED（不谎报 STOPPED）。
     */
    @Test
    fun destroyDrainedStopRequestedConfirmsGuardItselfBeforeReportingStopped() = runTest {
        fun stopRequestedCommand(s: FakeSession): SessionControlCommand.Stop {
            val engine = s.currentEngine
            return SessionControlCommand.Stop(
                source = "EngineEvent.StopRequested",
                stopGeneration = null,
                userStop = false,
                stopStartId = 1,
                expectedEngine = engine,
                expectedGeneration = s.generation.current(),
                expectedEngineGeneration = engine?.generation,
            )
        }

        val ok = FakeSession()
        ok.seedRunning(guardBlocking = true, guardAlive = true)
        ok.guardStopSucceeds = true
        ok.destroyWithDrainedStops(listOf(stopRequestedCommand(ok)))
        assertEquals(ConnectionStatus.STOPPED, ok.status)
        assertEquals("stopFlow 不确认守卫时 onDestroy 必须自己确认", 1, ok.guardStopCalls)
        assertNull(ok.error)

        val blocked = FakeSession()
        blocked.seedRunning(guardBlocking = true, guardAlive = true)
        blocked.guardStopSucceeds = false
        blocked.statusHistory.clear()
        blocked.destroyWithDrainedStops(listOf(stopRequestedCommand(blocked)))
        assertEquals(ConnectionStatus.FAILED, blocked.status)
        assertNotNull(blocked.error)
        assertFalse(blocked.statusHistory.contains(ConnectionStatus.STARTED))
    }

    // ======================= 1.0.16 第七轮追加测试 =======================

    /**
     * 1.0.16 第七轮追加审计：停止等锁超时后必须清 stopInProgress/stopping，给用户可重试/恢复路径。
     * reload 挂在 sessionMutex 内 → ACTION_STOP 等锁超时清卡死标志（第九轮：reload 在途 STARTING
     * 不被覆盖成 FAILED/error）→ 用户再次点连接（user-initiated 清 user-stop marker）→
     * 下一次 START 必须能执行并最终 STARTED。
     */
    @Test
    fun stopLockTimeoutClearsBlockingFlagsAndNextUserStartSucceeds() = runTest {
        val s = FakeSession(reloadScope = backgroundScope)
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertTrue(s.reloadStarted.isCompleted)

        s.onActionStop(startId = 2)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.stopLockTimeouts)
        // 1.0.16 第十轮：同一会话（acceptSeq 相等）的停止超时必须写 FAILED + error，不能吞掉停止。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse("超时后必须清 stopInProgress，否则下一次 START 恒被 RejectedStopping", s.stopInProgressFlag)
        assertFalse("超时后必须清 stopping 卡死标志", s.stoppingFlag)

        // 用户再次连接（user-initiated 清 user-stop marker 后入队）：reload 仍持锁，START 有界等锁
        s.onActionStart(startId = 3, userInitiated = true)
        settleWithoutAdvancingTime()
        assertEquals(0, s.startRejectedWhileStopping)

        // reload 恢复：代次已被停止推进 → 被取代收尾（真停引擎/关 TUN）释放锁 → START 拿到锁启动
        s.reloadGate.complete(Unit)
        settleScheduler()

        assertEquals(0, s.startRejectedWhileStopping)
        assertEquals(0, s.startLockTimeouts)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertEquals(1, s.engineStartCalls)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
    }

    /**
     * 1.0.16 第七轮追加审计：STOP 在控制队列里的排队等待也受上限约束。
     * 消费者被前一条命令卡住时，STOP 不能无限留在队列里让排在后面的新 START 永不执行：
     * 超时出队（调用方按等锁超时写 FAILED + 清卡死标志），后续 START 仍按 FIFO 正常执行。
     */
    @Test
    fun queuedStopExpiresWithinBoundedWaitSoQueuedStartIsNotBlocked() = runTest {
        val queue = SessionControlQueue(nowMs = { testScheduler.currentTime })
        val gate = CompletableDeferred<Unit>()
        val ran = mutableListOf<String>()
        backgroundScope.launch {
            queue.consumeWithAge { command, _ ->
                when (command) {
                    is SessionControlCommand.Start -> {
                        if (command.startId == 1) gate.await() // 前一条命令卡住消费者
                        ran += "start:${command.startId}"
                    }
                    is SessionControlCommand.Stop -> ran += "stop:${command.source}"
                    else -> Unit
                }
            }
        }

        queue.submit(SessionControlCommand.Start(source = "stuck", requestGeneration = 1L, startId = 1))
        settleScheduler()
        queue.submit(SessionControlCommand.Start(source = "ACTION_START", requestGeneration = 1L, startId = 2))
        queue.submit(
            SessionControlCommand.Stop(
                source = "ACTION_STOP",
                stopGeneration = 2L,
                userStop = true,
                stopStartId = 3,
            ),
        )
        settleScheduler()

        // 未到上限：STOP 仍在队列里（不能提前丢停止意图）
        assertTrue(queue.pendingSnapshot().any { it is SessionControlCommand.Stop })
        assertTrue(queue.expirePendingStops().isEmpty())

        // 到上限：超时 STOP 出队返回（由调用方写 FAILED + 清卡死标志）
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        val expired = queue.expirePendingStops()
        assertEquals(1, expired.size)
        assertEquals("ACTION_STOP", expired.single().source)
        assertTrue(
            "超时 STOP 必须出队，不能永远挡着后面的 START",
            queue.pendingSnapshot().none { it is SessionControlCommand.Stop },
        )
        assertEquals(0L, StopLockWaitPolicy.remainingWaitMs(StopLockWaitPolicy.MAX_WAIT_MS + 1))
        assertTrue(StopLockWaitPolicy.isQueueWaitExpired(StopLockWaitPolicy.MAX_WAIT_MS + 1))

        // 解卡后：后续 START 不再被超时 STOP 挡在后面，正常执行
        gate.complete(Unit)
        settleScheduler()
        assertTrue(ran.contains("start:2"))
        assertFalse(ran.any { it.startsWith("stop:") })
    }

    /**
     * 1.0.16 第七轮追加审计：普通销毁（无 drained STOP）路径 engine.stop 抛错不得写 STOPPED，
     * 必须写 FAILED + 错误并保留收尾入口（engineStopConfirmed=false → 下次断开/启动可重试清理）。
     */
    @Test
    fun plainDestroyEngineStopFailureWritesFailedAndKeepsFinalizeEntry() = runTest {
        val failed = FakeSession()
        failed.seedRunning()
        failed.destroyPlain(engineStopThrows = true)
        assertEquals(ConnectionStatus.FAILED, failed.status)
        assertNotNull(failed.error)
        assertFalse("engine.stop 抛错后绝不能报 STOPPED", failed.status == ConnectionStatus.STOPPED)
        assertFalse("必须保留 engineStopConfirmed=false 收尾入口", failed.engineStopConfirmed)
        assertTrue("engine.stop 失败后 TUN 必须保留（不得关闭形成直连窗口）", failed.tunOpen)
        assertEquals("失败分支不得 close TUN", 0, failed.tunCloseCalls)
        assertTrue(
            "收尾入口保留：下次断开必须继续派发 ACTION_STOP",
            StopFinalizePolicy.mustDispatchActionStop(
                statusStopped = true,
                engineStopConfirmed = failed.engineStopConfirmed,
                guardStillPresent = false,
                guardStopConfirmed = true,
            ),
        )
        assertTrue(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(false))
        assertFalse(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(true))
        assertTrue(SessionDestroyEngineStopPolicy.engineStopFailedMessage("boom").contains("boom"))
        assertTrue(SessionDestroyEngineStopPolicy.engineStopFailedMessage("boom").contains("重试"))

        // 正常销毁（engine.stop 成功）才允许 STOPPED
        val ok = FakeSession()
        ok.seedRunning()
        ok.destroyPlain(engineStopThrows = false)
        assertEquals(ConnectionStatus.STOPPED, ok.status)
        assertNull(ok.error)
        assertTrue(ok.engineStopConfirmed)
        assertEquals(1, ok.tunCloseCalls)
        assertFalse(ok.tunOpen)
    }

    /**
     * 1.0.16 第八轮追加审计：普通销毁 engine.stop 超时 → 不关闭 TUN（无直连窗口）、
     * 状态 FAILED + 可重试入口；绝不能被超时拖死或谎报 STOPPED。
     */
    @Test
    fun plainDestroyEngineStopTimeoutKeepsTunAndWritesFailedNoDirectWindow() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.destroyPlain(engineStopTimesOut = true)

        assertEquals(ConnectionStatus.FAILED, s.status)
        assertFalse("engine.stop 超时绝不能报 STOPPED", s.status == ConnectionStatus.STOPPED)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("超时"))
        assertTrue(s.error!!.contains("重试"))
        assertTrue("engine.stop 超时后 TUN 必须保留（不得关闭）", s.tunOpen)
        assertEquals("失败分支不得关闭 TUN", 0, s.tunCloseCalls)
        assertTrue("引擎可能仍在运行", s.engineRunning)
        assertFalse(s.engineStopConfirmed)
        assertTrue(
            "保留收尾入口：下次断开必须继续派发 ACTION_STOP",
            StopFinalizePolicy.mustDispatchActionStop(
                statusStopped = false,
                engineStopConfirmed = s.engineStopConfirmed,
                guardStillPresent = false,
                guardStopConfirmed = true,
            ),
        )
        // 无直连窗口：引擎未确认停止时必须还有 TUN 或守卫阻断兜底
        assertTrue("必须保留阻断（TUN 或守卫），不能出现直连窗口", s.tunOpen || s.guardBlocking)
        assertFalse(SessionDestroyEngineStopPolicy.shouldCloseTun(engineStopOk = false, guardBlocking = false))
    }

    /**
     * 1.0.16 第八轮追加审计：只有「守卫确认消失 + 引擎确认停止」才报 STOPPED；
     * 守卫仍阻断/存活时保持 FAILED + 重试收尾入口。
     */
    @Test
    fun plainDestroyReportsStoppedOnlyAfterGuardConfirmedAndEngineStopped() = runTest {
        val blocked = FakeSession()
        blocked.seedRunning(guardBlocking = true, guardAlive = true)
        blocked.destroyPlain(engineStopThrows = false)
        assertEquals("守卫仍阻断/存活不得报 STOPPED", ConnectionStatus.FAILED, blocked.status)
        assertNotNull(blocked.error)
        assertTrue(blocked.error!!.contains("重试"))
        assertTrue("引擎确认停止", blocked.engineStopConfirmed)
        assertTrue(blocked.guardBlocking)
        assertTrue(blocked.guardAlive)
        assertTrue(
            "守卫仍在：下次断开必须继续派发 ACTION_STOP 收尾",
            StopFinalizePolicy.mustDispatchActionStop(
                statusStopped = false,
                engineStopConfirmed = true,
                guardStillPresent = true,
                guardStopConfirmed = false,
            ),
        )
        assertTrue(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(engineStopOk = true, guardConfirmed = false))

        // 守卫确认消失（blocking=false, alive=false）+ 引擎确认停止 → STOPPED
        val confirmed = FakeSession()
        confirmed.seedRunning(guardBlocking = false, guardAlive = false)
        confirmed.destroyPlain(engineStopThrows = false)
        assertEquals(ConnectionStatus.STOPPED, confirmed.status)
        assertNull(confirmed.error)
        assertTrue(confirmed.engineStopConfirmed)
        assertFalse(confirmed.tunOpen)
        assertEquals("引擎确认停止后正常关闭 TUN", 1, confirmed.tunCloseCalls)
        assertFalse(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(engineStopOk = true, guardConfirmed = true))
    }

    // ======================= 1.0.16 第八轮追加测试：停止超时 / 等锁 / 队列有界 =======================

    /**
     * 1.0.16 第八轮追加审计 (a)：旧代次停止等锁超时不得清掉新停止/新会话的 stopInProgress/stopping，
     * 也不得把新会话状态覆盖成 FAILED。reload 挂起期间连续两次 ACTION_STOP：
     * 第一次 STOP(gen=2) 等锁超时时当前代次已是 3（第二次 STOP 接管）→ 只记 stale，flags/状态保持；
     * 第二次 STOP(gen=3) 才是当前代次并真正完成停止。
     */
    @Test
    fun staleStopTimeoutNeverClearsNewGenerationFlagsOrState() = runTest {
        val s = FakeSession(reloadScope = backgroundScope)
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertTrue(s.reloadStarted.isCompleted)
        assertEquals(ConnectionStatus.STARTING, s.status)

        // 第一次 STOP（gen=2）开始等锁；随后第二个 ACTION_STOP 同步推进到 gen=3（新停止接管 flags）。
        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        s.onActionStop(startId = 2)
        assertEquals(3L, s.generation.current())

        // 第一次 STOP 等锁超时：它的代次 2 已不是当前代次 3 → 绝不清新停止的 flags / 状态。
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopLockTimeouts)
        assertEquals(1, s.staleStopTimeouts)
        assertTrue("旧代次超时不得清新停止的 stopInProgress", s.stopInProgressFlag)
        // 与生产一致：ACTION_STOP 入口只置 stopInProgress，不置 stopping；stopFlow 还没执行所以仍是 false。
        // 旧代次超时不得改动它（不能提前清成别的值，也不能替新停止置位）。
        assertFalse("旧代次超时不得改动新停止的 stopping（入口未置位、stopFlow 未执行）", s.stoppingFlag)
        assertEquals(ConnectionStatus.STARTING, s.status)
        assertNull(s.error)
        assertEquals("旧代次超时不得安排延迟清理（新会话/新停止会自己收尾）", 0, s.delayedCleanupScheduled)

        // reload 恢复：看到停止中标记/代次已变 → 真停引擎/关 TUN；随后新 STOP(gen=3) 正常收尾。
        s.reloadGate.complete(Unit)
        settleScheduler()
        assertEquals(1, s.supersededCleanups)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse(s.stopInProgressFlag)
        // 与生产一致：stopFlow.run 里 setStopping(true) 置位且 stop 完成不清 stopping，
        // 由下一次 START（launchSessionLocked）清除；这里保留 true 以防旧 reload 复活。
        assertTrue(s.stoppingFlag)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
    }

    /**
     * 1.0.16 第八轮追加审计 (c)：START 等锁超时绝不能把健康 STARTED 会话误写成 FAILED。
     * 会话已健康 STARTED（引擎 + TUN 在、无守卫阻断），sessionMutex 被其他路径短暂占住导致
     * START 等锁超时：状态必须保持 STARTED、错误为空、不得停引擎。
     */
    @Test
    fun startLockTimeoutPreservesHealthyStartedSession() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()

        s.queue.submit(
            SessionControlCommand.Start(
                source = "ACTION_START",
                requestGeneration = s.generation.current(),
                startId = 1,
                userInitiated = true,
            ),
        )
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.START_LOCK_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.startLockTimeouts)
        assertEquals(1, s.healthyStartTimeouts)
        assertEquals("健康 STARTED 不得被等锁超时误写 FAILED", ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertFalse(s.statusHistory.contains(ConnectionStatus.FAILED))
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertEquals(0, s.engineStopCalls)

        gate.complete(Unit)
        settleScheduler()
        assertEquals(ConnectionStatus.STARTED, s.status)
    }

    /**
     * 1.0.16 第八轮追加审计 (b)：停止等锁超时后不能只写 FAILED/清标志就结束——
     * 必须安排延迟清理真正停引擎/TUN/守卫（reload 恢复后延迟清理把残留守卫停掉，最终 STOPPED）。
     */
    @Test
    fun stopTimeoutSchedulesDelayedCleanupThatReallyStopsEngineTunGuard() = runTest {
        val s = FakeSession(reloadScope = backgroundScope, cleanupScope = backgroundScope)
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertTrue(s.reloadStarted.isCompleted)

        s.onActionStop(startId = 2)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.stopLockTimeouts)
        // 1.0.16 第十轮：同一会话的停止超时必须写 FAILED + error，不能只清 flags 放行在途 reload。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse(s.stopInProgressFlag)
        assertFalse(s.stoppingFlag)
        assertEquals("超时后必须安排延迟清理（不能只恢复状态）", 1, s.delayedCleanupScheduled)

        // 释放 reload：它先按被取代收尾（停引擎/关 TUN）；随后延迟清理真正把残留守卫停掉。
        s.reloadGate.complete(Unit)
        advanceTimeBy(
            StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS + StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + 100,
        )
        runCurrent()
        settleScheduler()

        assertEquals(1, s.delayedCleanupRuns)
        // 延迟清理真正执行了 stopFlow（setStopping(true)），停止完成后 stopping 保持 true。
        assertTrue(s.stoppingFlag)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertFalse("守卫必须被真正停掉，不能永久残留", s.guardBlocking)
        assertFalse(s.guardAlive)
        assertTrue(s.guardStopCalls >= 1)
        assertFalse("全程不得报 STARTED", s.statusHistory.contains(ConnectionStatus.STARTED))
    }

    /**
     * 1.0.16 第八轮追加审计 (b)：停止超时后用户已重连并得到健康 STARTED 会话时，
     * 延迟清理绝不能把新会话停掉（必须跳过并保留 STARTED）。
     */
    @Test
    fun delayedStopCleanupSkipsHealthyStartedNewSession() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning()
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopLockTimeouts)
        // 1.0.16 第十轮：同一会话的 STOP 超时不得被 healthy-skip 吞掉 → 写 FAILED + error。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse(s.stopInProgressFlag)
        assertEquals(1, s.delayedCleanupScheduled)

        gate.complete(Unit)
        runCurrent()
        // 模拟超时后用户重连成功：新会话被接受（acceptSeq 前进）+ 健康 STARTED（引擎 + TUN 在、无守卫阻断）。
        s.status = ConnectionStatus.STARTED
        s.acceptNewSessionForTest()
        s.currentEngine = FakeEngine()
        s.engineRunning = true
        s.tunOpen = true

        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals("健康新会话必须跳过延迟清理", 1, s.delayedCleanupSkips)
        assertEquals(0, s.delayedCleanupRuns)
        assertEquals(0, s.engineStopCalls)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
    }

    /**
     * 1.0.16 第八轮追加审计 (b)：延迟清理第一次拿不到 sessionMutex 时不能直接放弃（否则永久残留）；
     * 必须在有界重试内继续尝试，锁释放后真正停掉引擎/TUN/守卫。
     */
    @Test
    fun delayedStopCleanupRetriesAfterLockFailureAndFinallyStopsResidual() = runTest {
        val s = FakeSession(reloadScope = backgroundScope, cleanupScope = backgroundScope)
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertTrue(s.reloadStarted.isCompleted)

        s.onActionStop(startId = 2)
        settleWithoutAdvancingTime()
        // STOP 等锁超时 → 安排延迟清理；清理第一次拿锁仍失败（reload 仍挂在 sessionMutex 内）。
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        advanceTimeBy(
            StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS +
                StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + 1,
        )
        runCurrent()
        assertEquals("第一次拿锁失败必须记一次重试，不能静默放弃", 1, s.delayedCleanupLockFailures)
        assertEquals(0, s.delayedCleanupRuns)
        // 1.0.16 第十轮：同一会话的停止超时已写 FAILED + error，清理拿锁失败不得把状态改回正常。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)

        // 释放 reload：被取代收尾释放锁后，延迟清理的下一次尝试必须真正停掉残留守卫。
        s.reloadGate.complete(Unit)
        advanceTimeBy(
            StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS + StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + 100,
        )
        runCurrent()
        settleScheduler()
        assertEquals(1, s.delayedCleanupRuns)
        assertEquals(0, s.delayedCleanupExhausted)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertFalse("守卫不能永久残留", s.guardBlocking)
        assertFalse(s.guardAlive)
    }

    /**
     * 1.0.16 第八轮追加审计 (b)：延迟清理重试次数耗尽（锁始终拿不到）时必须明确写 FAILED + 重试提示，
     * 不能把残留当成已停止（不能谎报 STOPPED）。
     */
    @Test
    fun delayedStopCleanupExhaustedKeepsFailedAndExplicitRetryMessage() = runTest {
        val s = FakeSession(reloadScope = backgroundScope, cleanupScope = backgroundScope)
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertTrue(s.reloadStarted.isCompleted)

        s.onActionStop(startId = 2)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        // 推进足够虚拟时间让全部有界重试耗尽（reload 始终不放锁）。
        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        advanceTimeBy(
            (StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS) *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS +
                StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS + 1_000,
        )
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(
            StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS * StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS,
            s.delayedCleanupLockFailures,
        )
        assertEquals(
            "1.0.16 第十二轮：一轮耗尽后必须再调度一轮有界清理",
            StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS - 1,
            s.delayedCleanupRoundRetries,
        )
        assertEquals("1.0.16 第十二轮：耗尽且有残留必须尝试守卫接管", 1, s.delayedCleanupGuardTakeovers)
        assertEquals(1, s.delayedCleanupExhausted)
        assertEquals(0, s.delayedCleanupRuns)
        // 1.0.16 第十轮：同一会话（acceptSeq 未前进）延迟清理重试耗尽必须写 FAILED + 重试提示，
        // 即使之前是 STARTED/STARTING 也不能保留（残留引擎/守卫仍在）。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertFalse(s.statusHistory.contains(ConnectionStatus.STOPPED))
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("延迟清理未完成"))
        assertTrue(s.error!!.contains("重试"))
        assertTrue("引擎仍有残留，不能谎报已停止", s.engineRunning)
        assertTrue(s.guardBlocking)
    }

    /**
     * 1.0.16 第十二轮：耗尽写 FAILED 前必须在 controlStateLock 内复检 acceptSeq。
     * 同代次新会话在耗尽写状态前被接受（acceptSeq 前进）时，不得写 FAILED/error 覆盖新会话。
     */
    @Test
    fun delayedStopCleanupExhaustedDoesNotWriteFailedWhenNewSessionAcceptedBeforeWrite() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.engineStopConfirmed = true
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        s.delayedCleanupExhaustedHook = {
            // 所有轮次耗尽后、写 FAILED 前：同代次新会话被接受（generation 不变，acceptSeq 前进）。
            s.acceptNewSessionForTest()
            s.status = ConnectionStatus.STARTED
            s.error = null
        }
        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        advanceTimeBy(
            (StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS) *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS +
                StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS + 1_000,
        )
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.delayedCleanupExhausted)
        assertEquals("同代次新会话已接受：不得写 FAILED", ConnectionStatus.STARTED, s.status)
        assertNull("同代次新会话已接受：不得写耗尽错误", s.error)
        assertTrue("不得覆盖新会话 engineStopConfirmed", s.engineStopConfirmed)
        assertEquals("已被新会话接管：不得尝试守卫接管", 0, s.delayedCleanupGuardTakeovers)
        assertTrue(s.logs.any { it.contains("new session owns state") })
        gate.complete(Unit)
        settleScheduler()
    }

    /**
     * 1.0.16 第八轮追加审计 (d)：有界排队等待覆盖 START/RELOAD/CYCLE，不只 STOP。
     * 前一条命令卡住消费者时，排在后面的 START/RELOAD/CYCLE 到上限必须出队丢弃并给明确结果，
     * 不能无限积压；解卡后排在后面的新命令仍正常执行。
     */
    @Test
    fun queuedStartReloadCycleExpireWithinBoundedWaitNotOnlyStop() = runTest {
        var clock = 0L
        val queue = SessionControlQueue(nowMs = { clock })
        val gate = CompletableDeferred<Unit>()
        val ran = mutableListOf<String>()
        backgroundScope.launch {
            queue.consumeWithAge { command, _ ->
                when (command) {
                    is SessionControlCommand.Start -> {
                        if (command.startId == 1) gate.await() // 前一条命令卡住消费者
                        ran += "start:${command.startId}"
                    }
                    is SessionControlCommand.Reload -> ran += "reload:${command.startId}"
                    is SessionControlCommand.CycleMode -> ran += "cycle:${command.requestGeneration}"
                    else -> Unit
                }
            }
        }
        queue.submit(SessionControlCommand.Start(source = "stuck", requestGeneration = 1L, startId = 1))
        settleScheduler()
        queue.submit(SessionControlCommand.Start(source = "ACTION_START", requestGeneration = 1L, startId = 2))
        queue.submit(SessionControlCommand.Reload(source = "ACTION_RELOAD", requestGeneration = 1L, startId = 3))
        queue.submit(SessionControlCommand.CycleMode(source = "ACTION_CYCLE_MODE", requestGeneration = 1L))
        settleScheduler()

        // 未到上限：一条也不能提前丢弃。
        clock = StopLockWaitPolicy.MAX_WAIT_MS - 1
        assertTrue(queue.expirePending().isEmpty())
        assertEquals("卡住的 START 已被消费者取走，队列里只剩后面 3 条", 3, queue.pendingCount())

        // 到上限：START/RELOAD/CYCLE 全部出队并带实际排队时长与明确可重试错误文案。
        clock = StopLockWaitPolicy.MAX_WAIT_MS
        val expired = queue.expirePending()
        assertEquals(
            setOf("ACTION_START", "ACTION_RELOAD", "ACTION_CYCLE_MODE"),
            expired.map { it.command.source }.toSet(),
        )
        assertTrue(expired.all { it.waitedMs >= StopLockWaitPolicy.MAX_WAIT_MS })
        expired.forEach { e ->
            val msg = ControlQueuePolicy.queueWaitExpiredMessage(e.command.source, e.waitedMs)
            assertTrue(msg.contains("超时"))
            assertTrue(msg.contains(e.command.source))
            assertTrue(msg.contains("重试"))
        }
        assertTrue(queue.pendingSnapshot().isEmpty())

        // 解卡后：超时的 START/RELOAD/CYCLE 不再执行（已出队），后续新 START 正常执行。
        gate.complete(Unit)
        settleScheduler()
        assertEquals(listOf("start:1"), ran)
    }

    /**
     * 1.0.16 第八轮追加审计 (d)：消费者真正取到的 START/RELOAD/CYCLE 若已超过排队上限，
     * 不执行命令：健康 STARTED 会话保留（不写 FAILED/错误），非健康会话写明确可重试错误。
     */
    @Test
    fun consumedExpiredStartReloadCyclePreserveHealthyStartedSession() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.statusHistory.clear()
        val queue = SessionControlQueue(nowMs = { testScheduler.currentTime })
        val release = CompletableDeferred<Unit>()
        val handled = mutableListOf<SessionControlCommand>()
        backgroundScope.launch {
            release.await()
            queue.consumeWithAge { command, age ->
                if (age >= StopLockWaitPolicy.MAX_WAIT_MS) s.onQueuedCommandExpiredForTest(command, age)
                else handled += command
            }
        }
        val commands = listOf(
            SessionControlCommand.Start(source = "ACTION_START", requestGeneration = s.generation.current(), startId = 1),
            SessionControlCommand.Reload(source = "ACTION_RELOAD", requestGeneration = s.generation.current(), startId = 2),
            SessionControlCommand.CycleMode(source = "ACTION_CYCLE_MODE", requestGeneration = s.generation.current()),
        )
        commands.forEach { assertTrue(queue.submit(it)) }
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        release.complete(Unit)
        settleScheduler()
        assertEquals(0, handled.size)
        assertEquals(3, s.queuedCommandTimeouts)
        assertEquals("健康 STARTED 会话不得被排队超时覆盖成 FAILED", ConnectionStatus.STARTED, s.status)
        assertNull("健康 STARTED 会话不得被写排队超时错误", s.error)
        assertEquals(2, s.queuedCommandHealthyPreserved)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertFalse(s.statusHistory.contains(ConnectionStatus.FAILED))

        // 非健康（已停止）会话：排队超时写明确可重试错误。
        val stopped = FakeSession()
        val queue2 = SessionControlQueue(nowMs = { testScheduler.currentTime })
        val release2 = CompletableDeferred<Unit>()
        backgroundScope.launch {
            release2.await()
            queue2.consumeWithAge { command, age ->
                if (age >= StopLockWaitPolicy.MAX_WAIT_MS) stopped.onQueuedCommandExpiredForTest(command, age)
            }
        }
        queue2.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = stopped.generation.current(),
                startId = 9,
            ),
        )
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        release2.complete(Unit)
        settleScheduler()
        assertEquals(1, stopped.queuedCommandTimeouts)
        assertNotNull(stopped.error)
        assertTrue(stopped.error!!.contains("超时"))
        assertTrue(stopped.error!!.contains("ACTION_RELOAD"))
        assertTrue(stopped.error!!.contains("重试"))
    }

    /**
     * 1.0.16 第八轮追加审计 (a)：同一代次下新会话 START 不推进 generation，
     * 旧 STOP 超时（提交时 acceptSeq=0）遇到新会话已被接受（acceptSeq=1）时不得清新会话 flags /
     * 覆盖成 FAILED。新会话自己接管 flags 与状态。
     */
    @Test
    fun sameGenerationNewSessionAcceptedBlocksStaleStopTimeout() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.statusHistory.clear()
        // 模拟：STOP 提交时 acceptSeq=0；之后用户重连，新会话被接受（acceptSeq=1）。
        val staleStop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = 0L,
        )
        s.acceptNewSessionForTest()
        assertEquals(1L, s.acceptSeqForTest())
        assertTrue(
            "同代次但新会话已接受 → 旧停止超时必须被丢弃",
            !StopTimeoutPolicy.shouldClearBlockingFlagsWithAcceptSeq(
                staleStop.stopGeneration!!,
                s.generation.current(),
                staleStop.acceptSeqAtSubmit,
                s.acceptSeqForTest(),
            ),
        )
        // 代次相同、序号相同（无新会话）→ 允许超时收尾。
        assertTrue(
            StopTimeoutPolicy.shouldClearBlockingFlagsWithAcceptSeq(
                staleStop.stopGeneration!!,
                s.generation.current(),
                acceptSeqAtSubmit = 1L,
                currentAcceptSeq = s.acceptSeqForTest(),
            ),
        )
        val staleMsg = StopTimeoutPolicy.staleAcceptSeqMessage(
            staleStop.source,
            staleStop.acceptSeqAtSubmit,
            s.acceptSeqForTest(),
        )
        assertTrue(staleMsg.contains("0"))
        assertTrue(staleMsg.contains("1"))
    }

    // ======================= 1.0.16 第九轮追加测试：cleanupScope + 真 START 复活竞态 =======================

    /**
     * 1.0.16 第九轮追加审计 (b)：停止超时后延迟清理尚未执行，用户立即 START 成功（健康 STARTED）。
     * 与生产一致：新会话被接受时 launchSessionLocked 取消尚未执行的延迟清理任务；
     * 随后时间推进越过 CLEANUP_DELAY_MS 也不得停掉新会话（引擎/TUN 保持、状态保持 STARTED）。
     */
    @Test
    fun stopTimeoutCleanupPendingThenRealStartRevivesSessionAndCleanupNeverStopsIt() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.stopLockTimeouts)
        // 1.0.16 第十轮：同一会话的 STOP 超时不得被 healthy-skip 吞掉 → 写 FAILED + error。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse(s.stopInProgressFlag)
        // 与生产一致：ACTION_STOP 入口只置 stopInProgress；stopFlow 未执行，stopping 仍是 false。
        assertFalse(s.stoppingFlag)
        assertEquals("超时后必须安排延迟清理", 1, s.delayedCleanupScheduled)
        assertEquals("延迟清理此刻尚未执行", 0, s.delayedCleanupRuns)
        assertEquals(0, s.delayedCleanupSkips)

        gate.complete(Unit)
        runCurrent()
        // 超时后用户立即重连：真 START 走生产 handleStart 路径（清 marker、清 flags、起引擎/TUN）。
        s.onActionStart(startId = 2, userInitiated = true)
        settleWithoutAdvancingTime()

        assertEquals(ConnectionStatus.STARTED, s.status)
        assertEquals(1, s.engineStartCalls)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertFalse(s.stopInProgressFlag)
        assertFalse(s.stoppingFlag)
        assertEquals("新会话被接受必须取消尚未执行的延迟清理", 1, s.delayedCleanupCancelled)
        assertEquals(0, s.delayedCleanupRuns)

        // 推进虚拟时间越过 CLEANUP_DELAY_MS：被取消/应跳过的延迟清理绝不停掉新会话。
        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(0, s.delayedCleanupRuns)
        assertEquals("延迟清理不得停掉新会话", 0, s.engineStopCalls)
        assertEquals("延迟清理不得关闭新会话 TUN", 0, s.tunCloseCalls)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertFalse("全程不得出现 STOPPED 覆盖新会话", s.statusHistory.contains(ConnectionStatus.STOPPED))
    }

    /**
     * 1.0.16 第十轮追加审计：同会话停止不许被 healthy-skip 吞掉。
     * 停止超时时旧会话仍是健康 STARTED（acceptSeq 未变 = 同一会话）：延迟清理绝不能跳过，
     * 必须真正停掉旧引擎/TUN；随后用户 START 建立全新健康会话（新引擎实例/TUN，STARTED）。
     */
    @Test
    fun stopTimeoutDelayedCleanupStopsSameSessionHealthyStartedThenRealStartBuildsFreshSession() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        val oldEngine = s.currentEngine
        assertNotNull(oldEngine)

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopLockTimeouts)
        // 同一会话的 STOP 超时写 FAILED + error（不再保留 STARTED 吞掉停止）。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertEquals(1, s.delayedCleanupScheduled)

        // 延迟清理醒来，但 sessionMutex 仍被占用：等待拿锁，尚未停引擎。
        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        assertEquals(0, s.delayedCleanupRuns)
        assertEquals(0, s.engineStopCalls)

        // 放锁：同一会话（acceptSeq 相等）不得被 healthy-skip 跳过，必须真正停掉旧引擎/TUN。
        gate.complete(Unit)
        settleWithoutAdvancingTime()
        assertEquals(1, s.delayedCleanupRuns)
        assertEquals(0, s.delayedCleanupSkips)
        assertEquals("同一会话的停止必须真正停引擎，不得被 healthy-skip 吞掉", 1, s.engineStopCalls)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertEquals(listOf<Int?>(1), s.stopSelfCalls)

        // 用户立即 START：建立全新健康会话（新引擎/TUN，STARTED）。
        s.onActionStart(startId = 2, userInitiated = true)
        settleScheduler()

        assertEquals(1, s.delayedCleanupRuns)
        assertEquals("延迟清理只停旧会话一次", 1, s.engineStopCalls)
        assertEquals("START 必须真正建立新会话", 1, s.engineStartCalls)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertTrue("新会话必须是新引擎实例", s.currentEngine !== oldEngine)
        assertTrue("新会话必须真正提交 STARTED", s.statusHistory.contains(ConnectionStatus.STARTED))
        assertEquals(0, s.stopSelfSkipped)
        assertFalse(s.stoppingFlag)
        assertFalse(s.stopInProgressFlag)
    }

    /**
     * 1.0.16 第九轮追加审计 (b)：旧代次延迟清理必须跳过，不误杀新停止/新 START 建立的会话。
     * 停止超时（gen=2）后用户再次停止（gen=3）并立即重连：gen=3 的 STOP 正常停旧会话，
     * 随后 START 建立新会话；gen=2 的延迟清理醒来发现代次已变必须跳过，绝不再碰新会话。
     */
    @Test
    fun delayedStopCleanupSkipsAfterNewStopAndRealStartAdvanceGeneration() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopLockTimeouts)
        assertEquals(1, s.delayedCleanupScheduled)
        // 1.0.16 第十轮：同一会话 STOP 超时写 FAILED + error。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertEquals(2L, s.generation.current())

        gate.complete(Unit)
        runCurrent()
        // 用户再次停止（新代次接管）→ 正常停旧会话；此时旧代次的延迟清理尚未到点。
        s.onActionStop(startId = 2)
        settleWithoutAdvancingTime()
        assertEquals(3L, s.generation.current())
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertEquals(1, s.engineStopCalls)

        // 旧代次延迟清理到点：代次已变 → 必须跳过，不得再执行 stopFlow。
        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.delayedCleanupSkips)
        assertEquals(0, s.delayedCleanupRuns)
        assertEquals(0, s.delayedCleanupCancelled)
        assertEquals(1, s.engineStopCalls)

        // 用户立即重连：新会话正常 STARTED。
        s.onActionStart(startId = 3, userInitiated = true)
        settleWithoutAdvancingTime()

        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertEquals(1, s.engineStartCalls)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertEquals("旧代次清理不得再停新会话", 1, s.engineStopCalls)
        assertFalse(s.stoppingFlag)
        assertFalse(s.stopInProgressFlag)
        // gen=3 的 STOP 收尾时最新 START 尚未送达（stopStartId=2 == latest=2）→ stopSelf(2) 生效。
        assertEquals(listOf<Int?>(2), s.stopSelfCalls)
    }

    // ======================= 1.0.16 第九轮追加测试：有界 stop / 迟到隔离 / 重试入口 =======================

    /**
     * 1.0.16 第九轮追加审计：cleanupSession/stopFlow 内的 engine.stop 必须有界。
     * 非协作 native stop 挂起时，stopFlow 在有界超时后明确失败（FAILED + 超时错误）、
     * 清掉 stopInProgress、保留 TUN 与待停引擎引用；sessionMutex 不被永久占满，下一次断开可重试成功。
     */
    @Test
    fun stopFlowEngineStopTimeoutIsBoundedReleasesLockAndCanRetry() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.engineStopHangs = true
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        // 有界超时之前：仍在停止中，不能提前报 STOPPED。
        assertEquals(ConnectionStatus.STOPPING, s.status)

        advanceTimeBy(EngineStopBoundPolicy.STOPFLOW_CLEANUP_TIMEOUT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals("engine.stop 超时后必须明确失败", ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("超时"))
        assertTrue(s.error!!.contains("重试"))
        assertFalse("超时后必须清 stopInProgress，队列不能卡死", s.stopInProgressFlag)
        assertFalse(s.engineStopConfirmed)
        assertNotNull("必须保留待停引擎引用供下次断开重试", s.pendingStopEngine)
        assertTrue("engine.stop 超时后不得关闭 TUN（无直连窗口）", s.tunOpen)
        assertFalse(s.statusHistory.contains(ConnectionStatus.STOPPED))
        assertFalse(s.statusHistory.contains(ConnectionStatus.STARTED))

        // 下次断开重试：引擎这次能停 → 待停引擎被真正停止并清空登记。
        s.engineStopHangs = false
        s.onActionStop(startId = 2)
        settleScheduler()
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertNull(s.pendingStopEngine)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertTrue(s.engineStopConfirmed)
        assertTrue("必须重试之前未确认停止的引擎", s.pendingEngineRetried >= 1)
    }

    /**
     * 1.0.16 第九轮追加审计：stopFlow 引擎停止失败（异常）必须保留待停引擎/收尾入口，
     * 下一次断开继续重试并最终 STOPPED（不能因 currentEngine 已清空就谎报已停止）。
     */
    @Test
    fun stopFlowEngineStopFailureRetainsPendingEngineAndNextStopRetries() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.engineStopFails = true
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleScheduler()
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse(s.engineStopConfirmed)
        assertNotNull("引擎停失败必须保留待停引用", s.pendingStopEngine)
        assertTrue("引擎停失败必须保留 TUN", s.tunOpen)
        assertFalse(s.statusHistory.contains(ConnectionStatus.STOPPED))
        assertTrue(
            "收尾入口保留：下次断开必须继续派发 ACTION_STOP",
            StopFinalizePolicy.mustDispatchActionStop(
                statusStopped = false,
                engineStopConfirmed = s.engineStopConfirmed,
                guardStillPresent = false,
                guardStopConfirmed = true,
            ),
        )

        // 下次断开：引擎这次能停 → 真正停止待停引擎，不因 currentEngine==null 而跳过。
        s.engineStopFails = false
        s.onActionStop(startId = 2)
        settleScheduler()
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertNull(s.pendingStopEngine)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertTrue(s.engineStopConfirmed)
        assertTrue("第二次停止必须重试待停引擎", s.pendingEngineRetried >= 1)
    }

    /**
     * 1.0.16 第九轮追加审计：stopFlow 守卫确认失败必须保留可重试入口，
     * 下一次断开重新确认守卫并最终 STOPPED。
     */
    @Test
    fun stopFlowGuardConfirmFailureLeavesRetryEntryAndNextStopConfirmsGuard() = runTest {
        val s = FakeSession()
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.guardStopSucceeds = false
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleScheduler()
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.guardBlocking)
        assertTrue(s.guardAlive)
        assertTrue(
            "守卫仍存在：收尾入口必须保留",
            StopFinalizePolicy.mustDispatchActionStop(
                statusStopped = false,
                engineStopConfirmed = s.engineStopConfirmed,
                guardStillPresent = true,
                guardStopConfirmed = false,
            ),
        )

        // 下次断开重试：守卫可停 → STOPPED（重新确认守卫消失）。
        s.guardStopSucceeds = true
        s.onActionStop(startId = 2)
        settleScheduler()
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse(s.guardBlocking)
        assertFalse(s.guardAlive)
        assertEquals(2, s.guardStopCalls)
        assertFalse(s.statusHistory.contains(ConnectionStatus.STARTED))
    }

    /**
     * 1.0.16 第九轮追加审计：守卫探测异常/读不到（GuardProbe.known=false）不得默认「无残留」，
     * onDestroy 必须保守按守卫仍存在处理，写 FAILED 而不是 STOPPED。
     */
    @Test
    fun guardProbeUnknownDuringDestroyWritesFailedNotStopped() = runTest {
        val s = FakeSession()
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.guardProbeKnown = false
        s.statusHistory.clear()
        s.destroyPlain(engineStopThrows = false)

        assertEquals("探测读不到不得写 STOPPED", ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("重试"))
        assertFalse(s.statusHistory.contains(ConnectionStatus.STOPPED))
        assertTrue(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(engineStopOk = true, guardConfirmed = false))
    }

    /**
     * 1.0.16 第九轮追加审计：onDestroy 守卫接管必须有界等待确认 TUN 真建立——
     * 「已发起启动」不算接管；未确认时保留 TUN（无直连窗口），只有确认后才把守卫阻断计入状态。
     */
    @Test
    fun destroyGuardTakeoverOnlyCountsWhenTunEstablishmentConfirmed() = runTest {
        // 未确认接管（发起后没等到 TUN 建立）：不得当作已接管，TUN 必须保留。
        val notConfirmed = FakeSession()
        notConfirmed.seedRunning(guardBlocking = false, guardAlive = false)
        notConfirmed.destroyPlain(engineStopTimesOut = true, guardTakeover = false)
        assertEquals(1, notConfirmed.guardTakeoverAttempts)
        assertFalse("发起启动不等于接管成功", notConfirmed.guardBlocking)
        assertTrue("未确认接管时必须保留 TUN", notConfirmed.tunOpen)
        assertEquals(ConnectionStatus.FAILED, notConfirmed.status)
        assertTrue(notConfirmed.error!!.contains("超时"))

        // 已确认接管（有界等待到 TUN 真建立）：守卫阻断计入，旧 TUN 可安全关闭。
        val confirmed = FakeSession()
        confirmed.seedRunning(guardBlocking = false, guardAlive = false)
        confirmed.destroyPlain(engineStopTimesOut = true, guardTakeover = true)
        assertEquals(1, confirmed.guardTakeoverAttempts)
        assertTrue("确认接管后守卫阻断生效", confirmed.guardBlocking)
        // 接管发生在关 TUN 判定之后：TUN 保留到系统用守卫替换，不提前关闭（无直连窗口）。
        assertTrue("确认接管时 TUN 保留到系统替换", confirmed.tunOpen)
        assertEquals(0, confirmed.tunCloseCalls)
        // 守卫仍在（已接管阻断）→ 不谎报 STOPPED，保留收尾入口。
        assertEquals(ConnectionStatus.FAILED, confirmed.status)
        assertTrue(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(engineStopOk = false, guardConfirmed = false))
    }

    /**
     * 1.0.16 第九轮追加审计：普通销毁路径也要重试上次未确认停止的待停引擎，
     * 全部确认停止后才清空登记并写 STOPPED。
     */
    @Test
    fun destroyPlainRetriesPendingEngineFromPreviousStopFailure() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.engineStopFails = true
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleScheduler()
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.pendingStopEngine)
        val stopsBefore = s.engineStopCalls

        // 之后服务销毁（无新会话）：必须重试待停引擎并确认停止，才允许 STOPPED。
        s.engineStopFails = false
        s.guardProbeKnown = true
        s.destroyPlain(engineStopThrows = false)
        // 之前已写 FAILED：销毁路径不得把 FAILED 覆盖成 STOPPED（保守），但残留必须真正清掉。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNull(s.pendingStopEngine)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertTrue(s.engineStopConfirmed)
        assertTrue("销毁路径必须重试待停引擎", s.engineStopCalls > stopsBefore)
    }

    // ======================= 1.0.16 第九轮追加测试：S1 代次/acceptSeq/看门狗 =======================

    /**
     * 1.0.16 第九轮追加审计 (1)：StopRequested 的 stopGeneration==null 分支，超时必须在控制锁内
     * 复检 expectedGeneration（+ acceptSeq）。stale 预检通过后新 ACTION_STOP 已推进代次：
     * 旧超时不得自己再推进成「当前代次」并清掉新停止的 stopInProgress/stopping。
     */
    @Test
    fun stopRequestedNullGenerationTimeoutRechecksGenerationInsideLock() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.statusHistory.clear()
        val stopRequested = SessionControlCommand.Stop(
            source = "EngineEvent.StopRequested",
            stopGeneration = null,
            userStop = false,
            stopStartId = 1,
            expectedGeneration = s.generation.current(),
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        // stale 预检通过后、进入控制锁前：新的 ACTION_STOP 已推进代次并置 stopInProgress/stopping。
        s.stopTimeoutHook = {
            s.onActionStop(startId = 2)
            s.stoppingFlag = true
        }
        s.onQueuedCommandExpiredForTest(stopRequested, StopLockWaitPolicy.MAX_WAIT_MS)

        assertEquals(1, s.staleStopTimeouts)
        assertTrue("旧 StopRequested 超时不得清新停止的 stopInProgress", s.stopInProgressFlag)
        assertTrue("旧 StopRequested 超时不得清新停止的 stopping", s.stoppingFlag)
        assertEquals("旧超时不得把新停止会话写成 FAILED", ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertEquals(0, s.delayedCleanupScheduled)
    }

    /**
     * 1.0.16 第九轮追加审计 (1)：同一代次下新会话已被接受（acceptSeq 前进）时，
     * 旧 ACTION_STOP 超时不得清掉新会话 flags / 覆盖状态。
     */
    @Test
    fun stopTimeoutAcceptSeqChangeInsideLockDoesNotClearNewSessionFlags() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.stopInProgressFlag = true
        s.stoppingFlag = true
        val stop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        // 同代次下新会话被接受：generation 不变，acceptSeq 递增。
        s.stopTimeoutHook = { s.acceptNewSessionForTest() }
        s.onQueuedCommandExpiredForTest(stop, StopLockWaitPolicy.MAX_WAIT_MS)

        assertEquals(1, s.staleStopTimeouts)
        assertTrue(s.stopInProgressFlag)
        assertTrue(s.stoppingFlag)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertEquals(0, s.delayedCleanupScheduled)
    }

    /**
     * 1.0.16 第九轮追加审计 (1)：延迟清理执行时必须比对调度时捕获的 acceptSeq。
     * 同一代次下新会话被接受（acceptSeq 递增）后，即使状态不是健康 STARTED，清理也必须跳过。
     */
    @Test
    fun delayedStopCleanupSkipsWhenNewSessionAcceptedAtSameGeneration() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning()
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.delayedCleanupScheduled)
        // 1.0.16 第十轮：同一会话的 STOP 超时写 FAILED + error。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)

        // 同代次新会话被接受（acceptSeq 递增）；状态置为非健康，验证跳过来自 acceptSeq 而非健康检查。
        s.acceptNewSessionForTest()
        s.status = ConnectionStatus.STOPPED
        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals("acceptSeq 已变化 → 延迟清理必须跳过", 1, s.delayedCleanupAcceptSeqSkips)
        assertEquals(0, s.delayedCleanupRuns)
        assertTrue("新会话引擎不得被停掉", s.engineRunning)
        assertEquals(ConnectionStatus.STOPPED, s.status)
    }

    /**
     * 1.0.16 第九轮追加审计 (4)：队列满拒绝的副作用（写 FAILED/error）必须先做代次 + acceptSeq +
     * 健康复检：不能污染 error、不能覆盖 STARTED/STARTING 在途会话或旧代次。
     */
    @Test
    fun queueRejectionSideEffectsDoNotOverwriteActiveSessionOrNewGeneration() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.onQueueRejectedForTest(
            SessionControlCommand.Start(source = "ACTION_START", requestGeneration = s.generation.current(), startId = 1),
        )
        s.onQueueRejectedForTest(
            SessionControlCommand.Reload(source = "ACTION_RELOAD", requestGeneration = s.generation.current(), startId = 2),
        )
        s.onQueueRejectedForTest(
            SessionControlCommand.CycleMode(source = "ACTION_CYCLE_MODE", requestGeneration = s.generation.current()),
        )
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertEquals(3, s.queueRejectionsIgnored)

        // 在途 STARTING 同样不得被覆盖。
        s.status = ConnectionStatus.STARTING
        s.onQueueRejectedForTest(
            SessionControlCommand.Reload(source = "ACTION_RELOAD", requestGeneration = s.generation.current(), startId = 3),
        )
        assertEquals(ConnectionStatus.STARTING, s.status)
        assertNull(s.error)
        assertEquals(4, s.queueRejectionsIgnored)

        // 旧代次命令的拒绝不得污染当前会话（即使当前是 STOPPED）。
        s.status = ConnectionStatus.STOPPED
        s.onQueueRejectedForTest(
            SessionControlCommand.Start(
                source = "ACTION_START",
                requestGeneration = s.generation.current() - 1,
                startId = 4,
            ),
        )
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertNull(s.error)
        assertEquals(5, s.queueRejectionsIgnored)

        // 当前代次且会话不在途/健康：拒绝必须写 FAILED + 明确错误。
        s.onQueueRejectedForTest(
            SessionControlCommand.Start(source = "ACTION_START", requestGeneration = s.generation.current(), startId = 5),
        )
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("已满"))

        // 1.0.16 第十轮：同一会话（acceptSeq 相等）的 STOP 被队列拒绝后必须写 FAILED + error，
        // 不能只清 flags 让 STARTED 会话继续跑（同会话停止被吞）。
        val started = FakeSession()
        started.seedRunning()
        started.stopInProgressFlag = true
        val stopCommand = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = started.generation.next(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = started.acceptSeqForTest(),
        )
        started.onQueueRejectedForTest(stopCommand)
        assertEquals(ConnectionStatus.FAILED, started.status)
        assertNotNull(started.error)
        assertTrue(started.error!!.contains("已满"))
        assertFalse(started.stopInProgressFlag)

        // 新会话已接受（acceptSeq 前进）时，旧 STOP 拒绝不得污染新会话（保留 STARTED + 不清 flags）。
        val newSession = FakeSession()
        newSession.seedRunning()
        newSession.stopInProgressFlag = true
        val staleStop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = newSession.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = newSession.acceptSeqForTest(),
        )
        newSession.acceptNewSessionForTest()
        newSession.onQueueRejectedForTest(staleStop)
        assertEquals(ConnectionStatus.STARTED, newSession.status)
        assertNull(newSession.error)
        assertTrue("旧停止拒绝不得清新会话 flags", newSession.stopInProgressFlag)
    }

    /**
     * 1.0.16 第九轮追加审计 (a)：ACTION_STOP 入口语义对齐生产。
     * 生产 onStartCommand(ACTION_STOP) 只置 stopInProgress 并推进代次；stopping 由 stopFlow.run 的
     * setStopping(true) / 超时收尾 / 新 START 管理。入口阶段 stopping 必须仍为 false，stopFlow 执行后才置位。
     */
    @Test
    fun actionStopEntryOnlySetsStopInProgressAndStopFlowSetsStopping() = runTest {
        val s = FakeSession()
        s.seedRunning()
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        assertTrue("ACTION_STOP 入口必须置 stopInProgress", s.stopInProgressFlag)
        assertFalse("ACTION_STOP 入口不得置 stopping（由 stopFlow/超时/新 START 管理）", s.stoppingFlag)

        gate.complete(Unit)
        settleScheduler()
        assertTrue("stopFlow 执行后 stopping 应为 true", s.stoppingFlag)
        assertFalse("stopFlow 完成清 stopInProgress", s.stopInProgressFlag)
        assertEquals(ConnectionStatus.STOPPED, s.status)
    }

    /**
     * 1.0.16 第九轮追加审计 (4)：START 等锁超时也必须做健康复检——
     * reload 在途（STARTING）时 START 等锁超时不得把状态覆盖成 FAILED/error。
     */
    @Test
    fun startLockTimeoutPreservesStartingInFlightSession() = runTest {
        val s = FakeSession(reloadScope = backgroundScope)
        s.seedRunning()
        backgroundScope.launch { s.consumeLoop() }
        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertTrue(s.reloadStarted.isCompleted)
        assertEquals(ConnectionStatus.STARTING, s.status)

        s.queue.submit(
            SessionControlCommand.Start(
                source = "ACTION_START",
                requestGeneration = s.generation.current(),
                startId = 2,
                userInitiated = true,
            ),
        )
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.START_LOCK_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.startLockTimeouts)
        assertEquals(1, s.activeSessionTimeoutsPreserved)
        assertEquals("在途 STARTING 不得被 START 等锁超时覆盖", ConnectionStatus.STARTING, s.status)
        assertNull(s.error)
        s.reloadGate.complete(Unit)
        settleScheduler()
    }

    // ======================= 1.0.16 第十轮追加测试：待停引擎门禁 / protectSocket 隔离 / TUN 归属原子化 =======================

    /**
     * 1.0.16 第十轮追加审计：旧引擎 stop 未确认（PendingEngineStopRegistry 待停）时，
     * 新 START 必须先有界重试停止；仍停不掉则明确拒绝并写 FAILED，绝不并行启动第二个内核。
     * 下次重试成功后才允许启动新会话。
     */
    @Test
    fun pendingEngineStopBlocksNewStartUntilBoundedRetryConfirmsStop() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.engineStopFails = true
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleScheduler()
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull("停失败必须保留待停引擎引用", s.pendingStopEngine)
        assertEquals(1, s.engineStopCalls)

        // 旧引擎未确认停止：START 被门禁拒绝，不得启动第二个内核（并行占端口/TUN）。
        s.onActionStart(startId = 2, userInitiated = true)
        settleScheduler()
        assertEquals(1, s.startRejectedPendingEngine)
        assertEquals("旧引擎未停完绝不允许并行启动新引擎", 0, s.engineStartCalls)
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("未确认停止"))
        assertTrue(s.error!!.contains("并行"))
        assertNotNull(s.pendingStopEngine)
        assertTrue(s.engineRunning)

        // 旧引擎这次能停：有界重试确认停止后才创建/启动新会话。
        s.engineStopFails = false
        s.onActionStart(startId = 3, userInitiated = true)
        settleScheduler()
        assertEquals(1, s.startRejectedPendingEngine)
        assertNull("确认停止后必须清空待停引用", s.pendingStopEngine)
        assertEquals(1, s.engineStartCalls)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertTrue("必须重试之前的待停引擎", s.pendingEngineRetried >= 2)
    }

    /**
     * 1.0.16 第十轮追加审计：有待停引擎时 reload 同样被门禁拦住（不得并行 reload/重建内核）。
     * 已有健康 STARTED 会话时只拒绝本次 reload、保留连接状态；重试确认停止后才真正 reload。
     */
    @Test
    fun pendingEngineStopBlocksReloadUntilBoundedRetryConfirmsStop() = runTest {
        val s = FakeSession(reloadScope = backgroundScope)
        s.seedRunning()
        s.pendingStopEngine = FakeEngine()
        s.engineStopFails = true
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }

        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 1,
            ),
        )
        settleScheduler()
        assertEquals(1, s.reloadRejectedPendingEngine)
        assertEquals("旧引擎未停完绝不允许 reload 新内核", 0, s.engineReloadCalls)
        assertEquals("已有健康 STARTED 会话不得被覆盖成 FAILED", ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertNotNull(s.pendingStopEngine)
        assertTrue(s.engineRunning)
        assertEquals(0, s.reloadCommitted)

        // 重试成功后才允许 reload。
        s.engineStopFails = false
        s.queue.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 2,
            ),
        )
        settleScheduler()
        assertTrue(s.reloadStarted.isCompleted)
        assertEquals(ConnectionStatus.STARTING, s.status)
        assertNull(s.pendingStopEngine)
        s.reloadGate.complete(Unit)
        settleScheduler()
        assertEquals(1, s.engineReloadCalls)
        assertEquals(1, s.reloadCommitted)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertTrue("必须重试之前的待停引擎", s.pendingEngineRetried >= 2)
    }

    // ======================= 1.0.16 第十轮追加测试：stop 自动重试 / 看门狗退出补查竞态 =======================

    /**
     * 1.0.16 第十轮追加审计：stopFlow 失败后必须真正调度自动重试（不只是返回文案）。
     * 首次停止引擎停失败 → 调度第 1 次重试；重试前引擎恢复可停 → 重试真正再次执行停止，
     * 成功后清空待停引擎（对应 PendingEngineStopRegistry）、状态 STOPPED、不再继续重试。
     */
    @Test
    fun stopFailureAutoRetryRunsBoundedAndClearsPendingEngineOnSuccess() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning()
        s.engineStopFails = true
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertEquals("失败后必须真正调度自动重试", 1, s.stopRetryScheduled)
        assertNotNull("引擎停失败必须保留待停引用", s.pendingStopEngine)
        assertEquals(0, s.stopRetryRuns)

        // 重试前引擎恢复可停：自动重试必须真正再次执行停止并清空待停登记。
        s.engineStopFails = false
        advanceTimeBy(StopFlowRetryPolicy.delayMsForAttempt(1) + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.stopRetryRuns)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertNull(s.error)
        assertNull("重试成功后必须清空待停引擎登记", s.pendingStopEngine)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertTrue(s.engineStopConfirmed)
        assertEquals(0, s.stopRetryExhausted)
    }

    /**
     * 1.0.16 第十轮追加审计：自动重试 in-flight 去重防并发重复重试。
     * 同代次已有重试在途 → 再次调度返回 false 并记录 dedupe；新代次允许替换（旧代次重试被取消）。
     */
    @Test
    fun stopAutoRetryInFlightIsDeduplicatedPerGenerationAndReplacedOnNewGeneration() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning()
        s.engineStopFails = true
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopRetryScheduled)

        // 同代次再次调度（并发/重复 stopFlow 失败）：不得启动第二份重试。
        assertFalse(
            "同代次在途重试必须去重",
            s.scheduleStopRetryForTest(s.generation.current(), true, 1, 1),
        )
        assertEquals(1, s.stopRetryDeduped)
        assertEquals(1, s.stopRetryScheduled)

        // 新代次：替换旧代次重试（旧任务取消），允许重新调度。
        assertTrue(
            s.scheduleStopRetryForTest(s.generation.current() + 1, true, 2, 1),
        )
        assertEquals(2, s.stopRetryScheduled)
    }

    /**
     * 1.0.16 第十轮追加审计：自动重试次数有界。引擎始终停不掉时最多重试 MAX_AUTO_RETRIES 次，
     * 之后明确耗尽（FAILED + 可重试错误），保留待停引擎/TUN 与收尾入口，绝不谎报 STOPPED。
     */
    @Test
    fun stopAutoRetryExhaustsBoundedAttemptsAndKeepsRetryEntry() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning()
        s.engineStopFails = true
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopRetryScheduled)

        advanceTimeBy(StopFlowRetryPolicy.delayMsForAttempt(1) + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopRetryRuns)

        advanceTimeBy(StopFlowRetryPolicy.delayMsForAttempt(2) + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(StopFlowRetryPolicy.MAX_AUTO_RETRIES, s.stopRetryRuns)
        assertEquals(1, s.stopRetryExhausted)
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("重试"))
        assertFalse("收尾入口必须保留", s.engineStopConfirmed)
        assertNotNull("待停引擎必须保留供下次重试", s.pendingStopEngine)
        assertTrue("引擎未确认停止时 TUN 必须保留（无直连窗口）", s.tunOpen)
    }

    /**
     * 1.0.16 第十轮追加审计：看门狗「退出瞬间新命令入队」竞态。
     * 看门狗发现队列空退出时，新命令在槽仍被占用期间入队（submit 的 ensure 不生效）；
     * 修复后退出 finally 内先释放槽再补查 pending，补起新看门狗，超时命令仍会被出队处理。
     */
    @Test
    fun queueDeadlineWatcherRearmsWhenCommandArrivesAtExitMoment() = runTest {
        val queue = SessionControlQueue(nowMs = { testScheduler.currentTime })
        val expired = mutableListOf<SessionControlQueue.ExpiredCommand>()
        var injected = false
        lateinit var watcher: QueueDeadlineWatcher
        watcher = QueueDeadlineWatcher(
            scope = backgroundScope,
            queue = queue,
            onExpired = { expired += it },
            onBeforeSlotRelease = {
                if (!injected) {
                    injected = true
                    // 退出瞬间新命令入队：此时槽仍被当前看门狗占用，ensure 不会启动第二份。
                    assertTrue(
                        queue.submit(
                            SessionControlCommand.Stop(
                                source = "ACTION_STOP",
                                stopGeneration = 2L,
                                userStop = true,
                                stopStartId = 1,
                            ),
                        ),
                    )
                    assertFalse("槽仍被占用时不得启动第二份看门狗", watcher.ensure())
                }
            },
        )
        assertTrue(watcher.ensure())
        settleWithoutAdvancingTime()
        assertTrue("退出瞬间入队的命令必须触发补查", injected)
        assertTrue("补查后必须有新看门狗在跑", watcher.isActive())
        assertTrue(queue.hasPending())

        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, expired.size)
        assertEquals("ACTION_STOP", expired.single().command.source)
        assertTrue("超时命令必须出队", queue.pendingSnapshot().isEmpty())
        assertFalse("队列清空后看门狗应退出", watcher.isActive())
    }

    // ======================= 1.0.16 第十轮追加测试：同会话停止不许被吞 / 队列拒绝真传 acceptSeq / restore START 终态 =======================

    /**
     * 1.0.16 第十轮追加审计：延迟清理重试耗尽时，同一会话即使仍处于 STARTED/STARTING
     * 也必须写 FAILED + 重试错误（不能保留 STARTED/STARTING 谎报会话正常）。
     */
    @Test
    fun delayedStopCleanupExhaustedOnStartedOrStartingWritesFailed() = runTest {
        for (activeStatus in listOf(ConnectionStatus.STARTED, ConnectionStatus.STARTING)) {
            val s = FakeSession(cleanupScope = backgroundScope)
            s.seedRunning(guardBlocking = true, guardAlive = true)
            s.statusHistory.clear()
            backgroundScope.launch { s.consumeLoop() }
            val gate = CompletableDeferred<Unit>()
            val locked = CompletableDeferred<Unit>()
            backgroundScope.launch {
                s.sessionMutex.lock()
                locked.complete(Unit)
                gate.await()
                s.sessionMutex.unlock()
            }
            locked.await()

            s.onActionStop(startId = 1)
            settleWithoutAdvancingTime()
            advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
            runCurrent()
            settleWithoutAdvancingTime()
            assertEquals(1, s.stopLockTimeouts)
            assertEquals("同会话停止超时必须写 FAILED", ConnectionStatus.FAILED, s.status)
            assertEquals(1, s.delayedCleanupScheduled)

            // 模拟同一会话此刻处于 STARTED/STARTING（acceptSeq 未前进 = 同一会话）。
            s.status = activeStatus
            s.error = null
            advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
            runCurrent()
            advanceTimeBy(
                (StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS) *
                    StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS *
                    StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS +
                    StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS + 1_000,
            )
            runCurrent()
            settleWithoutAdvancingTime()

            assertEquals(1, s.delayedCleanupExhausted)
            assertEquals(0, s.delayedCleanupRuns)
            assertEquals(
                "同一会话 STARTED/STARTING 重试耗尽也必须写 FAILED（status=$activeStatus）",
                ConnectionStatus.FAILED,
                s.status,
            )
            assertNotNull(s.error)
            assertTrue(s.error!!.contains("延迟清理未完成"))
            assertFalse(s.logs.any { it.contains("new session owns state") })
            assertFalse("不得谎报 STOPPED", s.statusHistory.contains(ConnectionStatus.STOPPED))
            gate.complete(Unit)
            settleScheduler()
        }
    }

    /**
     * 1.0.16 第十轮追加审计：队列满拒绝必须使用命令自带的 acceptSeqAtSubmit（不再硬编码 -1）：
     * - 同代次但新会话已接受（acceptSeq 前进）→ 旧 Start/Reload/Cycle 拒绝被忽略，不污染 error/状态；
     * - 同 acceptSeq 的 START 拒绝 → 写 FAILED + 错误；
     * - restore/trampoline START 在入口已写 STARTING，被队列满拒绝必须写终态 FAILED（不能永远 STARTING）。
     */
    @Test
    fun queueRejectionUsesStampedAcceptSeqAndFinalizesRestoreStart() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.acceptNewSessionForTest()
        s.onQueueRejectedForTest(
            SessionControlCommand.Start(
                source = "ACTION_START",
                requestGeneration = s.generation.current(),
                startId = 1,
                acceptSeqAtSubmit = 0L,
            ),
        )
        s.onQueueRejectedForTest(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = s.generation.current(),
                startId = 2,
                acceptSeqAtSubmit = 0L,
            ),
        )
        s.onQueueRejectedForTest(
            SessionControlCommand.CycleMode(
                source = "ACTION_CYCLE_MODE",
                requestGeneration = s.generation.current(),
                acceptSeqAtSubmit = 0L,
            ),
        )
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertEquals(3, s.queueRejectionsIgnored)

        // 同 acceptSeq 的 START 拒绝：写 FAILED + 明确错误。
        val t = FakeSession()
        t.onQueueRejectedForTest(
            SessionControlCommand.Start(
                source = "ACTION_START",
                requestGeneration = t.generation.current(),
                startId = 3,
                acceptSeqAtSubmit = t.acceptSeqForTest(),
            ),
        )
        assertEquals(ConnectionStatus.FAILED, t.status)
        assertNotNull(t.error)

        // restore START：入口已写 STARTING，被队列满拒绝必须写终态 FAILED 并报恢复失败。
        val r = FakeSession()
        r.status = ConnectionStatus.STARTING
        r.onQueueRejectedForTest(
            SessionControlCommand.Start(
                source = "ACTION_START",
                requestGeneration = r.generation.current(),
                startId = 4,
                restore = true,
                acceptSeqAtSubmit = r.acceptSeqForTest(),
            ),
        )
        assertEquals(ConnectionStatus.FAILED, r.status)
        assertNotNull(r.error)
        assertTrue(r.error!!.contains("已满"))
        assertEquals(1, r.restoreFailSignals)
    }

    /**
     * 1.0.16 第十轮追加审计：restore/trampoline START 被排队超时/等锁超时拒绝时，
     * 不能永久停在 STARTING（跳板/UI 永远等不到 started|failed），必须写明确终态 FAILED。
     */
    @Test
    fun restoreStartRejectedByQueueTimeoutOrLockTimeoutWritesFailedNotStarting() = runTest {
        // 1) 排队超时：restore START 入口已写 STARTING → 过期出队必须写 FAILED + 错误。
        val queued = FakeSession()
        queued.status = ConnectionStatus.STARTING
        queued.onQueuedCommandExpiredForTest(
            SessionControlCommand.Start(
                source = "ACTION_START",
                requestGeneration = queued.generation.current(),
                startId = 1,
                restore = true,
                acceptSeqAtSubmit = queued.acceptSeqForTest(),
            ),
            StopLockWaitPolicy.MAX_WAIT_MS,
        )
        assertEquals(ConnectionStatus.FAILED, queued.status)
        assertNotNull(queued.error)
        assertTrue(queued.error!!.contains("超时"))
        assertEquals(1, queued.restoreFailSignals)

        // 2) 等锁超时：sessionMutex 被占，restore START 有界等锁超时 → FAILED 终态。
        val s = FakeSession()
        s.status = ConnectionStatus.STARTING
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        s.onActionStart(startId = 2, userInitiated = true, restore = true)
        settleWithoutAdvancingTime()
        advanceTimeBy(StopLockWaitPolicy.START_LOCK_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.startLockTimeouts)
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("超时"))
        assertEquals(1, s.restoreFailSignals)
        gate.complete(Unit)
        settleScheduler()
    }

    // ======================= 1.0.16 第十一轮追加测试 =======================

    /**
     * 1.0.16 第十一轮追加审计：正常 Stop 执行路径（stopEverything 拿到 sessionMutex 后、stopFlow 之前）
     * 必须复检 acceptSeq：代次相同但新会话已被接受（acceptSeq 前进）时，旧 Stop 不得停新会话。
     */
    @Test
    fun normalStopInsideLockAcceptSeqRecheckDoesNotStopNewSession() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.statusHistory.clear()
        backgroundScope.launch { s.consumeLoop() }
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()

        // ACTION_STOP 入队（盖戳 acceptSeq=0）并推进代次；sessionMutex 被占用，Stop 尚未执行。
        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        // 同代次新会话已被接受：acceptSeq 前进，新会话接管 flags 与运行态。
        s.acceptNewSessionForTest()
        s.stopInProgressFlag = false
        s.status = ConnectionStatus.STARTED
        s.error = null
        gate.complete(Unit)
        settleWithoutAdvancingTime()

        assertEquals("旧 Stop 不得执行 stopFlow 停掉新会话", 0, s.stopFlowRuns)
        assertEquals("旧 Stop 必须被锁内 acceptSeq 复检丢弃", 1, s.staleStopIgnoredInsideLock)
        assertTrue("新会话引擎必须仍在运行", s.engineRunning)
        assertTrue("新会话 TUN 必须保持", s.tunOpen)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertFalse("旧 Stop 不得写 STOPPED", s.statusHistory.contains(ConnectionStatus.STOPPED))
    }

    /**
     * 1.0.16 第十一轮追加审计：自动重试耗尽写状态前必须验 acceptSeq——
     * 同代次下新会话已被接受（acceptSeq 前进）时，重试耗尽不得覆盖新会话状态/错误。
     */
    @Test
    fun stopAutoRetryExhaustedDoesNotOverwriteWhenNewSessionAcceptedAtSameGeneration() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope)
        s.seedRunning()
        s.engineStopFails = true
        backgroundScope.launch { s.consumeLoop() }

        s.onActionStop(startId = 1)
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopRetryScheduled)

        advanceTimeBy(StopFlowRetryPolicy.delayMsForAttempt(1) + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopRetryRuns)

        // 最后一次重试完成后、耗尽写状态前：同代次新会话被接受（acceptSeq 前进）。
        s.stopRetryExhaustedHook = {
            s.acceptNewSessionForTest()
            s.status = ConnectionStatus.STOPPED
            s.error = null
        }
        advanceTimeBy(StopFlowRetryPolicy.delayMsForAttempt(2) + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(StopFlowRetryPolicy.MAX_AUTO_RETRIES, s.stopRetryRuns)
        assertEquals(1, s.stopRetryExhausted)
        assertEquals("新会话已接受：重试耗尽不得覆盖状态", ConnectionStatus.STOPPED, s.status)
        assertNull("新会话已接受：重试耗尽不得写错误", s.error)
        assertTrue("新会话运行态不得被重试耗尽触碰", s.engineRunning && s.tunOpen)
    }

    /**
     * 1.0.16 第十一轮追加审计：看门狗逐条处理过期命令；单条处理抛错只上报 onError，
     * 不得丢掉同批其余过期命令（整批出队后 forEach 抛错会丢命令）。
     */
    @Test
    fun queueDeadlineWatcherProcessesRemainingExpiredCommandsAfterOneHandlerThrows() = runTest {
        val queue = SessionControlQueue(nowMs = { testScheduler.currentTime })
        val processed = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        val watcher = QueueDeadlineWatcher(
            scope = backgroundScope,
            queue = queue,
            onExpired = { expired ->
                if (expired.command.source == "ACTION_STOP") {
                    throw IllegalStateException("handler boom")
                }
                processed += expired.command.source
            },
            onError = { errors += it },
        )
        assertTrue(
            queue.submit(
                SessionControlCommand.Stop(
                    source = "ACTION_STOP",
                    stopGeneration = 1L,
                    userStop = true,
                    stopStartId = 1,
                ),
            ),
        )
        assertTrue(
            queue.submit(
                SessionControlCommand.Start(source = "ACTION_START", requestGeneration = 1L, startId = 2),
            ),
        )
        assertTrue(
            queue.submit(
                SessionControlCommand.Reload(source = "ACTION_RELOAD", requestGeneration = 1L, startId = 3),
            ),
        )
        assertTrue(watcher.ensure())
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(listOf("ACTION_START", "ACTION_RELOAD"), processed)
        assertEquals(1, errors.size)
        assertTrue(errors.single() is IllegalStateException)
        assertTrue("同批过期命令必须全部出队", queue.pendingSnapshot().isEmpty())
        assertFalse("队列清空后看门狗应退出", watcher.isActive())
    }

    // ======================= 1.0.16 第十一轮追加测试：finalizer 代次/acceptSeq 守卫 + 总预算硬上限 =======================

    /**
     * 1.0.16 第十一轮追加审计：finalizer 所属会话代次已前进（期间新停止/新会话推进 generation）时，
     * 过期 finalizer 不得写 ServiceState、不得执行旧 Stop、不得重派 pending START、不得清 user-stop marker。
     */
    @Test
    fun staleFinalizerByGenerationDoesNotWriteStateStopRedispatchOrClearMarker() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.userStopMarker = true
        val finalizeGeneration = s.generation.current()
        val finalizeAcceptSeq = s.acceptSeqForTest()
        // finalizer 捕获后新会话/新停止推进代次：finalizer 过期。
        val newGeneration = s.generation.next()

        val staleStop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = finalizeGeneration,
            userStop = true,
            stopStartId = 1,
            postErrorMessage = "旧停止错误",
            acceptSeqAtSubmit = finalizeAcceptSeq,
        )
        val pendingStart = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = newGeneration,
            startId = 2,
            userInitiated = true,
        )
        val r = s.runFinalizerForTest(
            finalizeGeneration = finalizeGeneration,
            finalizeAcceptSeq = finalizeAcceptSeq,
            pendingStops = listOf(staleStop),
            pendingStarts = listOf(pendingStart),
        )

        assertEquals("过期 finalizer 不得执行旧 Stop", 0, r.stopExecuted)
        assertEquals("过期 finalizer 不得写 ServiceState", 0, r.stateWrites)
        assertEquals("过期 finalizer 不得重派 pending START", 0, r.startsRedispatched)
        assertFalse("过期 finalizer 不得清 user-stop marker", r.markerCleared)
        assertEquals(0, r.guardConfirmCalls)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull("过期 finalizer 不得写 error", s.error)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertEquals("不得停引擎", 0, s.engineStopCalls)
        assertEquals("不得调 stopSelf", emptyList<Int?>(), s.stopSelfCalls)
        assertTrue("user-stop marker 必须保留", s.userStopMarker)
    }

    /**
     * 1.0.16 第十一轮追加审计：同代次下新会话被接受（acceptSeq 前进，START 不推进 generation）时，
     * 旧 finalizer 同样过期：不得停/写新会话、不得重派 START、不得清 marker。
     */
    @Test
    fun staleFinalizerByAcceptSeqDoesNotTouchNewSession() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.userStopMarker = true
        val finalizeGeneration = s.generation.current()
        val finalizeAcceptSeq = s.acceptSeqForTest()
        // 同代次新会话被接受：generation 不变，acceptSeq 前进。
        s.acceptNewSessionForTest()

        val staleStop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = finalizeGeneration,
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = finalizeAcceptSeq,
        )
        val pendingStart = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = finalizeGeneration,
            startId = 2,
            userInitiated = true,
        )
        val r = s.runFinalizerForTest(
            finalizeGeneration = finalizeGeneration,
            finalizeAcceptSeq = finalizeAcceptSeq,
            pendingStops = listOf(staleStop),
            pendingStarts = listOf(pendingStart),
        )

        assertEquals(0, r.stopExecuted)
        assertEquals(0, r.stateWrites)
        assertEquals(0, r.startsRedispatched)
        assertFalse(r.markerCleared)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertEquals(0, s.engineStopCalls)
        assertTrue("同代次新会话被接受后 marker 不得被旧 finalizer 清掉", s.userStopMarker)
        assertTrue(s.logs.any { it.contains("stale onDestroy finalize step skipped") })
    }

    /**
     * 1.0.16 第十一轮追加审计：finalizer 执行到一半时新会话被接受（acceptSeq 前进）——
     * 已开始的旧 Stop 可以完成，但后续的状态写入/重派 START/清 marker 必须全部被拦截。
     */
    @Test
    fun finalizerBecomesStaleMidwaySkipsRemainingSideEffects() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.userStopMarker = true
        val finalizeGeneration = s.generation.current()
        val finalizeAcceptSeq = s.acceptSeqForTest()
        val stop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = finalizeGeneration,
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = finalizeAcceptSeq,
        )
        val pendingStart = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = finalizeGeneration,
            startId = 2,
            userInitiated = true,
        )
        var advanced = false
        val r = s.runFinalizerForTest(
            finalizeGeneration = finalizeGeneration,
            finalizeAcceptSeq = finalizeAcceptSeq,
            pendingStops = listOf(stop),
            pendingStarts = listOf(pendingStart),
            onBeforeStep = { stage ->
                if (stage == "writeState" && !advanced) {
                    advanced = true
                    // 旧 Stop 已执行，但在写状态前同代次新会话被接受（acceptSeq 前进）。
                    s.acceptNewSessionForTest()
                }
            },
        )

        assertEquals("第一步时 finalizer 仍有效，旧 Stop 可执行一次", 1, r.stopExecuted)
        assertEquals("写状态前已过期 → 不得写 ServiceState", 0, r.stateWrites)
        assertEquals("过期后不得重派 pending START", 0, r.startsRedispatched)
        assertFalse("过期后不得清 user-stop marker", r.markerCleared)
        assertEquals(0, r.guardConfirmCalls)
        assertTrue(s.userStopMarker)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertTrue(s.logs.any { it.contains("stage=writeState") })
    }

    /**
     * 1.0.16 第十一轮追加审计：FINALIZE_BUDGET_MS 是累计硬上限。
     * 1.0.16 第十二轮：硬预算必须真截断全部步骤——预算耗尽后不得 closeTun、状态写入、
     * 清 marker（不只是跳过等待步骤）。
     * 1.0.16 修正轮：预算耗尽不得吞掉排队 START——START 仍必须重派（只受会话归属约束）。
     */
    @Test
    fun finalizerBudgetHardCapSkipsWaitingStepsAfterExhaustion() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.userStopMarker = true
        val finalizeGeneration = s.generation.current()
        val finalizeAcceptSeq = s.acceptSeqForTest()
        val stop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = finalizeGeneration,
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = finalizeAcceptSeq,
        )
        val pendingStart = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = finalizeGeneration,
            startId = 2,
            userInitiated = true,
        )
        var now = 0L
        val r = s.runFinalizerForTest(
            finalizeGeneration = finalizeGeneration,
            finalizeAcceptSeq = finalizeAcceptSeq,
            pendingStops = listOf(stop),
            pendingStarts = listOf(pendingStart),
            budgetMs = 100L,
            nowMs = { now },
            onBeforeStep = { stage ->
                // 进入第一步前预算已被前面的等待耗尽。
                if (stage == "pendingStop") now = 100L
            },
        )

        assertEquals("预算耗尽不得再执行排空 STOP", 0, r.stopExecuted)
        assertEquals("预算耗尽不得 closeTun", 0, r.tunClosed)
        assertEquals("预算耗尽不得写状态（硬上限截断全部步骤）", 0, r.stateWrites)
        assertEquals("预算耗尽不得再做守卫确认等待", 0, r.guardConfirmCalls)
        assertEquals("预算耗尽不得吞掉排队 START（仍必须重派）", 1, r.startsRedispatched)
        assertFalse("预算耗尽不得清 user-stop marker", r.markerCleared)
        assertEquals("预算耗尽后状态保持原样，不得被 finalizer 改写", ConnectionStatus.STARTED, s.status)
        assertTrue("预算耗尽不得关闭 TUN", s.tunOpen)
        assertTrue(s.userStopMarker)
        assertTrue(s.logs.any { it.contains("预算耗尽") })
    }

    /**
     * 1.0.16 第十二轮追加审计 (a)：onDestroy finalizer 排空 StopRequested（stopGeneration == null）时
     * 不得推进代次（否则把自己判成 stale，后续 staleAbort 吞掉守卫确认/引擎收尾/尾随 START 重派）；
     * 排在其后的 START 仍必须按终态一致性重派。
     */
    @Test
    fun finalizerDrainedStopRequestedDoesNotAdvanceGenerationAndRedispatchesTrailingStart() = runTest {
        val s = FakeSession()
        s.seedRunning()
        s.userStopMarker = true
        val finalizeGeneration = s.generation.current()
        val finalizeAcceptSeq = s.acceptSeqForTest()
        val engine = s.currentEngine
        val stopRequested = SessionControlCommand.Stop(
            source = "EngineEvent.StopRequested",
            stopGeneration = null,
            userStop = false,
            stopStartId = 1,
            expectedEngine = engine,
            expectedGeneration = finalizeGeneration,
            expectedEngineGeneration = engine?.generation,
            acceptSeqAtSubmit = finalizeAcceptSeq,
        )
        val trailingStart = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = finalizeGeneration,
            startId = 2,
            userInitiated = true,
        )

        val r = s.runFinalizerForTest(
            finalizeGeneration = finalizeGeneration,
            finalizeAcceptSeq = finalizeAcceptSeq,
            pendingStops = listOf(stopRequested),
            pendingStarts = listOf(trailingStart),
        )

        assertEquals("排空 StopRequested 不得推进会话代次", finalizeGeneration, s.generation.current())
        assertEquals("排空 StopRequested 仍必须真正执行停止", 1, r.stopExecuted)
        assertEquals("finalizer 未 stale：尾随 START 不得被吞", 1, r.startsRedispatched)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertFalse(
            "不得出现 finalizer 自我 stale 跳过日志",
            s.logs.any { it.contains("stale onDestroy finalize step skipped") },
        )
    }

    /**
     * 1.0.16 第十二轮追加审计 (c)：硬预算耗尽后不得 closeTun/写状态；
     * 且步骤的 isCurrent 校验与动作必须同一步完成（新会话接受后不得再 closeTun/写状态/重派）。
     * 1.0.16 修正轮：预算耗尽不得吞掉排队 START（仍重派），只有 stale（新会话已接受/新代次）才不得重派。
     */
    @Test
    fun finalizerCloseTunStateWriteAndRedispatchAreGatedByBudgetAndCurrentSession() = runTest {
        // 1) 预算在 closeTun 前耗尽：closeTun / 状态写入 / 重派 START / 清 marker 全部跳过。
        val budgetExhausted = FakeSession()
        budgetExhausted.seedRunning()
        budgetExhausted.userStopMarker = true
        val gen1 = budgetExhausted.generation.current()
        val seq1 = budgetExhausted.acceptSeqForTest()
        val start1 = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = gen1,
            startId = 2,
            userInitiated = true,
        )
        var now = 0L
        val r1 = budgetExhausted.runFinalizerForTest(
            finalizeGeneration = gen1,
            finalizeAcceptSeq = seq1,
            pendingStarts = listOf(start1),
            budgetMs = 100L,
            nowMs = { now },
            onBeforeStep = { stage ->
                if (stage == "closeTun") now = 100L
            },
        )
        assertEquals("预算耗尽不得 closeTun", 0, r1.tunClosed)
        assertTrue("预算耗尽不得关闭 TUN", budgetExhausted.tunOpen)
        assertEquals("预算耗尽不得写状态", 0, r1.stateWrites)
        assertEquals(ConnectionStatus.STARTED, budgetExhausted.status)
        assertEquals("预算耗尽不得吞掉排队 START（仍必须重派）", 1, r1.startsRedispatched)
        assertFalse("预算耗尽不得清 marker", r1.markerCleared)
        assertTrue(budgetExhausted.logs.any { it.contains("预算耗尽") })

        // 2) closeTun 前新会话已被接受（acceptSeq 前进）：finalizer 过期，不得 closeTun/写状态/重派。
        val stale = FakeSession()
        stale.seedRunning()
        stale.userStopMarker = true
        val gen2 = stale.generation.current()
        val seq2 = stale.acceptSeqForTest()
        val start2 = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = gen2,
            startId = 3,
            userInitiated = true,
        )
        val r2 = stale.runFinalizerForTest(
            finalizeGeneration = gen2,
            finalizeAcceptSeq = seq2,
            pendingStarts = listOf(start2),
            onBeforeStep = { stage ->
                if (stage == "closeTun") stale.acceptNewSessionForTest()
            },
        )
        assertEquals("同代次新会话已接受：不得 closeTun", 0, r2.tunClosed)
        assertTrue("新会话 TUN 不得被旧 finalizer 关闭", stale.tunOpen)
        assertEquals("过期 finalizer 不得写状态", 0, r2.stateWrites)
        assertEquals(ConnectionStatus.STARTED, stale.status)
        assertEquals("过期 finalizer 不得重派 START", 0, r2.startsRedispatched)
        assertFalse("过期 finalizer 不得清 marker", r2.markerCleared)
        assertTrue(stale.logs.any { it.contains("stale onDestroy finalize step skipped") })
    }

    /**
     * 1.0.16 第十一轮追加审计：排空 STOP 的 stopFlow 清理等待必须按传入的剩余总预算截断，
     * 不能固定等满 STOPFLOW_CLEANUP_TIMEOUT_MS（否则多步相加突破 FINALIZE_BUDGET_MS）。
     */
    @Test
    fun stopFlowCleanupWaitIsTruncatedByRemainingBudget() = runTest {
        val s = FakeSession(nowMs = { testScheduler.currentTime })
        s.seedRunning()
        s.engineStopHangs = true
        val stopGeneration = s.generation.next()
        var outcome: StopFlowOutcome? = null
        val job = launch {
            outcome = s.stopFlow.runDetailed(
                stopGeneration = stopGeneration,
                userStop = false,
                stopSelf = true,
                stopStartId = 1,
                autoScheduleRetry = false,
                budgetMs = 50L,
            )
        }
        runCurrent()
        // 50ms 预算内 cleanup 仍挂起：不得提前报停止完成。
        advanceTimeBy(49)
        runCurrent()
        assertNull("预算未耗尽前 stopFlow 不应结束", outcome)
        // 预算耗尽：按未确认停止收尾（保留待停引擎/TUN；内层 commit 被预算复检拦截），远早于固定 2000ms 超时。
        advanceTimeBy(2)
        runCurrent()
        job.join()
        assertNotNull(outcome)
        assertFalse("预算截断后 engine.stop 按未确认处理", outcome!!.engineStopOk)
        assertTrue(outcome!!.retryRequired)
        // 1.0.16 第十三轮：预算耗尽后内层 commitEngineStopFailed 也不得执行（不写状态/error）。
        assertEquals(
            "预算耗尽后内层 commitEngineStopFailed 不得写状态",
            ConnectionStatus.STOPPING,
            s.status,
        )
        assertNull("预算耗尽后不得回写 error", s.error)
        assertEquals("预算耗尽后不得 stopForeground", 0, s.foregroundStops)
        assertEquals("预算耗尽后不得调 stopSelf", emptyList<Int?>(), s.stopSelfCalls)
        assertNotNull("必须保留待停引擎供下次重试", s.pendingStopEngine)
        assertTrue("引擎未确认停止时不得关闭 TUN（无直连窗口）", s.tunOpen)
        assertFalse("不得谎报 STOPPED", s.statusHistory.contains(ConnectionStatus.STOPPED))
        assertFalse("不得写 FAILED（内层副作用须经预算复检）", s.statusHistory.contains(ConnectionStatus.FAILED))
    }

    /**
     * 1.0.16 第十三轮追加审计：stopFlow 入口预算已耗尽时，连 beginStop/标记/代次推进等内层副作用
     * 都不得执行（保持原状态、不碰引擎/TUN、不写 error）。
     */
    @Test
    fun stopFlowWithZeroBudgetAtEntryWritesNothing() = runTest {
        val s = FakeSession()
        s.seedRunning()
        val stopGeneration = s.generation.next()
        val outcome = s.stopFlow.runDetailed(
            stopGeneration = stopGeneration,
            userStop = true,
            stopSelf = true,
            stopStartId = 1,
            autoScheduleRetry = false,
            budgetMs = 0L,
        )

        assertFalse("预算为 0 时 stopFlow 不得声称已处理", outcome.handled)
        assertTrue(outcome.retryRequired)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertEquals("预算为 0 不得停引擎", 0, s.engineStopCalls)
        assertTrue(s.tunOpen)
        assertEquals(0, s.guardStopCalls)
        assertEquals(emptyList<Int?>(), s.stopSelfCalls)
        assertTrue(s.logs.any { it.contains("预算耗尽") })
    }

    /**
     * 1.0.16 第十三轮追加审计：守卫停止确认在预算内返回但自身耗尽了剩余预算时，
     * commitGuardStillBlocking 不得执行（不写 FAILED/error），也不得再调度自动重试。
     * 1.0.16 修正轮：守卫未确认消失时绝不写 STOPPED（即使引擎已确认停止）。
     */
    @Test
    fun stopFlowBudgetExhaustedInsideGuardStopSkipsFailureStateWriteAndRetry() = runTest {
        val s = FakeSession(
            cleanupScope = backgroundScope,
            nowMs = { testScheduler.currentTime },
        )
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.guardStopSucceeds = false
        s.guardStopDelayMs = 60L
        val stopGeneration = s.generation.next()
        var outcome: StopFlowOutcome? = null
        val job = launch {
            outcome = s.stopFlow.runDetailed(
                stopGeneration = stopGeneration,
                userStop = true,
                stopSelf = true,
                stopStartId = 1,
                budgetMs = 50L,
            )
        }
        advanceTimeBy(61L)
        runCurrent()
        job.join()

        assertNotNull(outcome)
        assertFalse("守卫未确认 → retryRequired", outcome!!.guardConfirmed)
        assertTrue(outcome!!.retryRequired)
        // 1.0.16 修正轮：守卫确认耗尽预算未确认消失 → 绝不假 STOPPED（保持 STOPPING，不写 STOPPED）；
        // 预算耗尽后也不得再写守卫错误 / FAILED 状态。
        assertEquals(ConnectionStatus.STOPPING, s.status)
        assertNull("预算耗尽后不得回写守卫错误", s.error)
        assertFalse("不得写 FAILED", s.statusHistory.contains(ConnectionStatus.FAILED))
        assertFalse("守卫未确认消失时不得写 STOPPED", s.statusHistory.contains(ConnectionStatus.STOPPED))
        assertEquals("预算耗尽后不得调度自动重试", 0, s.stopRetryScheduled)
        assertEquals("预算耗尽后不得 stopSelf", emptyList<Int?>(), s.stopSelfCalls)
    }

    /**
     * 1.0.16 修正轮：SessionStopFlow 必须先停守卫并确认消失，确认后才写 STOPPED。
     * 引擎停成功但守卫仍阻断/未确认 → 写 FAILED（不出现假 STOPPED）。
     */
    @Test
    fun stopFlowGuardUnconfirmedWritesFailedNotStopped() = runTest {
        val s = FakeSession(cleanupScope = backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.guardStopSucceeds = false
        s.statusHistory.clear()
        val stopGeneration = s.generation.next()
        val outcome = s.stopFlow.runDetailed(
            stopGeneration = stopGeneration,
            userStop = true,
            stopSelf = true,
            stopStartId = 1,
            budgetMs = Long.MAX_VALUE,
        )
        assertTrue("引擎已确认停止", outcome.engineStopOk)
        assertFalse("守卫未确认 → guardConfirmed=false", outcome.guardConfirmed)
        assertTrue(outcome.retryRequired)
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertFalse("守卫未确认消失时不得写假 STOPPED", s.statusHistory.contains(ConnectionStatus.STOPPED))
        assertNotNull("守卫错误必须回写", s.error)
    }

    /**
     * 1.0.16 第十一轮追加审计：onDestroy 已写 FAILED(service-destroyed) 终态时，
     * 队列里 pending 的 restore START 不得再重派（否则新实例重新写 STARTING 复活自动恢复）；
     * 若允许重派，必须原样保留 restore / target / requestToken / userInitiated。
     */
    @Test
    fun destroyDrainNeverRedispatchesRestoreStartAfterFailedTerminal() = runTest {
        val s = FakeSession()
        s.seedRunning()
        backgroundScope.launch { s.consumeLoop() }
        s.onActionStop(startId = 1)
        settleScheduler()
        assertEquals(ConnectionStatus.STOPPED, s.status)

        val restoreStart = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = s.generation.current(),
            startId = 2,
            userInitiated = false,
            restore = true,
            restoreTarget = "xray",
            restartGeneration = "1000-42",
        )
        val plan = SessionDestroyDrainPolicy.plan(listOf(restoreStart))
        val redispatched = plan
            .filterIsInstance<SessionDestroyDrainAction.RedispatchStart>()
            .map { it.command }
        assertEquals(1, redispatched.size)
        val command = redispatched.single()
        assertTrue(command.restore)
        assertEquals("xray", command.restoreTarget)
        assertEquals("1000-42", command.restartGeneration)
        assertFalse(command.userInitiated)

        assertFalse(
            "destroy 已写 FAILED 终态：restore START 不得重派复活自动恢复",
            SessionDestroyDrainPolicy.shouldRedispatchStartAfterDestroy(
                command,
                restoreTerminalWritten = true,
            ),
        )
        assertTrue(
            "未写 restore 终态时重派必须保留全部 restore extra",
            SessionDestroyDrainPolicy.shouldRedispatchStartAfterDestroy(
                command,
                restoreTerminalWritten = false,
            ),
        )
    }
}
