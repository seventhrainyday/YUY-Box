package com.yuybox.app.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.yuybox.app.ui.theme.AppearancePalette
import com.yuybox.app.ui.theme.YuyBoxTheme
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AppearancePickerTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun allSixPreviewsRemainSelectableAndSelectionTracksTheChosenPalette() {
        val selected = mutableStateOf(AppearancePalette.LIQUID_GLASS)
        compose.setContent {
            YuyBoxTheme(AppSettings(themeMode = ThemeMode.LIGHT, dynamicColor = false, language = "en"), selected.value) {
                Box(Modifier.width(360.dp)) {
                    ThemePalettePicker(selected.value) { selected.value = it }
                }
            }
        }
        compose.onNodeWithText("Offline", substring = true).assertDoesNotExist()
        AppearancePalette.entries.forEach { preset ->
            compose.onNodeWithContentDescription(preset.en).performClick().assertIsSelected()
            compose.runOnIdle { assertEquals(preset, selected.value) }
            AppearancePalette.entries.filter { it != preset }.forEach { other ->
                compose.onNodeWithContentDescription(other.en).assertIsNotSelected()
            }
        }
    }
}
