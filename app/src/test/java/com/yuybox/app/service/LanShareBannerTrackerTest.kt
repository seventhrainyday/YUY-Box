package com.yuybox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.16 第四轮追加审计 (c)：lanShare 通配监听未校验横幅的旧引擎校验。
 * 避免旧引擎遗留的 wildcardUnverified banner 残留/误报：
 * - 旧引擎事件不得设置新会话 banner；
 * - 启动/重载成功后按当前引擎结果覆盖或清除。
 */
class LanShareBannerTrackerTest {
    private val banner = LanShareBannerTracker.LAN_SHARE_BANNER

    @Test
    fun staleEngineWarningCannotSetNewSessionBanner() {
        val oldEngine = Any()
        val newEngine = Any()
        val tracker = LanShareBannerTracker()
        tracker.bindEngine(newEngine)

        assertFalse(
            "旧引擎 Warning 必须被拒绝（不得写新会话 banner）",
            tracker.onWarning(oldEngine, banner),
        )
        assertFalse("旧引擎事件不得改当前引擎结果", tracker.lastUnverifiedResult)
        assertNull("旧引擎事件后不应有 banner", tracker.bannerAfterSuccess())

        assertTrue("当前引擎 Warning 才可写入", tracker.onWarning(newEngine, banner))
        assertTrue(tracker.lastUnverifiedResult)
        assertEquals(banner, tracker.bannerAfterSuccess())

        // 旧引擎迟到的清除事件也不能覆盖当前引擎已置的结果。
        assertFalse(tracker.onWarning(oldEngine, null))
        assertTrue("当前引擎的未校验结果不得被旧引擎清除事件抹掉", tracker.lastUnverifiedResult)
        assertEquals(banner, tracker.bannerAfterSuccess())
    }

    @Test
    fun bindNewEngineClearsOldEngineBannerResult() {
        val oldEngine = Any()
        val newEngine = Any()
        val tracker = LanShareBannerTracker()
        tracker.bindEngine(oldEngine)
        assertTrue(tracker.onWarning(oldEngine, banner))
        assertEquals(banner, tracker.bannerAfterSuccess())

        // 换代：旧引擎结果清零，成功后按新引擎结果清除横幅（不残留旧 banner）。
        tracker.bindEngine(newEngine)
        assertFalse(tracker.lastUnverifiedResult)
        assertNull("新引擎绑定后旧 banner 必须清除", tracker.bannerAfterSuccess())

        // 新引擎校验通过（显式 null）也保持清除。
        assertTrue(tracker.onWarning(newEngine, null))
        assertNull(tracker.bannerAfterSuccess())

        // 解绑（停止）：旧引擎之后任何事件都不再被接受。
        tracker.bindEngine(null)
        assertFalse(tracker.onWarning(newEngine, banner))
        assertNull(tracker.bannerAfterSuccess())
    }

    @Test
    fun onlyFixedWildcardUnverifiedTextBecomesLanShareBanner() {
        val engine = Any()
        val tracker = LanShareBannerTracker()
        tracker.bindEngine(engine)

        assertTrue(tracker.onWarning(engine, "some other engine warning: retry later"))
        assertFalse("其它 Warning 文本不得写 lanShare 横幅", tracker.lastUnverifiedResult)
        assertNull(tracker.bannerAfterSuccess())

        assertFalse(
            "非固定文案不得被识别为通配未校验",
            LanShareBannerTracker.isLanShareUnverifiedWarning("lanShare 通配监听未校验（其它）"),
        )
        assertTrue(LanShareBannerTracker.isLanShareUnverifiedWarning("  $banner  "))
    }
}
