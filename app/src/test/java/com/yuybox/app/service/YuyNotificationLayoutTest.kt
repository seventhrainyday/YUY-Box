package com.yuybox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
    private val lightColors: String by lazy { projectFile("res/values/colors.xml") }
    private val nightColors: String by lazy { projectFile("res/values-night/colors.xml") }
    private val notificationsSource: String by lazy {
        projectFile("java/com/yuybox/app/service/YuyNotifications.kt")
    }

    /** 取出包含指定 id 的单个控件 XML 片段，避免把相邻控件的属性误算进来。 */
    private fun viewBlock(xml: String, tag: String, id: String): String =
        Regex("""<$tag\b[^>]*?android:id="@\+id/$id"[^>]*?/>""").find(xml)?.value
            ?: error("未找到 <$tag> @+id/$id")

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
    fun expandedTotalsUsesSystemPrimaryTextColorAnd13sp() {
        val totals = viewBlock(expanded, "TextView", "notif_expanded_totals")
        assertTrue(
            "总量行必须使用系统 primary 文本色: $totals",
            totals.contains("android:textColor=\"?android:attr/textColorPrimary\""),
        )
        assertTrue("总量行字号应为 13sp: $totals", totals.contains("android:textSize=\"13sp\""))
    }

    @Test
    fun expandedSecondaryLinesUseThemed70PercentColorAnd13sp() {
        assertTrue(
            "展开布局不应再使用系统 secondary 文本色（对比度不足）",
            !expanded.contains("?android:attr/textColorSecondary"),
        )
        listOf(
            "TextView" to "notif_expanded_meta",
            "Chronometer" to "notif_expanded_chronometer",
            "TextView" to "notif_expanded_node",
        ).forEach { (tag, id) ->
            val block = viewBlock(expanded, tag, id)
            assertTrue(
                "$id 必须使用自定义 70% 次要色资源: $block",
                block.contains("android:textColor=\"@color/yuy_notification_secondary\""),
            )
            assertTrue("$id 字号应为 13sp: $block", block.contains("android:textSize=\"13sp\""))
        }
    }

    @Test
    fun secondaryNotificationColorIs70PercentAndDefinedForLightAndNight() {
        val pattern = Regex("""<color\s+name="yuy_notification_secondary">#([0-9A-Fa-f]{8})</color>""")
        val light = pattern.find(lightColors)?.groupValues?.get(1)?.uppercase()
        val night = pattern.find(nightColors)?.groupValues?.get(1)?.uppercase()
        assertNotNull("res/values/colors.xml 缺少 yuy_notification_secondary", light)
        assertNotNull("res/values-night/colors.xml 缺少 yuy_notification_secondary", night)
        // alpha 0xB3 = 179/255 ≈ 70.2% 不透明；浅色用黑、深色用白，禁止写死单一颜色。
        assertEquals("B3000000", light)
        assertEquals("B3FFFFFF", night)
        assertTrue("浅色与深色不能共用同一写死颜色", light != night)
    }

    @Test
    fun remoteViewsExplicitlyApplySecondaryColorResource() {
        assertTrue(
            "YuyNotifications 应读取 R.color.yuy_notification_secondary",
            notificationsSource.contains("R.color.yuy_notification_secondary"),
        )
        listOf(
            "notif_expanded_meta",
            "notif_expanded_chronometer",
            "notif_expanded_node",
        ).forEach { id ->
            assertTrue(
                "YuyNotifications 应为 $id 套用 70% 次要色",
                notificationsSource.contains("views.setTextColor(R.id.$id, secondary)"),
            )
        }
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
