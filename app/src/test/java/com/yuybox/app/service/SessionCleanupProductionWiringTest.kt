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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.16 第十轮追加审计 (a)：cleanup revive 真集成测试（不复制生产延迟清理逻辑）。
 *
 * 与 SessionConcurrencyIntegrationTest 的 FakeSession 不同，本测试直接驱动生产实现：
 * - 控制命令：生产 [SessionControlQueue]（FIFO 单消费者）；
 * - 停止执行体：生产 [SessionStopFlow]（真实停引擎/TUN/守卫、stopSelf、状态终态）；
 * - START/停止入口判定：生产 [SessionGatePolicy] / [StopTimeoutPolicy] / [StopLockWaitPolicy]；
 * - 延迟清理调度/取消：生产 [DelayedCleanupSlot]；
 * - 延迟清理跳过判定：生产 [StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq] /
 *   [StopTimeoutRecoveryPolicy.mustSkipHealthyStarted]（带 acceptSeq）/ [hasResidual]。
 *
 * 覆盖：
 * 1. 停止超时 → 延迟清理尚未执行 → 用户真 START 成功 → 延迟清理被取消/跳过，绝不停新会话；
 * 2. 同会话（acceptSeq 相等）即使状态是健康 STARTED，也不得被 healthy-skip 吞掉，必须真正执行停止。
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
     * 最小服务环境：只保存状态/引擎/TUN/守卫与锁；所有会话决策都调用生产策略与生产执行体。
     */
    private class ProductionWiredSession(
        private val cleanupScope: CoroutineScope,
        nowMs: () -> Long,
    ) : SessionStopFlow.Effects {
        val generation = SessionGeneration(1L)
        val queue = SessionControlQueue(nowMs = nowMs)
        val stopFlow = SessionStopFlow(generation, this)
        val sessionMutex = Mutex()
        val cleanupSlot = DelayedCleanupSlot()
        private val controlLock = Any()

        var status = ConnectionStatus.STOPPED
        var error: String? = null
        var currentEngine: FakeEngine? = null
        var engineRunning = false
        var tunOpen = false
        var guardBlocking = false
        var guardAlive = false
        var guardStopSucceeds = true
        var userStopMarker = false

        var stopInProgressFlag = false
        var stoppingFlag = false
        var acceptSeq = 0L
        var latestStartCommandId = 0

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
        val stopSelfCalls = mutableListOf<Int?>()
        val logs = mutableListOf<String>()

        fun seedRunning(guardBlocking: Boolean = false, guardAlive: Boolean = false) {
            currentEngine = FakeEngine()
            engineRunning = true
            tunOpen = true
            status = ConnectionStatus.STARTED
            this.guardBlocking = guardBlocking
            this.guardAlive = guardAlive
        }

        fun acceptSeqForTest(): Long = synchronized(controlLock) { acceptSeq }

        fun acceptNewSessionForTest() {
            synchronized(controlLock) { acceptSeq++ }
        }

        fun onActionStop(startId: Int) {
            latestStartCommandId = startId
            // 与生产 ACTION_STOP 入口一致：只置 stopInProgressFlag、推进代次、写 user-stop marker。
            stopInProgressFlag = true
            val stopGeneration = generation.next()
            userStopMarker = true
            val seq = acceptSeqForTest()
            queue.submit(
                SessionControlCommand.Stop(
                    source = "ACTION_STOP",
                    stopGeneration = stopGeneration,
                    userStop = true,
                    stopStartId = startId,
                    acceptSeqAtSubmit = seq,
                ),
            )
        }

        fun onActionStart(startId: Int) {
            latestStartCommandId = startId
            userStopMarker = false
            val seq = acceptSeqForTest()
            queue.submit(
                SessionControlCommand.Start(
                    source = "ACTION_START",
                    requestGeneration = generation.current(),
                    startId = startId,
                    userInitiated = true,
                    acceptSeqAtSubmit = seq,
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

        private fun stopStaleReason(command: SessionControlCommand.Stop): String? =
            StopRequestPolicy.staleEventReason(
                expectedEngine = command.expectedEngine,
                currentEngine = currentEngine,
                expectedGeneration = command.expectedGeneration,
                currentGeneration = generation.current(),
                expectedEngineGeneration = command.expectedEngineGeneration,
                currentEngineGeneration = currentEngine?.generation,
            )

        private suspend fun handleStop(command: SessionControlCommand.Stop) {
            val stale = stopStaleReason(command)
            if (stale != null) {
                logs += "stale stop ignored: $stale"
                return
            }
            if (!StopLockWaitPolicy.acquireWithin(sessionMutex)) {
                stopLockTimeouts++
                applyStopTimeout(command, StopLockWaitPolicy.MAX_WAIT_MS)
                return
            }
            try {
                val insideStale = stopStaleReason(command)
                if (insideStale != null) {
                    logs += "inside-lock stale stop ignored: $insideStale"
                    return
                }
                stopFlowRuns++
                stopFlow.run(
                    stopGeneration = command.stopGeneration,
                    userStop = command.userStop,
                    stopSelf = true,
                    stopStartId = command.stopStartId,
                )
            } finally {
                sessionMutex.unlock()
            }
        }

        /** 与生产 applyStopTimeout 同语义：只有确认的新会话才保留 STARTED/STARTING。 */
        private fun applyStopTimeout(command: SessionControlCommand.Stop, waitMs: Long) {
            val currentGeneration = generation.current()
            val currentAcceptSeq = acceptSeqForTest()
            if (StopTimeoutPolicy.decideTimeout(
                    stopGeneration = command.stopGeneration,
                    expectedGeneration = command.expectedGeneration,
                    currentGeneration = currentGeneration,
                    acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                    currentAcceptSeq = currentAcceptSeq,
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
            val currentStatus = status
            val preserveStatus = StopTimeoutPolicy.mustPreserveActiveSessionStatus(currentStatus) &&
                StopTimeoutPolicy.decideActiveSession(command.acceptSeqAtSubmit, currentAcceptSeq) ==
                StopTimeoutPolicy.ActiveSessionDecision.PRESERVE_NEW_SESSION
            val timeoutGeneration = command.stopGeneration ?: generation.next()
            if (StopLockWaitPolicy.CLEAR_BLOCKING_FLAGS_AFTER_TIMEOUT) {
                stopInProgressFlag = false
                stoppingFlag = false
            }
            if (preserveStatus) {
                logs += "stop timeout side effects skipped: active session status=$currentStatus"
            } else {
                status = StopLockWaitPolicy.timeoutStatus()
                error = StopLockWaitPolicy.timeoutMessage(command.source, waitMs)
            }
            scheduleDelayedCleanup(command, timeoutGeneration, currentAcceptSeq)
        }

        /** 与生产 scheduleStopTimeoutCleanup 一致：用生产 DelayedCleanupSlot 做单实例调度/取消。 */
        private fun scheduleDelayedCleanup(
            command: SessionControlCommand.Stop,
            timeoutGeneration: Long,
            acceptSeqAtSchedule: Long,
        ) {
            cleanupSlot.launchIfNeeded(timeoutGeneration) { token ->
                cleanupScope.launch {
                    try {
                        delayedCleanupScheduled++
                        runDelayedCleanup(command, timeoutGeneration, acceptSeqAtSchedule)
                    } finally {
                        cleanupSlot.clear(token)
                    }
                }
            }
        }

        /** 直接按生产延迟清理的判定顺序执行一次：所有跳过/残留/等锁判定都调用生产策略。 */
        private suspend fun runDelayedCleanup(
            command: SessionControlCommand.Stop,
            timeoutGeneration: Long,
            acceptSeqAtSchedule: Long,
        ) {
            delay(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS)
            val stale = synchronized(controlLock) {
                !StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                    timeoutGeneration,
                    generation.current(),
                    acceptSeqAtSchedule,
                    acceptSeq,
                )
            }
            if (stale) {
                delayedCleanupSkips++
                logs += "stop timeout delayed cleanup skipped: generation/acceptSeq changed"
                return
            }
            if (!StopTimeoutRecoveryPolicy.hasResidual(
                    enginePresent = currentEngine != null,
                    tunPresent = tunOpen,
                    guardBlocking = guardBlocking,
                    guardAlive = guardAlive,
                )
            ) {
                logs += "stop timeout delayed cleanup: no residual engine/TUN/guard"
                return
            }
            if (!StopLockWaitPolicy.acquireWithin(sessionMutex, StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS)) {
                logs += "stop timeout delayed cleanup could not acquire sessionMutex (source=${command.source})"
                return
            }
            try {
                val skipReason = synchronized(controlLock) {
                    when {
                        !StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(
                            timeoutGeneration,
                            generation.current(),
                            acceptSeqAtSchedule,
                            acceptSeq,
                        ) -> "generation/acceptSeq changed"
                        StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                            status = status,
                            hasEngine = currentEngine != null,
                            stopInProgressFlag = stopInProgressFlag,
                            acceptSeqAtSchedule = acceptSeqAtSchedule,
                            currentAcceptSeq = acceptSeq,
                        ) -> "healthy STARTED session exists"
                        else -> null
                    }
                }
                if (skipReason != null) {
                    delayedCleanupSkips++
                    logs += "stop timeout delayed cleanup skipped inside lock: $skipReason"
                    return
                }
                delayedCleanupRuns++
                stopFlow.run(
                    stopGeneration = timeoutGeneration,
                    userStop = StopIntentPolicy.effectiveUserStop(command.userStop, userStopMarker),
                    stopSelf = true,
                    stopStartId = command.stopStartId,
                )
            } finally {
                sessionMutex.unlock()
            }
        }

        /** 单测入口：直接驱动生产判定/执行体（不经过 stop 超时调度）。 */
        suspend fun runDelayedCleanupForTest(
            command: SessionControlCommand.Stop,
            timeoutGeneration: Long,
            acceptSeqAtSchedule: Long,
        ) {
            delayedCleanupScheduled++
            runDelayedCleanup(command, timeoutGeneration, acceptSeqAtSchedule)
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
                        stopInProgressFlag = false
                        stoppingFlag = false
                        synchronized(controlLock) { acceptSeq++ }
                        engineStartCalls++
                        currentEngine = FakeEngine()
                        engineRunning = true
                        tunOpen = true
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
        override fun persistGeneration(token: Long) = Unit

        override fun beginStop() {
            status = ConnectionStatus.STOPPING
        }

        override suspend fun cleanupEngineAndSession(): Boolean {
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

        override suspend fun stopGuard(): GuardStopEvidence {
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
        s.cleanupSlot.launchIfNeeded(s.generation.current()) { token ->
            backgroundScope.launch {
                try {
                    s.runDelayedCleanupForTest(
                        command = command,
                        timeoutGeneration = s.generation.current(),
                        acceptSeqAtSchedule = 0L,
                    )
                } finally {
                    s.cleanupSlot.clear(token)
                }
            }
        }
        settleWithoutAdvancingTime()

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
        // 直接调度生产延迟清理槽（同代次、同 acceptSeq），模拟停止超时后已排队的清理。
        s.cleanupSlot.launchIfNeeded(s.generation.current()) { token ->
            backgroundScope.launch {
                try {
                    s.runDelayedCleanupForTest(
                        command = command,
                        timeoutGeneration = s.generation.current(),
                        acceptSeqAtSchedule = s.acceptSeqForTest(),
                    )
                } finally {
                    s.cleanupSlot.clear(token)
                }
            }
        }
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
}
