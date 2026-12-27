package com.yuybox.app.service

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 自定义通知布局的纯 JVM 结构断言：
 * RemoteViews 不能在普通 JVM 单测里真实 inflate，这里保证布局 ID/控件与 YuyNotifications 引用一致，
 * 以及通知仍使用 DecoratedCustomViewStyle + RemoteViews + 脱敏 publicVersion。
 */
class YuyNotificationLayoutTest {
    private fun projectFile(relative: String): String {
        val candidates = listOf(
            File("src/main/$relative"),
            File("app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("$relative not found from ${File(".").absolutePath}")
    }

    private val collapsed: String by lazy { projectFile("res/layout/notification_collapsed.xml") }
    private val expanded: String by lazy { projectFile("res/layout/notification_expanded.xml") }
    private val notificationsSource: String by lazy {
        projectFile("java/com/yuybox/app/service/YuyNotifications.kt")
    }

    @Test
    fun collapsedLayoutHasTwoTextLines() {
        assertTrue(collapsed.contains("@+id/notif_collapsed_root"))
        assertTrue(collapsed.contains("@+id/notif_collapsed_line1"))
        assertTrue(collapsed.contains("@+id/notif_collapsed_line2"))
        val textViews = Regex("<TextView\\b").findAll(collapsed).count()
        assertTrue("折叠布局只保留两行 TextView，实际 $textViews", textViews == 2)
    }

    @Test
    fun expandedLayoutHasTotalsMetaChronometerErrorAndActions() {
        listOf(
            "notif_expanded_root",
            "notif_expanded_title",
            "notif_expanded_line1",
            "notif_expanded_line2",
            "notif_expanded_totals",
            "notif_expanded_meta",
            "notif_expanded_chronometer",
            "notif_expanded_node",
            "notif_expanded_error",
            "notif_expanded_actions",
            "notif_action_disconnect",
            "notif_action_cycle",
            "notif_action_retry",
        ).forEach { id ->
            assertTrue("展开布局缺少 @+id/$id", expanded.contains("@+id/$id"))
        }
        assertTrue("展开布局必须包含 Chronometer", expanded.contains("<Chronometer"))
    }

    @Test
    fun remoteViewIdsInCodeExistInLayouts() {
        val allLayouts = collapsed + "\n" + expanded
        val ids = Regex("""R\.id\.(notif_[A-Za-z0-9_]+)""")
            .findAll(notificationsSource)
            .map { it.groupValues[1] }
            .toSet()
        assertTrue("YuyNotifications 应引用 notif_* 布局 ID", ids.isNotEmpty())
        ids.forEach { id ->
            assertTrue("布局缺少代码引用的 ID $id", allLayouts.contains("@+id/$id"))
        }
    }

    @Test
    fun notificationUsesDecoratedCustomViewsAndRedactedPublicVersion() {
        assertTrue(notificationsSource.contains("NotificationCompat.DecoratedCustomViewStyle()"))
        assertTrue(notificationsSource.contains(".setCustomContentView("))
        assertTrue(notificationsSource.contains(".setCustomBigContentView("))
        assertTrue(notificationsSource.contains(".setPublicVersion("))
        assertTrue(notificationsSource.contains("NotificationCompat.VISIBILITY_PRIVATE"))
        assertTrue(notificationsSource.contains(".setWhen("))
        assertTrue(notificationsSource.contains(".setUsesChronometer("))
        assertTrue(notificationsSource.contains(".setChronometer("))
        assertTrue(notificationsSource.contains(".setSilent(true)"))
    }
}
