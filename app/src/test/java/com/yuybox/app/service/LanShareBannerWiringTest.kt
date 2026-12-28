package com.yuybox.app.service

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 1.0.16 第四轮追加审计 (c) 服务接线静态回归（JVM 无法直接实例化 Android 服务）：
 * - Warning 事件必须经 [LanShareBannerTracker.onWarning] 按当前引擎实例校验，旧引擎事件不得写 banner；
 * - 启动/重载成功提交点必须按当前引擎结果覆盖/清除 banner；
 * - 新引擎绑定/解绑时清空旧结果。
 */
class LanShareBannerWiringTest {
    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/$relative"),
            File("app/src/main/java/$relative"),
            File("YUY-Box/app/src/main/java/$relative"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("source $relative not found from ${File(".").absolutePath}")
    }

    @Test
    fun warningEventsAreGatedByCurrentEngineBeforeWritingBanner() {
        val service = source("com/yuybox/app/service/YuyVpnService.kt")
        assertTrue(
            "Warning 事件必须经 lanShareBannerTracker.onWarning 校验当前引擎",
            service.contains("lanShareBannerTracker.onWarning(engine, raw)"),
        )
        assertTrue(
            "旧引擎 Warning 必须被拒绝（if !onWarning → stale ignored）",
            service.contains("if (!lanShareBannerTracker.onWarning(engine, raw))"),
        )
        assertTrue(
            "banner 文案只能来自当前引擎结果映射",
            service.contains("LanShareBannerTracker.bannerFor(lanShareBannerTracker.lastUnverifiedResult)"),
        )
    }

    @Test
    fun startAndReloadSuccessPublishCurrentEngineBanner() {
        val service = source("com/yuybox/app/service/YuyVpnService.kt")
        assertTrue(
            "新引擎绑定必须清空旧引擎结果/banner",
            service.contains("lanShareBannerTracker.bindEngine(engine)"),
        )
        assertTrue(
            "停止/解绑必须让旧引擎事件失效",
            service.contains("lanShareBannerTracker.bindEngine(null)"),
        )
        val publishes = Regex("""publishLanShareBannerAfterSuccess\(\)""").findAll(service).count()
        assertTrue(
            "启动/重载成功（含恢复旧会话）提交点都要按当前引擎结果覆盖或清除 banner，实际=$publishes",
            publishes >= 5,
        )
    }
}
