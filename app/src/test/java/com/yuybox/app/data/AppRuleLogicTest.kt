package com.yuybox.app.data

import com.yuybox.app.ui.state.AppRuleLogic
import com.yuybox.app.ui.state.InstalledApp
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 按应用路由规则 / 应用选择器的纯逻辑单测：
 * - 选择结果格式化为 PACKAGE（包名）/ UID（uid）规则值；
 * - 手动输入的未知 token 保留，取消勾选只移除应用对应的值；
 * - 规则列表与 VPN 分应用列表的解析/显示名称回退。
 */
class AppRuleLogicTest {
    private val apps = listOf(
        InstalledApp("浏览器", "com.example.browser", 10100),
        InstalledApp("Chat", "com.example.chat", 10101),
        InstalledApp("Maps", "com.example.maps", 10102),
    )

    @Test
    fun parseTokensUsesGeneratorSeparatorsAndFormatStaysGeneratorCompatible() {
        assertEquals(
            listOf("com.a", "com.b", "com.c"),
            AppRuleLogic.parseTokens(" com.a ,\n com.b\r\ncom.c,com.a , "),
        )
        assertEquals("com.a, com.b", AppRuleLogic.formatTokens(listOf(" com.a ", "", "com.b", "com.a")))
        assertEquals(
            listOf("10124", "10123"),
            AppRuleLogic.parseTokens(AppRuleLogic.formatTokens(listOf("10124", "10123", "10124"))),
        )
    }

    @Test
    fun packageSelectionFillsCommaSeparatedPackagesAndKeepsManualTokens() {
        val raw = "com.manual.unknown\ncom.example.browser"
        assertEquals(
            setOf("com.example.browser"),
            AppRuleLogic.selectedPackages(raw, RuleType.PACKAGE, apps),
        )
        assertEquals(
            "com.manual.unknown, com.example.browser, com.example.chat",
            AppRuleLogic.mergeSelection(
                raw,
                RuleType.PACKAGE,
                setOf("com.example.chat", "com.example.browser"),
                apps,
            ),
        )
        // 取消勾选已安装应用只移除应用对应的 token，手动输入仍保留
        assertEquals(
            "com.manual.unknown",
            AppRuleLogic.mergeSelection(raw, RuleType.PACKAGE, emptySet(), apps),
        )
        // 全新规则（空值）选择应用
        assertEquals(
            "com.example.maps",
            AppRuleLogic.mergeSelection("", RuleType.PACKAGE, setOf("com.example.maps"), apps),
        )
        // 非 PACKAGE/UID 规则不被改写
        assertEquals(
            "example.com",
            AppRuleLogic.mergeSelection(" example.com ", RuleType.DOMAIN_SUFFIX, setOf("com.example.chat"), apps),
        )
    }

    @Test
    fun uidSelectionWritesUidListAndKeepsUnknownUidTokens() {
        val raw = "10086\n10101, 10100"
        assertEquals(
            setOf("com.example.browser", "com.example.chat"),
            AppRuleLogic.selectedPackages(raw, RuleType.UID, apps),
        )
        assertEquals(
            "10086, 10100, 10101",
            AppRuleLogic.mergeSelection(
                raw,
                RuleType.UID,
                setOf("com.example.browser", "com.example.chat"),
                apps,
            ),
        )
        // 只选 Maps 时，已安装应用旧 uid 被替换，未知 uid 10086 保留
        assertEquals(
            "10086, 10102",
            AppRuleLogic.mergeSelection(raw, RuleType.UID, setOf("com.example.maps"), apps),
        )
    }

    @Test
    fun sharedUidHasNoSingleAppIconAndSelectionCoversEvenFilteredSiblings() {
        val browser = apps.first()
        val sibling = InstalledApp("Tools", "com.example.tools", browser.uid)
        val installed = apps + sibling
        val selected = AppRuleLogic.toggleApp(emptySet(), browser, installed, uidMode = true)
        assertEquals(setOf(browser.packageName, sibling.packageName), selected)
        assertEquals("10100", AppRuleLogic.mergeSelection("", RuleType.UID, selected, installed))
        assertEquals(emptySet<String>(), AppRuleLogic.toggleApp(selected, sibling, installed, uidMode = true))
        assertEquals(setOf(browser.packageName), AppRuleLogic.toggleApp(emptySet(), browser, installed, uidMode = false))
        val display = AppRuleLogic.ruleDisplays("10100", RuleType.UID, installed).single()
        assertTrue(display.sharedUid)
        assertEquals("10100", display.primary)
        assertNull(display.app)
        assertEquals(browser, AppRuleLogic.ruleDisplays(browser.packageName, RuleType.PACKAGE, installed).single().app)
    }

    @Test
    fun ruleDisplayResolvesAppNamesAndFallsBackToRawTokens() {
        val packageDisplays = AppRuleLogic.ruleDisplays(
            "com.example.chat, com.ghost.app",
            RuleType.PACKAGE,
            apps,
        )
        assertEquals(listOf("Chat", "com.ghost.app"), packageDisplays.map { it.primary })
        assertEquals(listOf("com.example.chat", null), packageDisplays.map { it.secondary })
        assertNotNull(packageDisplays[0].app)
        assertNull(packageDisplays[1].app)

        val uidDisplays = AppRuleLogic.ruleDisplays("10102, 99999", RuleType.UID, apps)
        assertEquals(listOf("Maps", "99999"), uidDisplays.map { it.primary })
        assertEquals("com.example.maps", uidDisplays[0].secondary)
        assertNull(uidDisplays[1].secondary)

        // 已安装应用列表为空（加载中/失败）时回退原始 token，不丢规则值
        assertEquals(
            listOf("com.example.chat"),
            AppRuleLogic.ruleDisplays("com.example.chat", RuleType.PACKAGE, emptyList()).map { it.primary },
        )
        assertEquals(
            listOf("10101"),
            AppRuleLogic.ruleDisplays("10101", RuleType.UID, emptyList()).map { it.primary },
        )
    }

    @Test
    fun searchMatchesLabelPackageAndUidOnlyInUidMode() {
        assertEquals(
            listOf("com.example.browser"),
            AppRuleLogic.filterApps(apps, "浏览器").map { it.packageName },
        )
        assertEquals(
            listOf("com.example.chat"),
            AppRuleLogic.filterApps(apps, "CHAT").map { it.packageName },
        )
        assertEquals(
            listOf("com.example.maps"),
            AppRuleLogic.filterApps(apps, "10102", uidMode = true).map { it.packageName },
        )
        assertTrue(AppRuleLogic.filterApps(apps, "10102", uidMode = false).isEmpty())
        assertEquals(apps, AppRuleLogic.filterApps(apps, "   "))
    }

    @Test
    fun vpnPackageDisplayUsesNamesForSelectedAppsWithRawFallback() {
        val displays = AppRuleLogic.packageDisplays(listOf("com.example.maps", "com.ghost.app"), apps)
        assertEquals(listOf("Maps", "com.ghost.app"), displays.map { it.primary })
        assertEquals("com.example.maps", displays[0].secondary)
        assertNull(displays[1].secondary)
        assertEquals(
            listOf("com.example.chat", "com.example.maps"),
            AppRuleLogic.orderedSelection(
                setOf("com.example.maps", "com.example.chat", "com.ghost.app"),
                apps,
            ),
        )
    }
}
