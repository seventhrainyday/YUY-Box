package com.yuybox.app.service

import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 */
class SessionConcurrencyIntegrationTest {

    /**
     * 模拟 YuyVpnService 控制面 + 运行态（引擎/TUN/守卫），实现 SessionStopFlow.Effects。
     * 控制入口（onActionStop / onActionStart / onRevoke）同步推进 generation/写 marker 后入队，
     * consumeLoop 等价于 YuyVpnService.handleControlCommand 的单消费者循环。
     */
    private class FakeSession(
        val generation: SessionGeneration = SessionGeneration(1L),
    ) : SessionStopFlow.Effects {
        val queue = SessionControlQueue()
        val stopFlow = SessionStopFlow(generation, this)

        // --- 运行态 ---
        var status = ConnectionStatus.STOPPED
        var error: String? = null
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

        // --- 控制面状态（对应 YuyVpnService 字段；命名避开 Effects 的 isStopInProgress()/setStopping()）---
        var stopInProgressFlag = false
        var stoppingFlag = false
        var latestStartCommandId = 0
        var sessionStartCommandId = 0

        fun seedRunning(guardBlocking: Boolean = false, guardAlive: Boolean = false) {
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

        fun submitStopRequested(startId: Int) {
            queue.submit(
                SessionControlCommand.Stop(
                    source = "EngineEvent.StopRequested",
                    stopGeneration = null,
                    userStop = false,
                    stopStartId = startId,
                ),
            )
        }

        // ===== 队列单消费者（对应 YuyVpnService.handleControlCommand）=====

        suspend fun consumeLoop() = queue.consume { handle(it) }

        private suspend fun handle(command: SessionControlCommand) {
            when (command) {
                is SessionControlCommand.Start -> handleStart(command)
                is SessionControlCommand.Reload -> Unit
                is SessionControlCommand.Stop -> {
                    val handled = stopFlow.run(
                        stopGeneration = command.stopGeneration,
                        userStop = command.userStop,
                        stopSelf = true,
                        stopStartId = command.stopStartId,
                    )
                    val postError = command.postErrorMessage
                    if (handled && postError != null) error = postError
                }
            }
        }

        private fun handleStart(command: SessionControlCommand.Start) {
            sessionStartCommandId = command.startId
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
                    engineRunning = true
                    engineStopConfirmed = false
                    tunOpen = true
                    tunOpenCalls++
                    status = ConnectionStatus.STARTED
                    error = null
                }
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
        yield()
        advanceUntilIdle()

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
        yield()
        advanceUntilIdle()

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
        yield()
        advanceUntilIdle()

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
        yield()
        advanceUntilIdle()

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
        yield()
        advanceUntilIdle()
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
        yield()
        advanceUntilIdle()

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
        yield()
        advanceUntilIdle()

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
        yield()
        advanceUntilIdle()
        assertEquals(listOf<Int?>(3), s.stopSelfCalls)
        assertEquals(ConnectionStatus.STOPPED, s.status)

        // stopSelf 后服务销毁（onDestroy 取消消费循环）：停止后立刻点连接，START 入队但尚未执行
        consumer.cancel()
        s.onActionStart(startId = 4, userInitiated = true)
        val drained = s.queue.drainPendingStarts()
        assertEquals(1, drained.size)
        assertEquals(4, drained.first().startId)
        assertFalse(s.queue.hasPending())

        // onDestroy 兜底重新派发 → 新实例处理该 START
        s.queue.submit(drained.first())
        backgroundScope.launch { s.consumeLoop() }
        yield()
        advanceUntilIdle()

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
        yield()
        advanceUntilIdle()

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
        yield()
        advanceUntilIdle()

        // 不能写成 STOPPED（引擎在跑而 UI 显示已停止 = 假状态）
        assertEquals(ConnectionStatus.FAILED, s.status)
        assertNotNull(s.error)
        assertFalse(s.stopInProgressFlag)
        assertEquals(1, s.engineStopCalls)
    }
}
