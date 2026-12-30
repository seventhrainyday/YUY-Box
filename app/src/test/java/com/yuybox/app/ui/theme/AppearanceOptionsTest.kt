package com.yuybox.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceOptionsTest {
    @Test fun accentsRetainThemeSurfacesAndMeetTextContrastAtBothBrightnessExtremes() {
        for (palette in AppearancePalette.entries) for (dark in listOf(false, true)) {
            val base = presetColorScheme(palette, dark)
            assertEquals(base, base.withAccents(palette, dark, null))
            for (picked in listOf(Color.Black, Color.White, Color.Yellow, Color.Red, Color.Cyan, Color.Blue, Color.Gray)) {
                val pair = customAccents(picked)
                val colors = base.withAccents(palette, dark, pair)
                assertEquals(base.background, colors.background)
                assertEquals(base.surfaceContainerHigh, colors.surfaceContainerHigh)
                assertEquals(base.onSurface, colors.onSurface)
                assertEquals(base.error, colors.error)
                val glass = GlassTokens(MIN_GLASS_OPACITY, dark, palette, accents = pair)
                assertEquals(picked, glass.accent(colors))
                assertNotEquals(picked, glass.accent2(colors))
                assertTrue(contrastRatio(glass.outline(colors, true), colors.surfaceContainerHigh) >= 3f)
                assertTrue(contrastRatio(colors.onPrimaryContainer, colors.primaryContainer) >= 4.5f)
                assertTrue(contrastRatio(colors.onPrimary, colors.primary) >= 4.5f)
                assertTrue(contrastRatio(colors.onTertiary, colors.tertiary) >= 4.5f)
                val photo = if (glass.clear) glass.photoInkHalo()
                    else glass.photoScrim(colors).compositeOver(if (dark) Color.White else Color.Black)
                for (backdrop in appearanceBackdropColors(palette, colors, dark) + photo) {
                    val card = glass.card(colors, false).compositeOver(backdrop)
                    for (ink in listOf(colors.primary, colors.tertiary)) {
                        assertTrue("$palette / $picked", contrastRatio(ink, card) >= 4.5f)
                        assertTrue("$palette / $picked", contrastRatio(ink, backdrop) >= 4.5f)
                    }
                }
            }
        }
    }

    @Test fun transparentStartsWithAnUnalteredPhotoAndLowFillIndependentOfGlassDefaults() {
        val preset = AppearancePalette.TRANSPARENT
        val options = AppearanceOptions.defaults(clear = true)
        assertEquals(0, options.photoBlur)
        assertEquals(0, options.dim)
        assertTrue(options.cardBlur in 1 until AppearanceOptions.defaults(clear = false).cardBlur)
        for (dark in listOf(true, false)) {
            val scheme = presetColorScheme(preset, dark)
            val glass = GlassTokens(options.opacity, dark, preset)
            assertEquals(Color.Transparent, glass.photoScrim(scheme))
            assertTrue(glass.card(scheme, false).alpha < .2f)
            assertTrue(glass.card(scheme, true).alpha < .2f)
            assertEquals(appearanceBackdropColors(AppearancePalette.LIQUID_GLASS, scheme, dark),
                appearanceBackdropColors(preset, scheme, dark))
            for (text in listOf(scheme.onSurface, scheme.onSurfaceVariant, scheme.primary, scheme.error)) {
                assertTrue(contrastRatio(text, glass.photoInkHalo()) >= 4.5f)
            }
        }
    }

    @Test fun importedOutOfRangeSettingsCannotDisableContrastOrOverflowBlur() {
        val outOfRange = AppearanceOptions(opacity = -12, photoBlur = -1, dim = 123, cardBlur = Int.MAX_VALUE)
        val clamped = outOfRange.clamped(clear = true)
        assertEquals(MIN_CLEAR_OPACITY, clamped.opacity)
        assertEquals(MIN_GLASS_OPACITY, outOfRange.clamped(clear = false).opacity)
        assertEquals(0, clamped.photoBlur)
        assertEquals(100, clamped.dim)
        assertEquals(MAX_CARD_BLUR_DP, clamped.cardBlur)
    }

    @Test fun presetOutlinesAndSizesRespondToThemeChoices() {
        val borders = AppearancePalette.entries.map { palette ->
            val glass = GlassTokens(DEFAULT_GLASS_OPACITY, true, palette)
            glass.outline(presetColorScheme(palette, true), true)
        }
        assertTrue(borders.distinct().size >= 4)
        assertEquals(CornerSize.LARGE, CornerSize.fromWire("obsolete"))
        val radii = CornerSize.entries.map { size ->
            assertEquals(size, CornerSize.fromWire(size.wire))
            GlassTokens(DEFAULT_GLASS_OPACITY, false, corners = size).radius(28.dp)
        }
        assertEquals(28.dp, radii.first())
        assertTrue(radii.zipWithNext().all { (a, b) -> a > b })
    }
}
