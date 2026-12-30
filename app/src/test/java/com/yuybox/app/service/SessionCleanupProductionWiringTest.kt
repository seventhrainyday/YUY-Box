package com.yuybox.app.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * 1.0.16 第十轮/第十一轮追加审计：cleanup revive 真集成测试（驱动生产本体，不复制生产逻辑）。
 *
 * 第十一轮起，本测试直接驱动生产实现（生产与测试共用同一份代码）：
 * - 控制命令盖戳 + 入队：生产 [ControlCommandStampGate]；
 * - 控制命令：生产 [SessionControlQueue]（FIFO 单消费者）；
 * - 停止超时/队列拒绝收尾：生产 [StopTimeoutFinalizer]；
 * - 停止执行体：生产 [SessionStopFlow]（真实停引擎/TUN/守卫、stopSelf、状态终态）；
 * - 延迟清理调度/执行：生产 [DelayedStopCleanupDriver] + [DelayedCleanupSlot]；
 * - START/停止入口判定：生产 [SessionGatePolicy] / [StopTimeoutPolicy] / [StopLockWaitPolicy] /
 *   [StopRequestPolicy.staleAcceptSeqReason]；
 * - 延迟清理跳过判定：生产 [StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq] /
 *   [StopTimeoutRecoveryPolicy.mustSkipHealthyStarted] / [hasResidual]；
 * - onDestroy finalizer 守卫：生产 [FinalizeDestroyGuard] / [FinalizeDestroyPolicy]。
 *
 * 测试里的 [ProductionWiredSession] 只保留 Android 侧最小桩（引擎/TUN/守卫/状态写入），
 * 不再复刻超时判定、延迟清理调度、停止收尾等逻辑。
 *
 * 覆盖：
 * 1. 停止超时 → 延迟清理尚未执行 → 用户真 START 成功 → 延迟清理被取消/跳过，绝不停新会话；
 * 2. 同会话（acceptSeq 相等）即使状态是健康 STARTED，也不得被 healthy-skip 吞掉，必须真正执行停止；
 * 3. 延迟清理等锁失败有界重试/耗尽写 FAILED（同会话不保留 STARTED）；
 * 4. Stop 执行前 acceptSeq 复检（同代次新会话已接受 → 旧 Stop 被丢弃）；
 * 5. 看门狗按每条命令自己的入队时间逐条过期；
 * 6. finalizer 代次/acceptSeq 守卫 + 总预算硬上限拦截过期状态写入。
 */
class SessionCleanupProductionWiringTest {

    private suspend fun TestScope.settleScheduler() {
        repeat(5) {
            yield()
            advanceUntilIdle()
        }
        runCurrent()
    }

    private suspend fun TestScope.settleWithoutAdvancingTime() {
        repeat(5) {
            yield()
            runCurrent()
        }
    }

    private class FakeEngine {
        var generation: Long = 1L
    }

    /**
     * 最小服务环境：只保存状态/引擎/TUN/守卫与锁；所有会话决策都调用生产驱动器/策略/执行体。
     */
    private class ProductionWiredSession(
        private val cleanupScope: CoroutineScope,
        nowMs: () -> Long,
    ) : SessionStopFlow.Effects {
        val generation = SessionGeneration(1L)
        val queue = SessionControlQueue(nowMs = nowMs)
        // 1.0.16 第十三轮：stopFlow 与测试虚拟时钟共用 nowMs（内层预算门禁可确定性验证）。
        val stopFlow = SessionStopFlow(generation, this, nowMs)
        val sessionMutex = Mutex()
        val cleanupSlot = DelayedCleanupSlot()
        private val controlStateLock = Any()

        var status = ConnectionStatus.STOPPED
        var error: String? = null
        var currentEngine: FakeEngine? = null
        var engineRunning = false
        var tunOpen = false
        var guardBlocking = false
        var guardAlive = false
        var guardStopSucceeds = true
        /** 1.0.16 第十三轮：cleanup 自身耗时（模拟预算在 cleanup 内耗尽）。 */
        var cleanupDelayMs = 0L
        var userStopMarker = false
        var engineStopConfirmed = true

        var stopInProgressFlag = false
        var stoppingFlag = false
        var acceptSeq = 0L
        var latestStartCommandId = 0
        var persistedGeneration = 0L
        /** 对应生产 controlCommandStampGate：盖戳与入队在同一把控制状态锁内原子完成。 */
        val stampGate = ControlCommandStampGate(
            lock = controlStateLock,
            acceptSeq = { acceptSeq },
            enqueue = { queue.submit(it) },
        )
        /** 1.0.16 收尾轮：测试与生产共用同一个守卫接管原子门（生产实现，不复制逻辑）。 */
        private val guardTakeoverGate = GuardTakeoverGate(
            lock = controlStateLock,
            currentGeneration = { generation.current() },
            currentAcceptSeq = { acceptSeq },
            attemptStarted = { token, gen, seq -> guardTakeoverAttempts.begin(token, gen, seq) },
            attemptFinished = { token -> guardTakeoverAttempts.finish(token) },
        )

        var engineStartCalls = 0
        var engineStopCalls = 0
        var tunCloseCalls = 0
        var guardStopCalls = 0
        var stopFlowRuns = 0
        var stopLockTimeouts = 0
        var staleStopTimeouts = 0
        var delayedCleanupScheduled = 0
        var delayedCleanupRuns = 0
        var delayedCleanupSkips = 0
        var delayedCleanupAcceptSeqSkips = 0
        var delayedCleanupLockFailures = 0
        var delayedCleanupExhausted = 0
        /** 1.0.16 第十二轮：清理轮次重试/守卫接管/耗尽写 FAILED 前并发注入点。 */
        var delayedCleanupRoundRetries = 0
        var delayedCleanupGuardTakeovers = 0
        var delayedCleanupGuardTakeoverConfirmed = 0
        var guardTakeoverSucceeds = true
        /** 1.0.16 收尾轮：生产 [GuardTakeoverGate] 的启动/回滚计数与并发注入点。 */
        var guardTakeoverStarts = 0
        var guardTakeoverRollbacks = 0
        /** 1.0.16 修正轮：守卫所有权/迟到建立/onRevoke 自推进模拟。 */
        var guardOwnerToken: String? = null
        val guardRevokedTokens = mutableSetOf<String>()
        val guardStartTokens = mutableListOf<String>()
        val guardRollbackTokens = mutableListOf<String>()
        var guardRollbackSucceeds = true
        var guardDeferEstablish = false
        var pendingLateGuardToken: String? = null
        var guardLateStartBlocked = 0
        private val guardTakeoverAttempts = GuardTakeoverAttempts()
        private var tunIdentity: Any? = Any()
        private var takeoverTunIdentity: Any? = null
        var guardTakeoverInProgressFlag = false
        var onRevokeDuringTakeoverCalls = 0
        var beforeGuardTakeoverCheckHook: (() -> Unit)? = null
        var duringGuardTakeoverStartHook: (() -> Unit)? = null
        var beforeExhaustedWriteHook: (() -> Unit)? = null
        val stopSelfCalls = mutableListOf<Int?>()
        val logs = mutableListOf<String>()

        val stopTimeoutFinalizer = StopTimeoutFinalizer(object : StopTimeoutFinalizer.Host {
            override fun <T> withControlStateLock(block: () -> T): T = synchronized(controlStateLock, block)
            override fun currentGeneration(): Long = generation.current()
            override fun currentAcceptSeq(): Long = acceptSeq
            override fun advanceGeneration(): Long = generation.next().also { persistedGeneration = it }
            override fun currentStatus(): ConnectionStatus = status
            override fun setStatus(status: ConnectionStatus) { this@ProductionWiredSession.status = status }
            override fun setError(message: String) { error = message }
            override fun setStopInProgress(value: Boolean) { stopInProgressFlag = value }
            override fun setStopping(value: Boolean) { stoppingFlag = value }
            override fun log(level: Int, message: String) { logs += message }
            override fun notifyStatus() = Unit
            override fun stopCommandStaleReason(command: SessionControlCommand.Stop): String? = stopReason(command)
        })

        private val cleanupListener = object : DelayedStopCleanupDriver.Listener {
            override fun onScheduled() { delayedCleanupScheduled++ }
            override fun onSkipped(staleByAcceptSeq: Boolean, insideLock: Boolean) {
                delayedCleanupSkips++
                if (staleByAcceptSeq) delayedCleanupAcceptSeqSkips++
            }
            override fun onLockFailure(attempt: Int) { delayedCleanupLockFailures++ }
            override fun onRun() { delayedCleanupRuns++ }
            override fun onRoundRetry(completedRounds: Int) { delayedCleanupRoundRetries++ }
            override fun onRescue(guardTakeoverConfirmed: Boolean) {
                delayedCleanupGuardTakeovers++
                if (guardTakeoverConfirmed) delayedCleanupGuardTakeoverConfirmed++
            }
            override fun onExhausted(supersededByNewSession: Boolean) { delayedCleanupExhausted++ }
        }

        val delayedCleanup = DelayedStopCleanupDriver(
            scope = cleanupScope,
            slot = cleanupSlot,
            host = object : DelayedStopCleanupDriver.Host {
                override fun <T> withControlStateLock(block: () -> T): T = synchronized(controlStateLock, block)
                override fun currentGeneration(): Long = generation.current()
                override fun currentAcceptSeq(): Long = acceptSeq
                override fun currentStatus(): ConnectionStatus = status
                override fun isStopInProgress(): Boolean = stopInProgressFlag
                override fun hasEngine(): Boolean = currentEngine != null
                override fun hasResidual(): Boolean = StopTimeoutRecoveryPolicy.hasResidual(
                    enginePresent = currentEngine != null || engineRunning,
                    tunPresent = tunOpen,
                    guardBlocking = guardBlocking,
                    guardAlive = guardAlive,
                )
                override suspend fun acquireSessionMutex(timeoutMs: Long): Boolean =
                    StopLockWaitPolicy.acquireWithin(sessionMutex, timeoutMs)
                override fun releaseSessionMutex() { sessionMutex.unlock() }
                override suspend fun runStopFlow(
                    stopGeneration: Long,
                    userStop: Boolean,
                    stopSelf: Boolean,
                    stopStartId: Int?,
                ): Boolean = stopFlow.run(
                    stopGeneration = stopGeneration,
                    userStop = StopIntentPolicy.effectiveUserStop(userStop, userStopMarker),
                    stopSelf = stopSelf,
                    stopStartId = stopStartId,
                )
                override fun setEngineStopConfirmed(confirmed: Boolean) {
                    engineStopConfirmed = confirmed
                }
                override fun setStatus(status: ConnectionStatus) { this@ProductionWiredSession.status = status }
                override fun setError(message: String) { error = message }
                override fun log(level: Int, message: String) { logs += message }
                override fun notifyStatus() = Unit
                override fun attemptGuardTakeover(timeoutGeneration: Long, acceptSeqAtSchedule: Long): Boolean {
                    beforeGuardTakeoverCheckHook?.invoke()
                    guardTakeoverInProgressFlag = true
                    try {
                        return guardTakeoverGate.takeover(
                            expectedGeneration = timeoutGeneration,
                            expectedAcceptSeq = acceptSeqAtSchedule,
                            startGuard = { ownershipToken ->
                                takeoverTunIdentity = tunIdentity
                                guardTakeoverStarts++
                                guardStartTokens += ownershipToken
                                when {
                                    // 生产 START 会由守卫主线程接受本次 token。
                                    guardBlocking -> {
                                        guardOwnerToken = ownershipToken
                                        duringGuardTakeoverStartHook?.invoke()
                                        true
                                    }
                                    !guardTakeoverSucceeds -> {
                                        duringGuardTakeoverStartHook?.invoke()
                                        false
                                    }
                                    guardDeferEstablish -> {
                                        // 本次启动尚未建立 TUN；回滚判定后才迟到处理该启动。
                                        // 生产在 onStartCommand 已记录 owner marker（先于 establish）。
                                        pendingLateGuardToken = ownershipToken
                                        guardOwnerToken = ownershipToken
                                        duringGuardTakeoverStartHook?.invoke()
                                        false
                                    }
                                    else -> {
                                        guardBlocking = true
                                        guardAlive = true
                                        guardOwnerToken = ownershipToken
                                        duringGuardTakeoverStartHook?.invoke()
                                        true
                                    }
                                }
                            },
                            rollbackGuard = { ownershipToken ->
                                guardTakeoverRollbacks++
                                guardRollbackTokens += ownershipToken
                                guardRevokedTokens += ownershipToken
                                if (!userStopMarker && !GuardTakeoverPolicy.replacementTunConfirmed(takeoverTunIdentity, tunIdentity)) {
                                    GuardTakeoverRollbackResult.KEPT_BLOCKING
                                } else if (!guardRollbackSucceeds) {
                                    GuardTakeoverRollbackResult.FAILED
                                } else if (GuardTakeoverOwnershipPolicy.ownsGuard(
                                    ownershipToken,
                                    guardOwnerToken,
                                )) {
                                    guardBlocking = false
                                    guardAlive = false
                                    guardOwnerToken = null
                                    GuardTakeoverRollbackResult.STOPPED
                                } else {
                                    // 未停止存量/其它轮次的守卫不等于回滚成功。
                                    if (guardBlocking || guardAlive) GuardTakeoverRollbackResult.KEPT_BLOCKING
                                    else GuardTakeoverRollbackResult.STOPPED
                                }
                            },
                            log = { _, message -> logs += message },
                        ) == GuardTakeoverGate.Outcome.CONFIRMED
                    } finally {
                        guardTakeoverInProgressFlag = false
                    }
                }
            },
            listener = cleanupListener,
            beforeExhaustedWrite = { beforeExhaustedWriteHook?.invoke() },
        )

        /**
         * 1.0.16 修正轮：模拟生产 onRevoke 在守卫接管/守卫存活期间的回调：
         * 不推进 generation、不写 user-stop marker，只保留 FAILED/阻断。
         */
        fun onRevokeDuringGuardTakeoverForTest() {
            onRevokeDuringTakeoverCalls++
            if (guardTakeoverAttempts.ownedAttempt(guardOwnerToken, generation.current(), acceptSeq) == null) {
                synchronized(controlStateLock) { generation.next() }
            }
        }

        /** 1.0.16 修正轮：回滚判定之后才到来的守卫建立（迟到启动）。 */
        fun lateEstablishGuardForTest() {
            val token = pendingLateGuardToken ?: return
            pendingLateGuardToken = null
            if (!GuardTakeoverOwnershipPolicy.startAllowed(token, guardRevokedTokens)) {
                // 生产 GuardVpnService.onStartCommand/establishGuard 会拒绝并 shutdown：
                // 守卫不得建立 TUN。
                guardLateStartBlocked++
                return
            }
            guardBlocking = true
            guardAlive = true
            guardOwnerToken = token
        }

        fun seedRunning(guardBlocking: Boolean = false, guardAlive: Boolean = false) {
            currentEngine = FakeEngine()
            engineRunning = true
            tunOpen = true
            status = ConnectionStatus.STARTED
            this.guardBlocking = guardBlocking
            this.guardAlive = guardAlive
            engineStopConfirmed = false
        }

        fun acceptSeqForTest(): Long = synchronized(controlStateLock) { acceptSeq }

        fun confirmReplacementTunForTest() { tunIdentity = Any() }

        fun acceptNewSessionForTest() {
            synchronized(controlStateLock) { acceptSeq++ }
        }

        fun onActionStop(startId: Int) {
            latestStartCommandId = startId
            // 与生产 ACTION_STOP 入口一致：锁内只置 stopInProgressFlag + 推进代次；stopping 由 stopFlow/超时管理。
            val stopGeneration = synchronized(controlStateLock) {
                stopInProgressFlag = true
                generation.next()
            }
            userStopMarker = true
            stampGate.submit(
                SessionControlCommand.Stop(
                    source = "ACTION_STOP",
                    stopGeneration = stopGeneration,
                    userStop = true,
                    stopStartId = startId,
                ),
            )
        }

        fun onActionStart(startId: Int) {
            latestStartCommandId = startId
            userStopMarker = false
            stampGate.submit(
                SessionControlCommand.Start(
                    source = "ACTION_START",
                    requestGeneration = generation.current(),
                    startId = startId,
                    userInitiated = true,
                ),
            )
        }

        suspend fun consumeLoop() = queue.consume { handle(it) }

        private suspend fun handle(command: SessionControlCommand) {
            when (command) {
                is SessionControlCommand.Start -> handleStart(command)
                is SessionControlCommand.Stop -> handleStop(command)
                else -> Unit
            }
        }

        fun stopReason(command: SessionControlCommand.Stop): String? =
            StopRequestPolicy.staleEventReason(
                expectedEngine = command.expectedEngine,
                currentEngine = currentEngine,
                expectedGeneration = command.expectedGeneration,
                currentGeneration = generation.current(),
                expectedEngineGeneration = command.expectedEngineGeneration,
                currentEngineGeneration = currentEngine?.generation,
            )

        suspend fun executeStopForTest(command: SessionControlCommand.Stop): Boolean = handleStop(command)

        private suspend fun handleStop(command: SessionControlCommand.Stop): Boolean {
            val stale = stopReason(command)
            if (stale != null) {
                logs += "stale stop ignored: $stale"
                return false
            }
            if (!StopLockWaitPolicy.acquireWithin(sessionMutex)) {
                stopLockTimeouts++
                when (val outcome = stopTimeoutFinalizer.apply(
                    command,
                    StopLockWaitPolicy.timeoutMessage(command.source),
                )) {
                    is StopTimeoutFinalizer.Outcome.Applied -> {
                        delayedCleanup.schedule(command, outcome.timeoutGeneration, outcome.acceptSeqAtTimeout)
                    }
                    StopTimeoutFinalizer.Outcome.StaleTimeout -> staleStopTimeouts++
                    StopTimeoutFinalizer.Outcome.StalePrecheck -> Unit
                }
                return false
            }
            try {
                val insideStale = stopReason(command)
                if (insideStale != null) {
                    logs += "inside-lock stale stop ignored: $insideStale"
                    return false
                }
                // 1.0.16 第十一轮：锁内复检 acceptSeq（同代次新会话已接受 → 旧 Stop 不得停新会话）。
                val acceptSeqStale = synchronized(controlStateLock) {
                    StopRequestPolicy.staleAcceptSeqReason(command.acceptSeqAtSubmit, acceptSeq)
                }
                if (acceptSeqStale != null) {
                    logs += "inside-lock stale stop ignored: $acceptSeqStale"
                    return false
                }
                val resolvedStopGeneration = if (command.stopGeneration == null) {
                    synchronized(controlStateLock) { generation.next().also { persistedGeneration = it } }
                } else {
                    command.stopGeneration
                }
                stopFlowRuns++
                stopFlow.run(
                    stopGeneration = resolvedStopGeneration,
                    userStop = command.userStop,
                    stopSelf = true,
                    stopStartId = command.stopStartId,
                )
                return true
            } finally {
                sessionMutex.unlock()
            }
        }

        private suspend fun handleStart(command: SessionControlCommand.Start) {
            if (!StopLockWaitPolicy.acquireWithin(sessionMutex, StopLockWaitPolicy.START_LOCK_WAIT_MS)) {
                logs += "start lock timeout"
                return
            }
            try {
                when (SessionGatePolicy.decideStart(stopInProgressFlag, command.requestGeneration, generation.current())) {
                    is SessionRequestResult.RejectedStopping -> {
                        status = ConnectionStatus.STOPPED
                        error = null
                    }
                    is SessionRequestResult.DiscardedOldGeneration -> Unit
                    is SessionRequestResult.Accepted -> {
                        if (userStopMarker) {
                            status = ConnectionStatus.STOPPED
                            return
                        }
                        // 与生产 launchSessionLocked 一致：新会话真正被接受 → 取消停止超时延迟清理。
                        cleanupSlot.cancel()
                        synchronized(controlStateLock) {
                            stopInProgressFlag = false
                            stoppingFlag = false
                            acceptSeq++
                        }
                        engineStartCalls++
                        currentEngine = FakeEngine()
                        engineRunning = true
                        tunOpen = true
                        engineStopConfirmed = false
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
            if (cleanupDelayMs > 0L) delay(cleanupDelayMs)
            val engine = currentEngine
            currentEngine = null
            if (engine != null || engineRunning) {
                engineStopCalls++
                engineRunning = false
            }
            if (tunOpen) {
                tunCloseCalls++
                tunOpen = false
            }
            engineStopConfirmed = true
            return true
        }

        override fun commitStopped() {
            status = ConnectionStatus.STOPPED
            error = null
        }

        override fun commitEngineStopFailed() {
            status = ConnectionStatus.FAILED
            error = "engine stop not confirmed"
        }

        override fun stopForeground() = Unit

        override suspend fun stopGuard(timeoutMs: Long): GuardStopEvidence {
            guardStopCalls++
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
            stopSelfCalls += stopStartId
        }

        override suspend fun cleanupStale(stopGeneration: Long, effectiveUserStop: Boolean) = Unit

        override fun log(level: Int, message: String) {
            logs += message
        }
    }

    /**
     * 停止超时 → 延迟清理尚未执行 → 用户真 START 成功 → 延迟清理被 DelayedCleanupSlot 取消/跳过，
     * 绝不停掉新会话。
     */
    @Test
    fun stopTimeoutThenRealStartCancelsPendingCleanupAndNeverStopsNewSession() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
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
        assertEquals(1, s.delayedCleanupScheduled)
        assertEquals("延迟清理此刻尚未执行", 0, s.delayedCleanupRuns)
        assertEquals(0L, s.acceptSeqForTest())

        gate.complete(Unit)
        runCurrent()
        // 用户真 START：走生产 SessionGatePolicy.decideStart；接受后取消 DelayedCleanupSlot 并递增 acceptSeq。
        s.onActionStart(startId = 2)
        settleWithoutAdvancingTime()

        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertEquals(1, s.engineStartCalls)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertFalse(s.stopInProgressFlag)
        assertEquals(2L, s.generation.current())
        assertEquals("新会话接受必须递增 acceptSeq", 1L, s.acceptSeqForTest())

        // 推进虚拟时间越过 CLEANUP_DELAY_MS：已取消的延迟清理绝不停新会话。
        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals("延迟清理不得执行", 0, s.delayedCleanupRuns)
        assertEquals("延迟清理不得停新会话引擎", 0, s.engineStopCalls)
        assertEquals("延迟清理不得关新会话 TUN", 0, s.tunCloseCalls)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
        assertEquals("新会话 acceptSeq 不得被旧清理改动", 1L, s.acceptSeqForTest())
    }

    /**
     * 延迟清理未被取消时也必须按生产 acceptSeq 判定跳过：同一代次下新会话被接受后，
     * 旧停止的延迟清理绝不能再停新会话。
     */
    @Test
    fun pendingDelayedCleanupSkipsWhenNewSessionAcceptedAtSameGeneration() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning()
        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        s.delayedCleanup.schedule(
            command = command,
            timeoutGeneration = s.generation.current(),
            acceptSeqAtSchedule = 0L,
        )
        settleWithoutAdvancingTime()
        assertEquals(1, s.delayedCleanupScheduled)

        // 同代次下新会话已被接受（acceptSeq 前进）：清理尚未到点。
        s.acceptNewSessionForTest()
        s.currentEngine = FakeEngine()
        s.engineRunning = true
        s.tunOpen = true
        s.status = ConnectionStatus.STARTED

        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        settleScheduler()

        assertEquals("acceptSeq 已前进 → 延迟清理必须跳过", 1, s.delayedCleanupSkips)
        assertEquals(1, s.delayedCleanupAcceptSeqSkips)
        assertEquals(0, s.delayedCleanupRuns)
        assertEquals("新会话引擎不得被停掉", 0, s.engineStopCalls)
        assertEquals("新会话 TUN 不得被关闭", 0, s.tunCloseCalls)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)
    }

    /**
     * 同会话（acceptSeq 相等）且状态是健康 STARTED：延迟清理不得被 healthy-skip 吞掉，
     * 必须真正执行 SessionStopFlow 停引擎/TUN/守卫。
     */
    @Test
    fun sameSessionHealthyStartedCleanupIsNotSwallowedByHealthySkipAndReallyStops() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = true, guardAlive = true)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertEquals(0L, s.acceptSeqForTest())

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        // 直接调度生产延迟清理驱动器（同代次、同 acceptSeq），模拟停止超时后已排队的清理。
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
        settleWithoutAdvancingTime()

        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        settleScheduler()

        assertEquals("同会话停止不得被 healthy-skip 吞掉", 1, s.delayedCleanupRuns)
        assertEquals("不得因健康 STARTED 跳过", 0, s.delayedCleanupSkips)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertNull(s.error)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertFalse(s.guardBlocking)
        assertFalse(s.guardAlive)
        assertTrue("必须真正停引擎", s.engineStopCalls >= 1)
        assertTrue("必须真正关 TUN", s.tunCloseCalls >= 1)
        assertTrue("必须真正停守卫", s.guardStopCalls >= 1)
        assertEquals(listOf<Int?>(1), s.stopSelfCalls)
    }

    /**
     * 同会话停止等锁超时 → 延迟清理必须真正执行停止（不是只写 FAILED/清 flags 就结束）。
     */
    @Test
    fun sameSessionStopTimeoutCleanupReallyStopsEngineTunGuard() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = true, guardAlive = true)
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
        assertEquals(0, s.delayedCleanupRuns)
        assertEquals(0L, s.acceptSeqForTest())
        // 同会话停止超时：不能保留 STARTED 假装会话正常，且必须安排延迟清理真正收尾。
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)

        gate.complete(Unit)
        runCurrent()
        advanceTimeBy(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS + 1)
        runCurrent()
        settleScheduler()

        assertEquals("同会话停止超时后必须真正执行延迟清理", 1, s.delayedCleanupRuns)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertNull(s.error)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
        assertFalse(s.guardBlocking)
        assertFalse(s.guardAlive)
        assertTrue(s.engineStopCalls >= 1)
        assertTrue(s.tunCloseCalls >= 1)
        assertTrue(s.guardStopCalls >= 1)
        assertEquals(listOf<Int?>(1), s.stopSelfCalls)
    }

    // ======================= 1.0.16 第十一轮：生产驱动器专项 =======================

    /**
     * 生产 [StopTimeoutFinalizer]：
     * - 同一会话（acceptSeq 相等）的停止超时必须写 FAILED + error 并清 flags；
     * - 同代次新会话已接受（acceptSeq 前进）→ 旧超时 stale 丢弃，不覆盖新会话；
     * - 代次已前进 → stale 丢弃；
     * - StopRequested（stopGeneration == null）在锁内推进代次并持久化。
     */
    @Test
    fun stopTimeoutFinalizerStopsSameSessionAndDiscardsStaleNewSessionOrGeneration() = runTest {
        val generation = AtomicLong(5L)
        val acceptSeq = AtomicLong(2L)
        var hostStatus = ConnectionStatus.STARTED
        var error: String? = null
        var stopInProgress = true
        var stopping = true
        var persisted = 0L
        val logs = mutableListOf<String>()
        val host = object : StopTimeoutFinalizer.Host {
            override fun <T> withControlStateLock(block: () -> T): T = synchronized(this, block)
            override fun currentGeneration(): Long = generation.get()
            override fun currentAcceptSeq(): Long = acceptSeq.get()
            override fun advanceGeneration(): Long = generation.incrementAndGet().also { persisted = it }
            override fun currentStatus(): ConnectionStatus = hostStatus
            override fun setStatus(status: ConnectionStatus) { hostStatus = status }
            override fun setError(message: String) { error = message }
            override fun setStopInProgress(value: Boolean) { stopInProgress = value }
            override fun setStopping(value: Boolean) { stopping = value }
            override fun log(level: Int, message: String) { logs += message }
            override fun notifyStatus() = Unit
            override fun stopCommandStaleReason(command: SessionControlCommand.Stop): String? = null
        }
        val finalizer = StopTimeoutFinalizer(host)

        val sameSession = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = 5L,
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = 2L,
        )
        val applied = finalizer.apply(sameSession, "timeout-message")
        assertTrue(applied is StopTimeoutFinalizer.Outcome.Applied)
        applied as StopTimeoutFinalizer.Outcome.Applied
        assertEquals(5L, applied.timeoutGeneration)
        assertEquals(2L, applied.acceptSeqAtTimeout)
        assertEquals(ConnectionStatus.FAILED, hostStatus)
        assertEquals("timeout-message", error)
        assertFalse(stopInProgress)
        assertFalse(stopping)

        // 同代次新会话已接受（acceptSeq 前进）：旧超时 stale 丢弃，不覆盖新会话。
        hostStatus = ConnectionStatus.STARTED
        error = null
        stopInProgress = true
        stopping = true
        acceptSeq.set(3L)
        val staleBySeq = finalizer.apply(sameSession, "timeout-message")
        assertEquals(StopTimeoutFinalizer.Outcome.StaleTimeout, staleBySeq)
        assertEquals(ConnectionStatus.STARTED, hostStatus)
        assertNull(error)
        assertTrue(stopInProgress)
        assertTrue(stopping)

        // 代次已前进：同样 stale 丢弃。
        generation.set(6L)
        acceptSeq.set(2L)
        val staleByGen = finalizer.apply(sameSession, "timeout-message")
        assertEquals(StopTimeoutFinalizer.Outcome.StaleTimeout, staleByGen)
        assertEquals(ConnectionStatus.STARTED, hostStatus)

        // StopRequested（stopGeneration == null）：锁内推进代次并持久化。
        generation.set(7L)
        acceptSeq.set(2L)
        val stopRequested = SessionControlCommand.Stop(
            source = "EngineEvent.StopRequested",
            stopGeneration = null,
            userStop = false,
            stopStartId = 1,
            expectedGeneration = 7L,
            acceptSeqAtSubmit = 2L,
        )
        val requested = finalizer.apply(stopRequested, "timeout-message")
        assertTrue(requested is StopTimeoutFinalizer.Outcome.Applied)
        requested as StopTimeoutFinalizer.Outcome.Applied
        assertEquals(8L, requested.timeoutGeneration)
        assertEquals(8L, generation.get())
        assertEquals(8L, persisted)
    }

    /**
     * 生产 [DelayedStopCleanupDriver]：等锁失败有界重试；重试耗尽时同一会话必须写 FAILED + 错误，
     * 不得保留 STARTED 谎报会话正常。
     */
    @Test
    fun delayedCleanupDriverRetriesLockFailuresAndExhaustsToFailedOnSameSession() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = true, guardAlive = true)
        // 长期占用 sessionMutex：延迟清理每次都等锁失败，最终耗尽。
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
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
        assertEquals("同会话重试耗尽必须写 FAILED", ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("延迟清理未完成"))
        assertTrue("引擎仍有残留，不能谎报已停止", s.engineRunning)
        assertTrue(s.guardBlocking)
        gate.complete(Unit)
        settleScheduler()
    }

    /**
     * 1.0.16 第十二轮：耗尽写 FAILED 前必须在 controlStateLock 内复检 acceptSeq。
     * 同代次新会话在耗尽写状态前被接受（acceptSeq 前进）时，不得写 FAILED/error 覆盖新会话。
     */
    @Test
    fun delayedCleanupExhaustedDoesNotWriteFailedWhenNewSessionAcceptedBeforeWrite() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.engineStopConfirmed = true
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        s.beforeExhaustedWriteHook = {
            // 模拟所有轮次耗尽后、写 FAILED 前同代次新会话被接受（generation 不变，acceptSeq 前进）。
            s.acceptNewSessionForTest()
            s.confirmReplacementTunForTest()
            s.status = ConnectionStatus.STARTED
            s.error = null
        }

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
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
        assertEquals(
            "同代次新会话已接受：不得写 FAILED",
            ConnectionStatus.STARTED,
            s.status,
        )
        assertNull("同代次新会话已接受：不得写耗尽错误", s.error)
        assertTrue("不得覆盖新会话 engineStopConfirmed", s.engineStopConfirmed)
        assertEquals("已被新会话接管：不得尝试守卫接管", 0, s.delayedCleanupGuardTakeovers)
        assertTrue(
            s.logs.any { it.contains("new session owns state") },
        )
        gate.complete(Unit)
        settleScheduler()
    }

    /**
     * 1.0.16 收尾轮：耗尽后、守卫接管门启动前复检时同代次新会话已被接受 → 不得启动守卫。
     */
    @Test
    fun delayedCleanupExhaustedSkipsGuardTakeoverWhenNewSessionAcceptedBeforeCheck() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.engineStopConfirmed = true
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        s.beforeGuardTakeoverCheckHook = {
            // 耗尽判定后、接管门启动前复检前：同代次新会话被接受（generation 不变，acceptSeq 前进）。
            s.acceptNewSessionForTest()
            s.confirmReplacementTunForTest()
            s.status = ConnectionStatus.STARTED
            s.error = null
        }

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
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

        assertEquals("接管前被取代不得启动守卫", 0, s.guardTakeoverStarts)
        assertEquals(0, s.guardTakeoverRollbacks)
        assertFalse(s.guardBlocking)
        assertFalse(s.guardAlive)
        assertEquals("不得覆盖新会话状态", ConnectionStatus.STARTED, s.status)
        assertNull("不得写耗尽错误覆盖新会话", s.error)
        assertTrue(s.logs.any { it.contains("guard takeover skipped before start") })
        gate.complete(Unit)
        settleScheduler()
    }

    /**
     * 1.0.16 收尾轮：守卫启动阻塞期间同代次新会话被接受 → 启动后锁内复检发现被取代，
     * 必须立即停守卫回滚，不能留下守卫黑洞新会话。
     */
    @Test
    fun delayedCleanupExhaustedRollsBackGuardTakeoverWhenNewSessionAcceptedDuringStart() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.engineStopConfirmed = true
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        s.duringGuardTakeoverStartHook = {
            // 启动守卫期间：同代次新会话被接受。
            s.acceptNewSessionForTest()
            s.confirmReplacementTunForTest()
            s.status = ConnectionStatus.STARTED
            s.error = null
        }

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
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

        assertEquals(1, s.delayedCleanupGuardTakeovers)
        assertEquals("守卫已启动一次", 1, s.guardTakeoverStarts)
        assertEquals("启动后发现被取代必须停守卫回滚", 1, s.guardTakeoverRollbacks)
        assertFalse("守卫不得继续黑洞新会话", s.guardBlocking)
        assertFalse(s.guardAlive)
        assertEquals("不得覆盖新会话状态", ConnectionStatus.STARTED, s.status)
        assertNull("不得写耗尽错误覆盖新会话", s.error)
        assertTrue(s.logs.any { it.contains("guard takeover superseded after start") })
        gate.complete(Unit)
        settleScheduler()
    }

    /**
     * 1.0.16 第十二轮：耗尽后仍有残留且守卫接管失败时，必须保持 FAILED + 明确错误 + 保留收尾入口
     * （engineStopConfirmed=false），不能静默放弃。
     */
    @Test
    fun delayedCleanupExhaustedKeepsFailedAndCleanupEntryWhenGuardTakeoverUnconfirmed() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.engineStopConfirmed = true
        s.guardTakeoverSucceeds = false
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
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

        assertEquals(1, s.delayedCleanupGuardTakeovers)
        assertEquals(0, s.delayedCleanupGuardTakeoverConfirmed)
        assertEquals(1, s.delayedCleanupExhausted)
        assertEquals("守卫接管失败也必须保持 FAILED", ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("延迟清理未完成"))
        assertTrue(s.error!!.contains("重试"))
        assertTrue("必须保留收尾入口（engineStopConfirmed=false）", !s.engineStopConfirmed)
        assertTrue("残留引擎仍在跑，不得谎报停止", s.engineRunning)
        assertTrue(s.logs.any { it.contains("guard VPN takeover not confirmed") })
        gate.complete(Unit)
        settleScheduler()
    }

    /**
     * Stop 执行前 acceptSeq 复检：同代次新会话已接受（acceptSeq 前进）时，旧 Stop 必须被丢弃，
     * 不得停掉刚接受的新会话。
     */
    @Test
    fun productionWiredStopExecutionRechecksAcceptSeqInsideLock() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning()
        val oldStop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        // 同代次下新会话已被接受：acceptSeq 前进，generation 不变。
        s.acceptNewSessionForTest()
        assertFalse(s.executeStopForTest(oldStop))
        assertEquals("旧 Stop 不得执行 stopFlow", 0, s.stopFlowRuns)
        assertEquals("新会话引擎不得被停", 0, s.engineStopCalls)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertTrue(s.engineRunning)
        assertTrue(s.tunOpen)

        // 新会话自己的 Stop（acceptSeq 匹配）才允许执行。
        val newStop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 2,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(s.executeStopForTest(newStop))
        assertEquals(1, s.stopFlowRuns)
        assertEquals(ConnectionStatus.STOPPED, s.status)
        assertFalse(s.engineRunning)
        assertFalse(s.tunOpen)
    }

    /**
     * 生产 [QueueDeadlineWatcher]：每条命令按自己的入队时间逐条过期（不是整批一起出队），
     * 先入队的先过期，后入队的未到期必须留在队列里。
     */
    @Test
    fun watchdogExpiresStaggeredCommandsOneByOneAtTheirOwnDeadline() = runTest {
        val queue = SessionControlQueue(nowMs = { testScheduler.currentTime })
        val expired = mutableListOf<SessionControlQueue.ExpiredCommand>()
        val watcher = QueueDeadlineWatcher(
            scope = backgroundScope,
            queue = queue,
            onExpired = { expired += it },
        )
        assertTrue(watcher.ensure())
        queue.submit(SessionControlCommand.Start(source = "ACTION_START", requestGeneration = 1L, startId = 1))
        settleWithoutAdvancingTime()

        advanceTimeBy(3_000L)
        runCurrent()
        queue.submit(
            SessionControlCommand.Stop(
                source = "ACTION_STOP",
                stopGeneration = 2L,
                userStop = true,
                stopStartId = 2,
            ),
        )
        settleWithoutAdvancingTime()
        assertEquals(2, queue.pendingCount())

        // 第一条到自己的上限（入队 0ms → 10000ms）；第二条入队 3000ms 尚未到期。
        advanceTimeBy(7_001L)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, expired.size)
        assertEquals("ACTION_START", expired.single().command.source)
        assertEquals(1, queue.pendingCount())
        assertEquals("ACTION_STOP", queue.pendingSnapshot().single().source)

        // 再推进越过第二条自己的上限（3000 + 10000）：逐条过期。
        advanceTimeBy(3_001L)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(2, expired.size)
        assertEquals("ACTION_STOP", expired[1].command.source)
        assertTrue("两条都过期后队列必须清空", queue.pendingSnapshot().isEmpty())
        assertFalse("队列清空后看门狗应退出", watcher.isActive())
    }

    /**
     * 生产 [FinalizeDestroyGuard]：onDestroy 后台 finalizer 捕获的会话归属被新会话/新代次取代后，
     * 所有状态写入步骤都必须被拦截；总预算耗尽后同样不得再执行等待步骤。
     */
    @Test
    fun finalizeDestroyGuardBlocksStateWritesAfterNewSessionAcceptedOrBudgetExhausted() {
        var now = 0L
        var generation = 5L
        var acceptSeq = 2L
        var status = ConnectionStatus.STOPPING
        val guard = FinalizeDestroyGuard(
            finalizeGeneration = 5L,
            finalizeAcceptSeq = 2L,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
            nowMs = { now },
            budgetMs = 1_000L,
        )
        fun writeFinalStatus(stage: String, value: ConnectionStatus): Boolean {
            if (!guard.allowsStep()) return false
            status = value
            return true
        }

        assertTrue(writeFinalStatus("finalStatus", ConnectionStatus.FAILED))
        assertEquals(ConnectionStatus.FAILED, status)

        // 同代次新会话被接受（acceptSeq 前进）：旧 finalizer 不得再写状态。
        acceptSeq = 3L
        assertFalse(writeFinalStatus("finalStatus", ConnectionStatus.STOPPED))
        assertEquals(ConnectionStatus.FAILED, status)
        assertTrue(guard.staleSkipMessage("finalStatus").contains("stale"))

        // 新代次（新停止/新会话）：同样拦截。
        generation = 6L
        acceptSeq = 2L
        assertFalse(writeFinalStatus("finalStatus", ConnectionStatus.STOPPED))

        // 预算硬上限：累计时间耗尽后剩余步骤一律跳过。
        generation = 5L
        acceptSeq = 2L
        now = 1_000L
        assertTrue(guard.budgetExhaustedMessage("engineStop").contains("预算耗尽"))
        assertFalse(writeFinalStatus("finalStatus", ConnectionStatus.STOPPED))
        assertEquals(0L, guard.boundedWaitMs(2_000L))
    }

    /**
     * 1.0.16 第十二轮追加审计 (c)：生产 [FinalizeDestroyGuard] 的硬预算必须截断全部步骤——
     * 预算耗尽后不得 closeTun、写状态、重派 START；同代次新会话接受后同样全部拦截。
     */
    @Test
    fun finalizeDestroyGuardBudgetExhaustedBlocksCloseTunStateWriteAndRedispatch() {
        var now = 0L
        var generation = 5L
        var acceptSeq = 2L
        var status = ConnectionStatus.STARTED
        var tunOpen = true
        var redispatched = 0
        var markerCleared = false
        val guard = FinalizeDestroyGuard(
            finalizeGeneration = 5L,
            finalizeAcceptSeq = 2L,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
            nowMs = { now },
            budgetMs = 100L,
        )

        // 预算耗尽：closeTun / 写状态 / 重派 START / 清 marker 一律不得执行。
        now = 100L
        assertEquals(FinalizeDestroyPolicy.Decision.BUDGET_EXHAUSTED, guard.decideStep())
        if (guard.allowsStep()) tunOpen = false
        if (guard.allowsStep()) status = ConnectionStatus.STOPPED
        if (guard.allowsStep()) redispatched++
        if (guard.allowsStep()) markerCleared = true
        assertTrue("预算耗尽不得 closeTun", tunOpen)
        assertEquals(ConnectionStatus.STARTED, status)
        assertEquals(0, redispatched)
        assertFalse(markerCleared)

        // 恢复预算但同代次新会话已接受：旧 finalizer 仍必须全部拦截。
        now = 0L
        acceptSeq = 3L
        assertEquals(FinalizeDestroyPolicy.Decision.STALE_IGNORE, guard.decideStep())
        if (guard.allowsStep()) tunOpen = false
        if (guard.allowsStep()) status = ConnectionStatus.STOPPED
        if (guard.allowsStep()) redispatched++
        if (guard.allowsStep()) markerCleared = true
        assertTrue("新会话已接受：不得 closeTun", tunOpen)
        assertEquals(ConnectionStatus.STARTED, status)
        assertEquals(0, redispatched)
        assertFalse(markerCleared)
    }

    /**
     * 1.0.16 修正轮：预算耗尽不得吞掉排队 START——finalizer 重派门禁只按会话归属判定，
     * 预算耗尽时仍允许重派；同代次新会话已接受/新代次（stale）才不得重派。
     */
    @Test
    fun finalizeDestroyGuardBudgetExhaustedStillRedispatchesStartButStaleDoesNot() {
        var generation = 5L
        var acceptSeq = 2L
        var now = 0L
        val guard = FinalizeDestroyGuard(
            finalizeGeneration = 5L,
            finalizeAcceptSeq = 2L,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
            nowMs = { now },
            budgetMs = 100L,
        )
        // 预算耗尽：重派 START 不被预算门禁丢弃（会话仍归属当前 finalizer）。
        now = 100L
        assertEquals(FinalizeDestroyPolicy.Decision.BUDGET_EXHAUSTED, guard.decideStep())
        assertTrue(
            "预算耗尽不得吞掉排队 START",
            FinalizeDestroyPolicy.shouldRedispatchStart(5L, generation, 2L, acceptSeq),
        )
        // 同代次新会话已接受：finalizer 过期，不得重派。
        acceptSeq = 3L
        assertFalse(
            "新会话已接受：过期 finalizer 不得重派 START",
            FinalizeDestroyPolicy.shouldRedispatchStart(5L, generation, 2L, acceptSeq),
        )
        // 新代次：同样不得重派。
        generation = 6L
        acceptSeq = 2L
        assertFalse(
            "新代次：过期 finalizer 不得重派 START",
            FinalizeDestroyPolicy.shouldRedispatchStart(5L, generation, 2L, acceptSeq),
        )
    }

    /**
     * 1.0.16 第十三轮追加审计：生产 [SessionStopFlow] 的 cleanup 在预算内未完成时，
     * 内层 commitEngineStopFailed/stopForeground/stopSelf 都不得执行（预算耗尽即停止副作用），
     * 也不得关闭 TUN（由 cleanup 自身的预算门禁保证）。
     */
    @Test
    fun stopFlowBudgetExhaustedSkipsInnerCommitStateWrites() = runTest {
        val s = ProductionWiredSession(backgroundScope, { testScheduler.currentTime })
        s.seedRunning()
        s.cleanupDelayMs = 60L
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
        advanceTimeBy(51L)
        runCurrent()
        job.join()

        assertNotNull(outcome)
        assertFalse("预算截断后 engine.stop 按未确认处理", outcome!!.engineStopOk)
        assertTrue(outcome!!.retryRequired)
        assertEquals(
            "预算耗尽后内层 commitEngineStopFailed 不得写状态",
            ConnectionStatus.STOPPING,
            s.status,
        )
        assertNull("预算耗尽后不得回写 error", s.error)
        assertTrue("预算耗尽后内层不得 closeTun", s.tunOpen)
        assertEquals("预算耗尽后内层不得 closeTun", 0, s.tunCloseCalls)
        assertEquals("预算耗尽后不得 stopSelf", emptyList<Int?>(), s.stopSelfCalls)
        assertTrue(s.logs.any { it.contains("预算耗尽") })
    }

    /**
     * 1.0.16 修正轮：SessionStopFlow 先停守卫并确认消失，确认后才写 STOPPED；守卫未确认消失写 FAILED。
     */
    @Test
    fun stopFlowGuardUnconfirmedWritesFailedNotStopped() = runTest {
        val s = ProductionWiredSession(backgroundScope, { testScheduler.currentTime })
        s.seedRunning(guardBlocking = true, guardAlive = true)
        s.guardStopSucceeds = false
        val stopGeneration = s.generation.next()
        val outcome = s.stopFlow.runDetailed(
            stopGeneration = stopGeneration,
            userStop = true,
            stopSelf = true,
            stopStartId = 1,
            budgetMs = Long.MAX_VALUE,
        )
        assertTrue("引擎已确认停止", outcome.engineStopOk)
        assertFalse("守卫未确认消失", outcome.guardConfirmed)
        assertTrue(outcome.retryRequired)
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull("守卫错误必须回写", s.error)
    }

    // ============== 1.0.16 修正轮：onRevoke 自推进 / 所有权回滚 / 迟到建立 ==============

    /**
     * 守卫接管期间系统替换旧 TUN 触发 onRevoke：生产 onRevoke 不推进代次，
     * 接管门启动后复检不得把 onRevoke 当成新会话取代而回滚守卫。
     */
    @Test
    fun guardTakeoverDuringOnRevokeDoesNotRollbackGuard() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.engineStopConfirmed = true
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        s.duringGuardTakeoverStartHook = {
            // 守卫启动/接管期间 onRevoke 到达：系统用守卫 VPN 替换旧 TUN 的自推进。
            s.onRevokeDuringGuardTakeoverForTest()
        }
        val generationBefore = s.generation.current()

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
        settleWithoutAdvancingTime()
        advanceTimeBy(
            (StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS) *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS +
                StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS +
                StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS + 1_000,
        )
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.onRevokeDuringTakeoverCalls)
        assertEquals("onRevoke 自推进不得触发回滚", 0, s.guardTakeoverRollbacks)
        assertEquals("守卫必须保留阻断，不得黑洞后又被误停", true, s.guardBlocking)
        assertTrue(s.guardAlive)
        assertEquals("守卫所有权仍属本次接管", s.guardStartTokens.single(), s.guardOwnerToken)
        assertEquals("onRevoke 接管期间不得推进代次", generationBefore, s.generation.current())
        assertFalse(s.logs.any { it.contains("superseded after start") })
        assertTrue(s.logs.any { it.contains("guard VPN takeover confirmed") })
        gate.complete(Unit)
        settleScheduler()
    }

    /**
     * 新会话在守卫启动期间被接受 + 守卫启动迟到建立：
     * 回滚先撤销 ownership token，迟到建立必须被拒绝/停掉（不得黑洞新会话）。
     */
    @Test
    fun guardTakeoverRollbackBlocksLateGuardEstablishAfterNewSessionAccepted() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.engineStopConfirmed = true
        s.guardDeferEstablish = true
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        s.duringGuardTakeoverStartHook = {
            // 启动守卫期间同代次新会话被接受（generation 不变，acceptSeq 前进）。
            s.acceptNewSessionForTest()
            s.confirmReplacementTunForTest()
            s.status = ConnectionStatus.STARTED
            s.error = null
        }

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
        settleWithoutAdvancingTime()
        advanceTimeBy(
            (StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS) *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS +
                StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS +
                StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS + 1_000,
        )
        runCurrent()
        settleWithoutAdvancingTime()

        assertEquals(1, s.guardTakeoverStarts)
        assertEquals("启动后发现新会话被接受必须回滚", 1, s.guardTakeoverRollbacks)
        val takeoverToken = s.guardStartTokens.single()
        assertEquals("回滚必须携带本次接管的 ownership token", takeoverToken, s.guardRollbackTokens.single())
        assertTrue("回滚 token 必须进入撤销表", takeoverToken in s.guardRevokedTokens)
        assertFalse("迟到建立前守卫尚未阻断", s.guardBlocking)

        // 回滚判定之后，本次启动的守卫才真正处理到 establish：必须被撤销标记拒绝。
        s.lateEstablishGuardForTest()
        assertEquals("迟到建立必须被堵死", 1, s.guardLateStartBlocked)
        assertFalse("迟到守卫不得建立 TUN", s.guardBlocking)
        assertFalse(s.guardAlive)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        assertTrue(s.logs.any { it.contains("guard takeover superseded after start") })
        gate.complete(Unit)
        settleScheduler()
    }

    /**
     * 新会话被接受后回滚停守卫失败：不得吞掉，必须记录 ERROR（同一 token 有界重试），
     * guardTakeoverConfirmed=false，保持 FAILED + 收尾入口，撤销标记保留。
     */
    @Test
    fun guardTakeoverRollbackFailureIsNotSwallowedAndKeepsRevocationMarker() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.engineStopConfirmed = true
        s.guardRollbackSucceeds = false
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        s.duringGuardTakeoverStartHook = {
            // 守卫已建立期间新会话被接受。
            s.acceptNewSessionForTest()
            s.confirmReplacementTunForTest()
            s.status = ConnectionStatus.STARTED
            s.error = null
        }

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
        settleWithoutAdvancingTime()
        advanceTimeBy(
            (StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS) *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS +
                StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS +
                StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS + 1_000,
        )
        runCurrent()
        settleWithoutAdvancingTime()

        val takeoverToken = s.guardStartTokens.single()
        assertEquals(
            "回滚失败必须有界重试（同一 ownership token）",
            GuardTakeoverGate.ROLLBACK_MAX_ATTEMPTS,
            s.guardTakeoverRollbacks,
        )
        assertTrue(s.guardRollbackTokens.all { it == takeoverToken })
        assertTrue("回滚失败后撤销标记保留", takeoverToken in s.guardRevokedTokens)
        assertTrue("回滚失败不得静默：日志必须含 ERROR 语义", s.logs.any { it.contains("rollback FAILED") })
        assertTrue(s.logs.any { it.contains("rollback not confirmed") })
        assertEquals("守卫接管不能报告 confirmed", 0, s.delayedCleanupGuardTakeoverConfirmed)
        assertTrue("守卫仍可能阻断，不得谎报已停止", s.guardBlocking)
        assertEquals("新会话已接受：旧清理不得把新会话状态覆盖成 FAILED", ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        gate.complete(Unit)
        settleScheduler()
    }

    /**
     * 回滚失败且守卫建立迟到：撤销标记必须已经写入，迟到的 establish 必须被拒绝并停掉，
     * 不得因为回滚停守卫失败而放过迟到的黑洞 TUN。
     */
    @Test
    fun guardTakeoverRollbackFailureStillBlocksLateGuardEstablish() = runTest {
        val s = ProductionWiredSession(backgroundScope, nowMs = { testScheduler.currentTime })
        s.seedRunning(guardBlocking = false, guardAlive = false)
        s.engineStopConfirmed = true
        s.guardDeferEstablish = true
        s.guardRollbackSucceeds = false
        val gate = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        backgroundScope.launch {
            s.sessionMutex.lock()
            locked.complete(Unit)
            gate.await()
            s.sessionMutex.unlock()
        }
        locked.await()
        s.duringGuardTakeoverStartHook = {
            // 守卫启动尚未建立 TUN 期间新会话被接受。
            s.acceptNewSessionForTest()
            s.confirmReplacementTunForTest()
            s.status = ConnectionStatus.STARTED
            s.error = null
        }

        val command = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = s.generation.current(),
            userStop = true,
            stopStartId = 1,
            acceptSeqAtSubmit = s.acceptSeqForTest(),
        )
        assertTrue(
            s.delayedCleanup.schedule(
                command = command,
                timeoutGeneration = s.generation.current(),
                acceptSeqAtSchedule = s.acceptSeqForTest(),
            ),
        )
        settleWithoutAdvancingTime()
        advanceTimeBy(
            (StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS + StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS) *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS *
                StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS +
                StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS +
                StopTimeoutRecoveryPolicy.RETRY_INTERVAL_MS + 1_000,
        )
        runCurrent()
        settleWithoutAdvancingTime()

        val takeoverToken = s.guardStartTokens.single()
        assertEquals(
            "回滚失败必须重试",
            GuardTakeoverGate.ROLLBACK_MAX_ATTEMPTS,
            s.guardTakeoverRollbacks,
        )
        assertTrue("重试始终使用本次接管的 token", s.guardRollbackTokens.all { it == takeoverToken })
        assertTrue("回滚失败也必须保留撤销标记", takeoverToken in s.guardRevokedTokens)
        assertTrue("回滚失败不得静默", s.logs.any { it.contains("rollback FAILED") })

        // 回滚判定之后守卫才真正 establish：撤销标记必须拒绝它，迟到黑洞不得建立。
        s.lateEstablishGuardForTest()
        assertEquals("迟到建立必须被堵死", 1, s.guardLateStartBlocked)
        assertFalse("迟到守卫不得建立 TUN", s.guardBlocking)
        assertFalse(s.guardAlive)
        assertEquals(ConnectionStatus.STARTED, s.status)
        assertNull(s.error)
        gate.complete(Unit)
        settleScheduler()
    }
}
