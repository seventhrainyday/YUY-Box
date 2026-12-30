package com.yuybox.app.ui.theme

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Deterministic component captures; release screenshots of real screens remain a separate check. */
@OptIn(ExperimentalTestApi::class)
class AppearanceScreenshotTest {
    @get:Rule val compose = createComposeRule()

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
