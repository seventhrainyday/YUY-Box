package com.yuybox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 自定义通知布局的纯 JVM 结构断言：
 * RemoteViews 不能在普通 JVM 单测里真实 inflate，这里保证布局 ID/控件与 YuyNotifications 引用一致，
 * 以及 1.0.13 的标题/字号/行距/padding、1.0.14 #3 的深浅色通知字色资源（真机截图验收不在此单测内完成），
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

    /** 取出包含指定 id 的根 LinearLayout 起始标签。 */
    private fun rootTag(xml: String, id: String): String =
        Regex("""<LinearLayout\b[^>]*?android:id="@\+id/$id"[^>]*?>""").find(xml)?.value
            ?: error("未找到根布局 @+id/$id")

    @Test
    fun collapsedLayoutHasTitleAndTwoSpeedLines() {
        assertTrue(collapsed.contains("@+id/notif_collapsed_root"))
        assertTrue(collapsed.contains("@+id/notif_collapsed_title"))
        assertTrue(collapsed.contains("@+id/notif_collapsed_line1"))
        assertTrue(collapsed.contains("@+id/notif_collapsed_line2"))
        val textViews = Regex("<TextView\\b").findAll(collapsed).count()
        assertTrue("折叠布局=标题 + 两行速度，实际 $textViews", textViews == 3)
        val root = rootTag(collapsed, "notif_collapsed_root")
        assertTrue("折叠根布局上 padding 应为 4dp: $root", root.contains("android:paddingTop=\"4dp\""))
        assertTrue("折叠根布局下 padding 应为 4dp: $root", root.contains("android:paddingBottom=\"4dp\""))
    }

    @Test
    fun collapsedTitleIs15spBoldSingleLinePrimaryColor() {
        val title = viewBlock(collapsed, "TextView", "notif_collapsed_title")
        assertTrue("折叠标题字号应为 15sp: $title", title.contains("android:textSize=\"15sp\""))
        assertTrue("折叠标题应加粗: $title", title.contains("android:textStyle=\"bold\""))
        assertTrue(
            "折叠标题应单行省略: $title",
            title.contains("android:maxLines=\"1\"") && title.contains("android:ellipsize=\"end\""),
        )
        assertTrue(
            "折叠标题主文字应显式主文字色资源: $title",
            title.contains("android:textColor=\"@color/yuy_notification_primary\""),
        )
    }

    @Test
    fun collapsedSpeedLinesAre14spPrimaryColorWithLineSpacing() {
        listOf("notif_collapsed_line1", "notif_collapsed_line2").forEach { id ->
            val block = viewBlock(collapsed, "TextView", id)
            assertTrue("$id 字号应为 14sp: $block", block.contains("android:textSize=\"14sp\""))
            assertTrue("$id 行距应为 3dp: $block", block.contains("android:lineSpacingExtra=\"3dp\""))
            assertTrue(
                "$id 主文字应显式主文字色资源: $block",
                block.contains("android:textColor=\"@color/yuy_notification_primary\""),
            )
            assertTrue(
                "$id 应单行省略: $block",
                block.contains("android:maxLines=\"1\"") && block.contains("android:ellipsize=\"end\""),
            )
        }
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
    fun expandedTitleIs16spBoldSingleLinePrimaryColor() {
        val title = viewBlock(expanded, "TextView", "notif_expanded_title")
        assertTrue("展开标题字号应为 16sp: $title", title.contains("android:textSize=\"16sp\""))
        assertTrue("展开标题应加粗: $title", title.contains("android:textStyle=\"bold\""))
        assertTrue(
            "展开标题应单行省略: $title",
            title.contains("android:maxLines=\"1\"") && title.contains("android:ellipsize=\"end\""),
        )
        assertTrue(
            "展开标题主文字应显式主文字色资源: $title",
            title.contains("android:textColor=\"@color/yuy_notification_primary\""),
        )
        val root = rootTag(expanded, "notif_expanded_root")
        assertTrue("展开根布局上 padding 应为 4dp: $root", root.contains("android:paddingTop=\"4dp\""))
        assertTrue("展开根布局下 padding 应为 4dp: $root", root.contains("android:paddingBottom=\"4dp\""))
    }

    @Test
    fun expandedBodyAndTotalsAre14spPrimaryColorWithLineSpacing() {
        listOf("notif_expanded_line1", "notif_expanded_line2", "notif_expanded_totals").forEach { id ->
            val block = viewBlock(expanded, "TextView", id)
            assertTrue("$id 字号应为 14sp: $block", block.contains("android:textSize=\"14sp\""))
            assertTrue("$id 行距应为 3dp: $block", block.contains("android:lineSpacingExtra=\"3dp\""))
            assertTrue(
                "$id 正文/总量应显式主文字色资源: $block",
                block.contains("android:textColor=\"@color/yuy_notification_primary\""),
            )
        }
    }

    @Test
    fun expandedSecondaryLinesUseExplicitSecondaryColorAnd14sp() {
        listOf("?android:attr/textColorPrimary", "?android:attr/textColorSecondary").forEach { attr ->
            assertTrue(
                "通知布局不应依赖主题文本色 $attr（主题文本色与通知栏底色可能相反，须用显式资源）",
                !expanded.contains(attr) && !collapsed.contains(attr),
            )
        }
        listOf(
            "TextView" to "notif_expanded_meta",
            "Chronometer" to "notif_expanded_chronometer",
            "TextView" to "notif_expanded_node",
        ).forEach { (tag, id) ->
            val block = viewBlock(expanded, tag, id)
            assertTrue(
                "$id 次要文字应显式次要文字色资源: $block",
                block.contains("android:textColor=\"@color/yuy_notification_secondary\""),
            )
            assertTrue("$id 字号应为 14sp: $block", block.contains("android:textSize=\"14sp\""))
            assertTrue("$id 行距应为 3dp: $block", block.contains("android:lineSpacingExtra=\"3dp\""))
        }
    }

    @Test
    fun notificationColorsAreDarkOnLightAndWhiteOnNight() {
        val primaryPattern = Regex("""<color\s+name="yuy_notification_primary">#([0-9A-Fa-f]+)</color>""")
        val secondaryPattern = Regex("""<color\s+name="yuy_notification_secondary">#([0-9A-Fa-f]+)</color>""")
        val lightPrimary = primaryPattern.find(lightColors)?.groupValues?.get(1)?.uppercase()
        val nightPrimary = primaryPattern.find(nightColors)?.groupValues?.get(1)?.uppercase()
        val lightSecondary = secondaryPattern.find(lightColors)?.groupValues?.get(1)?.uppercase()
        val nightSecondary = secondaryPattern.find(nightColors)?.groupValues?.get(1)?.uppercase()
        assertNotNull("res/values/colors.xml 缺少 yuy_notification_primary", lightPrimary)
        assertNotNull("res/values-night/colors.xml 缺少 yuy_notification_primary", nightPrimary)
        assertNotNull("res/values/colors.xml 缺少 yuy_notification_secondary", lightSecondary)
        assertNotNull("res/values-night/colors.xml 缺少 yuy_notification_secondary", nightSecondary)
        // 1.0.14 #3：浅色通知栏用深字（不透明黑 + 70% 黑），深色通知栏用白字（白 + 70% 白）。
        assertEquals("FF000000", lightPrimary)
        assertEquals("FFFFFFFF", nightPrimary)
        // alpha 0xB3 = 179/255 ≈ 70.2% 不透明。
        assertEquals("B3000000", lightSecondary)
        assertEquals("B3FFFFFF", nightSecondary)
        // 浅色与深色主/次色必须分开，不能像 1.0.13 一样同值白字。
        assertNotEquals("浅色与深色主文字色不应相同", lightPrimary, nightPrimary)
        assertNotEquals("浅色与深色次要文字色不应相同", lightSecondary, nightSecondary)
    }

    @Test
    fun notificationColorsAreResolvedByLayoutResourcesNotBakedOverrides() {
        // 1.0.14 #5：颜色必须由布局 @color + values/values-night 解析，禁止 RemoteViews 烘焙 setTextColor 覆盖。
        assertFalse(
            "YuyNotifications 不应再烘焙覆盖次要文字色",
            notificationsSource.contains("setTextColor(") || notificationsSource.contains("applySecondaryTextColor"),
        )
        listOf(
            "notif_expanded_meta",
            "notif_expanded_chronometer",
            "notif_expanded_node",
        ).forEach { id ->
            assertTrue("布局 $id 应引用 @color/yuy_notification_secondary", expanded.contains(id))
        }
        assertTrue(expanded.contains("@color/yuy_notification_secondary"))
        assertTrue(collapsed.contains("@color/yuy_notification_primary"))
    }

    @Test
    fun productionPersistentLogInitRedacts() {
        val source = java.io.File("src/main/java/com/yuybox/app/logging/PersistentLog.kt").readText()
        val start = source.indexOf("fun init(context: Context)")
        assertTrue("未找到 init(context)", start >= 0)
        val body = source.substring(start, minOf(source.length, start + 900))
        assertTrue("生产 init 必须传 redact = { LogRedactor.redact(it) }", body.contains("redact = { LogRedactor.redact(it) }"))
    }

    @Test
    fun remoteViewsBindGroupAwareTitleToCollapsedAndExpandedRows() {
        assertTrue(
            "折叠标题应绑定 content.displayTitle（[分组] 节点名）",
            notificationsSource.contains("views.setTextViewText(R.id.notif_collapsed_title, content.displayTitle)"),
        )
        assertTrue(
            "展开标题应绑定 content.displayTitle（[分组] 节点名）",
            notificationsSource.contains("views.setTextViewText(R.id.notif_expanded_title, content.displayTitle)"),
        )
        assertTrue(
            "标题分组名应来自 ServiceState.connectedGroupName",
            notificationsSource.contains("ServiceState.connectedGroupName.value"),
        )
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
