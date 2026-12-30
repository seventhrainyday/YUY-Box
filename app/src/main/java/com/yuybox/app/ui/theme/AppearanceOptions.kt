package com.yuybox.app.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.unit.Dp

internal enum class CornerSize(val wire: String, private val scale: Float) {
    LARGE("large", 1f), MEDIUM("medium", .72f), SMALL("small", .43f);

    fun radius(base: Dp) = base * scale

    companion object {
        fun fromWire(value: String?) = entries.firstOrNull { it.wire == value } ?: LARGE
    }
}

/** Decoration can stay saturated. Ink and controls must also work against the darkest/lightest
 * gradient stop, the card fill, a protected photo label and the text printed on a button. */
internal data class AccentPair(val primary: Color, val secondary: Color)

internal fun customAccents(color: Color): AccentPair {
    val high = maxOf(color.red, color.green, color.blue)
    val low = minOf(color.red, color.green, color.blue)
    val delta = high - low
    val sector = when {
        delta == 0f -> 3f
        high == color.red -> (color.green - color.blue) / delta
        high == color.green -> (color.blue - color.red) / delta + 2f
        else -> (color.red - color.green) / delta + 4f
    }
    val hue = (sector * 60f + 360f + 56f) % 360f
    return AccentPair(color, Color.hsv(hue, if (high == 0f) .55f else (delta / high).coerceIn(.55f, .85f), .96f))
}

internal fun contrastTint(color: Color, dark: Boolean, surfaces: List<Color>, minimum: Float = 4.6f): Color {
    val target = if (dark) Color.White else Color.Black
    for (step in 0..32) {
        val candidate = target.copy(alpha = step / 32f).compositeOver(color)
        if (surfaces.all { contrastRatio(candidate, it) >= minimum }) return candidate
    }
    return target
}

/** Dynamic and user colors are accent sources only. Surface, content and status colors stay
 * with the selected preset, including its dark variant. */
internal fun ColorScheme.withAccents(palette: AppearancePalette, dark: Boolean, accents: AccentPair?): ColorScheme {
    if (accents == null) return this
    val photo = if (palette == AppearancePalette.TRANSPARENT) {
        GlassTokens(MIN_CLEAR_OPACITY, dark, palette).protectedPhotoLimit()
    } else background.copy(alpha = BACKDROP_SCRIM_OPACITY).compositeOver(if (dark) Color.White else Color.Black)
    val surfaces = appearanceBackdropColors(palette, this, dark) +
        listOf(background, surfaceContainerHigh, photo, onPrimary, onTertiary)
    val ink = contrastTint(accents.primary, dark, surfaces)
    val secondaryInk = contrastTint(accents.secondary, dark, surfaces)
    return copy(
        primary = ink,
        tertiary = secondaryInk,
        surfaceTint = ink,
        primaryContainer = ink.copy(alpha = if (dark) .20f else .12f).compositeOver(surfaceContainerHigh),
        surfaceContainerHighest = ink.copy(alpha = if (dark) .13f else .06f).compositeOver(surfaceContainerHigh),
    )
}

internal const val MAX_PHOTO_BLUR_DP = 32
internal const val MAX_CARD_BLUR_DP = 32
internal const val MIN_CLEAR_OPACITY = 6

/** The clear preset has independent image controls. Switching from a frosted backdrop must not
 * carry the previous blur into the first clear preview. Corners, density and accents are shared. */
internal data class AppearanceOptions(
    val opacity: Int = DEFAULT_GLASS_OPACITY,
    val photoBlur: Int = 0,
    val dim: Int = 0,
    val cardBlur: Int = 18,
    val corners: CornerSize = CornerSize.LARGE,
    val compactNodes: Boolean = false,
    val accent: Color? = null,
) {
    fun clamped(clear: Boolean) = copy(
        opacity = opacity.coerceIn(if (clear) MIN_CLEAR_OPACITY else MIN_GLASS_OPACITY, MAX_GLASS_OPACITY),
        photoBlur = photoBlur.coerceIn(0, MAX_PHOTO_BLUR_DP),
        dim = dim.coerceIn(0, 100),
        cardBlur = cardBlur.coerceIn(0, MAX_CARD_BLUR_DP),
    )

    companion object {
        fun defaults(clear: Boolean) = if (clear) AppearanceOptions(opacity = 16, cardBlur = 3) else AppearanceOptions()
    }
}
