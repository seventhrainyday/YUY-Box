package com.yuybox.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 1.0.16 第七轮追加审计：仓库 / 编辑页 UI 的连线断言（JVM 单测跑不到 Compose 与 Room，
 * 这里对源码做结构断言，防止连线被回退）。
 * - 歧义拒绝映射（credentialOnlyAmbiguous 等）导致的本地定制丢失必须写进刷新报告（referenceReports），
 *   不许静默丢；
 * - 编辑页清空 detour 必须记 CLEARED（不复活）；未刷新过订阅（远端 detour 未知）时「采用上游」
 *   必须禁用并提示先刷新订阅（不得只翻来源标记造成假生效）。
 */
class SubscriptionRefreshWarnUiStructureTest {
    private fun appMainDir(): File {
        val candidates = listOf(
            File("src/main/java"),
            File("app/src/main/java"),
            File("YUY-Box/app/src/main/java"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("app main source dir not found from ${File(".").absolutePath}")
    }

    private fun source(relative: String): String =
        File(appMainDir(), relative).readText()

    @Test
    fun repositoryWritesAmbiguousMappingWarningsIntoRefreshReport() {
        val repo = source("com/yuybox/app/data/YuyRepository.kt")
        assertTrue(
            "刷新时必须调用 SubscriptionRemap.unmappedSimilarNodeHints 产出歧义丢定制 warning",
            repo.contains("SubscriptionRemap.unmappedSimilarNodeHints("),
        )
        val reportLine = repo.lines().firstOrNull { it.contains("report = cleanup.reports") }
        assertTrue("referenceReports 的 report 必须并入歧义 warning: $reportLine", reportLine != null)
        assertTrue(
            "report 必须包含 unmappedSimilarReports: $reportLine",
            reportLine!!.contains("unmappedSimilarReports"),
        )
    }

    @Test
    fun editorClearRecordsClearedAndBlocksFollowUpstreamUntilRefreshed() {
        val screen = source("com/yuybox/app/ui/screens/ProfilesScreen.kt")
        assertTrue(
            "编辑页下拉清空 detour 必须把草稿来源置 CLEARED（下次刷新不复活）",
            screen.contains("detourSource = if (target == null) DetourSource.CLEARED else DetourSource.LOCAL"),
        )
        assertFalse(
            "清空时不得再沿用旧来源（会把 UPSTREAM 存成 UPSTREAM+null，刷新被远端值复活）",
            screen.contains("detourSource = if (target == null) draft.detourSource"),
        )
        assertTrue(
            "编辑页必须用 followUpstreamBlockedReason 判断「采用上游」可用性",
            screen.contains("SubscriptionRefreshPolicy.followUpstreamBlockedReason(draft)"),
        )
        assertTrue(
            "远端 detour 未知时「采用上游」按钮必须禁用（不许假生效）",
            screen.contains("enabled = followBlocked == null"),
        )
        assertTrue(
            "必须提示「需先刷新订阅」才能采用上游",
            screen.contains("请先刷新订阅"),
        )
    }
}
