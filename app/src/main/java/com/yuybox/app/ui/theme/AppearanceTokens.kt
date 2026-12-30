package com.yuybox.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import com.yuybox.core.model.ThemeMode
import kotlin.math.max
import kotlin.math.min

/** Stable local preference IDs; never serialize enum ordinals. */
internal enum class AppearancePalette(val wire: String, val zh: String, val en: String) {
    LIQUID_GLASS("liquid-glass", "液态玻璃", "Liquid glass"),
    PURE_WHITE("pure-white", "纯白", "Pure white"),
    DARK_GLASS("dark-glass", "深色玻璃", "Dark glass"),
    MINT("mint", "薄荷绿", "Mint"),
    SAKURA("sakura", "樱花粉", "Sakura"),
    TRANSPARENT("transparent", "透明主题", "Transparent");

    /** Selecting white/dark chooses its matching mode; the mode picker can still follow the system. */
    fun themeModeOnSelect(current: ThemeMode): ThemeMode = if (current == ThemeMode.SCHEDULED) current else when (this) {
        PURE_WHITE -> ThemeMode.LIGHT
        DARK_GLASS -> ThemeMode.DARK
        else -> current
    }

    companion object {
        fun fromWire(wire: String?): AppearancePalette? = entries.firstOrNull { it.wire == wire } ?: when (wire) {
            "jade" -> MINT
            "ocean", "iris" -> LIQUID_GLASS
            "amber" -> PURE_WHITE
            "rose" -> SAKURA
            else -> null
        }

        fun fromStoredPreference(wire: String?): AppearancePalette? =
            if (wire == "dynamic") null else fromWire(wire) ?: LIQUID_GLASS
    }
}

internal const val MIN_GLASS_OPACITY = 45
internal const val DEFAULT_GLASS_OPACITY = 72
internal const val MAX_GLASS_OPACITY = 100

/** Keep photos visible in gutters; even black/white photos cannot exceed these backdrop bounds. */
internal const val BACKDROP_SCRIM_OPACITY = 0.84f

internal val LocalGlass = staticCompositionLocalOf { GlassTokens(DEFAULT_GLASS_OPACITY, dark = false) }

internal data class GlassTokens(
    val opacity: Int,
    val dark: Boolean,
    val palette: AppearancePalette = AppearancePalette.LIQUID_GLASS,
    val corners: CornerSize = CornerSize.LARGE,
    val compactNodes: Boolean = false,
    val accents: AccentPair? = null,
) {
    val clear: Boolean get() = palette == AppearancePalette.TRANSPARENT
    fun radius(base: Dp) = corners.radius(base)

    fun accent(scheme: ColorScheme): Color = accents?.primary ?: when (palette) {
        AppearancePalette.LIQUID_GLASS, AppearancePalette.TRANSPARENT -> if (dark) Color(0xFF43E8FF) else Color(0xFF05AFCF)
        AppearancePalette.MINT -> if (dark) scheme.primary else Color(0xFF008661)
        AppearancePalette.SAKURA -> if (dark) scheme.primary else Color(0xFFC23D78)
        else -> scheme.primary
    }

    fun accent2(scheme: ColorScheme): Color = accents?.secondary ?: when (palette) {
        AppearancePalette.LIQUID_GLASS, AppearancePalette.TRANSPARENT -> if (dark) Color(0xFFB877FF) else Color(0xFF795BF1)
        else -> scheme.tertiary
    }

    val alpha = opacity.coerceIn(if (clear) MIN_CLEAR_OPACITY else MIN_GLASS_OPACITY, MAX_GLASS_OPACITY) / 100f

    /** Physical fill used by FrostedGlass and the contrast checks. Selection is a border cue. */
    fun card(scheme: ColorScheme, selected: Boolean, tint: Color? = null): Color {
        if (clear) return scheme.surfaceContainerHigh.copy(alpha = alpha)
        val fraction = ((alpha - .45f) / .55f).coerceIn(0f, 1f)
        return scheme.surfaceContainerHigh.copy(alpha = if (dark) .27f + fraction * .55f else .14f + fraction * .65f)
    }

    fun chrome(scheme: ColorScheme, minimum: Float = 0.82f) = scheme.surface.copy(alpha = max(alpha, minimum))

    fun photoScrim(scheme: ColorScheme) = if (clear) Color.Transparent else scheme.background.copy(alpha = BACKDROP_SCRIM_OPACITY)

    /** Bound the extremes only inside a glass surface. Darken/Lighten leaves pixels already
     * on the safe side of the tint alone. This also works with both blur controls at zero. */
    fun photoBacking(hasPhoto: Boolean, minimum: Float = 0f): Color {
        if (!clear || !hasPhoto) return Color.Transparent
        return if (dark) Color(0xFF111111).copy(alpha = minimum.coerceIn(.85f, 1f))
            else Color(0xFFE9E9E9).copy(alpha = minimum.coerceIn(.70f, 1f))
    }

    // Against pure white (dark theme) or black (light), the local blend equals source-over.
    // In the dark theme the brightest glass highlight can further reduce ink contrast.
    fun protectedPhotoLimit(): Color {
        val backing = photoBacking(true).compositeOver(if (dark) Color.White else Color.Black)
        return if (dark) Color.White.copy(alpha = .04f).compositeOver(backing) else backing
    }

    fun photoInkHalo() = if (dark) Color.Black else Color.White

    // One border only, independent of slider and selected state thickness.
    fun outline(scheme: ColorScheme, selected: Boolean) = if (selected) {
        val surfaces = if (clear) listOf(scheme.surfaceContainerHigh, protectedPhotoLimit())
            else listOf(scheme.surfaceContainerHigh)
        contrastTint(accent(scheme), dark, surfaces, minimum = 3f)
    } else {
        Color.White.copy(alpha = if (dark) 0.48f else 0.70f)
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
    starting -> Color(0xFF603B00)
    dark -> Color(0xFF8BEDAC)
    else -> Color(0xFF0A4D29)
}

private data class PaletteColors(
    val lightAccent: Color, val lightSelected: Color, val lightBackground: Color, val lightCard: Color,
    val darkAccent: Color, val darkSelected: Color, val darkBackground: Color, val darkCard: Color,
)

private val presetColors = mapOf(
    AppearancePalette.LIQUID_GLASS to PaletteColors(
        Color(0xFF002868), Color(0xFF9DDCF4), Color(0xFF99BDF5), Color(0xFFC3D8F5),
        Color(0xFF66E5FF), Color(0xFF253A78), Color(0xFF02081D), Color(0xFF142342),
    ),
    AppearancePalette.PURE_WHITE to PaletteColors(
        Color(0xFF33465F), Color(0xFFDFE6F0), Color.White, Color(0xFFF2F4F7),
        Color(0xFFC7D2E8), Color(0xFF344257), Color(0xFF11151C), Color(0xFF252D3A),
    ),
    AppearancePalette.DARK_GLASS to PaletteColors(
        Color(0xFF414678), Color(0xFFE1E3FA), Color(0xFFF4F5FB), Color(0xFFE7E8F4),
        Color(0xFFC7CCFF), Color(0xFF383B62), Color(0xFF0D101B), Color(0xFF25293B),
    ),
    AppearancePalette.SAKURA to PaletteColors(
        Color(0xFF833656), Color(0xFFFFDCE7), Color(0xFFFCF5F8), Color(0xFFF3E3EB),
        Color(0xFFFFB9D0), Color(0xFF563047), Color(0xFF1B1018), Color(0xFF392332),
    ),
)

/** The same background and glass components serve every preset, including the photograph layer. */
internal fun appearanceBackdropColors(palette: AppearancePalette?, scheme: ColorScheme, dark: Boolean): List<Color> =
    when (palette) {
        AppearancePalette.LIQUID_GLASS, AppearancePalette.TRANSPARENT -> if (dark) {
            listOf(Color(0xFF020619), Color(0xFF071331), Color(0xFF080321))
        } else {
            listOf(Color(0xFF7CBFF3), Color(0xFFB3AAF1), Color(0xFF75B5EF))
        }
        AppearancePalette.PURE_WHITE -> if (dark) listOf(scheme.background, scheme.background) else listOf(Color.White, Color.White)
        else -> listOf(scheme.background, scheme.surfaceContainerLow, scheme.background)
    }

internal fun presetColorScheme(palette: AppearancePalette, dark: Boolean): ColorScheme {
    val base = if (dark) DarkColors else LightColors
    val p = presetColors[if (palette == AppearancePalette.TRANSPARENT) AppearancePalette.LIQUID_GLASS else palette]
        ?: return base
    val accent = if (dark) p.darkAccent else p.lightAccent
    val selected = if (dark) p.darkSelected else p.lightSelected
    val background = if (dark) p.darkBackground else p.lightBackground
    val card = if (dark) p.darkCard else p.lightCard
    val content = if (dark) Color(0xFFF0F5FF) else Color(0xFF071C40)
    val secondary = if (dark) Color(0xFFB7C8E7) else Color(0xFF142C4A)
    val tone2 = if (dark) Color(0xFFAAB3C8) else Color(0xFF3C495D)
    val tone2Background = if (dark) Color(0xFF333D51) else Color(0xFFDFE8F5)
    val softOutline = if (dark) Color(0xFF5B5462) else Color(0xFFB9ACB9)
    return base.copy(
        primary = accent,
        error = if (dark) base.error else Color(0xFF650C14),
        onPrimary = if (dark) Color(0xFF17101B) else Color.White,
        primaryContainer = selected,
        onPrimaryContainer = content,
        inversePrimary = if (dark) p.lightAccent else p.darkAccent,
        secondary = tone2,
        onSecondary = if (dark) Color(0xFF17101B) else Color.White,
        secondaryContainer = tone2Background,
        onSecondaryContainer = content,
        tertiary = if (dark) Color(0xFFC795FF) else Color(0xFF40146F),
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
        outline = if (dark) Color(0xFFB7ACBD) else Color(0xFF142C4A),
        outlineVariant = softOutline,
        surfaceContainerLowest = if (dark) Color(0xFF0A0B11) else Color.White,
        surfaceContainerLow = card.copy(alpha = 0.45f).compositeOver(background),
        surfaceContainer = card.copy(alpha = 0.72f).compositeOver(background),
        surfaceContainerHigh = card,
        surfaceContainerHighest = accent.copy(alpha = if (dark) 0.13f else 0.06f).compositeOver(card),
    )
}

/** Keep the preset's accent visible even in a thumbnail without the full wallpaper. */
internal fun themePreviewColors(preset: AppearancePalette): List<Color> {
    val dark = preset == AppearancePalette.DARK_GLASS
    val scheme = presetColorScheme(preset, dark)
    val base = appearanceBackdropColors(preset, scheme, dark)
    return when (preset) {
        AppearancePalette.TRANSPARENT -> listOf(Color(0xFFCDF8FF), Color(0xFFECDFFF), Color(0xFFFFDBEB))
        AppearancePalette.MINT, AppearancePalette.SAKURA ->
            listOf(scheme.primaryContainer, scheme.background, scheme.primaryContainer)
        else -> base
    }
}
