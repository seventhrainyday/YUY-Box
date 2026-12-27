package com.yuybox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 通知代理/直连拆分：数据源可用性判定、reload 基线与总量一致性。 */
class TrafficSplitTrackerTest {
    private fun total(
        upBps: Long = 3000,
        downBps: Long = 5000,
        upTotal: Long = 10_000,
        downTotal: Long = 20_000,
        available: Boolean = true,
    ) = TrafficStats(
        uplinkBps = upBps,
        downlinkBps = downBps,
        uploadTotal = upTotal,
        downloadTotal = downTotal,
        available = available,
    )

    @Test
    fun onlyProxyDataDoesNotAttributeAllTrafficToProxy() {
        val tracker = TrafficSplitTracker()
        tracker.onOutbound("p_node", 8000, 16000)

        val split = tracker.snapshot(total(), 1000)

        assertFalse("缺少 direct 数据源时拆分不可用", split.available)
        assertFalse(split.directKnown)
        assertTrue(split.proxyKnown)
        assertEquals(0L, split.proxyUploadTotal)
        assertEquals(0L, split.proxyDownloadTotal)
        assertEquals(0L, split.directUploadTotal)
        assertEquals(0L, split.directDownloadTotal)
        assertEquals(0L, split.proxyUpBps)
        assertEquals(0L, split.proxyDownBps)
    }

    @Test
    fun directOnlyDataDoesNotPretendProxyIsKnown() {
        val tracker = TrafficSplitTracker()
        tracker.onOutbound("direct", 100, 200)

        val split = tracker.snapshot(total(), 1000)

        assertFalse(split.available)
        assertTrue(split.directKnown)
        assertFalse(split.proxyKnown)
        assertEquals(0L, split.proxyUploadTotal)
        assertEquals(0L, split.directUploadTotal)
    }

    @Test
    fun totalUnavailableMakesSplitUnavailableEvenWithBothSources() {
        val tracker = TrafficSplitTracker()
        tracker.onOutbound("direct", 1000, 2000)
        tracker.onOutbound("p_node", 9000, 18000)

        val split = tracker.snapshot(total(available = false), 1000)

        assertFalse(split.available)
        assertTrue(split.directKnown)
        assertTrue(split.proxyKnown)
        assertEquals(0L, split.proxyUploadTotal)
        assertEquals(0L, split.directUploadTotal)
    }

    @Test
    fun bothSourcesKnownSplitsTotalsAndSpeeds() {
        val tracker = TrafficSplitTracker()
        tracker.onOutbound("direct", 1000, 2000)
        tracker.onOutbound("p_node", 9000, 18000)
        // 首个采样只建立速率基线。
        tracker.snapshot(total(), 1000)
        tracker.onOutbound("direct", 1500, 2500)

        val split = tracker.snapshot(total(upTotal = 10_500, downTotal = 20_500), 2000)

        assertTrue(split.available)
        assertTrue(split.directKnown)
        assertTrue(split.proxyKnown)
        assertEquals(1500L, split.directUploadTotal)
        assertEquals(2500L, split.directDownloadTotal)
        assertEquals(9000L, split.proxyUploadTotal)
        assertEquals(18000L, split.proxyDownloadTotal)
        assertEquals(500L, split.directUpBps)
        assertEquals(500L, split.directDownBps)
        assertEquals(2500L, split.proxyUpBps)
        assertEquals(4500L, split.proxyDownBps)
        assertTrue(
            "代理+直连上传总量不能超过总上传量",
            split.proxyUploadTotal + split.directUploadTotal <= 10_500L,
        )
        assertTrue(
            "代理+直连下载总量不能超过总下载量",
            split.proxyDownloadTotal + split.directDownloadTotal <= 20_500L,
        )
    }

    @Test
    fun directLeadingTotalIsClampedSoSplitNeverContradictsTotal() {
        val tracker = TrafficSplitTracker()
        tracker.onOutbound("direct", 100, 100)
        tracker.onOutbound("p_node", 1, 1)
        tracker.snapshot(total(upTotal = 1000, downTotal = 1000), 1000)
        // direct 独立上报领先于总流量采样（跨 reload/事件顺序），不得出现负代理或和 > 总量。
        tracker.onOutbound("direct", 1200, 1200)

        val split = tracker.snapshot(
            total(upBps = 500, downBps = 500, upTotal = 1000, downTotal = 1000),
            2000,
        )

        assertTrue(split.available)
        assertEquals(1000L, split.directUploadTotal)
        assertEquals(1000L, split.directDownloadTotal)
        assertEquals(0L, split.proxyUploadTotal)
        assertEquals(0L, split.proxyDownloadTotal)
        assertEquals(500L, split.directUpBps)
        assertEquals(500L, split.directDownBps)
        assertEquals(0L, split.proxyUpBps)
        assertEquals(0L, split.proxyDownBps)
        assertTrue(split.proxyUploadTotal >= 0L && split.proxyDownloadTotal >= 0L)
        assertEquals(1000L, split.proxyUploadTotal + split.directUploadTotal)
        assertEquals(1000L, split.proxyDownloadTotal + split.directDownloadTotal)
    }

    @Test
    fun sameEngineReloadCounterResetAddsOnlyFreshIncrementWithoutBaselineReset() {
        val tracker = TrafficSplitTracker()
        tracker.onOutbound("direct", 100, 100)
        tracker.onOutbound("p_node", 200, 300)
        tracker.snapshot(total(upTotal = 500, downTotal = 700), 1000)
        // Xray 等同引擎 reload 后统计归零：累计值回退，新增量从 0 重新累计。
        tracker.onOutbound("direct", 10, 20)

        val split = tracker.snapshot(total(upTotal = 510, downTotal = 720), 2000)

        assertTrue(split.available)
        assertEquals("旧累计 100 + 新引擎 10", 110L, split.directUploadTotal)
        assertEquals("旧累计 100 + 新引擎 20", 120L, split.directDownloadTotal)
        assertEquals(400L, split.proxyUploadTotal)
        assertEquals(600L, split.proxyDownloadTotal)
        assertEquals(510L, split.proxyUploadTotal + split.directUploadTotal)
        assertEquals(720L, split.proxyDownloadTotal + split.directDownloadTotal)
    }

    @Test
    fun resetBaselineKeepsDirectTotalsButRequiresFreshSourceEvents() {
        val tracker = TrafficSplitTracker()
        tracker.onOutbound("direct", 100, 200)
        tracker.onOutbound("p_node", 50, 50)
        tracker.snapshot(total(upTotal = 500, downTotal = 1000), 1000)

        tracker.resetBaseline()

        val between = tracker.snapshot(total(upTotal = 520, downTotal = 1020), 2000)
        assertFalse("新引擎数据源尚未上报时不可用", between.available)
        assertFalse(between.directKnown)
        assertFalse(between.proxyKnown)

        // 新引擎 per-tag 计数从 0 开始，只累计新代增量。
        tracker.onOutbound("direct", 20, 30)
        tracker.onOutbound("p_node", 10, 10)
        val split = tracker.snapshot(total(upTotal = 530, downTotal = 1040), 3000)
        assertTrue(split.available)
        assertEquals(120L, split.directUploadTotal)
        assertEquals(230L, split.directDownloadTotal)
        assertEquals(410L, split.proxyUploadTotal)
        assertEquals(810L, split.proxyDownloadTotal)
        assertEquals(530L, split.proxyUploadTotal + split.directUploadTotal)
        assertEquals(1040L, split.proxyDownloadTotal + split.directDownloadTotal)
    }

    @Test
    fun resetClearsSessionTotalsAndSources() {
        val tracker = TrafficSplitTracker()
        tracker.onOutbound("direct", 100, 200)
        tracker.onOutbound("p_node", 50, 50)
        tracker.snapshot(total(), 1000)

        tracker.reset()

        val split = tracker.snapshot(total(), 2000)
        assertFalse(split.available)
        assertFalse(split.directKnown)
        assertFalse(split.proxyKnown)
        assertEquals(0L, split.directUploadTotal)
        assertEquals(0L, split.proxyUploadTotal)
    }
}
