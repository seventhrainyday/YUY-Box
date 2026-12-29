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
        // 超时后用户已重连得到健康 STARTED 会话 → 延迟清理必须跳过（不能停掉新会话）。
        assertTrue(
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                stopInProgress = false,
            ),
        )
        assertFalse(
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = false,
                stopInProgress = false,
            ),
        )
        assertFalse(
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.STARTED,
                hasEngine = true,
                stopInProgress = true,
            ),
        )
        assertFalse(
            StopTimeoutRecoveryPolicy.mustSkipHealthyStarted(
                status = ConnectionStatus.FAILED,
                hasEngine = true,
                stopInProgress = false,
            ),
        )
        assertTrue(StopTimeoutRecoveryPolicy.CLEANUP_DELAY_MS in 1..StopLockWaitPolicy.MAX_WAIT_MS)
        assertTrue(StopTimeoutRecoveryPolicy.CLEANUP_WAIT_MS in 1..StopLockWaitPolicy.MAX_WAIT_MS)
        assertTrue(StopTimeoutRecoveryPolicy.MAX_CLEANUP_ATTEMPTS >= 2)
        val exhausted = StopTimeoutRecoveryPolicy.exhaustedMessage("ACTION_STOP", 3)
        assertTrue(exhausted.contains("重试"))
        assertTrue(exhausted.contains("ACTION_STOP"))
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
        var closed = 0
        var opened = 0
        var registered = 0
        val delegate = object : EngineHost {
            override fun openTun(request: TunRequest): Int {
                opened++
                return 7
            }

            override fun closeTun() {
                closed++
            }

            override fun protectSocket(fd: Int): Boolean = true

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
        val host = EngineScopedHost(delegate) { current }
        host.closeTun()
        assertEquals(1, closed)
        assertEquals(7, host.openTun(TunRequest()))
        host.registerTunInterface("tun0")
        assertEquals(1, registered)

        // 旧引擎（已不是当前引擎）：迟到的 stop 不得关闭新 TUN / 注册旧接口名 / 重建 TUN。
        current = false
        host.closeTun()
        assertEquals(1, closed)
        host.registerTunInterface("old-tun")
        assertEquals(1, registered)
        var refused = false
        try {
            host.openTun(TunRequest())
        } catch (_: IllegalStateException) {
            refused = true
        }
        assertTrue("旧引擎不得再建立/替换当前 TUN", refused)
        assertEquals(1, opened)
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
}
