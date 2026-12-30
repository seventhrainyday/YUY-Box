package com.yuybox.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ThemeMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AppLanguage { ZH, EN }

val LocalAppLanguage = compositionLocalOf { AppLanguage.ZH }

@Composable
fun tr(zh: String, en: String): String = if (LocalAppLanguage.current == AppLanguage.ZH) zh else en

fun resolveLanguage(code: String): AppLanguage = when (code) {
    "zh" -> AppLanguage.ZH
    "en" -> AppLanguage.EN
    else -> if (Locale.getDefault().language.startsWith("zh")) AppLanguage.ZH else AppLanguage.EN
}

// 浅色：偏冷的雾白底 + 深松石绿主色，弱化阴影，强调卡片层次
internal val LightColors = lightColorScheme(
    primary = Color(0xFF105B47),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFA9F2D6),
    onPrimaryContainer = Color(0xFF002117),
    secondary = Color(0xFF4C635A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCFE9DC),
    onSecondaryContainer = Color(0xFF092017),
    tertiary = Color(0xFF294C5B),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFC2E8FB),
    onTertiaryContainer = Color(0xFF001F2B),
    error = Color(0xFF981414),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF5F8F6),
    onBackground = Color(0xFF171D1A),
    surface = Color(0xFFF5F8F6),
    onSurface = Color(0xFF171D1A),
    inverseSurface = Color(0xFF28342F),
    inverseOnSurface = Color(0xFFF2F7F4),
    inversePrimary = Color(0xFF8CD5B9),
    surfaceTint = Color(0xFF105B47),
    surfaceVariant = Color(0xFFDBE5DF),
    onSurfaceVariant = Color(0xFF3F4944),
    outline = Color(0xFF43524B),
    outlineVariant = Color(0xFFBFC9C3),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFEFF3F0),
    surfaceContainer = Color(0xFFE9EEEB),
    surfaceContainerHigh = Color(0xFFE3E9E5),
    surfaceContainerHighest = Color(0xFFDDE4DF),
)

// 深色：不是简单反色——低饱和墨绿底、分层表面、提亮的薄荷绿主色与柔和的黄/红错误色
internal val DarkColors = darkColorScheme(
    primary = Color(0xFF8CD5B9),
    onPrimary = Color(0xFF00382A),
    primaryContainer = Color(0xFF1B5243),
    onPrimaryContainer = Color(0xFFA9F2D6),
    secondary = Color(0xFFB3CCC0),
    onSecondary = Color(0xFF1E352C),
    secondaryContainer = Color(0xFF344C42),
    onSecondaryContainer = Color(0xFFCFE9DC),
    tertiary = Color(0xFFA6CBDE),
    onTertiary = Color(0xFF073543),
    tertiaryContainer = Color(0xFF264B5B),
    onTertiaryContainer = Color(0xFFC2E8FB),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0D1512),
    onBackground = Color(0xFFDDE5DF),
    surface = Color(0xFF0D1512),
    onSurface = Color(0xFFDDE5DF),
    inverseSurface = Color(0xFFE2EBE5),
    inverseOnSurface = Color(0xFF111A16),
    inversePrimary = Color(0xFF105B47),
    surfaceTint = Color(0xFF8CD5B9),
    surfaceVariant = Color(0xFF3F4944),
    onSurfaceVariant = Color(0xFFBFC9C3),
    outline = Color(0xFFA9B5AE),
    outlineVariant = Color(0xFF3F4944),
    surfaceContainerLowest = Color(0xFF08100D),
    surfaceContainerLow = Color(0xFF121B17),
    surfaceContainer = Color(0xFF161F1B),
    surfaceContainerHigh = Color(0xFF1D2823),
    surfaceContainerHighest = Color(0xFF26312C),
)

private fun yuyShapes(corners: CornerSize) = Shapes(
    extraSmall = RoundedCornerShape(corners.radius(8.dp)),
    small = RoundedCornerShape(corners.radius(12.dp)),
    medium = RoundedCornerShape(corners.radius(16.dp)),
    large = RoundedCornerShape(corners.radius(22.dp)),
    extraLarge = RoundedCornerShape(corners.radius(28.dp)),
)

private val baseTypography = Typography()
private val YuyTypography = baseTypography.copy(
    titleLarge = baseTypography.titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
    titleMedium = baseTypography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    titleSmall = baseTypography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
    bodyLarge = baseTypography.bodyLarge.copy(lineHeight = 22.sp),
    bodyMedium = baseTypography.bodyMedium.copy(lineHeight = 20.sp),
    labelLarge = baseTypography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
)

/** Protect labels over detailed photos locally, including text outside the glass cards. */
internal fun Typography.withPhotoHalo(color: Color, density: Float): Typography {
    val halo = Shadow(color, offset = Offset(0f, .35f * density), blurRadius = 1.6f * density)
    return copy(
        displayLarge = displayLarge.copy(shadow = halo), displayMedium = displayMedium.copy(shadow = halo),
        displaySmall = displaySmall.copy(shadow = halo), headlineLarge = headlineLarge.copy(shadow = halo),
        headlineMedium = headlineMedium.copy(shadow = halo), headlineSmall = headlineSmall.copy(shadow = halo),
        titleLarge = titleLarge.copy(shadow = halo), titleMedium = titleMedium.copy(shadow = halo),
        titleSmall = titleSmall.copy(shadow = halo), bodyLarge = bodyLarge.copy(shadow = halo),
        bodyMedium = bodyMedium.copy(shadow = halo), bodySmall = bodySmall.copy(shadow = halo),
        labelLarge = labelLarge.copy(shadow = halo), labelMedium = labelMedium.copy(shadow = halo),
        labelSmall = labelSmall.copy(shadow = halo),
    )
}

@Composable
internal fun YuyBoxTheme(
    settings: AppSettings,
    palette: AppearancePalette? = null,
    opacity: Int = DEFAULT_GLASS_OPACITY,
    corners: CornerSize = CornerSize.LARGE,
    compactNodes: Boolean = false,
    accent: Color? = null,
    dynamicBase: AppearancePalette = AppearancePalette.LIQUID_GLASS,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val schedule = remember(context) { ScheduleState(context) }
    val dark = when (settings.themeMode) {
        ThemeMode.SCHEDULED -> schedule.isDark()
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val active = palette ?: dynamicBase
    val accents = remember(dark, palette, settings.dynamicColor, context, accent) {
        if (palette == null && settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val system = if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            AccentPair(system.primary, system.tertiary)
        } else accent?.let(::customAccents)
    }
    val colors = remember(dark, active, accents) {
        presetColorScheme(active, dark).withAccents(active, dark, accents)
    }
    val language = remember(settings.language) { resolveLanguage(settings.language) }
    val shapes = remember(corners) { yuyShapes(corners) }
    val glass = remember(dark, opacity, active, corners, compactNodes, accents) {
        GlassTokens(opacity, dark, active, corners, compactNodes, accents)
    }
    CompositionLocalProvider(LocalSchedule provides schedule, LocalAppLanguage provides language, LocalGlass provides glass, LocalContentColor provides colors.onBackground) {
        MaterialTheme(colorScheme = colors, shapes = shapes, typography = YuyTypography, content = content)
    }
}

/** 延迟分级：绿 ≤150ms，黄 ≤400ms，红 >400ms，无结果/失败为灰。 */
@Composable
fun latencyColor(ms: Int?): Color {
    return latencyColor(ms, LocalGlass.current.dark)
}

internal fun latencyColor(ms: Int?, dark: Boolean): Color {
    return when {
        ms == null || ms <= 0 -> if (dark) Color(0xFFB3BEB8) else Color(0xFF465650)
        ms <= 150 -> if (dark) Color(0xFF90E7B4) else Color(0xFF0B5934)
        ms <= 400 -> if (dark) Color(0xFFFFD878) else Color(0xFF634600)
        else -> if (dark) Color(0xFFFFACA5) else Color(0xFF8A1111)
    }
}

fun formatBytes(bytes: Long): String {
    val v = bytes.coerceAtLeast(0)
    return when {
        v >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", v / 1024.0 / 1024.0 / 1024.0)
        v >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", v / 1024.0 / 1024.0)
        v >= 1024L -> String.format(Locale.US, "%.1f KB", v / 1024.0)
        else -> "$v B"
    }
}

fun formatSpeed(bytesPerSecond: Long): String = formatBytes(bytesPerSecond.coerceAtLeast(0)) + "/s"

fun formatDuration(millis: Long): String {
    val totalSeconds = (millis / 1000).coerceAtLeast(0)
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%02d:%02d", m, s)
}

fun formatDateTime(epochMillis: Long): String {
    if (epochMillis <= 0) return "—"
    return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochMillis))
}

fun maskUrl(url: String): String {
    if (url.isBlank()) return ""
    return runCatching {
        val uri = java.net.URI(url)
        val host = uri.host ?: return@runCatching "••••"
        val scheme = uri.scheme ?: "https"
        "$scheme://$host" + if (uri.port > 0) ":${uri.port}" else "" + "/••••"
    }.getOrDefault("••••")
}

fun maskLinkForDisplay(link: String): String {
    return runCatching {
        val scheme = link.substringBefore("://")
        if (!link.contains("://")) return link.take(8) + "…"
        "$scheme://[已隐藏]"
    }.getOrDefault("••••")
}
