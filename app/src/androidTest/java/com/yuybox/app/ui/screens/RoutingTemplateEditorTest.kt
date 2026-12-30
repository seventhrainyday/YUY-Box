package com.yuybox.app.ui.screens

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import com.yuybox.app.system.GeoDataCheck
import com.yuybox.app.system.GeoDataPath
import com.yuybox.app.system.GeoDataState
import com.yuybox.app.system.GeoDataStatus
import com.yuybox.app.ui.state.RoutingAssets
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppearancePalette
import com.yuybox.app.ui.theme.YuyBoxTheme
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.config.TemplatePlacement
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GeoDataMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class RoutingTemplateEditorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun geoRouteControlsReflectTheSavedModeAndLockDuringTransfers() {
        val current = mutableStateOf(AppSettings(language = "zh", geoDataUpdateViaProxy = true))
        val busy = mutableStateOf(false)
        compose.setContent {
            YuyBoxTheme(current.value, AppearancePalette.TRANSPARENT) {
                GeoDataModePicker(current.value.geoDataMode, busy.value) {
                    current.value = current.value.withGeoDataMode(it)
                }
            }
        }
        compose.onNodeWithTag("geo-mode-PROXY").assertIsSelected()
        compose.onNodeWithTag("geo-mode-DIRECT").performClick().assertIsSelected()
        compose.onNodeWithText("绕过 VPN", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("geo-mode-AUTO").performClick().assertIsSelected()
        compose.runOnIdle { busy.value = true }
        GeoDataMode.entries.forEach { compose.onNodeWithTag("geo-mode-${it.name}").assertIsNotEnabled() }
    }

    @Test fun geoActionsWaitForRuleDownloadsAndTemplateSavesThenRecover() {
        val ready = UiState(settings = AppSettings(language = "zh"))
        val ui = mutableStateOf(ready)
        val assets = RoutingAssets(setOf("geoip-cn"), emptySet(), GeoDataStatus(GeoDataState.READY))
        var requests = 0
        compose.setContent {
            YuyBoxTheme(ui.value.settings, AppearancePalette.TRANSPARENT) {
                RoutingGeoStatus(ui.value, assets, emptySet(), onUpdate = { requests++ }, onSelectMode = {}, onSaveMirror = {})
            }
        }
        compose.onNodeWithTag("routing-geo-options").performClick()
        for (busy in listOf(ready.copy(ruleSetsBusy = true), ready.copy(ruleBatchSaving = true))) {
            compose.runOnIdle { ui.value = busy }
            compose.onNodeWithTag("routing-geo-update").assertIsNotEnabled()
            compose.onNodeWithTag("geo-mode-DIRECT").assertIsNotEnabled()
            compose.onNodeWithTag("geo-mirror-edit").assertIsNotEnabled()
        }
        compose.runOnIdle { ui.value = ready }
        compose.onNodeWithTag("geo-mode-DIRECT").assertIsEnabled()
        compose.onNodeWithTag("geo-mirror-edit").assertIsEnabled()
        compose.onNodeWithTag("routing-geo-update").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test fun optionalMirrorRejectsInvalidInputThenSavesAndClearsTheOrigin() {
        val saved = mutableStateOf("")
        compose.setContent {
            YuyBoxTheme(AppSettings(language = "zh"), AppearancePalette.MINT) {
                GeoDataMirrorEditor(saved.value, false) { saved.value = it }
            }
        }
        compose.onNodeWithTag("geo-mirror-edit").performClick()
        val field = compose.onNodeWithTag("geo-mirror-address")
        field.performTextReplacement("http://mirror.example")
        compose.onNodeWithTag("geo-mirror-save").assertIsNotEnabled()
        field.performTextReplacement("https://mirror.example/")
        compose.onNodeWithTag("geo-mirror-save").performClick()
        compose.runOnIdle { assertEquals("https://mirror.example", saved.value) }
        compose.onNodeWithTag("geo-mirror-edit").performClick()
        field.performTextReplacement("")
        compose.onNodeWithTag("geo-mirror-save").performClick()
        compose.runOnIdle { assertEquals("", saved.value) }
    }

    @Test fun displayDataDateIndependentlyOfARecheckAndItsFallbackPath() {
        val check = GeoDataCheck("test", 172800000L, GeoDataPath.SYSTEM_THEN_PROXY, usedApi = true, usedMirror = true)
        val status = GeoDataStatus(GeoDataState.READY, dataDate = "2026-12-28", updatedAtMs = 1L, lastSuccess = check)
        compose.setContent {
            YuyBoxTheme(AppSettings(language = "zh"), AppearancePalette.MINT) { GeoDataHistory(status) }
        }
        compose.onNodeWithText("上次成功", substring = true).assertIsDisplayed()
        compose.onNodeWithText("数据日期 2026-12-28").assertIsDisplayed()
        compose.onNodeWithText("系统网络失败 → 代理成功 · GitHub API · 备用镜像").assertIsDisplayed()
    }

    @Test fun availableCategoriesAndCompactChoicesUseTheSameDraft() {
        val custom = TemplateDraft(template = null)
        val draft = mutableStateOf(custom)
        val picker = mutableStateOf<DestinationPicker?>(null)
        val mode = mutableStateOf(GeoDataMode.AUTO)
        val ui = UiState(settings = AppSettings(language = "zh", themeMode = ThemeMode.LIGHT),
            rules = listOf(RouteRule("domain", RuleType.DOMAIN, "example.test")))
        val tags = RoutingCategory.entries.flatMap { it.tags }.toSet() - "geosite-youtube"
        val assets = RoutingAssets(tags, emptySet(), GeoDataStatus(GeoDataState.READY, updatedAtMs = 123456L))
        compose.setContent {
            YuyBoxTheme(ui.settings, AppearancePalette.MINT) {
                TemplateEditor(ui.copy(settings = ui.settings.withGeoDataMode(mode.value)), draft.value, assets,
                    onUpdateGeo = {}, onToggleHealth = {}, onSelectMode = { mode.value = it }, onSaveMirror = {},
                    onChooseTarget = { picker.value = it }, onSwitchMode = { draft.value = TemplateDraft() },
                    onChange = { draft.value = it })
            }
        }
        compose.onNodeWithText("上次更新", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("geo-mode-AUTO").assertDoesNotExist()
        compose.onNodeWithTag("routing-geo-options").performClick()
        compose.onNodeWithTag("geo-mode-PROXY").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithTag("geo-mirror-edit").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("routing-geo-options").performScrollTo().performClick()
        compose.onNodeWithText("更新通道 · 强制代理").assertIsDisplayed()
        compose.runOnIdle { assertEquals(custom, draft.value) }
        compose.onNodeWithText("全选").performClick()
        compose.onNodeWithTag("routing-selected-count").assertTextEquals("已选 22 项")
        compose.onNodeWithTag("category-YOUTUBE").assertIsNotEnabled()
        compose.runOnIdle { assertFalse(RoutingCategory.E_HENTAI in draft.value.selection) }
        compose.onNodeWithText("清空").performClick()
        compose.runOnIdle { assertEquals(custom, draft.value) }
        compose.onNodeWithTag("category-AI").performClick()
        compose.onNodeWithTag("routing-selected-count").assertTextEquals("已选 1 项")
        compose.onNodeWithTag("routing-templates").performClick()
        val list = compose.onNodeWithTag("routing-editor")
        fun click(tag: String) {
            list.performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).performScrollTo().performClick()
        }
        click("routing-more-templates")
        click("routing-template-NO_MICROSOFT")
        compose.runOnIdle { assertEquals(RoutingTemplate.NO_MICROSOFT, draft.value.template) }
        click("placement-AFTER_APPS")
        compose.onNodeWithTag("placement-AFTER_APPS").assertIsSelected()
        compose.runOnIdle { assertEquals(TemplatePlacement.AFTER_APPS, draft.value.placement) }
        compose.onNodeWithTag("override-AI").assertDoesNotExist()
        click("routing-overrides")
        click("override-AI")
        compose.runOnIdle { assertEquals(RoutingCategory.AI, picker.value?.category) }
        click("routing-overrides")
        compose.onNodeWithTag("override-AI").assertDoesNotExist()
        click("routing-manual")
        compose.runOnIdle { assertTrue(picker.value == DestinationPicker()) }
    }
}
