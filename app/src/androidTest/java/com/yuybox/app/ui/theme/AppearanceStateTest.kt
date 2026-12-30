package com.yuybox.app.ui.theme

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceStateTest {
    @Test fun previewDoesNotPersistUntilAppliedAndClearPhotoControlsDoNotLeakToOtherThemes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("test_appearance_state", Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        try {
            val state = AppearanceState(context, prefs)
            state.selectPalette(AppearancePalette.MINT)
            state.updateOptions(state.options.copy(photoBlur = 28, dim = 60))
            state.followSystemPalette()
            assertNull(AppearanceState(context, prefs).palette)
            assertEquals(AppearancePalette.MINT, AppearanceState(context, prefs).activePalette)
            state.previewPalette(AppearancePalette.TRANSPARENT)
            assertEquals(0, state.options.photoBlur)
            assertEquals(0, state.options.dim)
            val choices = state.options.copy(opacity = 13, cardBlur = 0, photoBlur = 2, dim = 19,
                corners = CornerSize.SMALL, compactNodes = true, accent = Color.Red)
            state.updateOptions(choices)
            assertNull(AppearanceState(context, prefs).palette)
            state.cancelPreview()
            assertEquals(AppearancePalette.MINT, state.activePalette)
            assertEquals(AppearanceOptions(photoBlur = 28, dim = 60), state.options)
            state.previewPalette(AppearancePalette.TRANSPARENT)
            state.updateOptions(choices)
            state.selectPalette(AppearancePalette.TRANSPARENT)
            val restarted = AppearanceState(context, prefs)
            assertEquals(AppearancePalette.TRANSPARENT, restarted.palette)
            assertEquals(choices, restarted.options)
            restarted.previewPalette(AppearancePalette.SAKURA)
            assertEquals(28, restarted.options.photoBlur)
            assertEquals(60, restarted.options.dim)
            assertTrue(restarted.options.compactNodes)
            restarted.cancelPreview()
            assertEquals(choices, restarted.options)
        } finally {
            prefs.edit().clear().apply()
        }
    }

    @Test fun sharpBackdropKeepsPixelEdgesWhileFrostedSampleAndDimAreIndependent() = runBlocking {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLACK)
        for (y in 0 until 64) for (x in 32 until 64) bitmap.setPixel(x, y, android.graphics.Color.WHITE)
        val glass = GlassTokens(16, true, AppearancePalette.TRANSPARENT)
        val scene = WallpaperScene(listOf(Color.Black, Color.White), dark = true, plain = false,
            photo = bitmap.asImageBitmap(), scrim = glass.photoScrim(DarkColors), size = IntSize(64, 64))
        fun render(source: WallpaperScene): Bitmap {
            val result = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(result.asImageBitmap()), Size(64f, 64f)) {
                paintWallpaper(source)
            }
            return result
        }
        assertNull(frostedSample(scene, 1f, 0))
        val frosted = requireNotNull(frostedSample(scene, 1f, 6)).asAndroidBitmap()
        assertTrue((frosted.getPixel(frosted.width / 2, 1) and 255) in 1..254)
        val sharp = render(scene)
        assertEquals(android.graphics.Color.BLACK, sharp.getPixel(31, 1))
        assertEquals(android.graphics.Color.WHITE, sharp.getPixel(32, 1))
        assertTrue((render(scene.copy(dim = 50)).getPixel(32, 1) and 255) in 126..129)
    }
}
