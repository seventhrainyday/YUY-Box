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
        var up = 9000L
        var down = 18000L
        val first = tracker.snapshot(total(upTotal = up, downTotal = down), start)
        assertTrue("刚启动/窗口未到不应降级", first.available)
        assertFalse(first.directSilenceDegraded)
        assertNull(first.selfCheckWarning)

        // 每秒增长 48KB：30s 滑动窗口内总增量远超 1 MiB 阈值，但窗口未满 30s 前不得降级。
        for (sec in 1 until window / 1000) {
            up += 24_000
            down += 24_000
            val split = tracker.snapshot(total(upTotal = up, downTotal = down), start + sec * 1000)
            assertTrue("窗口未到仍显示两行 (sec=$sec)", split.available)
            assertFalse(split.directSilenceDegraded)
        }

        up += 24_000
        down += 24_000
        val degraded = tracker.snapshot(total(upTotal = up, downTotal = down), start + window)
        assertFalse("规则模式 direct 恒 0 超过窗口必须降级为总速度", degraded.available)
        assertTrue(degraded.directSilenceDegraded)
        assertFalse("降级后 direct 不再标记为可信", degraded.directKnown)
        assertEquals(0L, degraded.proxyUploadTotal)
        assertEquals(0L, degraded.directUploadTotal)
        assertNotNull("降级时应输出一次自检告警", degraded.selfCheckWarning)
        assertTrue(degraded.selfCheckWarning!!.contains("traffic split degraded"))
        assertEquals(0L, degraded.selfCheckWindowDirectBytes)
        assertTrue(
            "窗口总增量应超过阈值",
            degraded.selfCheckWindowTotalBytes > TrafficSplitTracker.RULE_DIRECT_SILENCE_MIN_TRAFFIC_BYTES,
        )
        assertTrue(degraded.selfCheckWindowSamples >= TrafficSplitTracker.RULE_DIRECT_SILENCE_MIN_SAMPLES)
    }

    @Test
    fun backgroundTrafficAndThresholdAreInsufficientForDegradation() {
        val limit = TrafficSplitTracker.RULE_DIRECT_SILENCE_MIN_TRAFFIC_BYTES
        assertEquals(1024L * 1024L, limit)
        for (bytes in listOf(688_817L, limit, limit + 1)) {
            val tracker = TrafficSplitTracker()
            tracker.markKnownSources(RouteMode.RULE, "p_node")
            tracker.snapshot(total(upTotal = 0), 1_000)
            tracker.snapshot(total(upTotal = bytes / 2), 16_000)
            val split = tracker.snapshot(total(upTotal = bytes), 31_000)
            assertEquals(bytes, split.selfCheckWindowTotalBytes)
            assertEquals(bytes > limit, split.directSilenceDegraded)
            assertEquals(bytes > limit, split.selfCheckWarning != null)
            assertEquals(bytes <= limit, split.available)
        }
    }

    @Test
    fun interruptedObservationNeverCountsBytesOutsideTheNewWindow() {
        for (missing in listOf(false, true)) {
            val tracker = TrafficSplitTracker()
            tracker.markKnownSources(RouteMode.RULE, "p_node")
            tracker.snapshot(total(upTotal = 0), 1_000)
            tracker.snapshot(total(upTotal = 2_000_000), 2_000)
            if (missing) tracker.snapshot(total(available = false), 3_000)
            val resume = if (missing) 4_000L else 40_000L
            tracker.snapshot(total(upTotal = 5_000_000), resume)
            tracker.snapshot(total(upTotal = 5_000_100), resume + 1_000)
            val split = tracker.snapshot(total(upTotal = 5_000_200), resume + 27_000)
            assertEquals(200L, split.selfCheckWindowTotalBytes)
            assertTrue(split.available)
            assertNull(split.selfCheckWarning)
        }
    }

    @Test
    fun ruleModeSelfCheckRequiresMinimumSamples() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start)
        // 只有 2 次采样：即使时间窗口已到、窗口总增量超过阈值，也不得凭少量样本误降级。
        val twoSamples = tracker.snapshot(total(upTotal = 600_000, downTotal = 700_000), start + window)
        assertTrue(twoSamples.available)
        assertFalse(twoSamples.directSilenceDegraded)

        val threeSamples = tracker.snapshot(total(upTotal = 600_000, downTotal = 700_000), start + window)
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
        var up = 9000L
        var down = 18000L
        tracker.snapshot(total(upTotal = up, downTotal = down), start)
        var degradedAt = start
        var degraded = tracker.snapshot(total(upTotal = up, downTotal = down), start)
        for (sec in 1..window / 1000) {
            up += 24_000
            down += 24_000
            degradedAt = start + sec * 1000
            degraded = tracker.snapshot(total(upTotal = up, downTotal = down), degradedAt)
        }
        val firstWarn = degraded
        assertNotNull(firstWarn.selfCheckWarning)
        val firstWindowStart = firstWarn.selfCheckWindowStartMs

        val quiet = tracker.snapshot(total(upTotal = up, downTotal = down), degradedAt + 1000)
        assertFalse(quiet.available)
        assertTrue(quiet.directSilenceDegraded)
        assertNull("限频窗口内不得重复刷告警", quiet.selfCheckWarning)

        val idle = tracker.snapshot(total(upTotal = up, downTotal = down), degradedAt + interval)
        assertNull("空闲或断采期间不得重复告警", idle.selfCheckWarning)
        assertFalse("直连数据未恢复，继续只显示总量", idle.available)
        tracker.snapshot(total(upTotal = up, downTotal = down + 600_000), degradedAt + interval + 15_000)
        val nextWarn = tracker.snapshot(total(upTotal = up, downTotal = down + 1_200_000), degradedAt + interval + window)
        assertNotNull("超过限频间隔后应再次告警", nextWarn.selfCheckWarning)
        assertTrue("窗口应随时间滚动续期", nextWarn.selfCheckWindowStartMs > firstWindowStart)
    }

    @Test
    fun ruleModeDirectSilenceRecoversWhenDirectReportsData() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        var up = 9000L
        var down = 18000L
        tracker.snapshot(total(upTotal = up, downTotal = down), start)
        var degradedAt = start
        var degraded = tracker.snapshot(total(upTotal = up, downTotal = down), start)
        for (sec in 1..window / 1000) {
            up += 24_000
            down += 24_000
            degradedAt = start + sec * 1000
            degraded = tracker.snapshot(total(upTotal = up, downTotal = down), degradedAt)
        }
        assertFalse(degraded.available)

        // 直连上报恢复：降级立即解除，继续从总量中扣除直连。
        tracker.onOutbound("direct", 100, 200)
        up += 100
        down += 200
        val recovered = tracker.snapshot(
            total(upBps = 500, downBps = 1000, upTotal = up, downTotal = down),
            degradedAt + 2000,
        )
        assertTrue(recovered.available)
        assertFalse(recovered.directSilenceDegraded)
        assertTrue(recovered.directKnown)
        assertNull(recovered.selfCheckWarning)
        assertEquals(100L, recovered.directUploadTotal)
        assertEquals(200L, recovered.directDownloadTotal)
        assertEquals(up - 100L, recovered.proxyUploadTotal)
        assertEquals(down - 200L, recovered.proxyDownloadTotal)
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

        // 后续采样持续增长，使 30s 窗口内总增量超过 1 MiB。
        val growingUp = 650_000L
        val growingDown = 680_000L
        val second = tracker.snapshot(
            total(upTotal = growingUp, downTotal = growingDown),
            firstTrafficAt + 1000,
        )
        assertTrue(second.available)
        assertFalse(second.directSilenceDegraded)

        val beforeWindow = tracker.snapshot(
            total(upTotal = growingUp, downTotal = growingDown),
            firstTrafficAt + window - 1,
        )
        assertTrue(beforeWindow.available)
        assertFalse(beforeWindow.directSilenceDegraded)

        val degraded = tracker.snapshot(
            total(upTotal = growingUp, downTotal = growingDown),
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
        val beforeWindow = tracker.snapshot(
            total(upTotal = 600_000, downTotal = 650_000),
            start + window - 1,
        )
        assertTrue(beforeWindow.available)
        assertFalse(beforeWindow.directSilenceDegraded)
        val degraded = tracker.snapshot(
            total(upTotal = 600_000, downTotal = 650_000),
            start + window,
        )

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
        var up = 9000L
        var down = 18000L
        tracker.snapshot(total(upTotal = up, downTotal = down), start)
        for (sec in 1..window / 1000 + 60) {
            up += 24_000
            down += 24_000
            val split = tracker.snapshot(total(upTotal = up, downTotal = down), start + sec * 1000)
            assertTrue("global 模式仍可按已知零值显示两行", split.available)
            assertFalse(split.directSilenceDegraded)
            assertNull(split.selfCheckWarning)
            assertNull("global 模式不参与规则自检诊断", split.selfCheckDiagnostic)
        }

        val split = tracker.snapshot(total(upTotal = up, downTotal = down), start + window + 60_000)
        assertTrue("global 模式仍可按已知零值显示两行", split.available)
        assertFalse(split.directSilenceDegraded)
        assertNull(split.selfCheckWarning)
        assertNull(split.selfCheckDiagnostic)
    }

    @Test
    fun directModeKnownProxyZeroNeverDegrades() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.DIRECT, "direct")
        tracker.onOutbound("direct", 7000, 14000)

        val start = 1000L
        val window = TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS
        var up = 7000L
        var down = 14000L
        tracker.snapshot(total(upTotal = up, downTotal = down), start)
        for (sec in 1..window / 1000 + 60) {
            up += 24_000
            down += 24_000
            val split = tracker.snapshot(total(upTotal = up, downTotal = down), start + sec * 1000)
            assertTrue("direct 模式仍可按已知零值显示两行", split.available)
            assertFalse(split.directSilenceDegraded)
            assertNull(split.selfCheckWarning)
            assertNull("direct 模式不参与规则自检诊断", split.selfCheckDiagnostic)
        }

        val split = tracker.snapshot(total(upTotal = up, downTotal = down), start + window + 60_000)
        assertTrue("direct 模式仍可按已知零值显示两行", split.available)
        assertFalse(split.directSilenceDegraded)
        assertNull(split.selfCheckWarning)
        assertNull(split.selfCheckDiagnostic)
    }

    @Test
    fun directByteDoesNotDisarmRuleSelfCheckForTheWholeGeneration() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        var up = 9000L
        var down = 18000L
        tracker.snapshot(total(upTotal = up, downTotal = down), start)
        // direct 只上报 1 字节：窗口内仍不得降级，但旧样本滑出后新的 30s 窗口必须重新自检。
        tracker.onOutbound("direct", 1, 0)
        for (sec in 1..32) {
            up += 24_000
            down += 24_000
            val split = tracker.snapshot(total(upTotal = up, downTotal = down), start + sec * 1000)
            if (sec == 31) {
                assertTrue("direct 采样仍在窗口内时不得降级", split.available)
                assertFalse(split.directSilenceDegraded)
            }
            if (sec == 32) {
                assertFalse("direct 旧样本滑出窗口后仍必须能降级", split.available)
                assertTrue(split.directSilenceDegraded)
                assertNotNull("重新降级时输出 WARN", split.selfCheckWarning)
            }
        }
    }

    @Test
    fun ruleModeSelfCheckRecoversThenDegradesAgainAfterDirectStops() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        var up = 9000L
        var down = 18000L
        tracker.snapshot(total(upTotal = up, downTotal = down), start)
        var degraded: TrafficSplit? = null
        for (sec in 1..30) {
            up += 24_000
            down += 24_000
            degraded = tracker.snapshot(total(upTotal = up, downTotal = down), start + sec * 1000)
        }
        val degradedSplit = degraded!!
        assertFalse(degradedSplit.available)
        assertTrue(degradedSplit.directSilenceDegraded)

        // direct 恢复：当前窗口出现 direct 增量，立即恢复两行。
        up += 24_000
        down += 24_000
        tracker.onOutbound("direct", 100, 200)
        val recovered = tracker.snapshot(total(upTotal = up, downTotal = down), start + 31_000)
        assertTrue(recovered.available)
        assertFalse(recovered.directSilenceDegraded)
        assertTrue(recovered.directKnown)

        // direct 停止上报：其样本在窗口内期间保持两行；滑出窗口后的新 30s 窗口再次降级。
        for (sec in 32..61) {
            up += 24_000
            down += 24_000
            val split = tracker.snapshot(total(upTotal = up, downTotal = down), start + sec * 1000)
            assertTrue("direct 样本仍在窗口内时保持两行 (sec=$sec)", split.available)
            assertFalse(split.directSilenceDegraded)
        }
        up += 24_000
        down += 24_000
        val reDegraded = tracker.snapshot(total(upTotal = up, downTotal = down), start + 62_000)
        assertFalse("direct 停后新的 30s 滑动窗口仍应降级", reDegraded.available)
        assertTrue(reDegraded.directSilenceDegraded)
        assertNotNull(reDegraded.selfCheckWarning)
    }

    @Test
    fun ruleModeSelfCheckTotalTrafficBelowThresholdNeverDegrades() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        var up = 9000L
        var down = 18000L
        tracker.snapshot(total(upTotal = up, downTotal = down), start)
        var last = tracker.snapshot(total(upTotal = up, downTotal = down), start)
        // 每秒仅增长 1KB：30s 窗口总增量约 30KB，始终低于 1 MiB 阈值。
        for (sec in 1..60) {
            up += 1_000
            last = tracker.snapshot(total(upTotal = up, downTotal = down), start + sec * 1000)
            assertTrue("窗口总增量低于阈值时不得降级 (sec=$sec)", last.available)
            assertFalse(last.directSilenceDegraded)
            assertNull(last.selfCheckWarning)
        }
        assertTrue(last.selfCheckWindowTotalBytes <= TrafficSplitTracker.RULE_DIRECT_SILENCE_MIN_TRAFFIC_BYTES)
    }

    @Test
    fun ruleModeSelfCheckDiagnosticAndWarningAreRateLimited() {
        val tracker = TrafficSplitTracker()
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("p_node", 9000, 18000)

        val start = 1000L
        val first = tracker.snapshot(total(upTotal = 9000, downTotal = 18000), start)
        assertNotNull("首次采样应输出诊断", first.selfCheckDiagnostic)
        assertTrue(first.selfCheckDiagnostic!!.contains("windowTotal="))
        assertTrue(first.selfCheckDiagnostic!!.contains("samples="))

        val quiet = tracker.snapshot(total(upTotal = 10_000, downTotal = 19_000), start + 1000)
        assertNull("诊断限频窗口内不重复输出", quiet.selfCheckDiagnostic)

        val next = tracker.snapshot(
            total(upTotal = 11_000, downTotal = 20_000),
            start + TrafficSplitTracker.RULE_DIRECT_SILENCE_DIAG_INTERVAL_MS,
        )
        assertNotNull("超过诊断限频间隔后应再次输出", next.selfCheckDiagnostic)
        assertTrue(next.selfCheckDiagnostic!!.contains("windowDirect="))
    }

    @Test
    fun staleGenerationOutboundEventsAreDiscarded() {
        val tracker = TrafficSplitTracker()
        tracker.resetBaseline(7L)

        // 旧代次事件全部丢弃：不能建立数据源、不能累计 direct。
        tracker.onOutbound("direct", 100, 100, generation = 6L)
        tracker.onOutbound("p_node", 500, 500, generation = 6L)
        val stale = tracker.snapshot(total(upTotal = 1000, downTotal = 1000), 1000)
        assertFalse("旧代次事件不得建立数据源", stale.available)
        assertEquals(0L, stale.directUploadTotal)
        assertEquals(0L, stale.directDownloadTotal)

        tracker.onOutbound("direct", 50, 60, generation = 7L)
        tracker.onOutbound("p_node", 500, 500, generation = 7L)
        val fresh = tracker.snapshot(total(upTotal = 1000, downTotal = 1000), 2000)
        assertTrue(fresh.available)
        assertEquals(50L, fresh.directUploadTotal)
        assertEquals(60L, fresh.directDownloadTotal)
    }

    @Test
    fun beginGenerationKeepsPerTagBaselineButRejectsOldGenerationEvents() {
        val tracker = TrafficSplitTracker()
        tracker.resetBaseline(1L)
        tracker.markKnownSources(RouteMode.RULE, "p_node")
        tracker.onOutbound("direct", 100, 200, generation = 1L)
        tracker.onOutbound("p_node", 9000, 18000, generation = 1L)
        val first = tracker.snapshot(total(upTotal = 100, downTotal = 200), 1000)
        assertTrue(first.available)
        assertEquals(100L, first.directUploadTotal)

        tracker.beginGeneration(2L)
        tracker.onOutbound("direct", 500, 600, generation = 1L)
        tracker.onOutbound("p_node", 9500, 18500, generation = 1L)
        tracker.onOutbound("direct", 150, 260, generation = 2L)
        val second = tracker.snapshot(total(upTotal = 150, downTotal = 260), 2000)
        assertEquals("旧代次被丢弃，只累计新代次相对旧基线的增量", 150L, second.directUploadTotal)
        assertEquals(260L, second.directDownloadTotal)
    }

    @Test
    fun ruleModeSelfCheckDegradesWithJitteredSamplingCadence() {
        // 1.0.14 遗留 #1-A：采样周期略大于名义 1s（抖动 1.1s / 1.9s）或息屏 10s 刷新时，
        // 淘汰 30s 前样本后「保留样本跨度」恒小于 30s（亮屏约 29s、息屏约 20s），
        // 旧实现要求 span >= 30s，自检永不降级。修复后必须可达降级。
        for (periodMs in listOf(1_100L, 1_900L, 10_000L)) {
            val tracker = TrafficSplitTracker()
            tracker.markKnownSources(RouteMode.RULE, "p_node")
            tracker.onOutbound("p_node", 9000, 18000)

            val start = 1000L
            var up = 9000L
            var down = 18000L
            var step = 0
            var degradedAtMs = -1L
            val initial = tracker.snapshot(total(upTotal = up, downTotal = down), start)
            assertTrue("刚启动不应降级 (period=$periodMs)", initial.available)
            assertFalse(initial.directSilenceDegraded)

            while (step < 80 && degradedAtMs < 0L) {
                step++
                val t = start + step * periodMs
                // 每方向每秒 24KB 增长：30s 窗口内总增量远超 1 MiB 阈值。
                val grow = 24_000L * periodMs / 1000L
                up += grow
                down += grow
                val split = tracker.snapshot(total(upTotal = up, downTotal = down), t)
                if (split.directSilenceDegraded) {
                    degradedAtMs = t
                    assertFalse("降级后只显示总速度 (period=$periodMs)", split.available)
                    assertFalse("降级后 direct 不再标记为可信", split.directKnown)
                    assertEquals(0L, split.selfCheckWindowDirectBytes)
                    assertTrue(
                        "窗口总增量应超过阈值 (period=$periodMs)",
                        split.selfCheckWindowTotalBytes > TrafficSplitTracker.RULE_DIRECT_SILENCE_MIN_TRAFFIC_BYTES,
                    )
                    assertTrue(
                        "窗口采样数应达到下限 (period=$periodMs)",
                        split.selfCheckWindowSamples >= TrafficSplitTracker.RULE_DIRECT_SILENCE_MIN_SAMPLES,
                    )
                    assertNotNull("降级时应输出一次自检告警 (period=$periodMs)", split.selfCheckWarning)
                } else {
                    assertTrue("未满足静默时长前不得降级 (period=$periodMs, step=$step)", split.available)
                    assertTrue(
                        "静默观察不足 30s 不得降级 (period=$periodMs, elapsed=${t - start})",
                        t - start < TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS + periodMs,
                    )
                }
            }
            assertTrue("抖动/息屏采样周期 ${periodMs}ms 必须可达降级", degradedAtMs >= 0L)
            assertTrue(
                "降级不应晚于静默满 30s 后两个采样间隔 (period=$periodMs, degradedAt=$degradedAtMs)",
                degradedAtMs - start <= TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS + 2 * periodMs,
            )
        }
    }

    @Test
    fun jitteredSamplingKeepsTwoRowsWhileDirectReportsThenDegradesInNewWindow() {
        // 抖动/息屏采样周期下：窗口内 direct 有增量时不得降级（并立即恢复两行）；
        // direct 停后旧样本滑出、静默重新满 30s 的窗口仍必须降级。
        for (periodMs in listOf(1_900L, 10_000L)) {
            val tracker = TrafficSplitTracker()
            tracker.markKnownSources(RouteMode.RULE, "p_node")
            tracker.onOutbound("p_node", 9000, 18000)

            val start = 1000L
            val grow = 24_000L * periodMs / 1000L
            var up = 9000L
            var down = 18000L
            var step = 0
            var t = start
            var split = tracker.snapshot(total(upTotal = up, downTotal = down), t)
            while (!split.directSilenceDegraded && step < 60) {
                step++
                t += periodMs
                up += grow
                down += grow
                split = tracker.snapshot(total(upTotal = up, downTotal = down), t)
            }
            assertTrue("抖动采样下应先能降级 (period=$periodMs)", split.directSilenceDegraded)

            // direct 在窗口内有增量：立即恢复两行，静默计时清零。
            tracker.onOutbound("direct", 4096, 4096)
            step++
            t += periodMs
            up += grow + 4096
            down += grow + 4096
            val recovered = tracker.snapshot(total(upTotal = up, downTotal = down), t)
            assertTrue("direct 有增量窗口内不得降级 (period=$periodMs)", recovered.available)
            assertFalse(recovered.directSilenceDegraded)
            assertTrue(recovered.directKnown)
            assertEquals(4096L, recovered.directUploadTotal)
            assertEquals(4096L, recovered.directDownloadTotal)
            assertNull(recovered.selfCheckWarning)

            // direct 停后：其样本仍在窗口内期间保持两行；旧样本滑出后新的静默满 30s 再次降级。
            val directSampleAt = t
            var reDegraded = false
            var reDegradedAt = -1L
            while (step < 120 && !reDegraded) {
                step++
                t += periodMs
                up += grow
                down += grow
                val next = tracker.snapshot(total(upTotal = up, downTotal = down), t)
                if (next.directSilenceDegraded) {
                    reDegraded = true
                    reDegradedAt = t
                    assertFalse("再次降级后只显示总速度 (period=$periodMs)", next.available)
                    assertNotNull("再次降级时输出 WARN (period=$periodMs)", next.selfCheckWarning)
                } else {
                    assertTrue(
                        "direct 停后不应晚于 30s+3 个采样间隔才降级 (period=$periodMs, sinceDirect=${t - directSampleAt})",
                        t - directSampleAt <= TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS + 3 * periodMs,
                    )
                }
            }
            assertTrue("direct 停后新的 30s 静默期仍应降级 (period=$periodMs)", reDegraded)
            assertTrue(
                "direct 停后要重新静默满 30s 才降级 (period=$periodMs, sinceDirect=${reDegradedAt - directSampleAt})",
                reDegradedAt - directSampleAt >= TrafficSplitTracker.RULE_DIRECT_SILENCE_WINDOW_MS,
            )
        }
    }
}
