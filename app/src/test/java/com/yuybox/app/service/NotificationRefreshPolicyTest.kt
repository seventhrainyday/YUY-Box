package com.yuybox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRefreshPolicyTest {
    @Test
    fun screenOnRefreshesEverySecondAndScreenOffEveryTenSeconds() {
        var interactive = true
        val policy = NotificationRefreshPolicy(interactive = { interactive })
        assertEquals(1_000L, policy.intervalMs())
        assertFalse("亮屏不足 1s 不刷新", policy.shouldRefreshAt(nowMs = 999L, lastRefreshAtMs = 0L))
        assertTrue("亮屏 1s 刷新一次", policy.shouldRefreshAt(nowMs = 1_000L, lastRefreshAtMs = 0L))

        interactive = false
        assertEquals("息屏降到 10s", 10_000L, policy.intervalMs())
        assertFalse("息屏不足 10s 不刷新，避免 1s 级重建通知", policy.shouldRefreshAt(nowMs = 9_999L, lastRefreshAtMs = 0L))
        assertTrue("息屏 10s 慢刷新", policy.shouldRefreshAt(nowMs = 10_000L, lastRefreshAtMs = 0L))
    }

    @Test
    fun stateNodeModeOrErrorChangeRefreshesImmediatelyEvenWithScreenOff() {
        var interactive = false
        val policy = NotificationRefreshPolicy(interactive = { interactive })
        assertEquals(10_000L, policy.intervalMs())
        // 距上次刷新 1ms 也必须立即刷新：状态/节点/路由/内核/错误变化不受息屏退避限制。
        assertTrue(policy.shouldRefreshAt(nowMs = 1L, lastRefreshAtMs = 0L, immediateStateChange = true))
        assertEquals(1L, policy.nextRefreshAtMs(nowMs = 1L, immediateStateChange = true))
        assertEquals("非状态变化时按息屏 10s 周期", 10_002L, policy.nextRefreshAtMs(nowMs = 2L))
    }

    @Test
    fun screenOnRestoresOneSecondRealTimeCadenceImmediately() {
        var interactive = false
        val policy = NotificationRefreshPolicy(interactive = { interactive })
        assertEquals(10_000L, policy.intervalMs())
        interactive = true
        assertEquals("亮屏立刻回到 1s", 1_000L, policy.intervalMs())
        assertEquals("亮屏后下一次刷新在 1s 后", 6_000L, policy.nextRefreshAtMs(nowMs = 5_000L))
        assertTrue(policy.shouldRefreshAt(nowMs = 6_000L, lastRefreshAtMs = 5_000L))
    }

    @Test
    fun thirtyMinutesStandbyProducesTenSecondCadenceNotOneSecond() {
        var interactive = false
        val policy = NotificationRefreshPolicy(interactive = { interactive })
        var nowMs = 0L
        var lastRefreshAtMs = 0L
        var refreshes = 0
        repeat(30 * 60) {
            nowMs += 1_000L
            if (policy.shouldRefreshAt(nowMs, lastRefreshAtMs)) {
                lastRefreshAtMs = nowMs
                refreshes += 1
            }
        }
        // 30 分钟 = 1800 个 1s tick；息屏 10s 周期应只有 180 次通知刷新。
        assertEquals(180, refreshes)

        interactive = true
        nowMs = 0L
        lastRefreshAtMs = 0L
        refreshes = 0
        repeat(30 * 60) {
            nowMs += 1_000L
            if (policy.shouldRefreshAt(nowMs, lastRefreshAtMs)) {
                lastRefreshAtMs = nowMs
                refreshes += 1
            }
        }
        // 亮屏必须保持 1s 实时速度：同等 30 分钟 1800 次。
        assertEquals(1_800, refreshes)
    }
}
