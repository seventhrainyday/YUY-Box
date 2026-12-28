package com.yuybox.app.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
    ) : SessionStopFlow.Effects {
        val queue = SessionControlQueue()
        val stopFlow = SessionStopFlow(generation, this)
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
        var engineStopFails = false
        var userStopMarker = false
        var engineStopConfirmed = true

        // --- 调用计数 ---
        var engineStartCalls = 0
        var engineStopCalls = 0
        var tunOpenCalls = 0
        var tunCloseCalls = 0
        var guardStopCalls = 0
        var staleCleanupCalls = 0
        var startRejectedWhileStopping = 0
        var startDiscardedStale = 0
        var startRejectedUserStop = 0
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
            stopInProgressFlag = true
            val stopGeneration = generation.next()
            userStopMarker = true // 入口同步 recordUserStop
            queue.submit(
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
            queue.submit(
                SessionControlCommand.Stop(
                    source = "onRevoke",
                    stopGeneration = revokeGeneration,
                    userStop = false,
                    stopStartId = latestStartCommandId,
                    postErrorMessage = "VPN 权限已被系统或其他应用撤销",
                ),
            )
        }

        fun onActionStart(startId: Int, userInitiated: Boolean = true) {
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
            queue.submit(
                SessionControlCommand.Start(
                    source = "ACTION_START",
                    requestGeneration = requestGeneration,
                    startId = startId,
                    userInitiated = userInitiated,
                ),
            )
        }

        fun submitStopRequested(
            startId: Int,
            expectedGeneration: Long? = generation.current(),
            expectedEngineGeneration: Long? = currentEngine?.generation,
            expectedEngine: Any? = currentEngine,
        ) {
            queue.submit(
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

        private suspend fun handleStop(command: SessionControlCommand.Stop): Boolean {
            val staleReason = stopCommandStaleReason(command)
            if (staleReason != null) {
                recordStaleStop(command, staleReason)
                return false
            }
            // 对应 YuyVpnService.stopEverything：等 sessionMutex 有上限。
            if (!StopLockWaitPolicy.acquireWithin(sessionMutex)) {
                stopLockTimeouts++
                // 对应生产超时分支：StopRequested 尚未推进 generation 时补一次，写 FAILED + 错误，
                // 1.0.16 第七轮：并清掉 stopInProgress/stopping 卡死标志（下一次 START 才可能被接受）。
                if (command.stopGeneration == null) generation.next()
                if (StopLockWaitPolicy.CLEAR_BLOCKING_FLAGS_AFTER_TIMEOUT) {
                    stopInProgressFlag = false
                    stoppingFlag = false
                }
                status = StopLockWaitPolicy.timeoutStatus()
                error = StopLockWaitPolicy.timeoutMessage(command.source)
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
                stopFlowRuns++
                val handled = stopFlow.run(
                    stopGeneration = command.stopGeneration,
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

        /** onDestroy 排空时执行保留下来的 STOP（与队列消费者同一执行体）。 */
        suspend fun executeDrainedStop(command: SessionControlCommand.Stop): Boolean = handleStop(command)

        /**
         * 对应 YuyVpnService.onDestroy：执行排空的 STOP 后必须确认守卫 VPN 真消失；
         * 确认不了（或排空 STOP 未执行成功）写 FAILED + 错误，绝不报 STOPPED。
         */
        suspend fun destroyWithDrainedStops(stops: List<SessionControlCommand.Stop>) {
            var stopExecutedOk = true
            for (command in stops) {
                if (!executeDrainedStop(command)) stopExecutedOk = false
            }
            var blocking = guardBlocking
            var alive = guardAlive
            if (blocking || alive) {
                guardStopCalls++
                if (guardStopSucceeds) {
                    blocking = false
                    alive = false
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
         * engine.stop 抛错绝不能写 STOPPED，必须 FAILED + 错误并保留收尾入口（engineStopConfirmed=false）。
         */
        fun destroyPlain(engineStopThrows: Boolean = false) {
            var ok = true
            var reason: String? = null
            if (currentEngine != null) {
                engineStopCalls++
                if (engineStopThrows) {
                    ok = false
                    reason = "IllegalStateException: engine.stop failed"
                    engineRunning = true
                } else {
                    engineRunning = false
                }
            }
            currentEngine = null
            engineStopConfirmed = ok
            if (SessionDestroyEngineStopPolicy.keepsFinalizeEntry(ok)) {
                status = SessionDestroyEngineStopPolicy.terminalStatus(status, engineStopOk = false)
                error = SessionDestroyEngineStopPolicy.engineStopFailedMessage(reason)
            } else if (status != ConnectionStatus.FAILED) {
                status = SessionDestroyEngineStopPolicy.terminalStatus(status, engineStopOk = true)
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
                status = ConnectionStatus.STARTING
                reloadStarted.complete(Unit)
                reloadGate.await()
                if (stopInProgressFlag || stoppingFlag || generation.current() != token) {
                    // settleSupersededSession：引擎/TUN 真实收尾，状态按 SessionSupersededPolicy 写终态。
                    val stopOk = cleanupEngineAndSession()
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

        private suspend fun handleStart(command: SessionControlCommand.Start) {
            sessionStartCommandId = command.startId
            // 对应 YuyVpnService.launchSession（1.0.16 第七轮）：START 等 sessionMutex 有上限。
            if (!StopLockWaitPolicy.acquireWithin(sessionMutex, StopLockWaitPolicy.START_LOCK_WAIT_MS)) {
                startLockTimeouts++
                status = StopLockWaitPolicy.timeoutStatus()
                error = StopLockWaitPolicy.startLockTimeoutMessage(command.source)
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
                        stopInProgressFlag = false
                        stoppingFlag = false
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

        override suspend fun cleanupEngineAndSession(): Boolean {
            if (currentEngine != null) currentEngine = null
            if (engineRunning) {
                engineStopCalls++
                engineRunning = false
            }
            if (tunOpen) {
                tunCloseCalls++
                tunOpen = false
            }
            val ok = !engineStopFails
            engineStopConfirmed = ok
            return ok
        }

        override fun commitStopped() {
            status = ConnectionStatus.STOPPED
            error = null
        }

        override fun commitEngineStopFailed() {
            status = ConnectionStatus.FAILED
            error = "engine stop not confirmed"
        }

        override fun stopForeground() { foregroundStops++ }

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

        // 超过上限：STOP 放弃等锁 → FAILED + 错误 + 清掉 stopInProgress/stopping 卡死标志
        // （1.0.16 第七轮：否则下一次 START 永远被 decideStart 判 RejectedStopping，服务楔死无法重连）
        advanceTimeBy(StopLockWaitPolicy.MAX_WAIT_MS + 1)
        runCurrent()
        settleWithoutAdvancingTime()
        assertEquals(1, s.stopLockTimeouts)
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse(s.stopInProgressFlag)
        assertFalse(s.stoppingFlag)

        // reload 之后恢复：generation 已因停止推进 → 被取代收尾；最终仍不是 STARTED
        s.reloadGate.complete(Unit)
        settleScheduler()
        assertFalse("等锁超时后 reload 恢复也绝不能报 STARTED", s.statusHistory.contains(ConnectionStatus.STARTED))
        assertEquals(ConnectionStatus.FAILED, s.status)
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
     * reload 挂在 sessionMutex 内 → ACTION_STOP 等锁超时写 FAILED（不楔死）→ 用户再次点连接
     * （user-initiated 清 user-stop marker）→ 下一次 START 必须能执行并最终 STARTED。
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
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertTrue(s.error!!.contains("超时"))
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
    }
}
