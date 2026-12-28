package com.yuybox.app.sub

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 1.0.16 第三轮静态 UI 结构回归（JVM 无法跑 Compose）：
 * - 设置页必须有「订阅更新通知」开关入口（notificationEnabled），文案说明同时控制订阅失败通知
 *   与「当前节点被删自动切换」的 fallback 通知；
 * - Dashboard 必须把 lanShare 通配监听未校验显示为应用内横幅（不能只在日志 WARN）。
 */
class NotificationUiEntryTest {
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
    fun settingsOffersNotificationSwitchCoveringFallbackNotice() {
        val settings = source("com/yuybox/app/ui/screens/SettingsScreens.kt")
        assertTrue("必须有 notificationEnabled 开关绑定", settings.contains("ui.settings.notificationEnabled"))
        assertTrue(
            "开关 onCheckedChange 必须写回 notificationEnabled",
            settings.contains("s.copy(notificationEnabled = checked)"),
        )
        assertTrue("开关文案必须说明 fallback 通知也受控制", settings.contains("当前节点被删自动切换") || settings.contains("auto-switch"))
    }

    @Test
    fun dashboardShowsLanShareWildcardUnverifiedBanner() {
        val dashboard = source("com/yuybox/app/ui/screens/DashboardScreen.kt")
        assertTrue("Dashboard 必须显示 lanShare 通配监听未校验横幅", dashboard.contains("ui.lanShareWildcardBanner"))
    }

    @Test
    fun fallbackSelectionNoticeUsesSameNotificationSwitch() {
        val reload = source("com/yuybox/app/sub/BackgroundUpdateReload.kt")
        assertTrue(
            "fallback 通知必须受 notificationEnabled 同一开关控制",
            reload.contains("notificationsEnabled = SubscriptionUpdateNotificationPolicy.shouldNotify(settings)"),
        )
        val policy = source("com/yuybox/app/sub/SubscriptionUpdateNotificationPolicy.kt")
        assertTrue(policy.contains("settings.notificationEnabled"))
    }
}
