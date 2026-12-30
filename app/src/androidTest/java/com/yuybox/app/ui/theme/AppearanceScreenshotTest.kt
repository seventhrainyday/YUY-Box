package com.yuybox.app.ui.theme

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.components.GlassCardTone
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.LatencyBadge
import com.yuybox.app.ui.components.TrafficChart
import com.yuybox.app.ui.components.TrafficPoint
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Deterministic component captures; release screenshots of real screens remain a separate check. */
@OptIn(ExperimentalTestApi::class)
class AppearanceScreenshotTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun switchingPhotoPresetsDoesNotDisplayThePreviousWeakerBlurWhileSampling() {
        val photo = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).asImageBitmap()
        val scene = WallpaperScene(listOf(Color.Blue, Color.Black), dark = false, plain = true,
            photo = photo, size = IntSize(64, 64))
        val palette = mutableStateOf(AppearancePalette.TRANSPARENT)
        val ready = AtomicInteger()
        val sawStaleSample = AtomicBoolean()
        compose.setContent {
            val glass = GlassTokens(DEFAULT_GLASS_OPACITY, dark = false, palette = palette.value)
            CompositionLocalProvider(LocalGlass provides glass) {
                val blur = if (glass.clear) 1 else 28
                val sample = rememberBlurredScene(scene.sampleSource(), 1f, blur)
                val frame = scene.displayFrame(blur, sample, null)
                // Inspect every committed composition, including the one before the worker returns.
                SideEffect {
                    if (frame.scene.photo != null && sample?.blurDp != blur) sawStaleSample.set(true)
                    ready.set(sample?.blurDp ?: 0)
                }
            }
        }
        compose.waitUntil(timeoutMillis = 10_000) { ready.get() == 1 }
        compose.runOnIdle { palette.value = AppearancePalette.LIQUID_GLASS }
        compose.waitUntil(timeoutMillis = 10_000) { ready.get() == 28 }
        assertFalse(sawStaleSample.get())
    }

    @Test
    fun transparentPhotoProtectsTheCardButKeepsSurroundingPixelsUntinted() {
        val dark = mutableStateOf(false)
        val palette = AppearancePalette.TRANSPARENT
        fun photo(color: Int) = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(color)
        }.asImageBitmap()
        val black = photo(android.graphics.Color.BLACK)
        val white = photo(android.graphics.Color.WHITE)
        compose.setContent {
            val mode = if (dark.value) ThemeMode.DARK else ThemeMode.LIGHT
            YuyBoxTheme(AppSettings(themeMode = mode), palette, MIN_CLEAR_OPACITY) {
                val scene = WallpaperScene(listOf(Color.Blue, Color.Blue), dark.value, plain = true,
                    photo = if (dark.value) white else black)
                CompositionLocalProvider(LocalWallpaper provides scene) {
                    Box(Modifier.size(180.dp).testTag("transparent-photo"),
                        contentAlignment = Alignment.Center) {
                        Canvas(Modifier.matchParentSize()) {
                            paintWallpaper(scene.copy(size = IntSize(size.width.toInt(), size.height.toInt())))
                        }
                        YuyCard(Modifier.size(72.dp), tone = GlassCardTone.HERO) {}
                    }
                }
            }
        }
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark.value = night }
            val screen = compose.onNodeWithTag("transparent-photo").captureToImage().asAndroidBitmap()
            val card = Color(screen.getPixel(screen.width / 2, screen.height / 2))
            val scheme = presetColorScheme(palette, night)
            for (ink in listOf(scheme.onSurface, scheme.onSurfaceVariant, scheme.primary)) {
                assertTrue("dark=$night ink=$ink actual background=$card", contrastRatio(ink, card) >= 4.5f)
            }
            assertEquals(if (night) Color.White else Color.Black, Color(screen.getPixel(4, 4)))
        }
    }

    @Test
    fun captureSixPresetsInLightAndDarkAndPreserveCardAction() {
        val palette = mutableStateOf(AppearancePalette.LIQUID_GLASS)
        val mode = mutableStateOf(ThemeMode.LIGHT)
        val opacity = mutableStateOf(DEFAULT_GLASS_OPACITY)
        var clicks = 0
        var navigationClicks = 0
        compose.setContent {
            YuyBoxTheme(AppSettings(themeMode = mode.value, dynamicColor = false), palette.value, opacity.value) {
                val scheme = MaterialTheme.colorScheme
                val glass = LocalGlass.current
                val backdrop = Brush.verticalGradient(appearanceBackdropColors(palette.value, scheme, glass.dark))
                Box(Modifier.width(300.dp).testTag("appearance-fixture").background(backdrop)) {
                    Column(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(palette.value.en, style = MaterialTheme.typography.titleMedium)
                        GlassCapsule {
                            IconButton(onClick = { navigationClicks++ }, modifier = Modifier.testTag("capsule-menu")) { Text("Menu") }
                        }
                        YuyCard(Modifier.fillMaxWidth(), onClick = { clicks++ }, contentPadding = PaddingValues(12.dp)) {
                            Text("Node A")
                            Text("Profile details", color = scheme.onSurfaceVariant)
                            LatencyBadge(125)
                        }
                        YuyCard(Modifier.fillMaxWidth(), selected = true, tone = GlassCardTone.PROFILE) { Text("Active node") }
                        YuyCard(Modifier.fillMaxWidth(), tone = GlassCardTone.RULE) { Text("Route rule") }
                        YuyCard(Modifier.fillMaxWidth(), tone = GlassCardTone.FEATURE) {
                            TrafficChart(
                                points = listOf(TrafficPoint(12, 20), TrafficPoint(6, 28), TrafficPoint(23, 10)),
                                guide = scheme.outline.copy(alpha = 0.2f), upload = scheme.tertiary, download = scheme.primary,
                                modifier = Modifier.fillMaxWidth().height(28.dp),
                            )
                        }
                        InfoBanner("Connection warning", tone = BannerTone.WARN)
                    }
                }
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.filesDir, "appearance-screenshots")
        assertTrue(folder.isDirectory || folder.mkdirs())
        val captured = mutableListOf<String>()
        fun capture(name: String) {
            val png = compose.onNodeWithTag("appearance-fixture").captureToImage().asAndroidBitmap()
            File(folder, "$name.png").outputStream().use { assertTrue(png.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            captured += "$name.png"
        }
        for (preset in AppearancePalette.entries) {
            for (theme in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
                compose.runOnIdle {
                    palette.value = preset
                    opacity.value = AppearanceOptions.defaults(preset == AppearancePalette.TRANSPARENT).opacity
                    mode.value = theme
                }
                compose.onNodeWithText("Active node").assertIsDisplayed()
                capture("${preset.wire}-${theme.name.lowercase()}")
            }
        }
        for (endpoint in listOf(MIN_GLASS_OPACITY, MAX_GLASS_OPACITY)) {
            compose.runOnIdle {
                palette.value = AppearancePalette.SAKURA
                mode.value = ThemeMode.DARK
                opacity.value = endpoint
            }
            capture("sakura-dark-opacity-$endpoint")
        }
        compose.onNodeWithText("Node A").performClick()
        compose.onNodeWithTag("capsule-menu").performClick()
        compose.runOnIdle { assertEquals(1, clicks); assertEquals(1, navigationClicks) }
        File(folder, "manifest.txt").writeText(captured.joinToString("\n", postfix = "\n"))
    }
}
