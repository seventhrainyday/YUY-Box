package com.yuybox.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import kotlin.math.max
import kotlin.math.min

/** Stable local preference IDs; never serialize enum ordinals. */
internal enum class AppearancePalette(val wire: String, val zh: String, val en: String) {
    JADE("jade", "松石绿", "Jade"),
    OCEAN("ocean", "海盐蓝", "Ocean"),
    IRIS("iris", "鸢尾紫", "Iris"),
    AMBER("amber", "琥珀金", "Amber"),
    ROSE("rose", "蔷薇粉", "Rose");

    companion object {
        fun fromWire(wire: String?): AppearancePalette? = entries.firstOrNull { it.wire == wire }
    }
}

internal const val MIN_GLASS_OPACITY = 45
internal const val DEFAULT_GLASS_OPACITY = 76
internal const val MAX_GLASS_OPACITY = 100

/** Keep photos visible in gutters; even black/white photos cannot exceed these backdrop bounds. */
internal const val BACKDROP_SCRIM_OPACITY = 0.84f

internal val LocalGlass = staticCompositionLocalOf { GlassTokens(DEFAULT_GLASS_OPACITY, dark = false) }

internal data class GlassTokens(val opacity: Int, val dark: Boolean) {
    val alpha = opacity.coerceIn(MIN_GLASS_OPACITY, MAX_GLASS_OPACITY) / 100f

    fun card(scheme: ColorScheme, selected: Boolean, tint: Color? = null): Color {
        val base = if (selected) scheme.primaryContainer else scheme.surfaceContainerHigh
        // Keep both light and dark foreground roles stable when tinting the card.
        val fill = if (selected || tint == null) base else tint.copy(alpha = 0.025f).compositeOver(base)
        return fill.copy(alpha = if (selected) max(alpha, 0.84f) else alpha)
    }

    fun chrome(scheme: ColorScheme, minimum: Float = 0.82f) = scheme.surface.copy(alpha = max(alpha, minimum))

    fun photoScrim(scheme: ColorScheme) = scheme.background.copy(alpha = BACKDROP_SCRIM_OPACITY)

    // One border only, independent of slider and selected state thickness.
    fun outline(scheme: ColorScheme, selected: Boolean) = if (selected) {
        scheme.primary.copy(alpha = 0.72f)
    } else {
        scheme.outline.copy(alpha = if (dark) 0.30f else 0.23f)
    }
}

internal fun contrastRatio(foreground: Color, background: Color): Float {
    val foregroundLuminance = foreground.compositeOver(background).luminance()
    val backgroundLuminance = background.luminance()
    return (max(foregroundLuminance, backgroundLuminance) + 0.05f) /
        (min(foregroundLuminance, backgroundLuminance) + 0.05f)
}

/** Preserve the semantic cue but darken/lighten it against the chrome before drawing the status dot. */
internal fun connectionDotColor(dark: Boolean, starting: Boolean): Color = when {
    starting && dark -> Color(0xFFFFDA7D)
    starting -> Color(0xFF805500)
    dark -> Color(0xFF8BEDAC)
    else -> Color(0xFF146438)
}

private data class PaletteColors(
    val lightAccent: Color, val lightSelected: Color, val lightBackground: Color, val lightCard: Color,
    val darkAccent: Color, val darkSelected: Color, val darkBackground: Color, val darkCard: Color,
)

private val presetColors = mapOf(
    AppearancePalette.OCEAN to PaletteColors(
        Color(0xFF0B507C), Color(0xFFC4E6FB), Color(0xFFF3F9FD), Color(0xFFE1EDF6),
        Color(0xFF9DD7FF), Color(0xFF163C58), Color(0xFF0E151E), Color(0xFF202C3D),
    ),
    AppearancePalette.IRIS to PaletteColors(
        Color(0xFF534187), Color(0xFFE9DCFE), Color(0xFFF8F5FC), Color(0xFFEBE4F5),
        Color(0xFFD7C4FF), Color(0xFF453164), Color(0xFF14101D), Color(0xFF2C233B),
    ),
    AppearancePalette.AMBER to PaletteColors(
        Color(0xFF684200), Color(0xFFFFE4A9), Color(0xFFFCF8EE), Color(0xFFF1E7D2),
        Color(0xFFFFD68A), Color(0xFF4C3513), Color(0xFF19140D), Color(0xFF34291A),
    ),
    AppearancePalette.ROSE to PaletteColors(
        Color(0xFF833656), Color(0xFFFFDCE7), Color(0xFFFCF5F8), Color(0xFFF3E3EB),
        Color(0xFFFFB9D0), Color(0xFF563047), Color(0xFF1B1018), Color(0xFF392332),
    ),
)

internal fun presetColorScheme(palette: AppearancePalette, dark: Boolean): ColorScheme {
    val base = if (dark) DarkColors else LightColors
    val p = presetColors[palette] ?: return base
    val accent = if (dark) p.darkAccent else p.lightAccent
    val selected = if (dark) p.darkSelected else p.lightSelected
    val background = if (dark) p.darkBackground else p.lightBackground
    val card = if (dark) p.darkCard else p.lightCard
    val content = if (dark) Color(0xFFF6EFF5) else Color(0xFF211C22)
    val secondary = if (dark) Color(0xFFDBCFDB) else Color(0xFF3A333D)
    val tone2 = if (dark) Color(0xFFAAB3C8) else Color(0xFF3C495D)
    val tone2Background = if (dark) Color(0xFF333D51) else Color(0xFFDFE8F5)
    val softOutline = if (dark) Color(0xFF5B5462) else Color(0xFFB9ACB9)
    return base.copy(
        primary = accent,
        onPrimary = if (dark) Color(0xFF17101B) else Color.White,
        primaryContainer = selected,
        onPrimaryContainer = content,
        inversePrimary = if (dark) p.lightAccent else p.darkAccent,
        secondary = tone2,
        onSecondary = if (dark) Color(0xFF17101B) else Color.White,
        secondaryContainer = tone2Background,
        onSecondaryContainer = content,
        tertiary = if (dark) Color(0xFFF3CD90) else Color(0xFF62441E),
        tertiaryContainer = if (dark) Color(0xFF4D381E) else Color(0xFFFFE4BB),
        onTertiary = if (dark) Color(0xFF201306) else Color.White,
        onTertiaryContainer = content,
        background = background,
        onBackground = content,
        surface = background,
        onSurface = content,
        surfaceVariant = card,
        onSurfaceVariant = secondary,
        surfaceTint = accent,
        surfaceBright = if (dark) card else Color.White,
        surfaceDim = if (dark) background else card,
        outline = if (dark) Color(0xFFB7ACBD) else Color(0xFF625866),
        outlineVariant = softOutline,
        surfaceContainerLowest = if (dark) Color(0xFF0A0B11) else Color.White,
        surfaceContainerLow = card.copy(alpha = 0.45f).compositeOver(background),
        surfaceContainer = card.copy(alpha = 0.72f).compositeOver(background),
        surfaceContainerHigh = card,
        surfaceContainerHighest = accent.copy(alpha = if (dark) 0.13f else 0.06f).compositeOver(card),
    )
}
