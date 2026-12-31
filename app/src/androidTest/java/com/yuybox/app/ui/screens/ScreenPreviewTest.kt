package com.yuybox.app.ui.screens

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.yuybox.app.BuildConfig
import com.yuybox.app.data.LatencyRecord
import com.yuybox.app.system.GeoDataFailure
import com.yuybox.app.system.GeoDataIssue
import com.yuybox.app.system.GeoDataPath
import com.yuybox.app.ui.MainScaffold
import com.yuybox.app.ui.state.AppScreen
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppearancePalette
import com.yuybox.app.ui.theme.AppearanceState
import com.yuybox.app.ui.theme.YuyBoxTheme
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionInfo
import com.yuybox.core.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** The baseline screens use empty, disconnected state. Additional *-fixture captures use
 * in-memory test inputs only. No profile, rule, measurement or subscription is saved to the app. */
@OptIn(ExperimentalTestApi::class)
class ScreenPreviewTest {
    @get:Rule val compose = createComposeRule()

    @Test fun captureRealHomeNodesRoutingAndThemeLayouts() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        lateinit var model: MainViewModel
        lateinit var appearance: AppearanceState
        lateinit var back: OnBackPressedDispatcher
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            model = ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory.getInstance(app))[MainViewModel::class.java]
            appearance = AppearanceState(app)
        }
        val originalPalette=appearance.palette
        val snapshot=mutableStateOf(UiState(settingsLoaded=true,settings=AppSettings(language="zh",themeMode=ThemeMode.DARK)))
        val folder=File(app.filesDir,"ui-screen-previews")
        assertTrue(folder.isDirectory || folder.mkdirs())
        val tabs = mapOf(AppScreen.DASHBOARD to "首页", AppScreen.PROFILES to "节点",
            AppScreen.ROUTING to "规则", AppScreen.SETTINGS to "我的")
        var capsuleBounds: Rect? = null
        fun checkNavigation(expected: AppScreen) {
            compose.waitForIdle()
            val bounds = compose.onNodeWithTag("navigation-capsule").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            if (capsuleBounds == null) capsuleBounds = bounds
            assertEquals("The capsule moved on $expected", capsuleBounds, bounds)
            compose.onAllNodes(hasAnyAncestor(hasTestTag("navigation-capsule")) and
                SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)).assertCountEquals(4)
            tabs.forEach { (screen, label) ->
                val item = compose.onNodeWithTag("nav-" + screen.name).assertIsDisplayed().assertTextEquals(label)
                if (screen == expected) item.assertIsSelected() else item.assertIsNotSelected()
            }
        }
        fun capture(name: String, screen: AppScreen) {
            checkNavigation(screen)
            if (screen == AppScreen.DASHBOARD) {
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onNodeWithTag("dashboard-version").assertIsDisplayed()
                    .assertTextEquals("v${BuildConfig.VERSION_NAME}")
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> assertTrue(action(layouts)) }
                assertTrue("Build identifier was clipped on $name: " + layouts.map {
                    "size=${it.size} lines=${it.lineCount} widthOverflow=${it.didOverflowWidth} heightOverflow=${it.didOverflowHeight}"
                }, layouts.isNotEmpty() && layouts.none { it.hasVisualOverflow })
                val power = compose.onNodeWithTag("dashboard-power").assertIsDisplayed().fetchSemanticsNode()
                val nav = requireNotNull(capsuleBounds)
                // boundsInRoot alone is clipped by the list, masking a truncated bottom ring.
                assertTrue("Power ring clipped on $name", power.positionInRoot.y + power.size.height <= nav.top)
            }
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            File(folder, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        try {
            compose.setContent {
                back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                YuyBoxTheme(snapshot.value.settings,appearance.palette,appearance.opacity) {
                    MainScaffold(snapshot.value, model, appearance, {}, {}, rememberNodePageState(snapshot.value.profiles))
                }
            }
            compose.runOnIdle { appearance.selectPalette(AppearancePalette.LIQUID_GLASS) }
            val cases=listOf(
                Triple("home-dark",AppScreen.DASHBOARD,ThemeMode.DARK),
                Triple("home-light",AppScreen.DASHBOARD,ThemeMode.LIGHT),
                Triple("nodes-light",AppScreen.PROFILES,ThemeMode.LIGHT),
                Triple("routing-light",AppScreen.ROUTING,ThemeMode.LIGHT),
                Triple("mine-light",AppScreen.SETTINGS,ThemeMode.LIGHT),
            )
            for((name,screen,mode) in cases) {
                compose.runOnIdle { snapshot.value=snapshot.value.copy(selectedScreen=screen,settings=snapshot.value.settings.copy(themeMode=mode)) }
                capture(name, screen)
            }

            compose.onNodeWithTag("quick-UPDATE").assertIsDisplayed().assertTextEquals("检查更新")
            compose.onNodeWithTag("quick-LOGS").assertIsDisplayed().assertTextEquals("日志").performClick()
            compose.runOnIdle {
                assertEquals(AppScreen.LOGS, model.ui.value.selectedScreen)
                snapshot.value = snapshot.value.copy(selectedScreen = AppScreen.LOGS)
            }
            checkNavigation(AppScreen.SETTINGS)
            compose.runOnIdle {
                back.onBackPressed()
                assertEquals(AppScreen.SETTINGS, model.ui.value.selectedScreen)
                snapshot.value = snapshot.value.copy(selectedScreen = AppScreen.SETTINGS)
            }
            compose.onNodeWithTag("settings-TUN").assertIsDisplayed().performClick()
            compose.onNodeWithTag("editor-TUN").assertIsDisplayed()
            checkNavigation(AppScreen.SETTINGS)
            compose.onNodeWithTag("settings-back").performClick()
            for (group in SettingsGroup.entries) {
                compose.onNodeWithTag("settings-menu").performScrollToKey(group.name)
                compose.onNode(hasText(group.zh) and hasAnyAncestor(hasTestTag("settings-menu"))).assertIsDisplayed()
                group.links.forEach { entry ->
                    compose.onNodeWithTag("settings-" + entry.name).assertIsDisplayed().assertHasClickAction()
                }
                if (group == SettingsGroup.ROUTES) capture("mine-middle-light", AppScreen.SETTINGS)
            }
            compose.runOnIdle { snapshot.value = snapshot.value.copy(settings = snapshot.value.settings.copy(themeMode = ThemeMode.DARK)) }
            val about = compose.onNodeWithTag("settings-ABOUT").assertIsDisplayed()
            val aboutBounds = about.fetchSemanticsNode().boundsInRoot
            compose.onNodeWithTag("settings-BACKUP").assertIsDisplayed()
            compose.onNodeWithTag("settings-PREVIEW").assertIsDisplayed()
            capture("mine-data-dark", AppScreen.SETTINGS)
            about.performClick()
            compose.runOnIdle {
                assertEquals(AppScreen.ABOUT, model.ui.value.selectedScreen)
                snapshot.value = snapshot.value.copy(selectedScreen = AppScreen.ABOUT)
            }
            checkNavigation(AppScreen.SETTINGS)
            compose.onNodeWithTag("settings-back").assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(AppScreen.SETTINGS, model.ui.value.selectedScreen)
                snapshot.value = snapshot.value.copy(selectedScreen = AppScreen.SETTINGS)
            }
            assertEquals("Returning from About lost the menu position", aboutBounds,
                compose.onNodeWithTag("settings-ABOUT").assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithTag("settings-menu").performScrollToNode(hasTestTag("settings-GEO"))
            compose.onNodeWithTag("settings-GEO").performClick()
            compose.onNodeWithTag("editor-GEO").assertIsDisplayed()
            compose.onNodeWithTag("settings-update-srs").assertIsEnabled()
            compose.runOnIdle { snapshot.value = snapshot.value.copy(ruleSetsBusy = true) }
            compose.onNodeWithTag("settings-update-srs").assertIsNotEnabled()
            compose.onNodeWithTag("settings-update-geo").assertIsNotEnabled()
            compose.runOnIdle { snapshot.value = snapshot.value.copy(ruleSetsBusy = false, ruleBatchSaving = true) }
            compose.onNodeWithTag("settings-update-srs").assertIsNotEnabled()
            compose.onNodeWithTag("settings-update-geo").assertIsNotEnabled()
            compose.onNodeWithTag("geo-mirror-edit").assertIsNotEnabled()
            compose.runOnIdle {
                snapshot.value = snapshot.value.copy(ruleBatchSaving = false, settings = snapshot.value.settings.copy(themeMode = ThemeMode.LIGHT))
            }
            compose.onNodeWithTag("settings-update-srs").assertIsEnabled()
            compose.onNodeWithTag("nav-SETTINGS").performClick()
            compose.onNodeWithTag("quick-APPEARANCE").assertIsDisplayed().assertTextEquals("外观").performClick()
            capture("theme-picker-light", AppScreen.SETTINGS)

            // Visit a secondary screen in preview mode without capturing any real log content.
            compose.runOnIdle { appearance.previewPalette(AppearancePalette.TRANSPARENT) }
            for (systemBack in listOf(true, false)) {
                compose.onNodeWithTag("open-logs").assertIsDisplayed().assertTextEquals("日志").performClick()
                compose.runOnIdle {
                    assertEquals(AppScreen.LOGS, model.ui.value.selectedScreen)
                    snapshot.value = snapshot.value.copy(selectedScreen = model.ui.value.selectedScreen)
                }
                checkNavigation(AppScreen.SETTINGS)
                if (systemBack) compose.runOnIdle { back.onBackPressed() }
                else compose.onNodeWithTag("settings-back").assertIsDisplayed().performClick()
                compose.runOnIdle {
                    assertEquals(AppScreen.SETTINGS, model.ui.value.selectedScreen)
                    assertEquals(AppearancePalette.TRANSPARENT, appearance.preview)
                    snapshot.value = snapshot.value.copy(selectedScreen = AppScreen.SETTINGS)
                }
                compose.onNodeWithTag("open-logs").assertIsDisplayed()
            }
            compose.onNodeWithTag("nav-SETTINGS").performClick()
            compose.onNodeWithTag("quick-APPEARANCE").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(AppScreen.SETTINGS, model.ui.value.selectedScreen)
                assertEquals(AppearancePalette.TRANSPARENT, appearance.preview)
                back.onBackPressed()
                assertNull(appearance.preview)
            }

            val now = System.currentTimeMillis()
            val nodes = listOf(
                ProxyProfile("east", Protocols.VLESS, "🇭🇰 香港 HK-01", "east.example", 443,
                    fields = mapOf(FieldKeys.REALITY to "true"), source = ProfileSource.SUBSCRIPTION, subscriptionId = "demo", groupId = "east-asia"),
                ProxyProfile("west", Protocols.HYSTERIA2, "🇯🇵 日本 JP-02", "west.example", 443, groupId = "east-asia"),
                ProxyProfile("south", Protocols.TROJAN, "🇸🇬 新加坡 SG-01", "south.example", 443),
                ProxyProfile("other", Protocols.VMESS, "未测速节点", "other.example", 443),
            )
            compose.runOnIdle {
                snapshot.value = snapshot.value.copy(
                    selectedScreen = AppScreen.PROFILES, settings = snapshot.value.settings.copy(selectedProfileId = "east"),
                    groups = listOf(ProxyGroup("east-asia", "东亚"), ProxyGroup("empty", "空分组")),
                    profiles = nodes, subscriptions = listOf(Subscription("demo", "布局测试订阅", "https://demo.example/",
                        info = SubscriptionInfo(download = 3L shl 30, total = 8L shl 30, expireEpochSeconds = now / 1000 + 259200))),
                    latencies = nodes.zip(listOf(38, 56, 62)).associate { (node, delay) ->
                        node.id to LatencyRecord(node.id, delay, null, now)
                    },
                )
            }
            compose.onNodeWithText("布局测试订阅").assertDoesNotExist()
            compose.onNodeWithTag("node-add-subscription").assertIsDisplayed().performClick()
            compose.onNodeWithText("添加订阅").assertIsDisplayed()
            compose.onNodeWithText("取消").performClick()
            val groups = compose.onNodeWithTag("node-groups").assertIsDisplayed()
            val sort = compose.onNodeWithTag("node-sort").assertIsDisplayed()
            val barBounds = groups.fetchSemanticsNode().boundsInRoot
            assertTrue("The sort menu should remain beside the groups", sort.fetchSemanticsNode().boundsInRoot.center.y in barBounds.top..barBounds.bottom)
            compose.onNodeWithText("全部").assertIsSelected().assertTextEquals("全部", "4")
            compose.onNodeWithText("未分组").assertTextEquals("未分组", "2")
            groups.performScrollToKey("east-asia")
            compose.onNodeWithText("东亚").assertTextEquals("东亚", "2").performClick().assertIsSelected()
            compose.onNodeWithText("香港 HK-01", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("新加坡 SG-01", useUnmergedTree = true).assertDoesNotExist()
            groups.performScrollToKey("empty")
            compose.onNodeWithText("空分组").assertTextEquals("空分组", "0").performClick()
            compose.onNodeWithText("没有匹配的节点").assertIsDisplayed()
            compose.runOnIdle { snapshot.value = snapshot.value.copy(groups = snapshot.value.groups.take(1)) }
            compose.onNodeWithText("全部").assertIsSelected()
            sort.performClick()
            compose.onNodeWithText("延迟从低到高").performClick()
            compose.onNodeWithText("优选节点").assertIsDisplayed()
            compose.onNodeWithText("共 3 个").assertIsDisplayed()
            compose.onNodeWithText("其他节点").assertIsDisplayed()
            compose.onNodeWithText("共 1 个").assertIsDisplayed()
            compose.onNodeWithText("● 已选择", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("● 当前使用", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithText("VLESS · Reality", useUnmergedTree = true).assertIsDisplayed()
            val list = compose.onNodeWithTag("node-list").fetchSemanticsNode().boundsInRoot
            val testButton = compose.onNodeWithTag("node-latency-action").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("Latency action obscures a node", list.bottom <= testButton.top)
            capture("nodes-light-fixture", AppScreen.PROFILES)

            val original = snapshot.value.subscriptions.single()
            compose.runOnIdle { snapshot.value = snapshot.value.copy(subscriptions = listOf(original.copy(enabled = false))) }
            compose.onNodeWithText("2 在线").assertIsDisplayed()
            compose.onAllNodes(hasText("共 2 个")).assertCountEquals(2)

            compose.runOnIdle {
                snapshot.value = snapshot.value.copy(selectedScreen = AppScreen.ROUTING, subscriptions = listOf(original), rules = listOf(
                    RouteRule("a", RuleType.PACKAGE, "com.android.settings", "设置 走代理", OutboundRefs.profile("east")),
                    RouteRule("b", RuleType.PACKAGE, "com.android.systemui", "系统界面 直连", OutboundRefs.DIRECT),
                    RouteRule("c", RuleType.PACKAGE, "com.android.providers.downloads", "下载 拒绝", OutboundRefs.BLOCK),
                    RouteRule("d", RuleType.PACKAGE, "com.example.test", "测试应用", OutboundRefs.profile("missing"), enabled = false),
                ))
            }
            val ruleList = compose.onNodeWithTag("routing-rules", useUnmergedTree = true)
            val templates = compose.onNodeWithTag("routing-templates").assertIsDisplayed().fetchSemanticsNode()
            val tests = compose.onNodeWithTag("routing-diagnostics").assertIsDisplayed().fetchSemanticsNode()
            assertEquals(templates.size.width, tests.size.width)
            compose.onNodeWithText("16 模板 · 24 分类", useUnmergedTree = true).assertIsDisplayed()
            capture("routing-light-fixture", AppScreen.ROUTING)
            for (badge in listOf("PROXY · 🇭🇰 香港 HK-01", "DIRECT · 直连", "BLOCK · 拒绝", "节点不存在 · missing")) {
                ruleList.performScrollToNode(hasText(badge))
                compose.onNodeWithText(badge, useUnmergedTree = true).assertIsDisplayed()
            }
            ruleList.performScrollToIndex(0)
            compose.onNodeWithTag("routing-diagnostics").performClick()
            compose.onNodeWithTag("route-test-input").assertIsDisplayed()
            capture("routing-diagnostics-light", AppScreen.ROUTING)
            // Only simulate offline. This in-memory fixture deliberately has no valid remote nodes.
            compose.onNodeWithTag("route-test-input").performTextInput("youtube.com, example.org, youtube.com")
            compose.onNodeWithTag("route-test-form").performScrollToNode(hasTestTag("route-test-manual"))
            compose.onNodeWithTag("route-test-manual").performClick()
            compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("route-test-export")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("三核模拟 · 2").assertIsDisplayed()
            compose.onNodeWithTag("route-test-results").performScrollToNode(hasText("youtube.com"))
            compose.onNodeWithText("youtube.com").assertIsDisplayed()
            compose.onNodeWithTag("route-test-results").performScrollToNode(hasText("example.org"))
            compose.onNodeWithText("example.org").assertIsDisplayed()
            compose.onNodeWithTag("route-test-back").performClick()
            compose.onNodeWithTag("route-test-close").performClick()
            compose.onNodeWithText("直连 1").performClick()
            compose.onNodeWithText("DIRECT · 直连", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("BLOCK · 拒绝", useUnmergedTree = true).assertDoesNotExist()

            // Reuse the real scaffold and empty Geo cache. Never download or install a rule set.
            compose.runOnIdle {
                snapshot.value = snapshot.value.copy(geodataUpdateError = "EPERM",
                    geodataFailure = GeoDataFailure(GeoDataPath.SYSTEM, GeoDataIssue.NETWORK))
            }
            compose.onNodeWithText("分流分类与模板").performClick()
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("routing-geo-update")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("routing-geo-update").assertTextEquals("重试")
            compose.onNodeWithText("系统网络 · 无法下载").assertIsDisplayed()
            compose.onNodeWithTag("routing-geo-options").assertTextEquals("更新通道 · 自动").performClick()
            compose.onNodeWithTag("geo-mode-AUTO").assertIsSelected()
            compose.onNodeWithTag("routing-geo-options").performClick()
            compose.onNodeWithText("EPERM", substring = true).assertDoesNotExist()
            compose.onNodeWithTag("routing-geo-details").performClick()
            compose.onNodeWithTag("routing-geo-detail-text").assertTextEquals("EPERM")
            compose.onNodeWithTag("routing-geo-details").performClick()
            compose.onNodeWithTag("routing-geo-detail-text").assertDoesNotExist()
            compose.onNodeWithTag("routing-template-STANDARD").assertIsSelected()
            compose.onNodeWithTag("routing-plan-count").assertTextEquals("将生成 10 条规则 · 应用后共 14 条")
            capture("routing-templates-light", AppScreen.ROUTING)
            compose.onNodeWithTag("routing-editor").performScrollToNode(hasTestTag("routing-template-GFW"))
            compose.onNodeWithTag("routing-template-GFW").performClick().assertIsSelected()
            compose.onNodeWithTag("routing-plan-count").assertTextEquals("将生成 2 条规则 · 应用后共 6 条")
            compose.onNodeWithTag("routing-preview").performClick()
            compose.onNodeWithTag("routing-apply").assertIsNotEnabled()
            compose.onNodeWithText("返回修改").performClick()
            compose.onNodeWithTag("routing-editor").performScrollToNode(hasTestTag("routing-categories"))
            compose.runOnIdle {
                appearance.selectPalette(AppearancePalette.TRANSPARENT)
                snapshot.value = snapshot.value.copy(geodataUpdateError = null, geodataFailure = null, settings = snapshot.value.settings.copy(themeMode = ThemeMode.DARK))
            }
            compose.onNodeWithTag("routing-categories").performClick()
            compose.onNodeWithTag("routing-selected-count").assertTextEquals("已选 0 项")
            compose.onNodeWithTag("routing-preview").assertIsNotEnabled()
            capture("routing-categories-transparent-dark", AppScreen.ROUTING)
            compose.onNodeWithTag("routing-templates").performClick()
            compose.onNodeWithTag("routing-plan-count").assertTextEquals("将生成 2 条规则 · 应用后共 6 条")
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                if(originalPalette==null) appearance.followSystemPalette() else appearance.selectPalette(originalPalette)
                owner.viewModelStore.clear()
            }
        }
    }
}
