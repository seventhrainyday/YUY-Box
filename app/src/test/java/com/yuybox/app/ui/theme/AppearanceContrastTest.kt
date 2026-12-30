package com.yuybox.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceContrastTest {
    @Test
    fun `scrim presets keep text and indicators legible at both opacity limits over photos`() {
        assertEquals(6, AppearancePalette.entries.map { it.wire }.toSet().size)
        // The transparent preset applies its tint inside the card, verified separately.
        for (palette in AppearancePalette.entries - AppearancePalette.TRANSPARENT) {
            assertEquals(palette, AppearancePalette.fromWire(palette.wire))
            for (dark in listOf(false, true)) {
                val scheme = presetColorScheme(palette, dark)
                for (source in listOf(Color.Black, Color.White, Color.Red, Color.Green, Color.Blue)) {
                    for (opacity in listOf(MIN_GLASS_OPACITY, DEFAULT_GLASS_OPACITY, MAX_GLASS_OPACITY)) {
                        val glass = GlassTokens(opacity, dark, palette)
                        val backdrop = glass.photoScrim(scheme).compositeOver(source)
                        val card = glass.card(scheme, selected = false).compositeOver(backdrop)
                        val feature = glass.card(scheme, selected = false, tint = scheme.primary).compositeOver(backdrop)
                        val rule = glass.card(scheme, selected = false, tint = scheme.secondary).compositeOver(backdrop)
                        val selected = glass.card(scheme, selected = true).compositeOver(backdrop)
                        val chrome = glass.chrome(scheme).compositeOver(backdrop)
                        val at = "$palette dark=$dark opacity=$opacity backdrop=$source"
                        aa("$at body", scheme.onSurface, card)
                        aa("$at secondary", scheme.onSurfaceVariant, card)
                        aa("$at settings section label", scheme.primary, card)
                        aa("$at traffic download", scheme.primary, feature, minimum = 3f)
                        aa("$at traffic upload", scheme.tertiary, feature, minimum = 3f)
                        aa("$at feature secondary", scheme.onSurfaceVariant, feature)
                        aa("$at rule primary", scheme.onSurface, rule)
                        aa("$at rule secondary", scheme.onSurfaceVariant, rule)
                        aa("$at page", scheme.onBackground, backdrop)
                        aa("$at log timestamp", scheme.outline, backdrop)
                        aa("$at log warning", scheme.tertiary, backdrop)
                        aa("$at log error", scheme.error, backdrop)
                        aa("$at selected node", scheme.onPrimaryContainer, selected)
                        aa("$at selected node metadata", scheme.onSurfaceVariant, selected)
                        aa("$at chrome", scheme.onSurface, chrome)
                        aa("$at chrome metadata", scheme.onSurfaceVariant, chrome)
                        aa("$at action", scheme.onPrimary, scheme.primary)
                        aa("$at error banner", scheme.onErrorContainer, scheme.errorContainer)
                        aa("$at info banner", scheme.onSecondaryContainer, scheme.secondaryContainer)
                        aa("$at warning banner", scheme.onTertiaryContainer, scheme.tertiaryContainer)
                        for (ms in listOf(null, 120, 270, 650)) {
                            val label = latencyColor(ms, dark)
                            aa("$at latency badge $ms", label, scheme.surfaceContainerLow)
                        }
                        for (starting in listOf(false, true)) {
                            val dot = connectionDotColor(dark, starting)
                            aa("$at status dot", dot, dot.copy(alpha = 0.16f).compositeOver(chrome), minimum = 3f)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun clearCardsProtectInkOverOppositePhotosEvenAtMinimumFill() {
        val preset = AppearancePalette.TRANSPARENT
        for (dark in listOf(false, true)) {
            val source = if (dark) Color.White else Color.Black
            val base = presetColorScheme(preset, dark)
            for (custom in listOf(null, Color.Black, Color.White, Color.Gray, Color.Green, Color.Blue)) {
                val pair = custom?.let(::customAccents)
                val colors = base.withAccents(preset, dark, pair)
                for (opacity in listOf(MIN_CLEAR_OPACITY, 16, MAX_GLASS_OPACITY)) {
                    val glass = GlassTokens(opacity, dark, preset, accents = pair)
                    assertEquals(Color.Transparent, glass.photoScrim(colors))
                    assertEquals(Color.Transparent, glass.photoBacking(false))
                    assertEquals(Color.Transparent, glass.copy(palette = AppearancePalette.LIQUID_GLASS).photoBacking(true))
                    assertEquals(.94f, glass.photoBacking(true, .94f).alpha, 1f / 255f)
                    // At both adverse extremes Darken/Lighten pick the backing color. Include
                    // the fill and the brightest possible highlight in the physical draw order.
                    val backing = glass.photoBacking(true).compositeOver(source)
                    val fill = glass.card(colors, selected = false).compositeOver(backing)
                    val card = if (dark) Color.White.copy(alpha = .04f).compositeOver(fill) else fill
                    val at = "transparent dark=$dark custom=$custom opacity=$opacity"
                    for (ink in listOf(colors.onSurface, colors.onSurfaceVariant, colors.primary, colors.tertiary, colors.error)) {
                        aa("$at text $ink", ink, card)
                    }
                    aa("$at selected outline", glass.outline(colors, true), card, minimum = 3f)
                }
            }
        }
    }

    @Test
    fun `opacity stays in the configured range and does not alter contrast floors`() {
        val scheme = presetColorScheme(AppearancePalette.MINT, false)
        val minimum = GlassTokens(MIN_GLASS_OPACITY, false)
        val outOfRange = GlassTokens(-1, false)
        assertEquals(minimum.card(scheme, false), outOfRange.card(scheme, false))
        assertEquals(0.14f, minimum.card(scheme, true).alpha, 1f / 255f)
        assertEquals(0.82f, minimum.chrome(scheme).alpha, 1f / 255f)
        assertEquals(0.79f, GlassTokens(Int.MAX_VALUE, false).card(scheme, false).alpha, 1f / 255f)
    }

    private fun aa(where: String, foreground: Color, background: Color, minimum: Float = 4.5f) {
        val actual = contrastRatio(foreground, background)
        assertTrue("$where: ${actual}:1 < ${minimum}:1", actual >= minimum)
    }
}
