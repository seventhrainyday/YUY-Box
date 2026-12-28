package com.yuybox.app.service

import com.yuybox.app.engine.EngineEvent
import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * E 线 22/23/27 纯逻辑回归：
 * - 停止先递增 generation，旧 start/reload 在提交前被丢弃（不复活、不关错 TUN）；
 * - 同 hash reload 只在健康 STARTED + 引擎 + TUN + 守卫未阻断时跳过，否则完整重建；
 * - stopping=true 时请求有明确结果与终态，不静默 return；
 * - debounce 请求携带 generation 与来源集合，终态回调（IPv6/通知模式）不被普通 reload 吞。
 */
class SessionGateTest {
    @Test
    fun freshProcessGenerationIsValidAndPersistedValueContinuesMonotonically() {
        // 1.0.16 追加审计：新进程不能恒从 0 开始（守卫 stopAfterNewTunEstablished 会恒判无效）。
        assertTrue(SessionGeneration().current() > 0L)
        val restored = SessionGeneration.fromPersisted(0L)
        assertTrue(restored.current() > 0L)
        val persisted = SessionGeneration.fromPersisted(7L)
        assertEquals(7L, persisted.current())
        val next = persisted.next()
        assertEquals(8L, next)
        assertFalse(persisted.isCurrent(7L))
        assertEquals(8L, persisted.current())
        // 显式 0 起始仍保持原有同进程递增语义（JVM 单测/旧调用兼容）
        val explicitZero = SessionGeneration(0L)
        assertEquals(1L, explicitZero.next())
    }

    @Test
    fun stopIncrementsGenerationAndInvalidatesInFlightStart() {
        val generation = SessionGeneration(0L)
        val token = generation.current()
        assertEquals(SessionRequestResult.Accepted(token), SessionGatePolicy.decideStart(false, token, generation.current()))

        // 停止先递增 generation
        val stopped = generation.next()
        assertTrue(stopped > token)
        assertFalse(generation.isCurrent(token))
        assertEquals(
            SessionRequestResult.DiscardedOldGeneration,
            SessionGatePolicy.decideStart(false, token, generation.current()),
        )
        // 提交前校验：旧 token 不得提交 STARTED/元数据/hash
        assertEquals(
            SessionGatePolicy.CommitDecision.DISCARD_SUPERSEDED,
            SessionGatePolicy.decideCommit(stopping = false, token = token, currentGeneration = generation.current()),
        )
        // 新 token 才可以提交
        assertEquals(
            SessionGatePolicy.CommitDecision.COMMIT,
            SessionGatePolicy.decideCommit(stopping = false, token = stopped, currentGeneration = generation.current()),
        )
    }

    @Test
    fun startingWhileStoppingReturnsExplicitRejectionAndTerminalStatus() {
        val result = SessionGatePolicy.decideStart(stopping = true, requestGeneration = 7L, currentGeneration = 7L)
        assertEquals(SessionRequestResult.RejectedStopping, result)
        assertEquals(ConnectionStatus.STOPPED, SessionGatePolicy.stoppingTerminalStatus())
        assertTrue(SessionGatePolicy.stoppingReason("ACTION_START", 7L).contains("ACTION_START"))

        // 即便 token 仍是当前值，stopping=true 也必须在提交前丢弃（不允许停止后复活）
        assertEquals(
            SessionGatePolicy.CommitDecision.DISCARD_STOPPING,
            SessionGatePolicy.decideCommit(stopping = true, token = 7L, currentGeneration = 7L),
        )
    }

    @Test
    fun sameHashSkipRequiresHealthyStartedEngineTunAndNoGuardBlocking() {
        val healthy = ReloadSkipState(
            hashMatches = true,
            status = ConnectionStatus.STARTED,
            hasEngine = true,
            serviceMode = ServiceMode.VPN,
            tunEstablished = true,
            guardBlocking = false,
        )
        assertEquals(ReloadSkipPolicy.Decision.SKIP_HEALTHY, ReloadSkipPolicy.decide(healthy))
        assertTrue(ReloadSkipPolicy.COMMIT_META_ON_SKIP)

        // 守卫黑洞：TUN 可能还在，但绝不能把 hash 相同误报成已连接 → 完整重建
        assertEquals(
            ReloadSkipPolicy.Decision.REBUILD,
            ReloadSkipPolicy.decide(healthy.copy(guardBlocking = true)),
        )
        // VPN 模式无 TUN
        assertEquals(
            ReloadSkipPolicy.Decision.REBUILD,
            ReloadSkipPolicy.decide(healthy.copy(tunEstablished = false)),
        )
        // 状态不是 STARTED（FAILED/STARTING/STOPPED）
        for (status in listOf(ConnectionStatus.FAILED, ConnectionStatus.STARTING, ConnectionStatus.STOPPED, ConnectionStatus.STOPPING)) {
            assertEquals(
                "status=$status 不得跳过",
                ReloadSkipPolicy.Decision.REBUILD,
                ReloadSkipPolicy.decide(healthy.copy(status = status)),
            )
        }
        // 引擎已不在
        assertEquals(
            ReloadSkipPolicy.Decision.REBUILD,
            ReloadSkipPolicy.decide(healthy.copy(hasEngine = false)),
        )
        // hash 不同
        assertEquals(
            ReloadSkipPolicy.Decision.REBUILD,
            ReloadSkipPolicy.decide(healthy.copy(hashMatches = false)),
        )
        // 仅代理模式不需要 TUN
        assertEquals(
            ReloadSkipPolicy.Decision.SKIP_HEALTHY,
            ReloadSkipPolicy.decide(healthy.copy(serviceMode = ServiceMode.PROXY_ONLY, tunEstablished = false)),
        )
    }

    @Test
    fun debounceMergesSourcesAndKeepsTerminalCallbacks() {
        val first = ReloadRequestMerger.merge(null, generation = 5L, source = "ACTION_RELOAD")
        assertEquals(setOf("ACTION_RELOAD"), first.sources)

        val withIpv6 = ReloadRequestMerger.merge(first, generation = 5L, source = "IPV6_AUTO_FOLLOW")
        val withBoth = ReloadRequestMerger.merge(withIpv6, generation = 5L, source = "NOTIFICATION_CYCLE_MODE")
        assertEquals(setOf("ACTION_RELOAD", "IPV6_AUTO_FOLLOW", "NOTIFICATION_CYCLE_MODE"), withBoth.sources)
        assertTrue(ReloadRequestMerger.hasTerminalSource(withBoth.sources))
        assertTrue(ReloadRequestMerger.shouldNotifyIpv6Follow(withBoth.sources))
        assertEquals("IPV6_AUTO_FOLLOW", ReloadRequestMerger.primarySource(withBoth.sources))
        assertEquals(5L, withBoth.generation)

        // generation 变化：旧合并结果作废并替换为新代次请求
        val newGen = ReloadRequestMerger.merge(withBoth, generation = 6L, source = "ACTION_RELOAD")
        assertEquals(6L, newGen.generation)
        assertEquals(setOf("ACTION_RELOAD"), newGen.sources)
        assertTrue(ReloadRequestMerger.isStale(withBoth, currentGeneration = 6L))
        assertFalse(ReloadRequestMerger.isStale(newGen, currentGeneration = 6L))
        assertFalse(ReloadRequestMerger.hasTerminalSource(newGen.sources))
    }

    @Test
    fun supersededSessionMustStopEngineBeforeShowingStopped() {
        // 1.0.16 #4：提交前被停止/新代次取代时，引擎可能已经启动/重载完成——
        // 必须先真的停引擎，绝不允许「引擎在跑而 UI 显示已停止」。
        assertTrue(SessionSupersededPolicy.requiresEngineStop(engineRunning = true))
        assertFalse(SessionSupersededPolicy.requiresEngineStop(engineRunning = false))

        // 引擎已停（或本来就没起来）→ 终态 STOPPED。
        assertEquals(
            ConnectionStatus.STOPPED,
            SessionSupersededPolicy.terminalStatus(ConnectionStatus.STARTING, engineStillRunning = false),
        )
        assertEquals(
            ConnectionStatus.STOPPED,
            SessionSupersededPolicy.terminalStatus(ConnectionStatus.STARTED, engineStillRunning = false),
        )
        assertEquals(
            ConnectionStatus.STOPPED,
            SessionSupersededPolicy.terminalStatus(ConnectionStatus.STOPPING, engineStillRunning = false),
        )
        // 引擎没能停下：绝不能当成已停止，必须 FAILED 明示。
        assertEquals(
            ConnectionStatus.FAILED,
            SessionSupersededPolicy.terminalStatus(ConnectionStatus.STARTING, engineStillRunning = true),
        )
        // 守卫 VPN 接管 / 现有 TUN 阻断态（FAILED）不得被覆盖成 STOPPED。
        assertEquals(
            ConnectionStatus.FAILED,
            SessionSupersededPolicy.terminalStatus(ConnectionStatus.FAILED, engineStillRunning = false),
        )
    }

    // ===== 1.0.16 第三轮追加审计：停止/启动串行化 =====

    @Test
    fun oldStopEverythingWithStaleGenerationCannotKillNewSession() {
        // 停止请求携带发起时 generation；代次已被新的停止/onRevoke 推进时，旧停止只清理旧代次残留。
        val generation = SessionGeneration(0L)
        val stop1 = generation.next() // 第一次停止：0 -> 1
        assertEquals(StopRequestPolicy.Decision.PROCEED, StopRequestPolicy.decide(stop1, generation.current()))

        // 新的停止/换代：1 -> 2；旧 stop1 必须被丢弃，不得触碰新会话
        val stop2 = generation.next()
        assertEquals(StopRequestPolicy.Decision.STALE_IGNORE, StopRequestPolicy.decide(stop1, generation.current()))
        assertEquals(StopRequestPolicy.Decision.PROCEED, StopRequestPolicy.decide(stop2, generation.current()))

        // 旧代次绑定的 pending reload 可清；当前新代次请求不可被旧停止清掉
        assertTrue(StopRequestPolicy.canClearPendingReload(stop1, pendingReloadGeneration = stop1, currentGeneration = stop2))
        assertFalse(StopRequestPolicy.canClearPendingReload(stop1, pendingReloadGeneration = stop2, currentGeneration = stop2))
        assertFalse(StopRequestPolicy.canClearPendingReload(stop2, pendingReloadGeneration = stop2, currentGeneration = stop2))
    }

    @Test
    fun guardStopPollReturnMustRecheckSessionCurrentAndUserStopBeforeStarted() {
        // 守卫停止轮询返回后：会话仍当前且无 user-stop 才允许写 STARTED
        assertEquals(
            SessionStartCommitPolicy.Decision.COMMIT_STARTED,
            SessionStartCommitPolicy.decideAfterGuardStop(sessionStillCurrent = true, userStopMarker = false),
        )
        // 用户已停止（即便 session 仍被视作 current）绝不能写 STARTED
        assertEquals(
            SessionStartCommitPolicy.Decision.USER_STOPPED,
            SessionStartCommitPolicy.decideAfterGuardStop(sessionStillCurrent = true, userStopMarker = true),
        )
        // 会话被新代次/停止取代：不得写 STARTED
        assertEquals(
            SessionStartCommitPolicy.Decision.SUPERSEDED,
            SessionStartCommitPolicy.decideAfterGuardStop(sessionStillCurrent = false, userStopMarker = false),
        )
        assertFalse(SessionStartCommitPolicy.allowsStarted(SessionStartCommitPolicy.Decision.USER_STOPPED))
        assertFalse(SessionStartCommitPolicy.allowsStarted(SessionStartCommitPolicy.Decision.SUPERSEDED))

        // 模拟守卫停止轮询期间用户点停止：token=5 的会话被停止递增到 6 并写 user-stop marker
        val generation = SessionGeneration(5L)
        val token = generation.current()
        var userStopMarker = false
        generation.next() // ACTION_STOP 先递增 generation
        userStopMarker = true
        val decision = SessionStartCommitPolicy.decideAfterGuardStop(
            sessionStillCurrent = generation.isCurrent(token),
            userStopMarker = userStopMarker,
        )
        assertEquals(SessionStartCommitPolicy.Decision.USER_STOPPED, decision)
        assertFalse(SessionStartCommitPolicy.allowsStarted(decision))
    }

    // ===== 1.0.16 第五轮追加审计：StopRequested 必须验代次，不只验引擎身份 =====

    @Test
    fun stopRequestedStaleEventReasonChecksGenerationAndEngineIdentity() {
        val engine = Any()
        // 全部一致才允许执行
        assertNull(
            StopRequestPolicy.staleEventReason(
                expectedEngine = engine,
                currentEngine = engine,
                expectedGeneration = 7L,
                currentGeneration = 7L,
                expectedEngineGeneration = 3L,
                currentEngineGeneration = 3L,
            ),
        )
        // 旧引擎实例：即使会话代次仍是当前值也丢弃
        assertNotNull(
            StopRequestPolicy.staleEventReason(
                expectedEngine = Any(),
                currentEngine = engine,
                expectedGeneration = 7L,
                currentGeneration = 7L,
                expectedEngineGeneration = 3L,
                currentEngineGeneration = 3L,
            ),
        )
        // 旧会话代次：事件提交后会话已换代（新的停止/启动推进 generation）→ 丢弃
        assertNotNull(
            StopRequestPolicy.staleEventReason(
                expectedEngine = engine,
                currentEngine = engine,
                expectedGeneration = 7L,
                currentGeneration = 8L,
                expectedEngineGeneration = 3L,
                currentEngineGeneration = 3L,
            ),
        )
        // 同引擎跨 reload（引擎代次前进）的迟到事件 → 丢弃
        assertNotNull(
            StopRequestPolicy.staleEventReason(
                expectedEngine = engine,
                currentEngine = engine,
                expectedGeneration = 7L,
                currentGeneration = 7L,
                expectedEngineGeneration = 3L,
                currentEngineGeneration = 4L,
            ),
        )
        // ACTION_STOP/onRevoke 不带以上字段：照常放行
        assertNull(
            StopRequestPolicy.staleEventReason(
                expectedEngine = null,
                currentEngine = engine,
                expectedGeneration = null,
                currentGeneration = 7L,
                expectedEngineGeneration = null,
                currentEngineGeneration = null,
            ),
        )
    }

    // ===== 1.0.16 第六轮追加审计：事件盖戳 / 等锁上限 / onDestroy 守卫确认 =====

    @Test
    fun stopRequestedEventCarriesEmitTimeEngineGeneration() {
        // 引擎在 emit 时盖戳（事件构造时捕获），服务端用这个值校验，不在接收时现读 engine.generation。
        val event = EngineEvent.StopRequested(generation = 42L)
        assertEquals(42L, event.generation)
        val engine = Any()
        // 同引擎 reload 后引擎代次前进到 44：盖戳 42 的迟到事件必须被判 stale。
        assertNotNull(
            StopRequestPolicy.staleEventReason(
                expectedEngine = engine,
                currentEngine = engine,
                expectedGeneration = 7L,
                currentGeneration = 7L,
                expectedEngineGeneration = event.generation,
                currentEngineGeneration = 44L,
            ),
        )
        // 事件盖戳与当前引擎代次一致才放行。
        assertNull(
            StopRequestPolicy.staleEventReason(
                expectedEngine = engine,
                currentEngine = engine,
                expectedGeneration = 7L,
                currentGeneration = 7L,
                expectedEngineGeneration = event.generation,
                currentEngineGeneration = 42L,
            ),
        )
    }

    @Test
    fun stopLockWaitPolicyBoundsMutexWaitAndNeverReportsStarted() = runBlocking {
        assertTrue(StopLockWaitPolicy.MAX_WAIT_MS in 1..60_000L)
        assertTrue(StopLockWaitPolicy.DESTROY_WAIT_MS in 1..StopLockWaitPolicy.MAX_WAIT_MS)
        val mutex = Mutex()
        mutex.lock() // 模拟 reload 挂在 sessionMutex 内不释放
        try {
            assertFalse(
                "等锁必须超时返回 false（不能无限等待）",
                StopLockWaitPolicy.acquireWithin(mutex, timeoutMs = 50L),
            )
            assertEquals(ConnectionStatus.FAILED, StopLockWaitPolicy.timeoutStatus())
            val message = StopLockWaitPolicy.timeoutMessage("EngineEvent.StopRequested")
            assertTrue(message.contains("超时"))
            assertTrue(message.contains("EngineEvent.StopRequested"))
        } finally {
            mutex.unlock()
        }
        // 锁空闲时正常拿到（调用方负责 unlock）。
        assertTrue(StopLockWaitPolicy.acquireWithin(mutex, timeoutMs = 50L))
        mutex.unlock()
    }

    @Test
    fun destroyDrainedStopRequiresGuardConfirmationBeforeReportingStopped() {
        // 守卫确认不了 / 排空 STOP 未真实执行 → 都不允许报 STOPPED。
        assertFalse(SessionDestroyStopPolicy.canReportStopped(drainedStopExecutedOk = true, guardConfirmed = false))
        assertFalse(SessionDestroyStopPolicy.canReportStopped(drainedStopExecutedOk = false, guardConfirmed = true))
        assertFalse(SessionDestroyStopPolicy.canReportStopped(drainedStopExecutedOk = false, guardConfirmed = false))
        assertTrue(SessionDestroyStopPolicy.canReportStopped(drainedStopExecutedOk = true, guardConfirmed = true))
        // 1.0.16 第七轮：有界轮询确认守卫消失后可把等待期间的临时 FAILED 写回 STOPPED；
        // 但引擎未确认停止或守卫仍未确认时绝不允许。
        assertTrue(
            SessionDestroyStopPolicy.canRestoreStoppedAfterGuardConfirmed(
                drainedStopExecutedOk = true,
                guardConfirmed = true,
                engineStopConfirmed = true,
            ),
        )
        assertFalse(
            SessionDestroyStopPolicy.canRestoreStoppedAfterGuardConfirmed(
                drainedStopExecutedOk = true,
                guardConfirmed = true,
                engineStopConfirmed = false,
            ),
        )
        assertFalse(
            SessionDestroyStopPolicy.canRestoreStoppedAfterGuardConfirmed(
                drainedStopExecutedOk = true,
                guardConfirmed = false,
                engineStopConfirmed = true,
            ),
        )
        val message = SessionDestroyStopPolicy.unconfirmedMessage(
            drainedStopExecutedOk = false,
            guardBlocking = true,
            guardAlive = false,
        )
        assertTrue(message.contains("stopExecuted=false"))
        assertTrue(message.contains("guardBlocking=true"))
    }

    // ===== 1.0.16 第七轮追加审计：超时恢复 / 守卫有界轮询 / 普通销毁引擎失败 =====

    @Test
    fun stopWaitTimeoutPolicyBoundsQueueWaitAndLeavesRetryPath() {
        // 排队预算：总等待（排队 + 等锁）不超过 MAX_WAIT_MS。
        assertEquals(StopLockWaitPolicy.MAX_WAIT_MS, StopLockWaitPolicy.remainingWaitMs(0L))
        assertEquals(StopLockWaitPolicy.MAX_WAIT_MS - 4_000L, StopLockWaitPolicy.remainingWaitMs(4_000L))
        assertEquals(0L, StopLockWaitPolicy.remainingWaitMs(StopLockWaitPolicy.MAX_WAIT_MS + 1))
        assertFalse(StopLockWaitPolicy.isQueueWaitExpired(StopLockWaitPolicy.MAX_WAIT_MS - 1))
        assertTrue(StopLockWaitPolicy.isQueueWaitExpired(StopLockWaitPolicy.MAX_WAIT_MS))
        assertTrue(StopLockWaitPolicy.CLEAR_BLOCKING_FLAGS_AFTER_TIMEOUT)
        // 超时错误文案必须给可重试路径（不能只说失败）。
        val stopMsg = StopLockWaitPolicy.timeoutMessage("ACTION_STOP")
        assertTrue(stopMsg.contains("可重试"))
        assertTrue(stopMsg.contains("ACTION_STOP"))
        val startMsg = StopLockWaitPolicy.startLockTimeoutMessage("ACTION_START")
        assertTrue(startMsg.contains("可重试"))
        assertTrue(startMsg.contains("ACTION_START"))
        assertTrue(StopLockWaitPolicy.START_LOCK_WAIT_MS in 1..60_000L)
    }

    @Test
    fun guardStopConfirmationPollsBoundedUntilGuardReallyGone() {
        // stopService 是异步的：前两次探测仍 alive/blocking，第三次才实测消失 → 必须轮询等到，不能立即判 FAILED。
        var fakeNow = 0L
        var probes = 0
        val confirmed = GuardStopConfirmPolicy.awaitConfirmed(
            timeoutMs = 200L,
            pollIntervalMs = 50L,
            nowMs = { fakeNow },
            sleepMs = { ms -> fakeNow += ms },
            probe = {
                probes++
                probes >= 3
            },
        )
        assertTrue("等异步退出完成后再确认", confirmed)
        assertEquals(3, probes)
        assertEquals(100L, fakeNow)

        // 一直不消失：到上限返回 false（调用方写 FAILED + 错误，不谎报 STOPPED）。
        fakeNow = 0L
        var neverProbes = 0
        val notConfirmed = GuardStopConfirmPolicy.awaitConfirmed(
            timeoutMs = 200L,
            pollIntervalMs = 50L,
            nowMs = { fakeNow },
            sleepMs = { ms -> fakeNow += ms },
            probe = {
                neverProbes++
                false
            },
        )
        assertFalse(notConfirmed)
        assertEquals(200L, fakeNow)
        assertTrue(neverProbes >= 2)

        assertTrue(GuardStopConfirmPolicy.confirmed(blocking = false, alive = false))
        assertFalse(GuardStopConfirmPolicy.confirmed(blocking = true, alive = false))
        assertFalse(GuardStopConfirmPolicy.confirmed(blocking = false, alive = true))
        assertTrue(GuardStopConfirmPolicy.DESTROY_CONFIRM_TIMEOUT_MS in 1..5_000L)
    }

    @Test
    fun plainDestroyEngineStopFailureNeverReportsStoppedAndKeepsFinalizeEntry() {
        // engine.stop 抛错 → FAILED（哪怕之前是 STARTED/STOPPING），绝不 STOPPED。
        for (current in listOf(
            ConnectionStatus.STARTED,
            ConnectionStatus.STARTING,
            ConnectionStatus.STOPPING,
            ConnectionStatus.STOPPED,
        )) {
            assertEquals(
                "current=$current 引擎 stop 失败不得写 STOPPED",
                ConnectionStatus.FAILED,
                SessionDestroyEngineStopPolicy.terminalStatus(current, engineStopOk = false),
            )
        }
        // 原 FAILED 不得被覆盖成 STOPPED。
        assertEquals(
            ConnectionStatus.FAILED,
            SessionDestroyEngineStopPolicy.terminalStatus(ConnectionStatus.FAILED, engineStopOk = true),
        )
        assertEquals(
            ConnectionStatus.STOPPED,
            SessionDestroyEngineStopPolicy.terminalStatus(ConnectionStatus.STARTED, engineStopOk = true),
        )
        assertTrue(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(engineStopOk = false))
        assertFalse(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(engineStopOk = true))
        val message = SessionDestroyEngineStopPolicy.engineStopFailedMessage("boom")
        assertTrue(message.contains("boom"))
        assertTrue(message.contains("重试"))
    }
}
