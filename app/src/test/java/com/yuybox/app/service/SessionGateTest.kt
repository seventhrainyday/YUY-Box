package com.yuybox.app.service

import com.yuybox.core.model.ServiceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
