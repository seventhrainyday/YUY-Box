package com.yuybox.app.data

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 应用选择器 UI 结构回归（无法在 JVM 跑 Compose 时的静态校验）：
 * 保证 PACKAGE/UID 规则有选择器入口、结果走统一纯逻辑合并、列表回退原始值，
 * VPN 分应用选择器具备搜索/多选/保存/清除，应用列表读取在 IO 线程并区分失败与空列表。
 */
class AppPickerUiStructureTest {
    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/$relative"),
            File("app/src/main/java/$relative"),
            File("YUY-Box/app/src/main/java/$relative"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("source $relative not found from ${File(".").absolutePath}")
    }

    private fun routing(): String = source("com/yuybox/app/ui/screens/RoutingScreen.kt")

    @Test
    fun ruleEditorOffersAppPickerOnlyForPackageAndUid() {
        val routing = routing()
        assertTrue(routing.contains("type == RuleType.PACKAGE || type == RuleType.UID"))
        assertTrue(routing.contains("从应用列表选择"))
        assertTrue(routing.contains("AppPickerDialog("))
        assertTrue(routing.contains("AppRuleLogic.selectedPackages"))
        assertTrue(routing.contains("AppRuleLogic.mergeSelection"))
        // 手动输入框仍在，且选择器只写回同一 value 状态
        assertTrue(routing.contains("value = value,"))
        assertTrue(routing.contains("value = it"))
    }

    @Test
    fun ruleListShowsAppIconsAndNamesWithRawTokenFallback() {
        val routing = routing()
        assertTrue(routing.contains("AppRuleLogic.ruleDisplays"))
        assertTrue(routing.contains("AppIcon("))
        assertTrue(routing.contains("rule.value.ifBlank"))
    }

    @Test
    fun vpnPerAppPickerHasSearchMultiSelectSaveAndClear() {
        val picker = source("com/yuybox/app/ui/components/AppPicker.kt")
        assertTrue(picker.contains("OutlinedTextField("))
        assertTrue(picker.contains("Checkbox("))
        assertTrue(picker.contains("LazyColumn("))
        assertTrue(picker.contains("onApply(selected)"))
        assertTrue(picker.contains("清空选择"))
        assertTrue(picker.contains("已安装应用列表读取失败"))
        assertTrue(picker.contains("UID "))
        val routing = routing()
        assertTrue(routing.contains("packageDisplays"))
        assertTrue(routing.contains("perAppVpnPackages = emptyList()"))
        assertTrue(routing.contains("perAppVpnPackages = packages.sorted()"))
    }

    @Test
    fun installedAppsLoadsOnIoAndReportsFailureSeparatelyFromEmpty() {
        val viewModel = source("com/yuybox/app/ui/state/MainViewModel.kt")
        val load = viewModel
            .substringAfter("suspend fun installedAppsOrNull()", "")
            .substringBefore("suspend fun installedApps()")
        assertTrue(load.contains("withContext(Dispatchers.IO)"))
        assertTrue(load.contains("uid = info.uid"))
        assertTrue(load.contains(".getOrNull()"))

        val routing = routing()
        assertTrue(routing.contains("viewModel.installedAppsOrNull()"))
        assertTrue(routing.contains("appsLoadFailed = loaded == null"))
        // 失败提示与手动输入提示同时存在
        assertTrue(routing.contains("仍可直接在上方手动输入包名/UID"))
    }

    @Test
    fun ruleValueFormatterStaysCompatibleWithConfigGeneratorSeparators() {
        val logic = source("com/yuybox/app/ui/state/AppRuleLogic.kt")
        assertTrue(logic.contains("""raw.split(',', '\n', '\r')"""))
        assertTrue(logic.contains("""joinToString(", ")"""))
        assertTrue(logic.contains("RuleType.PACKAGE -> apps"))
    }
}
