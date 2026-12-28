package com.yuybox.app.service

import com.yuybox.core.model.RouteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test
    fun modeHintsOnlyMarkEdgesThatTheSessionGuarantees() {
        val global = TrafficSplitTracker.knownSourcesFor(RouteMode.GLOBAL, "p_node")
        assertTrue(global.directKnown)
        assertTrue(global.proxyKnown)

        val rule = TrafficSplitTracker.knownSourcesFor(RouteMode.RULE, "p_node")
        assertTrue(rule.directKnown)
        assertTrue(rule.proxyKnown)

        val direct = TrafficSplitTracker.knownSourcesFor(RouteMode.DIRECT, "direct")
        assertTrue(direct.directKnown)
        assertTrue("直连模式不把流量交给代理出站，代理边可按模式确定为零", direct.proxyKnown)

        // finalTag 损坏/指向 direct 时不能确认代理边，必须保持未知（不冒充两行）。
        val brokenBlank = TrafficSplitTracker.knownSourcesFor(RouteMode.RULE, "")
        assertTrue(brokenBlank.directKnown)
        assertFalse(brokenBlank.proxyKnown)
        val brokenDirect = TrafficSplitTracker.knownSourcesFor(RouteMode.GLOBAL, "direct")
        assertFalse(brokenDirect.proxyKnown)
    }

    @Test
    fun globalModeBaselineShowsTwoEdgesWhenOnlyProxyHasTraffic() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.GLOBAL, "p_node")
        tracker.onOutbound("p_node", 8000, 16000)

        val split = tracker.snapshot(total(upTotal = 8000, downTotal = 16000), 1000)

        assertTrue("全局模式启动后两侧数据源已知，折叠应为两行", split.available)
        assertTrue(split.directKnown)
        assertTrue(split.proxyKnown)
        assertEquals(8000L, split.proxyUploadTotal)
        assertEquals(16000L, split.proxyDownloadTotal)
        assertEquals(0L, split.directUploadTotal)
        assertEquals(0L, split.directDownloadTotal)
        assertEquals(0L, split.proxyUpBps)
        assertEquals(0L, split.proxyDownBps)
        assertEquals(8000L, split.proxyUploadTotal + split.directUploadTotal)
        assertEquals(16000L, split.proxyDownloadTotal + split.directDownloadTotal)
    }

    @Test
    fun directModeBaselineKeepsOtherEdgeAtZeroWithOnlyDirectTraffic() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.DIRECT, "direct")
        tracker.onOutbound("direct", 7000, 14000)
        // 首次采样建立速率基线。
        tracker.snapshot(total(upBps = 500, downBps = 1000, upTotal = 7000, downTotal = 14000), 1000)
        tracker.onOutbound("direct", 7500, 15000)

        val split = tracker.snapshot(
            total(upBps = 500, downBps = 1000, upTotal = 7500, downTotal = 15000),
            2000,
        )

        assertTrue(split.available)
        assertEquals(7500L, split.directUploadTotal)
        assertEquals(15000L, split.directDownloadTotal)
        assertEquals(0L, split.proxyUploadTotal)
        assertEquals(0L, split.proxyDownloadTotal)
        assertEquals(500L, split.directUpBps)
        assertEquals(1000L, split.directDownBps)
        assertEquals(0L, split.proxyUpBps)
        assertEquals(0L, split.proxyDownBps)
    }

    @Test
    fun globalModeBaselineStillSubtractsDirectWhenDirectTrafficAppears() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.GLOBAL, "p_node")
        tracker.onOutbound("direct", 1000, 2000)
        tracker.onOutbound("p_node", 9000, 18000)
        tracker.snapshot(total(upTotal = 10_000, downTotal = 20_000), 1000)
        tracker.onOutbound("direct", 1500, 2500)

        val split = tracker.snapshot(
            total(upBps = 500, downBps = 500, upTotal = 10_500, downTotal = 20_500),
            2000,
        )

        assertTrue(split.available)
        assertEquals("零值基线不能把后续 direct 流量算给代理", 1500L, split.directUploadTotal)
        assertEquals(2500L, split.directDownloadTotal)
        assertEquals(9000L, split.proxyUploadTotal)
        assertEquals(18000L, split.proxyDownloadTotal)
        assertEquals(500L, split.directUpBps)
        assertEquals(500L, split.directDownBps)
        assertEquals(0L, split.proxyUpBps)
        assertEquals(0L, split.proxyDownBps)
    }

    @Test
    fun renewingSessionHintsOnSameEngineReloadDoesNotDoubleCount() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("direct", 100, 200)
        tracker.onOutbound("p_node", 50, 50)
        tracker.snapshot(total(upTotal = 500, downTotal = 1000), 1000)
        // 同引擎 reload：sing-box/Mihomo 的 per-tag 累计值连续，服务只重新注入 known 基线。
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("direct", 150, 260)

        val split = tracker.snapshot(total(upTotal = 550, downTotal = 1060), 2000)

        assertTrue(split.available)
        assertEquals("只累计新代增量，不把旧累计重复计入", 150L, split.directUploadTotal)
        assertEquals(260L, split.directDownloadTotal)
        assertEquals(400L, split.proxyUploadTotal)
        assertEquals(800L, split.proxyDownloadTotal)
        assertTrue(split.proxyUploadTotal + split.directUploadTotal <= 550L)
        assertTrue(split.proxyDownloadTotal + split.directDownloadTotal <= 1060L)
        assertTrue(split.proxyUpBps >= 0L && split.proxyDownBps >= 0L)
        assertTrue(split.directUpBps >= 0L && split.directDownBps >= 0L)
    }

    @Test
    fun brokenFinalTagDoesNotPretendProxyEdgeIsKnown() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "")
        tracker.onOutbound("direct", 8000, 16000)

        val split = tracker.snapshot(total(upTotal = 8000, downTotal = 16000), 1000)

        assertFalse("无法确认代理边时不能冒充两行", split.available)
        assertTrue(split.directKnown)
        assertFalse(split.proxyKnown)
        assertEquals(0L, split.proxyUploadTotal)
        assertEquals(0L, split.directUploadTotal)
    }

    @Test
    fun firstSampleDoesNotAttributeTotalSpeedToProxy() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.DIRECT, "direct")
        tracker.onOutbound("direct", 5000, 10000)

        val split = tracker.snapshot(
            total(upBps = 1000, downBps = 2000, upTotal = 5000, downTotal = 10000),
            1000,
        )

        assertTrue(split.available)
        assertEquals("首次采样只建基线，不能把总速度当作代理速度", 0L, split.proxyUpBps)
        assertEquals(0L, split.proxyDownBps)
        assertEquals(0L, split.directUpBps)
        assertEquals(0L, split.directDownBps)
        assertEquals(0L, split.proxyUploadTotal)
        assertEquals(5000L, split.directUploadTotal)
    }

    @Test
    fun resetClearsInjectedSourceBaseline() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.GLOBAL, "p_node")
        assertTrue(tracker.snapshot(total(), 1000).available)

        tracker.reset()

        val split = tracker.snapshot(total(), 2000)
        assertFalse(split.available)
        assertFalse(split.directKnown)
        assertFalse(split.proxyKnown)
    }

    @Test
    fun ruleModeDirectSilenceBeyondWindowDegradesToTotalOnly() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        val first = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start)
        assertTrue("刚启动/窗口未到不应降级", first.available)
        assertFalse(first.directSilenceDegraded)
        assertNull(first.selfCheckWarning)

        val beforeWindow = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start + window - 1)
        assertTrue("窗口未到仍显示两行", beforeWindow.available)
        assertFalse(beforeWindow.directSilenceDegraded)

        val degraded = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start + window)
        assertFalse("规则模式 direct 恒 0 超过窗口必须降级为总速度", degraded.available)
        assertTrue(degraded.directSilenceDegraded)
        assertFalse("降级后 direct 不再标记为可信", degraded.directKnown)
        assertEquals(0L, degraded.proxyUploadTotal)
        assertEquals(0L, degraded.directUploadTotal)
        assertNotNull("降级时应输出一次自检告警", degraded.selfCheckWarning)
        assertTrue(degraded.selfCheckWarning!!.contains("traffic split degraded"))
    }

    @Test
    fun ruleModeSelfCheckRequiresMinimumSamples() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        // 只有 2 次采样：即使时间窗口已到也不得凭单次/少量样本误降级。
        tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start)
        val twoSamples = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start + window)
        assertTrue(twoSamples.available)
        assertFalse(twoSamples.directSilenceDegraded)

        val threeSamples = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start + window + 1000)
        assertFalse(threeSamples.available)
        assertTrue(threeSamples.directSilenceDegraded)
    }

    @Test
    fun ruleModeSelfCheckWarningIsRateLimited() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        val interval = TrafficSplitTracker.RULE_DIRECT_SILENCE_WARN_INTERVAL_MS
        tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start)
        tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start + window - 1)
        val degradedAt = start + window
        val firstWarn = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), degradedAt)
        assertNotNull(firstWarn.selfCheckWarning)

        val quiet = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), degradedAt + 1000)
        assertFalse(quiet.available)
        assertTrue(quiet.directSilenceDegraded)
        assertNull("限频窗口内不得重复刷告警", quiet.selfCheckWarning)

        val nextWarn = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), degradedAt + interval)
        assertNotNull("超过限频间隔后应再次告警", nextWarn.selfCheckWarning)
    }

    @Test
    fun ruleModeDirectSilenceRecoversWhenDirectReportsData() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start)
        tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start + window - 1)
        val degradedAt = start + window
        val degraded = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), degradedAt)
        assertFalse(degraded.available)

        // 直连上报恢复：降级立即解除，继续从总量中扣除直连。
        tracker.onOutbound("direct", 100, 200)
        val recovered = tracker.snapshot(
            total(upBps = 500, downBps = 1000, upTotal = 9100, downTotal = 18200),
            degradedAt + 2000,
        )
        assertTrue(recovered.available)
        assertFalse(recovered.directSilenceDegraded)
        assertTrue(recovered.directKnown)
        assertNull(recovered.selfCheckWarning)
        assertEquals(100L, recovered.directUploadTotal)
        assertEquals(200L, recovered.directDownloadTotal)
        assertEquals(9000L, recovered.proxyUploadTotal)
        assertEquals(18000L, recovered.proxyDownloadTotal)
    }

    @Test
    fun ruleModeZeroTrafficDoesNotDegradeAndStartsWindowWhenTrafficAppears() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        val idle = tracker.snapshot(
            total(upBps = 0, downBps = 0, upTotal = 0, downTotal = 0),
            start,
        )
        assertTrue(idle.available)
        assertFalse(idle.directSilenceDegraded)

        val stillIdle = tracker.snapshot(
            total(upBps = 0, downBps = 0, upTotal = 0, downTotal = 0),
            start + window + 10_000,
        )
        assertTrue("总流量为 0 时不得降级", stillIdle.available)
        assertFalse(stillIdle.directSilenceDegraded)

        // 流量刚出现：即使服务已运行很久，也要从首个有流量的采样重新计时。
        val firstTrafficAt = start + window + 20_000
        val firstTraffic = tracker.snapshot(
            total(upTotal = 9000, downTotal = 18000),
            firstTrafficAt,
        )
        assertTrue(firstTraffic.available)
        assertFalse(firstTraffic.directSilenceDegraded)

        val beforeWindow = tracker.snapshot(
            total(upTotal = 9000, downTotal = 18000),
            firstTrafficAt + window - 1,
        )
        assertTrue(beforeWindow.available)
        assertFalse(beforeWindow.directSilenceDegraded)

        val degraded = tracker.snapshot(
            total(upTotal = 9000, downTotal = 18000),
            firstTrafficAt + window,
        )
        assertFalse(degraded.available)
        assertTrue(degraded.directSilenceDegraded)
    }

    @Test
    fun ruleModeSelfCheckUsesPerGenerationDirectBaseline() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("direct", 100, 200)
        tracker.onOutbound("p_node", 9000, 18000)
        tracker.snapshot(total(upTotal = 9100, downTotal = 18200), 1000)

        // 新引擎代次：会话直连总量保留，但本代尚无 direct 上报。
        tracker.resetBaseline()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 100, 100)

        val start = 2000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        tracker.snapshot(total(upTotal = 9200, downTotal = 18300), start)
        tracker.snapshot(total(upTotal = 9200, downTotal = 18300), start + window - 1)
        val degraded = tracker.snapshot(total(upTotal = 9200, downTotal = 18300), start + window)

        assertFalse(degraded.available)
        assertTrue(degraded.directSilenceDegraded)
    }

    @Test
    fun globalModeKnownDirectZeroNeverDegrades() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.GLOBAL, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start)
        tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start + window - 1)
        val split = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start + window + 60_000)

        assertTrue("global 模式仍可按已知零值显示两行", split.available)
        assertFalse(split.directSilenceDegraded)
        assertNull(split.selfCheckWarning)
    }

    @Test
    fun directModeKnownProxyZeroNeverDegrades() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.DIRECT, "direct")
        tracker.onOutbound("direct", 7000, 14000)

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        tracker.snapshot(total(upTotal = 7000, downTotal = 14000), start)
        tracker.snapshot(total(upTotal = 7000, downTotal = 14000), start + window - 1)
        val split = tracker.snapshot(total(upTotal = 7000, downTotal = 14000), start + window + 60_000)

        assertTrue("direct 模式仍可按已知零值显示两行", split.available)
        assertFalse(split.directSilenceDegraded)
        assertNull(split.selfCheckWarning)
    }
}
