package com.yuybox.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import com.yuybox.core.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearancePresetTest {
    @Test fun thumbnailsKeepSixDistinctPalettes() {
        assertEquals(6, AppearancePalette.entries.map(::themePreviewColors).distinct().size)
        assertTrue(themePreviewColors(AppearancePalette.PURE_WHITE).all { it == Color.White })
        val mint = themePreviewColors(AppearancePalette.MINT).first()
        val pink = themePreviewColors(AppearancePalette.SAKURA).first()
        assertTrue(mint.green > mint.red)
        assertTrue(pink.red > pink.green)
    }

    @Test
    fun exactSixPresetsAndBluePurpleDefaultAreStable() {
        assertEquals(listOf("液态玻璃", "纯白", "深色玻璃", "薄荷绿", "樱花粉", "透明主题"), AppearancePalette.entries.map { it.zh })
        assertEquals(AppearancePalette.LIQUID_GLASS, AppearancePalette.fromStoredPreference(null))
        assertEquals(AppearancePalette.LIQUID_GLASS, AppearancePalette.fromStoredPreference("unknown-legacy-value"))
        val scheme = presetColorScheme(AppearancePalette.LIQUID_GLASS, false)
        val gradient = appearanceBackdropColors(AppearancePalette.LIQUID_GLASS, scheme, false)
        assertTrue(gradient.first().blue > gradient.first().red)
        assertTrue(gradient[1].red > gradient[1].green)
        assertTrue(gradient[1].blue > gradient[1].green)
    }

    @Test
    fun oldPersistedIdsMigrateAndNewIdsRoundTrip() {
        val aliases = mapOf(
            "jade" to AppearancePalette.MINT, "ocean" to AppearancePalette.LIQUID_GLASS,
            "iris" to AppearancePalette.LIQUID_GLASS, "amber" to AppearancePalette.PURE_WHITE,
            "rose" to AppearancePalette.SAKURA,
        )
        aliases.forEach { (old, expected) -> assertEquals(expected, AppearancePalette.fromStoredPreference(old)) }
        AppearancePalette.entries.forEach { assertEquals(it, AppearancePalette.fromStoredPreference(it.wire)) }
        assertNull(AppearancePalette.fromWire("unrecognized"))
    }

    @Test
    fun explicitDynamicChoiceSurvivesRestartAndWhiteDarkSelectionsChooseTheirModes() {
        assertNull(AppearancePalette.fromStoredPreference("dynamic"))
        for (preset in AppearancePalette.entries) {
            assertEquals(ThemeMode.SCHEDULED, preset.themeModeOnSelect(ThemeMode.SCHEDULED))
        }
        for (mode in ThemeMode.entries - ThemeMode.SCHEDULED) {
            assertEquals(ThemeMode.LIGHT, AppearancePalette.PURE_WHITE.themeModeOnSelect(mode))
            assertEquals(ThemeMode.DARK, AppearancePalette.DARK_GLASS.themeModeOnSelect(mode))
            assertEquals(mode, AppearancePalette.MINT.themeModeOnSelect(mode))
            assertEquals(mode, AppearancePalette.SAKURA.themeModeOnSelect(mode))
            assertEquals(mode, AppearancePalette.LIQUID_GLASS.themeModeOnSelect(mode))
        }
        val white = presetColorScheme(AppearancePalette.PURE_WHITE, false)
        assertEquals(Color.White, white.background)
        assertTrue(appearanceBackdropColors(AppearancePalette.PURE_WHITE, white, false).all { it == Color.White })
    }

    @Test
    fun actualPresetGradientsKeepTextReadableAtEveryOpacityLimit() {
        for (palette in AppearancePalette.entries) for (dark in listOf(false, true)) {
            val scheme = presetColorScheme(palette, dark)
            for (background in appearanceBackdropColors(palette, scheme, dark)) {
                assertTrue("$palette page dark=$dark", contrastRatio(scheme.onBackground, background) >= 4.5f)
                val clear = palette == AppearancePalette.TRANSPARENT
                val minimum = if (clear) MIN_CLEAR_OPACITY else MIN_GLASS_OPACITY
                for (opacity in listOf(minimum, AppearanceOptions.defaults(clear).opacity, MAX_GLASS_OPACITY)) {
                    val glass = GlassTokens(opacity, dark, palette)
                    val card = glass.card(scheme, selected = false).compositeOver(background)
                    assertTrue("$palette text dark=$dark opacity=$opacity", contrastRatio(scheme.onSurface, card) >= 4.5f)
                    assertTrue("$palette metadata dark=$dark opacity=$opacity", contrastRatio(scheme.onSurfaceVariant, card) >= 4.5f)
                }
            }
        }
    }
}
