package com.yuybox.app.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptivePollPolicyTest {
    @Test
    fun screenOffKeepsMaximumDelayEvenWithContinuousTraffic() {
        val policy = AdaptivePollPolicy(baseIntervalMs = 1_000L)
        repeat(20) {
            policy.onActivity()
            assertEquals(10_000L, policy.intervalForPower(false))
        }
        assertEquals(1_000L, policy.intervalForPower(true))
    }

    @Test
    fun screenOffPreservesLongConfiguredIntervalsAndIdleState() {
        val slow = AdaptivePollPolicy(baseIntervalMs = 60_000L)
        assertEquals(60_000L, slow.intervalForPower(false))
        val policy = AdaptivePollPolicy(baseIntervalMs = 2_000L)
        policy.onIdle()
        assertEquals(10_000L, policy.intervalForPower(false))
        assertEquals(4_000L, policy.intervalForPower(true))
    }

    @Test
    fun idleBackoffGrowsToFiveToTenSecondsAndCaps() {
        val policy = AdaptivePollPolicy(baseIntervalMs = 1_000L)
        assertEquals(1_000L, policy.currentIntervalMs)
        val intervals = (1..9).map { policy.onIdle() }
        assertEquals(
            listOf(2_000L, 3_000L, 4_000L, 5_000L, 6_000L, 7_000L, 8_000L, 9_000L, 10_000L),
            intervals,
        )
        assertEquals("无流量继续空闲应封顶 10s", 10_000L, policy.onIdle())
        assertEquals(10_000L, policy.currentIntervalMs)
    }

    @Test
    fun trafficOrStateActivityRestoresOneSecondImmediately() {
        val policy = AdaptivePollPolicy(baseIntervalMs = 1_000L)
        repeat(20) { policy.onIdle() }
        assertEquals(10_000L, policy.currentIntervalMs)
        assertEquals("检测到流量/状态变化立即恢复基础 1s", 1_000L, policy.onActivity())
        assertEquals(1_000L, policy.currentIntervalMs)
        assertEquals("恢复后下一次空闲从 2s 重新退避", 2_000L, policy.onIdle())
    }

    @Test
    fun proxiesTwoSecondBaseBacksOffAndResetsToItsBase() {
        val policy = AdaptivePollPolicy(baseIntervalMs = 2_000L)
        assertEquals(4_000L, policy.onIdle())
        assertEquals(6_000L, policy.onIdle())
        assertEquals(8_000L, policy.onIdle())
        assertEquals(10_000L, policy.onIdle())
        assertEquals(10_000L, policy.onIdle())
        assertEquals(2_000L, policy.onActivity())
    }

    @Test
    fun configuredIntervalAboveTenSecondsStaysAtItsBase() {
        // 测试用 60s 轮询（关闭遥测轮询）不能被退避策略缩短或拉长。
        val policy = AdaptivePollPolicy(baseIntervalMs = 60_000L)
        assertEquals(60_000L, policy.maxIntervalMs)
        assertEquals(60_000L, policy.onIdle())
        assertEquals(60_000L, policy.onIdle())
        assertEquals(60_000L, policy.onActivity())
    }

    @Test
    fun resetReturnsToBaseForNewSession() {
        val policy = AdaptivePollPolicy(baseIntervalMs = 1_000L)
        repeat(5) { policy.onIdle() }
        assertEquals(6_000L, policy.currentIntervalMs)
        policy.reset()
        assertEquals(1_000L, policy.currentIntervalMs)
    }
}
