package com.yuybox.app.ui.screens

import android.app.Application
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.yuybox.app.ui.MainScaffold
import com.yuybox.app.ui.state.AppScreen
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppearanceState
import com.yuybox.app.ui.theme.YuyBoxTheme
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class NodeNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun subscriptionsAndTabSwitchKeepSearchGroupSortSelectionAndScroll() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val owner = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
        lateinit var model: MainViewModel
        lateinit var appearance: AppearanceState
        lateinit var back: OnBackPressedDispatcher
        lateinit var focus: FocusManager
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            model = ViewModelProvider(owner, ViewModelProvider.AndroidViewModelFactory.getInstance(app))[MainViewModel::class.java]
            model.selectScreen(AppScreen.PROFILES)
            appearance = AppearanceState(app)
        }
        val rows = (49 downTo 10).map {
            ProxyProfile("demo-$it", Protocols.SOCKS, "Demo $it", "demo.example", 443, groupId = "test")
        } + listOf(
            ProxyProfile("other", Protocols.SOCKS, "Another", "other.example", 443, groupId = "test"),
            ProxyProfile("ungrouped", Protocols.SOCKS, "Demo 00", "other.example", 443),
        )
        val fixture = mutableStateOf(UiState(
            settingsLoaded = true, settings = AppSettings(language = "zh"),
            profiles = rows, groups = listOf(ProxyGroup("test", "示例组", GroupType.URL_TEST)),
        ))
        try {
            compose.setContent {
                back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                focus = LocalFocusManager.current
                val navigation by model.ui.collectAsState()
                val ui = fixture.value.copy(selectedScreen = navigation.selectedScreen)
                YuyBoxTheme(ui.settings, appearance.palette, appearance.opacity) {
                    MainScaffold(ui, model, appearance, {}, {}, rememberNodePageState(ui.profiles))
                }
            }
            compose.onNodeWithTag("node-search").performTextReplacement("demo")
            compose.runOnIdle { focus.clearFocus() }
            compose.onNodeWithTag("node-groups").performScrollToKey("test")
            compose.onNodeWithText("示例组").performClick()
            compose.onNodeWithTag("node-sort").performClick()
            compose.onNodeWithText("名称").performClick()
            compose.onNodeWithContentDescription("更多节点操作").performClick()
            compose.onNodeWithText("多选").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("全选") and isEnabled()).fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodes(hasText("Demo 10"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("全选").performClick()
            compose.onNodeWithText("已选 40 ·", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Demo 10", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag("node-list").performScrollToKey("demo-24")
            val anchor = compose.onNodeWithText("Demo 24", useUnmergedTree = true)
            val bounds = anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot

            fun checkPage(count: Int) {
                compose.waitUntil(10_000) {
                    compose.onAllNodes(hasText("Demo 24"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithTag("node-search").assertTextEquals("demo")
                compose.onNodeWithText("示例组").assertIsSelected().assertTextEquals("示例组", count.toString())
                compose.onNodeWithTag("node-sort").assertTextEquals("名称")
                compose.onNodeWithText("已选 $count ·", substring = true).assertIsDisplayed()
                assertEquals(bounds, anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            }

            compose.onNodeWithContentDescription("更多节点操作").performClick()
            compose.onNodeWithText("订阅管理").performClick()
            compose.onNodeWithText("全部更新").assertIsDisplayed()
            compose.runOnIdle { back.onBackPressed() }
            checkPage(40)

            compose.onNodeWithTag("nav-ROUTING").performClick()
            compose.onNodeWithTag("nav-ROUTING").assertIsSelected()
            compose.runOnIdle { fixture.value = fixture.value.copy(profiles = rows.drop(1)) }
            compose.onNodeWithTag("nav-PROFILES").performClick()
            checkPage(39)

            // A selection can outlive its visible group. A refresh can then replace one of its IDs.
            compose.onNodeWithTag("node-groups").performScrollToIndex(1)
            compose.onNodeWithText("未分组").performClick()
            compose.onNodeWithText("删除").performScrollTo().performClick()
            compose.onNodeWithText("确定删除选中的 39 个节点吗？").assertIsDisplayed()
            compose.onNodeWithText("含其他分组的 39 个节点。").assertIsDisplayed()
            compose.runOnIdle {
                fixture.value = fixture.value.copy(profiles = rows.drop(1).map {
                    if (it.id == "demo-24") it.copy(latencyGeneration = 1) else it
                })
            }
            compose.onNodeWithTag("node-delete-confirm").assertIsNotEnabled()
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithText("已选 38 ·", substring = true).assertIsDisplayed()
            compose.onNodeWithTag("node-groups").performScrollToKey("test")
            compose.onNodeWithText("示例组").performClick()

            // A removed URL test group must not leave an invisible filter or stale bulk action.
            compose.onNodeWithTag("nav-ROUTING").performClick()
            compose.runOnIdle { fixture.value = fixture.value.copy(profiles = listOf(rows.last())) }
            compose.onNodeWithTag("nav-PROFILES").performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText("Demo 00"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("全部").assertIsSelected().assertTextEquals("全部", "1")
            compose.onNodeWithText("已选 0 ·", substring = true).assertIsDisplayed()
            compose.onNodeWithText("示例组").assertDoesNotExist()
        } finally {
            instrumentation.runOnMainSync { owner.viewModelStore.clear() }
        }
    }
}
