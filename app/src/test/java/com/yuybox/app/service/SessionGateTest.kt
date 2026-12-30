package com.yuybox.app.service

import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.engine.TunRequest
import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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

    @Test
    fun plainDestroyEngineStopIsBoundedAndFailureKeepsTunWithoutDirectWindow() = runBlocking {
        // engine.stop 正常完成 → STOPPED
        assertEquals(
            SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED,
            SessionDestroyEngineStopPolicy.stopWithTimeout(200L) { },
        )
        // engine.stop 抛错 → FAILED（不能写成 STOPPED）
        assertEquals(
            SessionDestroyEngineStopPolicy.EngineStopOutcome.FAILED,
            SessionDestroyEngineStopPolicy.stopWithTimeout(200L) { throw IllegalStateException("boom") },
        )
        // engine.stop 挂起超过上限 → TIMED_OUT（必须有界返回，不能无限阻塞 onDestroy）
        val timedOut = SessionDestroyEngineStopPolicy.stopWithTimeout(50L) { delay(10_000L) }
        assertEquals(SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT, timedOut)
        assertFalse(SessionDestroyEngineStopPolicy.stopConfirmed(timedOut))
        assertTrue(SessionDestroyEngineStopPolicy.ENGINE_STOP_TIMEOUT_MS in 1..5_000L)
        assertTrue(SessionDestroyEngineStopPolicy.ENGINE_STOP_JOIN_GRACE_MS in 0..1_000L)

        // 失败/超时分支绝不关闭 TUN（没有引擎接管路由时关 TUN = 直连窗口）
        assertFalse(SessionDestroyEngineStopPolicy.shouldCloseTun(engineStopOk = false, guardBlocking = false))
        // 守卫 VPN 已接管阻断时关闭旧 TUN 不产生直连窗口
        assertTrue(SessionDestroyEngineStopPolicy.shouldCloseTun(engineStopOk = false, guardBlocking = true))
        // 引擎确认停止后正常关闭
        assertTrue(SessionDestroyEngineStopPolicy.shouldCloseTun(engineStopOk = true, guardBlocking = false))

        // 失败分支尝试守卫接管：仅 VPN 模式 + TUN 仍在 + 守卫未阻断 + 引擎未确认停止
        assertTrue(
            SessionDestroyEngineStopPolicy.shouldAttemptGuardTakeover(
                engineStopOk = false, vpnMode = true, tunStillOpen = true, guardBlocking = false,
            ),
        )
        assertFalse(
            SessionDestroyEngineStopPolicy.shouldAttemptGuardTakeover(
                engineStopOk = false, vpnMode = false, tunStillOpen = true, guardBlocking = false,
            ),
        )
        assertFalse(
            SessionDestroyEngineStopPolicy.shouldAttemptGuardTakeover(
                engineStopOk = false, vpnMode = true, tunStillOpen = false, guardBlocking = false,
            ),
        )
        assertFalse(
            SessionDestroyEngineStopPolicy.shouldAttemptGuardTakeover(
                engineStopOk = false, vpnMode = true, tunStillOpen = true, guardBlocking = true,
            ),
        )
        assertFalse(
            SessionDestroyEngineStopPolicy.shouldAttemptGuardTakeover(
                engineStopOk = true, vpnMode = true, tunStillOpen = true, guardBlocking = false,
            ),
        )
    }

    @Test
    fun plainDestroyReportsStoppedOnlyWhenEngineStoppedAndGuardConfirmedGone() {
        // 引擎确认停止 + 守卫确认消失 → 才允许 STOPPED
        assertEquals(
            ConnectionStatus.STOPPED,
            SessionDestroyEngineStopPolicy.terminalStatus(
                ConnectionStatus.STARTED, engineStopOk = true, guardConfirmed = true,
            ),
        )
        // 引擎已停但守卫仍存在（未确认消失）→ FAILED + 保留收尾入口
        assertEquals(
            ConnectionStatus.FAILED,
            SessionDestroyEngineStopPolicy.terminalStatus(
                ConnectionStatus.STARTED, engineStopOk = true, guardConfirmed = false,
            ),
        )
        assertTrue(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(engineStopOk = true, guardConfirmed = false))
        // 引擎未确认停止（超时/抛错）→ FAILED + 保留收尾入口
        assertEquals(
            ConnectionStatus.FAILED,
            SessionDestroyEngineStopPolicy.terminalStatus(
                ConnectionStatus.STARTED, engineStopOk = false, guardConfirmed = true,
            ),
        )
        assertTrue(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(engineStopOk = false, guardConfirmed = true))
        // 全部确认才不保留收尾入口
        assertFalse(SessionDestroyEngineStopPolicy.keepsFinalizeEntry(engineStopOk = true, guardConfirmed = true))
        val guardMsg = SessionDestroyEngineStopPolicy.guardStillPresentMessage(guardBlocking = true, guardAlive = false)
        assertTrue(guardMsg.contains("blocking=true"))
        assertTrue(guardMsg.contains("重试"))
        assertTrue(SessionDestroyEngineStopPolicy.engineStopTimeoutReason(1_500L).contains("1500"))
    }

    // ===== 1.0.16 第八轮追加审计：停止超时 / 等锁 / 队列有界 =====

    @Test
    fun stopWaitTimeoutOnlyClearsFlagsForCurrentGeneration() {
        // (a) 当前代次超时才允许清 stopInProgress/stopping、写 FAILED。
        assertEquals(
            StopTimeoutPolicy.Decision.APPLY_TIMEOUT,
            StopTimeoutPolicy.decide(timeoutGeneration = 7L, currentGeneration = 7L),
        )
        assertTrue(StopTimeoutPolicy.shouldClearBlockingFlags(7L, 7L))
        assertTrue(StopTimeoutPolicy.shouldWriteTimeoutStatus(7L, 7L))

        // 旧代次停止超时（期间新停止/新会话已推进 generation）不得清新会话 flags / 状态。
        assertEquals(
            StopTimeoutPolicy.Decision.STALE_IGNORE,
            StopTimeoutPolicy.decide(timeoutGeneration = 7L, currentGeneration = 8L),
        )
        assertFalse(StopTimeoutPolicy.shouldClearBlockingFlags(7L, 8L))
        assertFalse(StopTimeoutPolicy.shouldWriteTimeoutStatus(7L, 8L))
        val stale = StopTimeoutPolicy.staleMessage("ACTION_STOP", 7L, 8L)
        assertTrue(stale.contains("ignored"))
        assertTrue(stale.contains("7"))
        assertTrue(stale.contains("8"))

        // 1.0.16 第八轮 (a) 追加：同一代次下新会话 START 不推进 generation，必须再校验「新会话接受序号」。
        assertTrue(StopTimeoutPolicy.shouldClearBlockingFlagsWithAcceptSeq(7L, 7L, 2L, 2L))
        assertFalse(
            "同代次但超时判定后已有新会话被接受：旧停止超时不得清新会话 flags",
            StopTimeoutPolicy.shouldClearBlockingFlagsWithAcceptSeq(7L, 7L, 2L, 3L),
        )
        assertFalse(StopTimeoutPolicy.shouldClearBlockingFlagsWithAcceptSeq(7L, 8L, 2L, 2L))
        // acceptSeqAtSubmit=-1（旧事件/直接构造命令）：跳过序号检查，仍按代次判定。
        assertTrue(StopTimeoutPolicy.shouldClearBlockingFlagsWithAcceptSeq(7L, 7L, -1L, 5L))
        val staleSeq = StopTimeoutPolicy.staleAcceptSeqMessage("ACTION_STOP", 2L, 3L)
        assertTrue(staleSeq.contains("ignored"))
        assertTrue(staleSeq.contains("2"))
        assertTrue(staleSeq.contains("3"))
    }

    @Test
    fun stopTimeoutRecoverySchedulesRealCleanupAndSkipsHealthyNewSession() {
        // (b) 超时后不能只恢复状态：还要按代次调度真正清理引擎/TUN/守卫。
        assertTrue(StopTimeoutRecoveryPolicy.shouldRunCleanup(7L, 7L))
        assertFalse(StopTimeoutRecoveryPolicy.shouldRunCleanup(7L, 8L))
        assertTrue(StopTimeoutRecoveryPolicy.hasResidual(true, false, false, false))
        assertTrue(StopTimeoutRecoveryPolicy.hasResidual(false, true, false, false))
        assertTrue(StopTimeoutRecoveryPolicy.hasResidual(false, false, true, false))
        assertTrue(StopTimeoutRecoveryPolicy.hasResidual(false, false, false, true))
        assertFalse(StopTimeoutRecoveryPolicy.hasResidual(false, false, false, false))
        // 1.0.16 第十轮：healthy-skip 必须看 acceptSeq——
        // 同一会话（acceptSeq 相等）或无法判定（< 0）必须执行停止，不能跳过；
        // 只有确认的新会话（acceptSeq 已知且已前进）才允许跳过（不能停掉新会话）。
        assertFalse(
            "同一会话的 STARTED 健康会话不得被 healthy-skip 吞掉",
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                stopInProgress = false,
                acceptSeqAtSchedule = 2L,
                currentAcceptSeq = 2L,
            ),
        )
        assertFalse(
            "acceptSeq 无法判定（< 0）时保守执行停止",
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                stopInProgress = false,
            ),
        )
        assertTrue(
            "停止后已有新会话被接受（acceptSeq 前进）才允许跳过",
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                stopInProgress = false,
                acceptSeqAtSchedule = 2L,
                currentAcceptSeq = 3L,
            ),
        )
        assertFalse(
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = false,
                stopInProgress = false,
                acceptSeqAtSchedule = 2L,
                currentAcceptSeq = 3L,
            ),
        )
        assertFalse(
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                stopInProgress = true,
                acceptSeqAtSchedule = 2L,
                currentAcceptSeq = 3L,
            ),
        )
        assertFalse(
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.FAILED,
                hasEngine = true,
                stopInProgress = false,
                acceptSeqAtSchedule = 2L,
                currentAcceptSeq = 3L,
            ),
        )
        assertTrue(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS in 1..StopLockWaitPolicy.MAX_WAIT_MS)
        assertTrue(StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS in 1..StopLockWaitPolicy.MAX_WAIT_MS)
        assertTrue(StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS >= 2)
        assertTrue("1.0.16 第十二轮：至少两轮有界清理", StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS >= 2)
        assertTrue(
            StopTimeoutRecoveryPolicy.shouldStartAnotherCleanupRound(
                completedRounds = 1,
                residual = true,
            ),
        )
        assertFalse(
            StopTimeoutRecoveryPolicy.shouldStartAnotherCleanupRound(
                completedRounds = StopTimeoutRecoveryPolicy.MAX_CLEANUP_ROUNDS,
                residual = true,
            ),
        )
        assertFalse(StopTimeoutRecoveryPolicy.shouldStartAnotherCleanupRound(1, residual = false))
        assertTrue(StopTimeoutRecoveryPolicy.shouldAttemptGuardTakeoverOnExhausted(residual = true))
        assertFalse(StopTimeoutRecoveryPolicy.shouldAttemptGuardTakeoverOnExhausted(residual = false))
        val exhausted = StopTimeoutRecoveryPolicy.exhaustedMessage("ACTION_STOP", 3)
        assertTrue(exhausted.contains("重试"))
        assertTrue(exhausted.contains("ACTION_STOP"))
        val exhaustedWithGuard = StopTimeoutRecoveryPolicy.exhaustedMessage("ACTION_STOP", 3, true)
        assertTrue(exhaustedWithGuard.contains("守卫 VPN 已接管阻断"))
        assertTrue(exhaustedWithGuard.contains("重试"))
    }

    @Test
    fun startWaitTimeoutNeverOverwritesHealthyStartedSession() {
        // (c) 健康 STARTED（引擎在 + 无守卫阻断 + VPN 模式有 TUN）绝不能被 START 等锁超时写成 FAILED。
        assertTrue(
            StartLockWaitPolicy.isHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                serviceMode = ServiceMode.VPN,
                tunEstablished = true,
                guardBlocking = false,
            ),
        )
        // 仅代理模式不需要 TUN。
        assertTrue(
            StartLockWaitPolicy.isHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                serviceMode = ServiceMode.PROXY_ONLY,
                tunEstablished = false,
                guardBlocking = false,
            ),
        )
        // 确实未启动/不健康 → 允许写 FAILED + 可重试错误。
        for (status in listOf(
            ConnectionStatus.STOPPED,
            ConnectionStatus.STARTING,
            ConnectionStatus.STOPPING,
            ConnectionStatus.FAILED,
        )) {
            assertFalse(
                "status=$status 不是健康 STARTED，必须写 FAILED",
                StartLockWaitPolicy.isHealthyStarted(status, true, ServiceMode.VPN, true, false),
            )
        }
        assertFalse(StartLockWaitPolicy.isHealthyStarted(ConnectionStatus.STARTED, false, ServiceMode.VPN, true, false))
        assertFalse(StartLockWaitPolicy.isHealthyStarted(ConnectionStatus.STARTED, true, ServiceMode.VPN, false, false))
        assertFalse(StartLockWaitPolicy.isHealthyStarted(ConnectionStatus.STARTED, true, ServiceMode.VPN, true, true))
        assertFalse(StartLockWaitPolicy.shouldWriteFailure(healthyStarted = true))
        assertTrue(StartLockWaitPolicy.shouldWriteFailure(healthyStarted = false))
        assertEquals(ConnectionStatus.STARTED, StartLockWaitPolicy.terminalStatus(healthyStarted = true))
        assertEquals(ConnectionStatus.FAILED, StartLockWaitPolicy.terminalStatus(healthyStarted = false))
        val preserved = StartLockWaitPolicy.preservedMessage("ACTION_START", 10_000L)
        assertTrue(preserved.contains("ACTION_START"))
        assertTrue(preserved.contains("STARTED"))
        // 1.0.16 第八轮 (d)：RELOAD/CYCLE 排队超时也不能覆盖健康 STARTED 会话。
        val preservedReload = StartLockWaitPolicy.preservedHealthySessionMessage("ACTION_RELOAD", 12_345L)
        assertTrue(preservedReload.contains("ACTION_RELOAD"))
        assertTrue(preservedReload.contains("STARTED"))
        assertTrue(preservedReload.contains("12345"))
        assertTrue(preservedReload.contains("丢弃"))
    }

    @Test
    fun controlQueueHasCapacityLimitWithExplicitError() {
        // (e) 队列容量上限：超限 submit 返回 false，队列不无界增长，错误文案明确可重试。
        assertTrue(ControlQueuePolicy.MAX_PENDING in 1..1024)
        assertTrue(ControlQueuePolicy.accepts(0, 2))
        assertTrue(ControlQueuePolicy.accepts(1, 2))
        assertFalse(ControlQueuePolicy.accepts(2, 2))
        val rejected = ControlQueuePolicy.rejectedMessage("ACTION_RELOAD", maxPending = 2)
        assertTrue(rejected.contains("已满"))
        assertTrue(rejected.contains("ACTION_RELOAD"))
        assertTrue(rejected.contains("重试"))
        val expired = ControlQueuePolicy.queueWaitExpiredMessage("ACTION_START", 12_345L)
        assertTrue(expired.contains("超时"))
        assertTrue(expired.contains("ACTION_START"))
        assertTrue(expired.contains("12345"))

        val queue = SessionControlQueue(nowMs = { 0L }, maxPending = 2)
        assertTrue(
            queue.submit(
                SessionControlCommand.Start(source = "ACTION_START", requestGeneration = 1L, startId = 1),
            ),
        )
        assertTrue(
            queue.submit(
                SessionControlCommand.Stop(
                    source = "ACTION_STOP",
                    stopGeneration = 2L,
                    userStop = true,
                    stopStartId = 2,
                ),
            ),
        )
        assertFalse(
            "队列已满：第三条必须被拒绝",
            queue.submit(
                SessionControlCommand.Reload(source = "ACTION_RELOAD", requestGeneration = 2L, startId = 3),
            ),
        )
        assertEquals(2, queue.pendingCount())
        assertEquals(2, queue.pendingSnapshot().size)
    }

    @Test
    fun queueExpiryCoversStartReloadCycleAndStopWithinBoundedWait() {
        // (d) 有界排队等待覆盖 START/RELOAD/CYCLE，不只 STOP。
        var clock = 0L
        val queue = SessionControlQueue(nowMs = { clock })
        val start = SessionControlCommand.Start(source = "ACTION_START", requestGeneration = 1L, startId = 1)
        val reload = SessionControlCommand.Reload(source = "ACTION_RELOAD", requestGeneration = 1L, startId = 2)
        val cycle = SessionControlCommand.CycleMode(source = "ACTION_CYCLE_MODE", requestGeneration = 1L)
        val stop = SessionControlCommand.Stop(
            source = "ACTION_STOP",
            stopGeneration = 2L,
            userStop = true,
            stopStartId = 3,
        )
        assertTrue(queue.submit(start))
        assertTrue(queue.submit(reload))
        assertTrue(queue.submit(cycle))
        assertTrue(queue.submit(stop))

        // 未到上限：一条也不能提前丢弃（不能提前丢停止/启动意图）。
        clock = StopLockWaitPolicy.MAX_WAIT_MS - 1
        assertTrue(queue.expirePending().isEmpty())
        assertEquals(4, queue.pendingCount())

        // 到上限：START/RELOAD/CYCLE/STOP 全部出队并带实际排队时长。
        clock = StopLockWaitPolicy.MAX_WAIT_MS
        val expired = queue.expirePending()
        assertEquals(4, expired.size)
        assertEquals(
            setOf("ACTION_START", "ACTION_RELOAD", "ACTION_CYCLE_MODE", "ACTION_STOP"),
            expired.map { it.command.source }.toSet(),
        )
        assertTrue(expired.all { it.waitedMs >= StopLockWaitPolicy.MAX_WAIT_MS })
        assertTrue(queue.pendingSnapshot().isEmpty())
        assertFalse(queue.hasPending())

        // 旧接口 expirePendingStops 仍只返回 STOP（第七轮调用兼容）。
        var clock2 = 0L
        val queue2 = SessionControlQueue(nowMs = { clock2 })
        queue2.submit(SessionControlCommand.Start(source = "ACTION_START", requestGeneration = 1L, startId = 1))
        queue2.submit(
            SessionControlCommand.Stop(
                source = "ACTION_STOP",
                stopGeneration = 2L,
                userStop = true,
                stopStartId = 2,
            ),
        )
        clock2 = StopLockWaitPolicy.MAX_WAIT_MS + 1
        val expiredStops = queue2.expirePendingStops()
        assertEquals(1, expiredStops.size)
        assertEquals("ACTION_STOP", expiredStops.single().source)
        assertEquals(1, queue2.pendingCount())
        assertTrue(queue2.pendingSnapshot().single() is SessionControlCommand.Start)
    }

    // ===== 1.0.16 第九轮追加审计：守卫探测保守 / 有界 engine.stop / 迟到隔离 / 重试入口 =====

    @Test
    fun guardProbeUnknownIsNeverTreatedAsGoneOrConfirmedBlocking() {
        // 探测异常/读不到：既不能当「已确认消失」（写 STOPPED），也不能当「已确认阻断」（关旧 TUN/接管成功）。
        val unknown = GuardProbe(blocking = false, alive = false, known = false)
        assertFalse(unknown.confirmedGone)
        assertFalse(unknown.confirmedBlocking)
        assertTrue("未知必须保守视为可能仍有残留", unknown.residualMaybe)
        assertFalse(GuardStopConfirmPolicy.confirmed(unknown))
        assertFalse(GuardStopConfirmPolicy.blockingConfirmed(unknown))
        assertEquals(true to true, GuardStopConfirmPolicy.conservativePair(unknown))
        assertFalse(GuardTakeoverPolicy.takeoverConfirmed(unknown))
        assertFalse(GuardTakeoverPolicy.takeoverConfirmed(known = false, blocking = true))
        assertTrue(GuardTakeoverPolicy.takeoverConfirmed(known = true, blocking = true))
        assertFalse(GuardTakeoverPolicy.takeoverConfirmed(known = true, blocking = false))
        val takeoverMsg = GuardTakeoverPolicy.message(confirmed = false, probe = unknown, timeoutMs = 2_000L)
        assertTrue(takeoverMsg.contains("未确认"))
        assertTrue(takeoverMsg.contains("2000"))

        // 探测成功且实测都消失才允许 confirmed / STOPPED。
        val gone = GuardProbe(blocking = false, alive = false, known = true)
        assertTrue(gone.confirmedGone)
        assertTrue(GuardStopConfirmPolicy.confirmed(gone))
        assertFalse(gone.residualMaybe)
        assertEquals(
            ConnectionStatus.STOPPED,
            SessionDestroyEngineStopPolicy.terminalStatus(
                ConnectionStatus.STARTED,
                engineStopOk = true,
                guardConfirmed = GuardStopConfirmPolicy.confirmed(gone),
            ),
        )
        // 探测未知 → 必须 FAILED（不能写 STOPPED）。
        assertEquals(
            ConnectionStatus.FAILED,
            SessionDestroyEngineStopPolicy.terminalStatus(
                ConnectionStatus.STARTED,
                engineStopOk = true,
                guardConfirmed = GuardStopConfirmPolicy.confirmed(unknown),
            ),
        )
        assertTrue(GuardTakeoverPolicy.CONFIRM_TIMEOUT_MS in 1..5_000L)
        assertTrue(GuardTakeoverPolicy.JOIN_GRACE_MS in 0..1_000L)
    }

    @Test
    fun engineStopBoundedTimeoutIsExplicitFailureAndKeepsRetryEntry() = runBlocking {
        // engine.stop 挂起超过上限 → 有界返回 false（未确认停止），且显式回调 onTimeout。
        var timedOut = false
        val ok = EngineStopBoundPolicy.stopWithin(50L, onTimeout = { timedOut = true }) { delay(10_000L) }
        assertFalse(ok)
        assertTrue(timedOut)
        // 抛错 → false + onFailure（同样按未确认停止）。
        var failed = false
        assertFalse(
            EngineStopBoundPolicy.stopWithin(200L, onFailure = { failed = true }) {
                throw IllegalStateException("boom")
            },
        )
        assertTrue(failed)
        assertTrue(EngineStopBoundPolicy.stopWithin(200L) { })

        // 未确认停止必须保留引擎引用/收尾入口供下次断开重试。
        assertTrue(EngineStopBoundPolicy.shouldRetainEngineForRetry(confirmedStopped = false))
        assertFalse(EngineStopBoundPolicy.shouldRetainEngineForRetry(confirmedStopped = true))
        val timeoutMsg = EngineStopBoundPolicy.cleanupTimeoutMessage("ACTION_STOP")
        assertTrue(timeoutMsg.contains("超时"))
        assertTrue(timeoutMsg.contains("重试"))
        assertTrue(EngineStopBoundPolicy.cleanupTimeoutMessage("ACTION_STOP", 1_234L).contains("1234"))
        assertTrue(EngineStopBoundPolicy.STOPFLOW_CLEANUP_TIMEOUT_MS > EngineStopBoundPolicy.CLEANUP_ENGINE_STOP_TIMEOUT_MS)
        assertTrue(EngineStopBoundPolicy.CLEANUP_ENGINE_STOP_TIMEOUT_MS in 1..5_000L)
        val engineTimeoutMsg = EngineStopBoundPolicy.engineStopTimeoutMessage("engine=singbox")
        assertTrue(engineTimeoutMsg.contains("超时"))
        assertTrue(engineTimeoutMsg.contains("engine=singbox"))
    }

    @Test
    fun lateEngineStopCompletionCannotWriteNewSessionStateOrCloseNewTun() {
        val oldEngine = Any()
        val newEngine = Any()
        // 旧 stop 迟到完成时已有新引擎实例：结果不得写新会话状态。
        assertFalse(
            EngineStopBoundPolicy.shouldApplyStopResult(
                stoppedEngine = oldEngine,
                currentEngine = newEngine,
                stopSessionGeneration = 5L,
                currentSessionGeneration = 5L,
            ),
        )
        assertTrue(EngineStopBoundPolicy.isLateCompletionForNewEngine(oldEngine, newEngine))
        assertFalse(EngineStopBoundPolicy.isLateCompletionForNewEngine(oldEngine, null))
        // 会话代次已前进：同样不得写状态。
        assertFalse(
            EngineStopBoundPolicy.shouldApplyStopResult(
                stoppedEngine = oldEngine,
                currentEngine = null,
                stopSessionGeneration = 5L,
                currentSessionGeneration = 6L,
            ),
        )
        assertTrue(
            EngineStopBoundPolicy.shouldApplyStopResult(
                stoppedEngine = oldEngine,
                currentEngine = null,
                stopSessionGeneration = 6L,
                currentSessionGeneration = 6L,
            ),
        )

        // 多引擎停止结果聚合：任一超时/失败都不能算确认停止；超时优先暴露。
        assertEquals(
            SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED,
            SessionDestroyEngineStopPolicy.combineOutcomes(emptyList()),
        )
        assertEquals(
            SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED,
            SessionDestroyEngineStopPolicy.combineOutcomes(
                listOf(
                    SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED,
                    SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED,
                ),
            ),
        )
        assertEquals(
            SessionDestroyEngineStopPolicy.EngineStopOutcome.FAILED,
            SessionDestroyEngineStopPolicy.combineOutcomes(
                listOf(
                    SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED,
                    SessionDestroyEngineStopPolicy.EngineStopOutcome.FAILED,
                ),
            ),
        )
        assertEquals(
            SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT,
            SessionDestroyEngineStopPolicy.combineOutcomes(
                listOf(
                    SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED,
                    SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT,
                    SessionDestroyEngineStopPolicy.EngineStopOutcome.FAILED,
                ),
            ),
        )

        // stopFlow 失败（引擎停失败/守卫确认失败）必须保留可重试入口。
        assertTrue(StopFlowRetryPolicy.retryRequired(engineStopOk = false, guardConfirmed = true))
        assertTrue(StopFlowRetryPolicy.retryRequired(engineStopOk = true, guardConfirmed = false))
        assertFalse(StopFlowRetryPolicy.retryRequired(engineStopOk = true, guardConfirmed = true))
        assertTrue(StopFlowRetryPolicy.retryMessage(false, true).contains("重试"))
        assertTrue(StopFlowRetryPolicy.retryMessage(true, false).contains("守卫"))
        assertTrue(StopFlowRetryPolicy.retryMessage(false, false).contains("引擎"))
    }

    @Test
    fun scopedHostBlocksLateOldEngineFromClosingNewTun() {
        var interactive = false
        var closed = 0
        var opened = 0
        var registered = 0
        var protectedCalls = 0
        val delegate = object : EngineHost {
            override fun isInteractive(): Boolean = interactive
            override fun openTun(request: TunRequest): Int {
                opened++
                return 7
            }

            override fun closeTun() {
                closed++
            }

            override fun protectSocket(fd: Int): Boolean {
                protectedCalls++
                return true
            }

            override fun findConnectionOwner(
                ipProtocol: Int,
                sourceAddress: String,
                sourcePort: Int,
                destinationAddress: String,
                destinationPort: Int,
            ): SocketOwner? = null

            override fun interfaces(): List<HostInterface> = emptyList()

            override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit

            override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit

            override fun registerTunInterface(name: String) {
                registered++
            }

            override fun underlyingNetwork(): HostNetwork? = null
        }
        var current = true
        val staleLogs = mutableListOf<String>()
        val host = EngineScopedHost(
            delegate = delegate,
            engineToken = "engineA",
            isCurrent = { current },
            onStaleCall = { staleLogs += it },
        )
        assertFalse(host.isInteractive())
        interactive = true
        assertTrue(host.isInteractive())
        host.closeTun()
        assertEquals(1, closed)
        assertEquals(7, host.openTun(TunRequest()))
        host.registerTunInterface("tun0")
        assertEquals(1, registered)
        assertTrue(host.protectSocket(11))
        assertEquals(1, protectedCalls)

        // 旧引擎（已不是当前引擎）：迟到的 stop 不得关闭新 TUN / 注册旧接口名 / 重建 TUN。
        current = false
        host.closeTun()
        assertEquals(1, closed)
        host.registerTunInterface("old-tun")
        assertEquals(1, registered)
        // 1.0.16 第十轮：旧引擎迟到的 protect 不得作用于新会话 socket/fd。
        assertFalse("旧引擎 protectSocket 必须返回 false", host.protectSocket(12))
        assertEquals("旧引擎不得再调用 delegate.protectSocket", 1, protectedCalls)
        assertTrue(staleLogs.any { it.contains("protectSocket") })
        assertTrue(staleLogs.any { it.contains("closeTun") })
        var refused = false
        try {
            host.openTun(TunRequest())
        } catch (_: IllegalStateException) {
            refused = true
        }
        assertTrue("旧引擎不得再建立/替换当前 TUN", refused)
        assertEquals(1, opened)
    }

    @Test
    fun scopedHostUsesAtomicServiceOpsAndRejectsStaleProtectCloseRegister() {
        var current = true
        var opened = 0
        var closed = 0
        var registered = 0
        var protectedCalls = 0
        val staleLogs = mutableListOf<String>()
        val delegate = object : EngineHost {
            override fun openTun(request: TunRequest): Int = 1
            override fun closeTun() { error("旧引擎不得直接走 delegate.closeTun") }
            override fun protectSocket(fd: Int): Boolean = error("旧引擎不得直接走 delegate.protectSocket")
            override fun findConnectionOwner(
                ipProtocol: Int,
                sourceAddress: String,
                sourcePort: Int,
                destinationAddress: String,
                destinationPort: Int,
            ): SocketOwner? = null
            override fun interfaces(): List<HostInterface> = emptyList()
            override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
            override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
            override fun registerTunInterface(name: String) { error("旧引擎不得直接走 delegate.registerTunInterface") }
            override fun underlyingNetwork(): HostNetwork? = null
        }
        val host = EngineScopedHost(
            delegate = delegate,
            engineToken = "engineA",
            isCurrent = { current },
            onStaleCall = { staleLogs += it },
            openTunScoped = { _, _ -> opened++; 9 },
            closeTunScoped = { token ->
                // 模拟服务侧 tunLock 内原子比较 currentEngine + tunOwner。
                if (current && token == "engineA") { closed++; true } else false
            },
            registerTunScoped = { token, _ ->
                if (current && token == "engineA") { registered++; true } else false
            },
            protectScoped = { token, _ ->
                if (current && token == "engineA") { protectedCalls++; true } else false
            },
        )

        assertEquals(9, host.openTun(TunRequest()))
        assertEquals(1, opened)
        assertTrue(host.protectSocket(21))
        host.closeTun()
        host.registerTunInterface("tun0")
        assertEquals(1, protectedCalls)
        assertEquals(1, closed)
        assertEquals(1, registered)

        // 引擎被新引擎替换后：即使旧引擎线程已通过外层 isCurrent() 预检，
        // 服务侧原子比较也会拒绝（返回 false），且旧引擎不再触发任何 delegate 调用。
        current = false
        assertFalse(host.protectSocket(22))
        assertEquals(1, protectedCalls)
        host.closeTun()
        host.registerTunInterface("old-tun")
        assertEquals(1, closed)
        assertEquals(1, registered)
        assertTrue(staleLogs.any { it.contains("protectSocket") })
        assertTrue(staleLogs.any { it.contains("closeTun") })
        assertTrue(staleLogs.any { it.contains("registerTunInterface") })
    }

    @Test
    fun tunOwnershipGateOnlyReleasesOwnedTunForCurrentEngine() {
        val gate = TunOwnershipGate()
        var currentEngine: Any? = "engineA"
        assertFalse("非当前引擎不得绑定 TUN", gate.bindIfCurrent("engineB") { currentEngine })
        assertTrue(gate.bindIfCurrent("engineA") { currentEngine })
        assertTrue(gate.isOwnedBy("engineA"))

        // 旧引擎先通过检查，随后新引擎替换并绑定新 TUN：旧引擎的迟到 close 必须失败。
        currentEngine = "engineB"
        assertTrue(gate.bindIfCurrent("engineB") { currentEngine })
        assertFalse(
            "旧引擎不得释放/关闭新引擎的 TUN",
            gate.releaseIfCurrentOwned("engineA") { currentEngine },
        )
        assertTrue("新 TUN 归属必须保持", gate.isOwnedBy("engineB"))

        // 新引擎自己的 close 成功并清空归属。
        assertTrue(gate.releaseIfCurrentOwned("engineB") { currentEngine })
        assertFalse(gate.isOwnedBy("engineB"))
        // 归属已清空后，非当前引擎仍然不能关（currentEngine 校验优先）。
        assertFalse(gate.releaseIfCurrentOwned("engineA") { currentEngine })
    }

    @Test
    fun tunOwnershipGateSerializesStaleReleaseWithEngineReplacementOnSharedLock() {
        val lock = Any()
        val gate = TunOwnershipGate(lock)
        var currentEngine: Any? = "engineA"
        assertTrue(gate.bindIfCurrent("engineA") { currentEngine })

        val releaseResult = java.util.concurrent.atomic.AtomicBoolean(true)
        val releaseDone = java.util.concurrent.CountDownLatch(1)
        // 模拟旧引擎线程：已通过外层 isCurrent() 检查，随后调用原子 close（releaseIfCurrentOwned）。
        val oldEngineThread = Thread {
            releaseResult.set(gate.releaseIfCurrentOwned("engineA") { currentEngine })
            releaseDone.countDown()
        }
        // 主线程持有与 gate 共享的锁，模拟「新引擎替换 currentEngine + 绑定新 TUN」的原子段。
        synchronized(lock) {
            oldEngineThread.start()
            currentEngine = "engineB"
            assertTrue(gate.bindIfCurrent("engineB") { currentEngine })
            // 旧线程必须阻塞在同一把锁上，不能趁替换窗口关闭/释放新 TUN。
            assertFalse(releaseDone.await(50, java.util.concurrent.TimeUnit.MILLISECONDS))
        }
        assertTrue(releaseDone.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse("旧引擎迟到 close 必须失败", releaseResult.get())
        assertTrue("新引擎 TUN 归属必须保持", gate.isOwnedBy("engineB"))
    }

    @Test
    fun pendingEngineStartGateRejectsParallelEngineStartUntilStopConfirmed() {
        val before = PendingEngineStopRegistry.snapshot()
        PendingEngineStopRegistry.clear()
        try {
            assertFalse(PendingEngineStopRegistry.hasPending())
            assertEquals(
                PendingEngineStartPolicy.Decision.PROCEED,
                PendingEngineStartPolicy.decide(PendingEngineStopRegistry.engines().size),
            )
            val pending = Any()
            PendingEngineStopRegistry.retain(pending)
            assertTrue(PendingEngineStopRegistry.hasPending())
            assertEquals(1, PendingEngineStopRegistry.size())
            assertEquals(
                PendingEngineStartPolicy.Decision.RETRY_PENDING,
                PendingEngineStartPolicy.decide(PendingEngineStopRegistry.size()),
            )
            assertEquals(
                PendingEngineStartPolicy.Decision.REJECT_PENDING,
                PendingEngineStartPolicy.decideAfterRetry(PendingEngineStopRegistry.size()),
            )
            assertFalse(PendingEngineStartPolicy.canStartNewEngine(PendingEngineStopRegistry.size()))
            val message = PendingEngineStartPolicy.rejectedMessage("ACTION_START", "startEngine", 1)
            assertTrue(message.contains("ACTION_START"))
            assertTrue(message.contains("startEngine"))
            assertTrue(message.contains("未确认停止"))
            assertTrue(message.contains("并行"))
            PendingEngineStopRegistry.remove(pending)
            assertFalse(PendingEngineStopRegistry.hasPending())
            assertEquals(
                PendingEngineStartPolicy.Decision.PROCEED,
                PendingEngineStartPolicy.decideAfterRetry(PendingEngineStopRegistry.size()),
            )
        } finally {
            PendingEngineStopRegistry.clear()
            before.forEach { PendingEngineStopRegistry.retain(it) }
        }
    }

    // ===== 1.0.16 第九轮追加审计：StopRequested 代次复检 / 延迟清理 acceptSeq / 队列拒绝健康复检 / 看门狗原子 =====

    @Test
    fun stopRequestedNullGenerationTimeoutRechecksExpectedGenerationAndAcceptSeq() {
        // StopRequested（stopGeneration==null）：expectedGeneration + acceptSeq 仍当前才允许超时收尾。
        assertEquals(
            StopTimeoutPolicy.Decision.APPLY_TIMEOUT,
            StopTimeoutPolicy.decideTimeout(
                stopGeneration = null,
                expectedGeneration = 7L,
                currentGeneration = 7L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 2L,
            ),
        )
        assertEquals(
            "旧 StopRequested 超时不得在代次已前进后推进成当前代次",
            StopTimeoutPolicy.Decision.STALE_IGNORE,
            StopTimeoutPolicy.decideTimeout(null, 7L, 8L, 2L, 2L),
        )
        assertEquals(
            "同代次新会话已被接受（acceptSeq 前进）→ 旧超时作废",
            StopTimeoutPolicy.Decision.STALE_IGNORE,
            StopTimeoutPolicy.decideTimeout(null, 7L, 7L, 2L, 3L),
        )
        // 非 null stopGeneration 沿用代次 + acceptSeq 判定。
        assertEquals(
            StopTimeoutPolicy.Decision.APPLY_TIMEOUT,
            StopTimeoutPolicy.decideTimeout(7L, null, 7L, 2L, 2L),
        )
        assertEquals(
            StopTimeoutPolicy.Decision.STALE_IGNORE,
            StopTimeoutPolicy.decideTimeout(7L, null, 7L, 2L, 3L),
        )
        assertFalse(StopTimeoutPolicy.shouldApplyNullGenerationTimeout(7L, 8L, -1L, 5L))
        assertTrue(StopTimeoutPolicy.shouldApplyNullGenerationTimeout(null, 8L, -1L, 5L))
    }

    @Test
    fun stopTimeoutHealthCheckPreservesStartedAndStartingStatus() {
        assertTrue(StopTimeoutPolicy.mustPreserveActiveSessionStatus(ConnectionStatus.STARTED))
        assertTrue(StopTimeoutPolicy.mustPreserveActiveSessionStatus(ConnectionStatus.STARTING))
        for (status in listOf(
            ConnectionStatus.STOPPED,
            ConnectionStatus.STOPPING,
            ConnectionStatus.FAILED,
        )) {
            assertFalse(StopTimeoutPolicy.mustPreserveActiveSessionStatus(status))
        }
    }

    @Test
    fun delayedCleanupRequiresCapturedAcceptSeqToStillMatch() {
        assertTrue(StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(7L, 7L, 2L, 2L))
        assertFalse(
            "同代次新会话被接受（acceptSeq 前进）→ 延迟清理必须跳过",
            StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(7L, 7L, 2L, 3L),
        )
        assertFalse(StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(7L, 8L, 2L, 2L))
        // 未捕获（-1）兼容旧路径，只按代次判定。
        assertTrue(StopTimeoutRecoveryPolicy.shouldRunCleanupWithAcceptSeq(7L, 7L, -1L, 5L))
        val msg = StopTimeoutRecoveryPolicy.staleAcceptSeqMessage("ACTION_STOP", 2L, 3L)
        assertTrue(msg.contains("skipped"))
        assertTrue(msg.contains("2"))
        assertTrue(msg.contains("3"))
    }

    @Test
    fun queueRejectionSideEffectsRequireCurrentGenerationAndHealthyCheck() {
        assertTrue(
            QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(7L, 7L, 2L, 2L, ConnectionStatus.STOPPED),
        )
        assertFalse(
            "旧代次拒绝不得污染当前会话",
            QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(7L, 8L, 2L, 2L, ConnectionStatus.STOPPED),
        )
        assertFalse(
            "同代次新会话已接受 → 拒绝不得污染 error",
            QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(7L, 7L, 2L, 3L, ConnectionStatus.STOPPED),
        )
        assertFalse(
            "健康 STARTED 不得被拒绝覆盖",
            QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(7L, 7L, -1L, 5L, ConnectionStatus.STARTED),
        )
        assertFalse(
            "在途 STARTING 不得被拒绝覆盖",
            QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(7L, 7L, -1L, 5L, ConnectionStatus.STARTING),
        )
        assertTrue(QueueRejectionSideEffectPolicy.preservesSessionStatus(ConnectionStatus.STARTED))
        assertTrue(QueueRejectionSideEffectPolicy.preservesSessionStatus(ConnectionStatus.STARTING))
        val msg = QueueRejectionSideEffectPolicy.preservedMessage("ACTION_RELOAD", ConnectionStatus.STARTING, 7L, 7L)
        assertTrue(msg.contains("ACTION_RELOAD"))
        assertTrue(msg.contains("STARTING"))
        assertTrue(msg.contains("FAILED"))
    }

    @Test
    fun watchdogJobSlotStartsSingleInstanceAtomically() {
        val slot = SingleInstanceJobSlot()
        var starts = 0
        val first = Job()
        assertTrue(slot.launchIfIdle { starts++; first })
        assertFalse("已有活动看门狗时不得启动第二份", slot.launchIfIdle { starts++; Job() })
        assertEquals(1, starts)
        first.cancel()
        val second = Job()
        assertTrue(slot.launchIfIdle { starts++; second })
        assertEquals(2, starts)
        slot.clear(1L) // 旧 token 不得清掉新看门狗引用
        assertFalse("旧 token 清理不得清掉新看门狗", slot.launchIfIdle { starts++; Job() })
        assertEquals(2, starts)
        slot.clear(2L)
        assertTrue(slot.launchIfIdle { starts++; Job() })
        assertEquals(3, starts)
    }

    @Test
    fun delayedCleanupSlotIsSingleInstancePerGenerationAndCancelIsAtomic() {
        val slot = DelayedCleanupSlot()
        var starts = 0
        val first = Job()
        assertTrue(slot.launchIfNeeded(7L) { starts++; first })
        assertFalse("同代次已有清理在跑 → 复用，不启动第二份", slot.launchIfNeeded(7L) { starts++; Job() })
        assertEquals(1, starts)
        val second = Job()
        assertTrue("旧代次任务必须被取消并替换为当前代次", slot.launchIfNeeded(8L) { starts++; second })
        assertEquals(2, starts)
        assertTrue("旧代次任务应被取消", first.isCancelled)
        slot.clear(1L) // 旧 token 不得清掉新任务
        assertFalse(slot.launchIfNeeded(8L) { starts++; Job() })
        slot.cancel()
        assertTrue("cancel 后旧任务被取消", second.isCancelled)
        assertTrue("cancel 后可重新调度", slot.launchIfNeeded(9L) { starts++; Job() })
        assertEquals(3, starts)
    }

    // ===== 1.0.16 第十轮追加审计：同会话停止不许被吞 / restore START 终态 =====

    @Test
    fun activeSessionStopTimeoutOnlyPreservesConfirmedNewSession() {
        // acceptSeq 相等 = 同一会话：必须真实收尾，绝不能保留 STARTED/STARTING 吞掉停止。
        assertEquals(
            StopTimeoutPolicy.ActiveSessionDecision.STOP_SAME_SESSION,
            StopTimeoutPolicy.decideActiveSession(acceptSeqAtSubmit = 2L, currentAcceptSeq = 2L),
        )
        // acceptSeq 已知且已前进 = 新会话：允许保留。
        assertEquals(
            StopTimeoutPolicy.ActiveSessionDecision.PRESERVE_NEW_SESSION,
            StopTimeoutPolicy.decideActiveSession(acceptSeqAtSubmit = 2L, currentAcceptSeq = 3L),
        )
        // acceptSeq 无法判定（< 0）：保守按同一会话处理。
        assertEquals(
            StopTimeoutPolicy.ActiveSessionDecision.STOP_SAME_SESSION,
            StopTimeoutPolicy.decideActiveSession(acceptSeqAtSubmit = -1L, currentAcceptSeq = 5L),
        )
        assertTrue(StopTimeoutPolicy.mustStopSameSessionForActiveStatus(ConnectionStatus.STARTED, 2L, 2L))
        assertTrue(StopTimeoutPolicy.mustStopSameSessionForActiveStatus(ConnectionStatus.STARTING, 2L, 2L))
        assertTrue(StopTimeoutPolicy.mustStopSameSessionForActiveStatus(ConnectionStatus.STARTED, -1L, 5L))
        assertFalse(StopTimeoutPolicy.mustStopSameSessionForActiveStatus(ConnectionStatus.STARTED, 2L, 3L))
        assertFalse(StopTimeoutPolicy.mustStopSameSessionForActiveStatus(ConnectionStatus.STOPPED, 2L, 2L))

        // 停止清理路径的健康跳过同样必须确认新会话：同会话健康 STARTED 不得跳过。
        assertFalse(
            StartLockWaitPolicy.isHealthyNewSession(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                serviceMode = ServiceMode.VPN,
                tunEstablished = true,
                guardBlocking = false,
                acceptSeqAtSchedule = 2L,
                currentAcceptSeq = 2L,
            ),
        )
        assertFalse(
            StartLockWaitPolicy.isHealthyNewSession(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                serviceMode = ServiceMode.VPN,
                tunEstablished = true,
                guardBlocking = false,
                acceptSeqAtSchedule = -1L,
                currentAcceptSeq = 5L,
            ),
        )
        assertTrue(
            StartLockWaitPolicy.isHealthyNewSession(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                serviceMode = ServiceMode.VPN,
                tunEstablished = true,
                guardBlocking = false,
                acceptSeqAtSchedule = 2L,
                currentAcceptSeq = 3L,
            ),
        )
        assertFalse(
            StartLockWaitPolicy.isHealthyNewSession(
                status = ConnectionStatus.STARTING,
                hasEngine = true,
                serviceMode = ServiceMode.VPN,
                tunEstablished = true,
                guardBlocking = false,
                acceptSeqAtSchedule = 2L,
                currentAcceptSeq = 3L,
            ),
        )
    }

    @Test
    fun rejectedRestoreStartWritesTerminalStatusInsteadOfStayingStarting() {
        // restore/trampoline START 在入口已把状态写成 STARTING：被队列拒绝/超时必须写 FAILED。
        assertEquals(
            QueueRejectionSideEffectPolicy.StartTerminalAction.WRITE_FAILED,
            QueueRejectionSideEffectPolicy.decideStartTerminal(
                isRestoreStart = true,
                requestGeneration = 7L,
                currentGeneration = 7L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 2L,
                status = ConnectionStatus.STARTING,
            ),
        )
        // 普通 START 被拒绝时当前 STARTING 属于另一会话：保留，不覆盖。
        assertEquals(
            QueueRejectionSideEffectPolicy.StartTerminalAction.PRESERVE_CURRENT_SESSION,
            QueueRejectionSideEffectPolicy.decideStartTerminal(
                isRestoreStart = false,
                requestGeneration = 7L,
                currentGeneration = 7L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 2L,
                status = ConnectionStatus.STARTING,
            ),
        )
        // 健康 STARTED 会话（哪怕是 restore START 被拒）不得被覆盖成 FAILED。
        assertEquals(
            QueueRejectionSideEffectPolicy.StartTerminalAction.PRESERVE_CURRENT_SESSION,
            QueueRejectionSideEffectPolicy.decideStartTerminal(
                isRestoreStart = true,
                requestGeneration = 7L,
                currentGeneration = 7L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 2L,
                status = ConnectionStatus.STARTED,
            ),
        )
        // 旧代次 / 新会话已接受的 restore START 拒绝不得污染当前会话。
        assertEquals(
            QueueRejectionSideEffectPolicy.StartTerminalAction.PRESERVE_CURRENT_SESSION,
            QueueRejectionSideEffectPolicy.decideStartTerminal(
                isRestoreStart = true,
                requestGeneration = 7L,
                currentGeneration = 8L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 2L,
                status = ConnectionStatus.STARTING,
            ),
        )
        assertEquals(
            QueueRejectionSideEffectPolicy.StartTerminalAction.PRESERVE_CURRENT_SESSION,
            QueueRejectionSideEffectPolicy.decideStartTerminal(
                isRestoreStart = true,
                requestGeneration = 7L,
                currentGeneration = 7L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 3L,
                status = ConnectionStatus.STARTING,
            ),
        )
        // 非活跃状态：restore START 被拒绝写 FAILED 终态。
        assertEquals(
            QueueRejectionSideEffectPolicy.StartTerminalAction.WRITE_FAILED,
            QueueRejectionSideEffectPolicy.decideStartTerminal(
                isRestoreStart = true,
                requestGeneration = 7L,
                currentGeneration = 7L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 2L,
                status = ConnectionStatus.STOPPED,
            ),
        )
        assertEquals(ConnectionStatus.FAILED, QueueRejectionSideEffectPolicy.startTerminalStatus())

        // finalizeStarting 门禁：默认仍保留 STARTING；restore START 才允许覆盖写终态。
        assertFalse(
            QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(
                requestGeneration = 7L,
                currentGeneration = 7L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 2L,
                status = ConnectionStatus.STARTING,
            ),
        )
        assertTrue(
            QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(
                requestGeneration = 7L,
                currentGeneration = 7L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 2L,
                status = ConnectionStatus.STARTING,
                finalizeStarting = true,
            ),
        )
        assertFalse(
            QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(
                requestGeneration = 7L,
                currentGeneration = 7L,
                acceptSeqAtSubmit = 2L,
                currentAcceptSeq = 2L,
                status = ConnectionStatus.STARTED,
                finalizeStarting = true,
            ),
        )
    }

    // ===== 1.0.16 第十轮追加审计：stop 自动重试 / onDestroy 主线程预算 / 迟到停止观测 =====

    @Test
    fun stopFlowRetryPolicyIsBoundedBacksOffAndChecksResidual() {
        assertTrue("自动重试次数必须有界", StopFlowRetryPolicy.MAX_AUTO_RETRIES in 1..5)
        assertTrue(StopFlowRetryPolicy.RETRY_DELAY_MS > 0L)
        assertTrue(StopFlowRetryPolicy.RETRY_LOCK_WAIT_MS > 0L)
        // 递增退避：第 2 次重试等待必须大于第 1 次。
        assertTrue(
            StopFlowRetryPolicy.delayMsForAttempt(2) > StopFlowRetryPolicy.delayMsForAttempt(1),
        )
        // 有界次数：0..MAX-1 可再排，MAX 起不再自动重试。
        assertTrue(StopFlowRetryPolicy.canScheduleAutoRetry(0))
        assertTrue(StopFlowRetryPolicy.canScheduleAutoRetry(StopFlowRetryPolicy.MAX_AUTO_RETRIES - 1))
        assertFalse(StopFlowRetryPolicy.canScheduleAutoRetry(StopFlowRetryPolicy.MAX_AUTO_RETRIES))
        assertFalse(StopFlowRetryPolicy.canScheduleAutoRetry(-1))

        // 只有「代次/acceptSeq 未变 + 仍有引擎/守卫残留」才允许重试。
        assertTrue(StopFlowRetryPolicy.shouldAttemptRetry(7L, 7L, 2L, 2L, engineStopConfirmed = false, guardResidualMaybe = false))
        assertTrue(StopFlowRetryPolicy.shouldAttemptRetry(7L, 7L, 2L, 2L, engineStopConfirmed = true, guardResidualMaybe = true))
        assertFalse("旧代次不得重试", StopFlowRetryPolicy.shouldAttemptRetry(7L, 8L, 2L, 2L, false, false))
        assertFalse("同代次新会话已接受不得重试", StopFlowRetryPolicy.shouldAttemptRetry(7L, 7L, 2L, 3L, false, false))
        assertFalse("已确认停止且无守卫残留不得再重试", StopFlowRetryPolicy.shouldAttemptRetry(7L, 7L, 2L, 2L, true, false))

        val scheduled = StopFlowRetryPolicy.retryScheduledMessage("stopFlow", 7L, 1, scheduled = true)
        assertTrue(scheduled.contains("scheduled"))
        assertTrue(scheduled.contains("attempt=1"))
        val deduped = StopFlowRetryPolicy.retryScheduledMessage("stopFlow", 7L, 1, scheduled = false)
        assertTrue(deduped.contains("dedup"))
        assertTrue(StopFlowRetryPolicy.retryDedupedMessage("stopFlow", 7L).contains("deduped"))
        assertTrue(StopFlowRetryPolicy.retryExhaustedMessage("stopFlow", 2).contains("重试"))
        assertTrue(StopFlowRetryPolicy.retryExhaustedMessage("stopFlow", 2).contains("收尾入口"))
    }

    @Test
    fun serviceDestroyMainThreadBudgetStaysBelowAnrThreshold() {
        assertTrue(
            "onDestroy 主线程总等待必须 ≤3s，远低于 ANR 5s",
            ServiceDestroyPolicy.MAIN_THREAD_BUDGET_MS in 1..3_000L,
        )
        assertTrue(ServiceDestroyPolicy.MAIN_THREAD_BUDGET_MS < 5_000L)
        assertTrue(ServiceDestroyPolicy.FINALIZE_BUDGET_MS >= ServiceDestroyPolicy.MAIN_THREAD_BUDGET_MS)
        assertEquals(0L, ServiceDestroyPolicy.remainingBudgetMs(deadlineMs = 1_000L, nowMs = 1_500L))
        assertEquals(500L, ServiceDestroyPolicy.remainingBudgetMs(deadlineMs = 1_000L, nowMs = 500L))
        assertTrue(ServiceDestroyPolicy.mustFinalizeAsync(0L))
        assertFalse(ServiceDestroyPolicy.mustFinalizeAsync(1L))
        val message = ServiceDestroyPolicy.asyncFinalizeMessage(
            budgetMs = ServiceDestroyPolicy.MAIN_THREAD_BUDGET_MS,
            pendingStops = 1,
            pendingStarts = 2,
            engines = 3,
        )
        assertTrue(message.contains("异步"))
        assertTrue(message.contains("收尾入口"))
        assertTrue(message.contains("engineStopConfirmed=false"))
        assertTrue(ServiceDestroyPolicy.finalizeBudgetExhaustedMessage("engineStop").contains("未确认"))
    }

    @Test
    fun lateEngineStopCompletionIsObservableNotSilent() {
        val stopped = EngineStopBoundPolicy.lateCompletionMessage(
            "sing-box",
            SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED,
        )
        assertTrue(stopped.contains("late engine.stop completion"))
        assertTrue(stopped.contains("sing-box"))
        assertTrue(stopped.contains("STOPPED"))
        val timedOut = EngineStopBoundPolicy.lateCompletionMessage(
            "mihomo",
            SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT,
        )
        assertTrue(timedOut.contains("TIMED_OUT"))
        // 迟到完成仍不得覆盖新引擎/新会话（只有当前无引擎 + 代次未变才可写状态）。
        assertFalse(
            EngineStopBoundPolicy.shouldApplyStopResult(
                stoppedEngine = "old",
                currentEngine = "new",
                stopSessionGeneration = 5L,
                currentSessionGeneration = 5L,
            ),
        )
        assertFalse(
            EngineStopBoundPolicy.shouldApplyStopResult(
                stoppedEngine = "old",
                currentEngine = null,
                stopSessionGeneration = 5L,
                currentSessionGeneration = 6L,
            ),
        )
    }

    // ===== 1.0.16 第十一轮追加审计：原子盖戳入队 / 正常 Stop acceptSeq 复检 / 逐条过期 =====

    @Test
    fun controlCommandStampGateAlwaysOverridesPresetAcceptSeq() {
        val lock = Any()
        val seq = java.util.concurrent.atomic.AtomicLong(3L)
        val enqueued = mutableListOf<SessionControlCommand>()
        val gate = ControlCommandStampGate(lock, { seq.get() }) {
            enqueued += it
            true
        }

        // 预置 -1 与调用方预置值（99/42/7）都必须被锁内当前 acceptSeq 覆盖，不得绕过盖戳。
        gate.submit(
            SessionControlCommand.Start(
                source = "ACTION_START",
                requestGeneration = 1L,
                startId = 1,
                acceptSeqAtSubmit = -1L,
            ),
        )
        gate.submit(
            SessionControlCommand.Reload(
                source = "ACTION_RELOAD",
                requestGeneration = 1L,
                startId = 2,
                acceptSeqAtSubmit = 99L,
            ),
        )
        gate.submit(
            SessionControlCommand.CycleMode(
                source = "ACTION_CYCLE_MODE",
                requestGeneration = 1L,
                acceptSeqAtSubmit = 42L,
            ),
        )
        gate.submit(
            SessionControlCommand.Stop(
                source = "ACTION_STOP",
                stopGeneration = 1L,
                userStop = true,
                stopStartId = 1,
                acceptSeqAtSubmit = 7L,
            ),
        )

        assertEquals(listOf(3L, 3L, 3L, 3L), enqueued.map { it.acceptSeqAtSubmit })
        assertEquals(4, enqueued.size)
    }

    @Test
    fun controlCommandStampGateHoldsSharedLockAcrossStampAndEnqueue() {
        val lock = Any()
        val seq = java.util.concurrent.atomic.AtomicLong(5L)
        val bumpDone = java.util.concurrent.CountDownLatch(1)
        var acceptSeqChangedDuringEnqueue = true
        val gate = ControlCommandStampGate(lock, { seq.get() }) {
            val bumper = Thread {
                synchronized(lock) { seq.incrementAndGet() }
                bumpDone.countDown()
            }
            bumper.start()
            // 入队回调仍在 controlStateLock 内：并发的 acceptSeq 递增必须被挡在锁外。
            acceptSeqChangedDuringEnqueue =
                bumpDone.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            true
        }
        val result = gate.submit(
            SessionControlCommand.Start(
                source = "ACTION_START",
                requestGeneration = 1L,
                startId = 1,
                acceptSeqAtSubmit = 99L,
            ),
        )

        assertEquals(5L, result.command.acceptSeqAtSubmit)
        assertFalse("盖戳与入队期间必须持有同一把锁，acceptSeq 不得交错递增", acceptSeqChangedDuringEnqueue)
        assertTrue("提交返回后锁释放，等待的递增必须完成", bumpDone.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(6L, seq.get())
    }

    @Test
    fun stopRequestPolicyRejectsSameGenerationNewSessionAcceptSeq() {
        assertNull(StopRequestPolicy.staleAcceptSeqReason(acceptSeqAtSubmit = 2L, currentAcceptSeq = 2L))
        assertNull(StopRequestPolicy.staleAcceptSeqReason(acceptSeqAtSubmit = -1L, currentAcceptSeq = 9L))
        val reason = StopRequestPolicy.staleAcceptSeqReason(acceptSeqAtSubmit = 2L, currentAcceptSeq = 3L)
        assertNotNull(reason)
        assertTrue(reason!!.contains("stale acceptSeq"))
        assertTrue(reason.contains("2"))
        assertTrue(reason.contains("3"))
    }

    @Test
    fun expireNextRemovesOneExpiredCommandAtATime() {
        var clock = 0L
        val queue = SessionControlQueue(nowMs = { clock })
        assertTrue(
            queue.submit(
                SessionControlCommand.Start(source = "ACTION_START", requestGeneration = 1L, startId = 1),
            ),
        )
        assertTrue(
            queue.submit(
                SessionControlCommand.Stop(
                    source = "ACTION_STOP",
                    stopGeneration = 2L,
                    userStop = true,
                    stopStartId = 2,
                ),
            ),
        )
        clock = StopLockWaitPolicy.MAX_WAIT_MS - 1
        assertNull(queue.expireNext())
        assertEquals(2, queue.pendingCount())

        clock = StopLockWaitPolicy.MAX_WAIT_MS
        assertEquals("ACTION_START", queue.expireNext()?.command?.source)
        assertEquals("每次只取一条，剩余命令仍在队列里", 1, queue.pendingCount())
        assertEquals("ACTION_STOP", queue.expireNext()?.command?.source)
        assertTrue(queue.pendingSnapshot().isEmpty())
        assertNull(queue.expireNext())
    }

    // ===== 1.0.16 第十一轮追加审计：finalizer 会话归属守卫 + 总预算硬上限 =====

    @Test
    fun finalizeDestroyPolicyRequiresGenerationAndAcceptSeqAndHardBudget() {
        // 仍属于所属会话（generation + acceptSeq 都未变）才允许步骤。
        assertTrue(FinalizeDestroyPolicy.isCurrent(5L, 5L, 2L, 2L))
        assertFalse("代次已前进（新停止/新会话）不得继续 finalize", FinalizeDestroyPolicy.isCurrent(5L, 6L, 2L, 2L))
        assertFalse("同代次但新会话已接受（acceptSeq 前进）不得继续 finalize", FinalizeDestroyPolicy.isCurrent(5L, 5L, 2L, 3L))
        assertTrue("acceptSeq 未捕获（<0）按旧路径只比代次", FinalizeDestroyPolicy.isCurrent(5L, 5L, -1L, 9L))

        // 步骤门禁：stale 优先于预算；预算为 0 时任何等待步骤必须跳过。
        assertEquals(
            FinalizeDestroyPolicy.Decision.STALE_IGNORE,
            FinalizeDestroyPolicy.decideStep(5L, 6L, 2L, 2L, remainingBudgetMs = 100L),
        )
        assertEquals(
            FinalizeDestroyPolicy.Decision.BUDGET_EXHAUSTED,
            FinalizeDestroyPolicy.decideStep(5L, 5L, 2L, 2L, remainingBudgetMs = 0L),
        )
        assertEquals(
            FinalizeDestroyPolicy.Decision.PROCEED,
            FinalizeDestroyPolicy.decideStep(5L, 5L, 2L, 2L, remainingBudgetMs = 1L),
        )
        assertFalse(FinalizeDestroyPolicy.shouldRunStep(5L, 5L, 2L, 2L, 0L))
        assertTrue(FinalizeDestroyPolicy.shouldRunStep(5L, 5L, 2L, 2L, 1L))
        // 清 user-stop marker 前同样必须校验会话归属：过期 finalizer 不得清 marker。
        assertTrue(FinalizeDestroyPolicy.shouldClearUserStopMarker(5L, 5L, 2L, 2L))
        assertFalse(FinalizeDestroyPolicy.shouldClearUserStopMarker(5L, 6L, 2L, 2L))
        assertFalse(FinalizeDestroyPolicy.shouldClearUserStopMarker(5L, 5L, 2L, 3L))

        // 等待时长按剩余总预算截断（不是每步各自给完整超时）。
        assertEquals(1_000L, FinalizeDestroyPolicy.boundedWaitMs(2_000L, 1_000L))
        assertEquals(2_000L, FinalizeDestroyPolicy.boundedWaitMs(2_000L, 5_000L))
        assertEquals(0L, FinalizeDestroyPolicy.boundedWaitMs(2_000L, 0L))
        assertEquals(0L, FinalizeDestroyPolicy.boundedWaitMs(-5L, 1_000L))
        assertEquals(300L, FinalizeDestroyPolicy.stopFlowBudgetMs(2_000L, 300L))

        val stale = FinalizeDestroyPolicy.staleSkipMessage("pendingStops", 5L, 6L, 2L, 2L)
        assertTrue(stale.contains("stale onDestroy finalize step skipped"))
        assertTrue(stale.contains("pendingStops"))
        assertTrue(stale.contains("不写状态"))
        assertTrue(stale.contains("不重派 START"))
        assertTrue(stale.contains("不清 marker"))
        assertTrue(FinalizeDestroyPolicy.budgetExhaustedMessage("engineStop").contains("预算耗尽"))
    }

    @Test
    fun startRedispatchDecisionIgnoresBudgetButDistinguishesStaleOwnership() {
        assertEquals(
            "预算耗尽不是 redispatch 的拒绝原因",
            FinalizeDestroyPolicy.RedispatchDecision.ALLOW,
            FinalizeDestroyPolicy.redispatchDecision(5L, 5L, 2L, 2L),
        )
        assertEquals(
            "新 generation 归属变化才拒绝重派",
            FinalizeDestroyPolicy.RedispatchDecision.STALE_IGNORE,
            FinalizeDestroyPolicy.redispatchDecision(5L, 6L, 2L, 2L),
        )
        assertEquals(
            "同 generation 的新 acceptSeq 也使旧 finalizer stale",
            FinalizeDestroyPolicy.RedispatchDecision.STALE_IGNORE,
            FinalizeDestroyPolicy.redispatchDecision(5L, 5L, 2L, 3L),
        )
    }

    @Test
    fun finalizeDestroyGuardBudgetIsCumulativeHardCapAcrossSteps() {
        var now = 0L
        var generation = 7L
        var acceptSeq = 4L
        val guard = FinalizeDestroyGuard(
            finalizeGeneration = 7L,
            finalizeAcceptSeq = 4L,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
            nowMs = { now },
            budgetMs = ServiceDestroyPolicy.FINALIZE_BUDGET_MS,
        )
        assertEquals(ServiceDestroyPolicy.FINALIZE_BUDGET_MS, guard.remainingBudgetMs())
        assertTrue(guard.allowsStep())
        // 第一步等待截断到剩余预算。
        assertEquals(
            ServiceDestroyPolicy.FINALIZE_BUDGET_MS,
            guard.boundedWaitMs(ServiceDestroyPolicy.FINALIZE_BUDGET_MS * 10),
        )
        // 第一步消耗 3s：第二步只能拿到剩余 5s。
        now = 3_000L
        assertEquals(ServiceDestroyPolicy.FINALIZE_BUDGET_MS - 3_000L, guard.remainingBudgetMs())
        assertEquals(1_500L, guard.boundedWaitMs(1_500L))
        assertEquals(
            ServiceDestroyPolicy.FINALIZE_BUDGET_MS - 3_000L,
            guard.boundedWaitMs(ServiceDestroyPolicy.FINALIZE_BUDGET_MS),
        )
        // 累计消耗完总预算：后续步骤一律 BUDGET_EXHAUSTED（不能再拿一份新的超时）。
        now = ServiceDestroyPolicy.FINALIZE_BUDGET_MS
        assertEquals(0L, guard.remainingBudgetMs())
        assertEquals(FinalizeDestroyPolicy.Decision.BUDGET_EXHAUSTED, guard.decideStep())
        assertFalse(guard.allowsStep())
        assertEquals(0L, guard.boundedWaitMs(2_000L))
        assertTrue(guard.budgetExhaustedMessage("guardConfirm").contains("预算耗尽"))

        // 期间代次/acceptSeq 前进：即使还有预算也必须 stale 跳过。
        now = 1_000L
        generation = 8L
        assertEquals(FinalizeDestroyPolicy.Decision.STALE_IGNORE, guard.decideStep())
        assertFalse(guard.allowsStep())
        assertTrue(guard.staleSkipMessage("writeState").contains("stale"))

        // 同代次新会话被接受（acceptSeq 前进）同样 stale。
        generation = 7L
        acceptSeq = 5L
        assertFalse(guard.allowsStep())
        assertEquals(FinalizeDestroyPolicy.Decision.STALE_IGNORE, guard.decideStep())
    }

    @Test
    fun stopFlowGuardStopBudgetIsBoundedByPolicyConstant() {
        assertTrue(EngineStopBoundPolicy.STOPFLOW_GUARD_STOP_TIMEOUT_MS in 1..5_000L)
        val msg = EngineStopBoundPolicy.guardStopBudgetExhaustedMessage("stopFlow")
        assertTrue(msg.contains("预算已耗尽"))
        assertTrue(msg.contains("收尾入口"))
    }

    // ===== 1.0.16 第十一轮追加审计：destroy 重派 restore START 与终态一致 =====

    @Test
    fun destroyNeverRedispatchesRestoreStartAfterFailedTerminalWritten() {
        val restoreStart = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = 7L,
            startId = 1,
            userInitiated = false,
            restore = true,
            restoreTarget = "xray",
            restartGeneration = "1000-42",
        )
        assertFalse(
            "destroy 已写 FAILED(service-destroyed) 时重派 restore START 会复活自动恢复",
            SessionDestroyDrainPolicy.shouldRedispatchStartAfterDestroy(
                restoreStart,
                restoreTerminalWritten = true,
            ),
        )
        assertTrue(
            "destroy 未写 restore 终态时允许按原 extra 重派",
            SessionDestroyDrainPolicy.shouldRedispatchStartAfterDestroy(
                restoreStart,
                restoreTerminalWritten = false,
            ),
        )
        val userStart = restoreStart.copy(
            restore = false,
            restoreTarget = null,
            restartGeneration = null,
        )
        assertTrue(
            "非 restore 的用户 START 仍可重派（保留 userInitiated）",
            SessionDestroyDrainPolicy.shouldRedispatchStartAfterDestroy(
                userStart,
                restoreTerminalWritten = true,
            ),
        )
    }

    @Test
    fun startCommandKeepsRestoreExtrasForDestroyRedispatch() {
        val start = SessionControlCommand.Start(
            source = "ACTION_START",
            requestGeneration = 7L,
            startId = 3,
            userInitiated = false,
            restore = true,
            restoreTarget = "xray",
            restartGeneration = "1000-42",
        )
        assertEquals("xray", start.restoreTarget)
        assertEquals("1000-42", start.restartGeneration)
        val copied = start.copy(acceptSeqAtSubmit = 5L)
        assertEquals("xray", copied.restoreTarget)
        assertEquals("1000-42", copied.restartGeneration)
        assertTrue(copied.restore)
        assertFalse(copied.userInitiated)
    }

    // ===== 1.0.16 第十二轮追加审计：finalizer 排空 StopRequested / 进程级共享代次 / 硬预算截断 =====

    @Test
    fun finalizerDrainedStopRequestedUsesCurrentGenerationWithoutAdvancing() {
        // 排空 StopRequested（stopGeneration==null）：沿用 expectedGeneration，不推进代次。
        assertEquals(
            7L,
            FinalizeDestroyPolicy.drainedStopGeneration(expectedGeneration = 7L, currentGeneration = 7L),
        )
        assertEquals(
            7L,
            FinalizeDestroyPolicy.drainedStopGeneration(expectedGeneration = null, currentGeneration = 7L),
        )
        // expectedGeneration 已不是当前代次：该 StopRequested 已 stale，必须丢弃（不得再推进代次）。
        assertNull(
            FinalizeDestroyPolicy.drainedStopGeneration(expectedGeneration = 6L, currentGeneration = 7L),
        )
        // 不推进代次 → finalizer 自身仍 current，后续步骤不会被误判 stale。
        val resolved = FinalizeDestroyPolicy.drainedStopGeneration(7L, 7L)
        assertNotNull(resolved)
        assertTrue(FinalizeDestroyPolicy.isCurrent(resolved!!, 7L, 2L, 2L))
    }

    @Test
    fun processSharedGenerationAndAcceptSeqAreVisibleAcrossServiceInstances() {
        SessionGeneration.resetSharedForTest(generation = 5L, acceptSeq = 2L)
        try {
            val oldInstance = SessionGeneration.sharedFromPersisted(5L)
            val newInstance = SessionGeneration.sharedFromPersisted(5L)

            // 新实例推进代次 → 旧实例（旧 finalizer）立即看到同一值。
            assertEquals(6L, newInstance.next())
            assertEquals("旧实例必须感知新实例推进的代次", 6L, oldInstance.current())
            assertFalse(oldInstance.isCurrent(5L))
            assertFalse(
                "旧 finalizer 捕获的 generation 已过期",
                FinalizeDestroyPolicy.isCurrent(
                    finalizeGeneration = 5L,
                    currentGeneration = oldInstance.current(),
                    finalizeAcceptSeq = 2L,
                    currentAcceptSeq = SessionGeneration.currentSharedAcceptSeq(),
                ),
            )

            // 新实例接受新会话（acceptSeq 递增，代次不变）→ 旧实例看到 acceptSeq 变化。
            SessionGeneration.sharedAcceptSeq().incrementAndGet()
            assertEquals(3L, SessionGeneration.currentSharedAcceptSeq())
            assertFalse(
                "同代次新会话已接受：旧 finalizer 必须过期",
                FinalizeDestroyPolicy.isCurrent(
                    finalizeGeneration = 6L,
                    currentGeneration = oldInstance.current(),
                    finalizeAcceptSeq = 2L,
                    currentAcceptSeq = SessionGeneration.currentSharedAcceptSeq(),
                ),
            )

            // 同进程后续实例从持久化恢复不得把共享代次回退。
            val restarted = SessionGeneration.sharedFromPersisted(5L)
            assertEquals(6L, restarted.current())
            assertTrue(SessionGeneration.sharedControlStateLock() === SessionGeneration.sharedControlStateLock())
            assertTrue(SessionGeneration.sharedSessionMutex() === SessionGeneration.sharedSessionMutex())
        } finally {
            SessionGeneration.resetSharedForTest()
        }
    }

    @Test
    fun finalizeDestroyBudgetExhaustedBlocksStateWritesAndRedispatch() {
        // 1.0.16 第十二轮：总预算耗尽后，状态写入/重派 START 等所有步骤都不得再执行。
        var now = 0L
        var generation = 5L
        var acceptSeq = 2L
        var status = ConnectionStatus.STARTED
        var redispatched = 0
        val guard = FinalizeDestroyGuard(
            finalizeGeneration = 5L,
            finalizeAcceptSeq = 2L,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
            nowMs = { now },
            budgetMs = 100L,
        )
        now = 100L
        assertEquals(FinalizeDestroyPolicy.Decision.BUDGET_EXHAUSTED, guard.decideStep())
        assertFalse(guard.allowsStep())
        if (guard.allowsStep()) status = ConnectionStatus.STOPPED
        if (guard.allowsStep()) redispatched++
        assertEquals(ConnectionStatus.STARTED, status)
        assertEquals(0, redispatched)
        // 预算耗尽后即使代次/acceptSeq 仍匹配也不得执行。
        assertEquals(5L, generation)
        assertEquals(2L, acceptSeq)
    }

    @Test
    fun restoreTerminalAndRedispatchUseOneAtomicRule() {
        // 1.0.16 第十二轮：销毁已写 restore 终局时不得重派 restore START；非 restore 用户 START 仍可重派。
        assertFalse(
            com.yuybox.app.system.RestoreSignalPolicy.shouldRedispatchAfterTerminal(
                startRestore = true,
                terminalWritten = true,
            ),
        )
        assertTrue(
            com.yuybox.app.system.RestoreSignalPolicy.shouldRedispatchAfterTerminal(
                startRestore = false,
                terminalWritten = true,
            ),
        )
        assertTrue(
            com.yuybox.app.system.RestoreSignalPolicy.shouldRedispatchAfterTerminal(
                startRestore = true,
                terminalWritten = false,
            ),
        )
        // 执行期 TTL 到期必须给出 failed(timeout) 终局，而不是继续悬挂。
        val timeout = com.yuybox.app.system.RestoreSignalPolicy.timeoutStatus()
        assertTrue(com.yuybox.app.system.RestoreHandoffPolicy.isFailedStatus(timeout))
        assertTrue(com.yuybox.app.system.RestoreHandoffPolicy.isTerminalStatus(timeout))
        assertTrue(timeout.contains("timeout"))
    }

    @Test
    fun restoreTokenTtlTrampolineTimeoutAndAbortOrderAreEnforced() {
        // 1.0.16 第十三轮：restore token 带随机部分与 TTL，过期令牌不被接受。
        val now = 1_000_000L
        val token = com.yuybox.app.system.RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "a1b2c3d4")
        val other = com.yuybox.app.system.RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "f9e8d7c6")
        assertTrue(
            com.yuybox.app.system.RestoreHandoffPolicy.restoreRestartTokenMatches(token, token, token, now),
        )
        assertFalse(
            "过期 token 不得被服务入口接受",
            com.yuybox.app.system.RestoreHandoffPolicy.restoreRestartTokenMatches(
                token,
                token,
                token,
                now + com.yuybox.app.system.RestoreHandoffPolicy.RESTORE_TOKEN_TTL_MS + 1L,
            ),
        )
        assertFalse(
            "不匹配 token 不得被服务入口接受",
            com.yuybox.app.system.RestoreHandoffPolicy.restoreRestartTokenMatches(other, other, token, now),
        )

        // 跳板 TTL 超时：非终局写 failed(timeout)，已有终局不覆盖。
        val ackTimeout = com.yuybox.app.system.RestoreHandoffPolicy.timeoutTerminalIfNotTerminal(
            com.yuybox.app.system.RestoreHandoffPolicy.STATUS_REQUESTED,
            "trampoline-ack-timeout",
        )
        assertTrue(com.yuybox.app.system.RestoreHandoffPolicy.isFailedStatus(ackTimeout))
        assertTrue(com.yuybox.app.system.RestoreHandoffPolicy.isTerminalStatus(ackTimeout))
        assertNull(
            com.yuybox.app.system.RestoreHandoffPolicy.timeoutTerminalIfNotTerminal(
                com.yuybox.app.system.RestoreHandoffPolicy.STATUS_STARTED,
                "trampoline-ack-timeout",
            ),
        )

        // abort 收尾顺序：先写终局，再清 restore-request，最后失效 generation。
        val steps = com.yuybox.app.system.RestoreHandoffPolicy.abortCleanupSteps(
            roundOwnsGeneration = true,
            terminalAlreadyWritten = false,
        )
        assertEquals(
            listOf(
                com.yuybox.app.system.RestoreHandoffPolicy.AbortCleanupStep.WRITE_TERMINAL,
                com.yuybox.app.system.RestoreHandoffPolicy.AbortCleanupStep.CLEAR_RESTORE_REQUEST,
                com.yuybox.app.system.RestoreHandoffPolicy.AbortCleanupStep.INVALIDATE_GENERATION,
            ),
            steps,
        )
        assertTrue(
            "旧轮次 abort 不得清掉新轮次的恢复请求/generation",
            com.yuybox.app.system.RestoreHandoffPolicy.abortCleanupSteps(
                roundOwnsGeneration = false,
                terminalAlreadyWritten = false,
            ).isEmpty(),
        )
    }

    @Test
    fun guardTakeoverGateSkipsStartWhenSessionSupersededBeforeTakeover() {
        // 1.0.16 收尾轮：接管前复检发现会话已被取代（acceptSeq 或 generation 前进）→ 绝不启动守卫。
        val lock = Any()
        var generation = 5L
        var acceptSeq = 2L
        var starts = 0
        var rollbacks = 0
        val gate = GuardTakeoverGate(
            lock = lock,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
        )

        // 同代次新会话已被接受（acceptSeq 前进）。
        acceptSeq = 3L
        assertEquals(
            GuardTakeoverGate.Outcome.SKIPPED_STALE,
            gate.takeover(
                expectedGeneration = 5L,
                expectedAcceptSeq = 2L,
                startGuard = { _ -> starts++; true },
                rollbackGuard = { _ -> rollbacks++; GuardTakeoverRollbackResult.STOPPED },
            ),
        )

        // 新停止推进代次（generation 前进）。
        generation = 6L
        assertEquals(
            GuardTakeoverGate.Outcome.SKIPPED_STALE,
            gate.takeover(
                expectedGeneration = 5L,
                expectedAcceptSeq = 3L,
                startGuard = { _ -> starts++; true },
                rollbackGuard = { _ -> rollbacks++; GuardTakeoverRollbackResult.STOPPED },
            ),
        )

        assertEquals("被取代时不得启动守卫", 0, starts)
        assertEquals(0, rollbacks)
    }

    @Test
    fun guardTakeoverGateRollsBackGuardWhenSupersededDuringStart() {
        // 1.0.16 收尾轮：启动守卫期间同代次新会话被接受 → 启动后在锁内复检发现被取代，立即停守卫回滚。
        val lock = Any()
        var generation = 5L
        var acceptSeq = 2L
        var guardStarted = false
        var rollbacks = 0
        val gate = GuardTakeoverGate(
            lock = lock,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
        )

        val outcome = gate.takeover(
            expectedGeneration = 5L,
            expectedAcceptSeq = 2L,
            startGuard = { _ ->
                guardStarted = true
                synchronized(lock) { acceptSeq = 3L } // 启动阻塞期间新会话被接受
                true
            },
            rollbackGuard = { _ ->
                rollbacks++
                guardStarted = false
                GuardTakeoverRollbackResult.STOPPED
            },
        )

        assertEquals(GuardTakeoverGate.Outcome.ROLLED_BACK, outcome)
        assertEquals("启动后发现被取代必须停守卫回滚", 1, rollbacks)
        assertFalse("守卫不得继续黑洞新会话", guardStarted)
    }

    @Test
    fun guardTakeoverGateKeepsConfirmedGuardWhenSessionStillCurrent() {
        // 会话仍当前且守卫确认建立：不得误回滚。
        val lock = Any()
        var generation = 5L
        var acceptSeq = 2L
        var guardStarted = false
        var rollbacks = 0
        val gate = GuardTakeoverGate(
            lock = lock,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
        )

        val outcome = gate.takeover(
            expectedGeneration = 5L,
            expectedAcceptSeq = 2L,
            startGuard = { _ ->
                guardStarted = true
                true
            },
            rollbackGuard = { _ ->
                rollbacks++
                GuardTakeoverRollbackResult.FAILED
            },
        )

        assertEquals(GuardTakeoverGate.Outcome.CONFIRMED, outcome)
        assertEquals(0, rollbacks)
        assertTrue(guardStarted)
    }

    @Test
    fun guardTakeoverRollbackActionSeparatesUserStopFromNewSession() {
        // 1.0.16 收尾轮：回滚策略区分「用户停止/新停止」与「同代次新会话被接受」。
        assertEquals(
            GuardTakeoverPolicy.TakeoverRollbackAction.STOP_GUARD,
            GuardTakeoverPolicy.rollbackAction(
                expectedGeneration = 5L,
                currentGeneration = 6L,
                expectedAcceptSeq = 2L,
                currentAcceptSeq = 2L,
                userStopMarker = false,
            ),
        )
        assertEquals(
            GuardTakeoverPolicy.TakeoverRollbackAction.STOP_GUARD,
            GuardTakeoverPolicy.rollbackAction(
                expectedGeneration = 5L,
                currentGeneration = 5L,
                expectedAcceptSeq = 2L,
                currentAcceptSeq = 2L,
                userStopMarker = true,
            ),
        )
        assertEquals(
            GuardTakeoverPolicy.TakeoverRollbackAction.STOP_AFTER_SESSION_ESTABLISHED,
            GuardTakeoverPolicy.rollbackAction(
                expectedGeneration = 5L,
                currentGeneration = 5L,
                expectedAcceptSeq = 2L,
                currentAcceptSeq = 3L,
                userStopMarker = false,
            ),
        )
        assertEquals(
            GuardTakeoverPolicy.TakeoverRollbackAction.KEEP_GUARD,
            GuardTakeoverPolicy.rollbackAction(
                expectedGeneration = 5L,
                currentGeneration = 5L,
                expectedAcceptSeq = 2L,
                currentAcceptSeq = 2L,
                userStopMarker = false,
            ),
        )
    }

    @Test
    fun guardTakeoverGateDetectsRealStopGenerationAdvanceDuringStart() {
        // 1.0.16 修正轮：守卫接管期间系统替换旧 TUN 触发 onRevoke，onRevoke 可能自推进 generation；
        // 这不是新会话取代，启动后复检不得据此回滚守卫。
        val lock = Any()
        var generation = 5L
        var acceptSeq = 2L
        var rollbacks = 0
        val gate = GuardTakeoverGate(
            lock = lock,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
            newOwnershipToken = { "tok-onrevoke" },
        )

        val outcome = gate.takeover(
            expectedGeneration = 5L,
            expectedAcceptSeq = 2L,
            startGuard = { _ ->
                // 模拟 onRevoke 在守卫启动期间推进代次（acceptSeq 不变 = 没有新会话被接受）。
                synchronized(lock) { generation = 6L }
                true
            },
            rollbackGuard = { _ ->
                rollbacks++
                GuardTakeoverRollbackResult.STOPPED
            },
        )

        assertEquals(GuardTakeoverGate.Outcome.ROLLED_BACK, outcome)
        assertEquals("匹配 token 的 revoke 已不推进代次，真正代次变化必须复核回滚", 1, rollbacks)
        assertEquals(6L, generation)
    }

    @Test
    fun guardTakeoverGateReportsRollbackFailureAndRetainsRevocationMarker() {
        // 1.0.16 修正轮：新会话被接受期间守卫已建立，但回滚停守卫失败 → 不得吞掉；
        // 必须记录 ERROR、有界重试（每次用同一 ownership token），并返回 ROLLBACK_FAILED，
        // 撤销表保留该 token 以拒绝迟到建立。
        val lock = Any()
        var generation = 5L
        var acceptSeq = 2L
        val rollbackTokens = mutableListOf<String>()
        val logs = mutableListOf<String>()
        val revoked = mutableSetOf<String>()
        val gate = GuardTakeoverGate(
            lock = lock,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
            newOwnershipToken = { "tok-rollback-fail" },
        )

        val outcome = gate.takeover(
            expectedGeneration = 5L,
            expectedAcceptSeq = 2L,
            startGuard = { token ->
                synchronized(lock) { acceptSeq = 3L } // 启动期间新会话被接受
                revoked += token
                true
            },
            rollbackGuard = { token ->
                rollbackTokens += token
                GuardTakeoverRollbackResult.FAILED // 停守卫失败/未确认
            },
            log = { _, message -> logs += message },
        )

        assertEquals(GuardTakeoverGate.Outcome.ROLLBACK_FAILED, outcome)
        assertEquals("同一 ownership token 有界重试", GuardTakeoverGate.ROLLBACK_MAX_ATTEMPTS, rollbackTokens.size)
        assertTrue("重试必须始终使用本次接管的 token", rollbackTokens.all { it == "tok-rollback-fail" })
        assertTrue(logs.any { it.contains("rollback not confirmed") })
        assertTrue(logs.any { it.contains("rollback FAILED") })
        assertEquals("撤销标记必须保留，迟到建立被拒绝", false, GuardTakeoverOwnershipPolicy.startAllowed("tok-rollback-fail", revoked))
        assertTrue(GuardTakeoverOwnershipPolicy.startAllowed("tok-next-round", revoked))
    }

    @Test
    fun guardTakeoverRollbackOwnershipTokenNeverKillsPreexistingOrOtherRoundGuard() {
        // 1.0.16 修正轮：回滚只停本次接管拥有的守卫；此前已存在的守卫/别的轮次守卫不能被误杀。
        val lock = Any()
        var generation = 5L
        var acceptSeq = 2L
        var guardOwner = "tok-preexisting"
        var guardBlocking = true
        val gate = GuardTakeoverGate(
            lock = lock,
            currentGeneration = { generation },
            currentAcceptSeq = { acceptSeq },
            newOwnershipToken = { "tok-this-round" },
        )

        val outcome = gate.takeover(
            expectedGeneration = 5L,
            expectedAcceptSeq = 2L,
            startGuard = { _ ->
                // 守卫此前已存在：startAndWait 直接返回已阻断，不把所有权改记到本次接管。
                synchronized(lock) { acceptSeq = 3L }
                true
            },
            rollbackGuard = { token ->
                // 生产 GuardVpnService.rollbackOwnedGuard 的等价所有权判定。
                if (GuardTakeoverOwnershipPolicy.ownsGuard(token, guardOwner)) {
                    guardBlocking = false
                    guardOwner = ""
                }
                if (guardBlocking) GuardTakeoverRollbackResult.KEPT_BLOCKING else GuardTakeoverRollbackResult.STOPPED
            },
        )

        assertEquals(GuardTakeoverGate.Outcome.KEPT_BLOCKING, outcome)
        assertTrue("此前已存在的守卫不得被本次回滚误杀", guardBlocking)
        assertEquals("tok-preexisting", guardOwner)
        assertFalse(GuardTakeoverOwnershipPolicy.ownsGuard("tok-this-round", guardOwner))
        assertFalse(GuardTakeoverOwnershipPolicy.ownsGuard("tok-this-round", "tok-other-round"))
    }

    @Test
    fun guardTakeoverOwnershipPolicyRequiresExactTokenAndRefusesRevokedLateStart() {
        assertTrue(GuardTakeoverOwnershipPolicy.ownsGuard("tok-a", "tok-a"))
        assertFalse(GuardTakeoverOwnershipPolicy.ownsGuard("tok-a", "tok-b"))
        assertFalse(GuardTakeoverOwnershipPolicy.ownsGuard("tok-a", null))
        assertFalse(GuardTakeoverOwnershipPolicy.ownsGuard(null, "tok-a"))
        assertTrue(GuardTakeoverOwnershipPolicy.startAllowed(null, listOf("tok-a")))
        assertFalse(GuardTakeoverOwnershipPolicy.startAllowed("tok-a", listOf("tok-a")))
        assertTrue(GuardTakeoverOwnershipPolicy.startAllowed("tok-b", listOf("tok-a")))
        assertFalse(GuardTakeoverOwnershipPolicy.startAllowed("tok-b", null))
        assertFalse(GuardTakeoverOwnershipPolicy.startAllowed(null, null))
        assertTrue(GuardTakeoverOwnershipPolicy.canStopRevokedGuard("tok-a", "tok-a", listOf("tok-a"), true))
        assertFalse(GuardTakeoverOwnershipPolicy.canStopRevokedGuard("tok-a", "tok-b", listOf("tok-a"), true))
        assertFalse(GuardTakeoverOwnershipPolicy.canStopRevokedGuard("tok-a", "tok-a", null, true))
        assertFalse(GuardTakeoverOwnershipPolicy.canStopRevokedGuard("tok-a", "tok-a", listOf("tok-a"), false))
        // 1.0.16 修正轮：带 token 的取消不得作用于 owner 未知/属于别的轮次的未建立启动。
        assertTrue(GuardTakeoverOwnershipPolicy.shouldCancelIdleStart(null, "tok-a"))
        assertTrue(GuardTakeoverOwnershipPolicy.shouldCancelIdleStart("tok-a", "tok-a"))
        assertFalse(GuardTakeoverOwnershipPolicy.shouldCancelIdleStart("tok-a", "tok-b"))
        assertFalse(GuardTakeoverOwnershipPolicy.shouldCancelIdleStart("tok-a", null))
    }

    /**
     * 1.0.16 第十三轮追加审计：预算耗尽后的内层副作用门禁（postError 回写 / closeTun /
     * 异常 catch 写 FAILED）必须与剩余预算一致——remaining <= 0 时一律不得执行。
     */
    @Test
    fun innerSideEffectBudgetPolicyBlocksSideEffectsAfterBudgetExhausted() {
        // deadline / hasBudgetLeft 边界：剩余 0 即耗尽，Long.MAX_VALUE 表示无限制。
        assertEquals(1_000L, ServiceDestroyPolicy.budgetDeadlineMs(1_000L, nowMs = 0L))
        assertTrue(ServiceDestroyPolicy.hasBudgetLeft(1_000L, nowMs = 999L))
        assertFalse(ServiceDestroyPolicy.hasBudgetLeft(1_000L, nowMs = 1_000L))
        assertTrue(ServiceDestroyPolicy.hasBudgetLeft(Long.MAX_VALUE, nowMs = Long.MAX_VALUE - 1L))
        assertEquals(Long.MAX_VALUE, ServiceDestroyPolicy.budgetDeadlineMs(Long.MAX_VALUE, nowMs = 5L))

        // 预算耗尽：postError 回写被拦截（即使已处理、有文案、仍属当前会话）。
        assertFalse(
            InnerSideEffectBudgetPolicy.shouldWritePostError(
                handled = true,
                hasPostError = true,
                stillCurrent = true,
                remainingBudgetMs = 0L,
            ),
        )
        assertTrue(
            InnerSideEffectBudgetPolicy.shouldWritePostError(
                handled = true,
                hasPostError = true,
                stillCurrent = true,
                remainingBudgetMs = 1L,
            ),
        )
        // 会话已过期/无文案/未处理时同样不写。
        assertFalse(
            InnerSideEffectBudgetPolicy.shouldWritePostError(
                handled = true,
                hasPostError = true,
                stillCurrent = false,
                remainingBudgetMs = 100L,
            ),
        )
        assertFalse(
            InnerSideEffectBudgetPolicy.shouldWritePostError(
                handled = false,
                hasPostError = true,
                stillCurrent = true,
                remainingBudgetMs = 100L,
            ),
        )

        // closeTun：策略允许但预算耗尽 → 不得关闭 TUN。
        assertFalse(InnerSideEffectBudgetPolicy.allowsCloseTun(remainingBudgetMs = 0L, policyAllows = true))
        assertTrue(InnerSideEffectBudgetPolicy.allowsCloseTun(remainingBudgetMs = 1L, policyAllows = true))
        assertFalse(InnerSideEffectBudgetPolicy.allowsCloseTun(remainingBudgetMs = 100L, policyAllows = false))

        // 异常 catch 写 FAILED：预算耗尽或会话过期都不得写。
        assertTrue(
            InnerSideEffectBudgetPolicy.shouldWriteFailureOnException(
                finalizeGeneration = 5L,
                currentGeneration = 5L,
                finalizeAcceptSeq = 2L,
                currentAcceptSeq = 2L,
                remainingBudgetMs = 100L,
            ),
        )
        assertFalse(
            InnerSideEffectBudgetPolicy.shouldWriteFailureOnException(
                finalizeGeneration = 5L,
                currentGeneration = 5L,
                finalizeAcceptSeq = 2L,
                currentAcceptSeq = 2L,
                remainingBudgetMs = 0L,
            ),
        )
        assertFalse(
            InnerSideEffectBudgetPolicy.shouldWriteFailureOnException(
                finalizeGeneration = 5L,
                currentGeneration = 5L,
                finalizeAcceptSeq = 2L,
                currentAcceptSeq = 3L,
                remainingBudgetMs = 100L,
            ),
        )
    }

    /**
     * 1.0.16 修正轮：预算耗尽后迟到的 engine.stop 完成不得写 engineStopConfirmed
     * （既不写 true 也不写 false 覆盖）；会话代次/acceptSeq 已取代时同样不得写。
     */
    @Test
    fun lateEngineStopCompletionIsSuppressedAfterBudgetExhaustedOrSessionChanged() {
        val engine = "engine-a"
        // 预算仍有效 + 当前无引擎 + 同代次同 acceptSeq → 允许写确认。
        assertTrue(
            EngineStopBoundPolicy.shouldApplyLateStopConfirmed(
                stoppedEngine = engine,
                currentEngine = null,
                stopSessionGeneration = 5L,
                currentSessionGeneration = 5L,
                stopAcceptSeq = 2L,
                currentAcceptSeq = 2L,
                remainingBudgetMs = 1L,
            ),
        )
        // 预算耗尽 → 不得写（不写 true，也不写 false 覆盖）。
        assertFalse(
            EngineStopBoundPolicy.shouldApplyLateStopConfirmed(
                stoppedEngine = engine,
                currentEngine = null,
                stopSessionGeneration = 5L,
                currentSessionGeneration = 5L,
                stopAcceptSeq = 2L,
                currentAcceptSeq = 2L,
                remainingBudgetMs = 0L,
            ),
        )
        // 会话代次已前进（新停止/新会话）→ 不得写。
        assertFalse(
            EngineStopBoundPolicy.shouldApplyLateStopConfirmed(
                stoppedEngine = engine,
                currentEngine = null,
                stopSessionGeneration = 5L,
                currentSessionGeneration = 6L,
                stopAcceptSeq = 2L,
                currentAcceptSeq = 2L,
                remainingBudgetMs = 100L,
            ),
        )
        // 同代次新会话已接受（acceptSeq 前进）→ 不得写。
        assertFalse(
            EngineStopBoundPolicy.shouldApplyLateStopConfirmed(
                stoppedEngine = engine,
                currentEngine = null,
                stopSessionGeneration = 5L,
                currentSessionGeneration = 5L,
                stopAcceptSeq = 2L,
                currentAcceptSeq = 3L,
                remainingBudgetMs = 100L,
            ),
        )
        // 已有新引擎实例 → 不得写。
        assertFalse(
            EngineStopBoundPolicy.shouldApplyLateStopConfirmed(
                stoppedEngine = engine,
                currentEngine = "engine-b",
                stopSessionGeneration = 5L,
                currentSessionGeneration = 5L,
                stopAcceptSeq = 2L,
                currentAcceptSeq = 2L,
                remainingBudgetMs = 100L,
            ),
        )
        // acceptSeq 未捕获（<0）时只比代次 + 预算。
        assertTrue(
            EngineStopBoundPolicy.shouldApplyLateStopConfirmed(
                stoppedEngine = engine,
                currentEngine = null,
                stopSessionGeneration = 5L,
                currentSessionGeneration = 5L,
                stopAcceptSeq = -1L,
                currentAcceptSeq = 9L,
                remainingBudgetMs = 100L,
            ),
        )
    }
}
