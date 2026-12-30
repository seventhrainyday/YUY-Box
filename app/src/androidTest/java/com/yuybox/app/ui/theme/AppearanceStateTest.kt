package com.yuybox.app.ui.theme

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceStateTest {
    @Test fun comparingPalettesKeepsBothPhotoDraftsUntilApplyOrCancel() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = context.getSharedPreferences("test_appearance_compare", Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        try {
            val state = AppearanceState(context, prefs)
            val defaults = state.options
            val clearDefaults = AppearanceOptions.defaults(clear = true)
            val frosted = defaults.copy(photoBlur = 22, dim = 62, opacity = 80, cardBlur = 15)
            val clear = clearDefaults.copy(photoBlur = 1, dim = 3, opacity = 11, cardBlur = 4,
                corners = CornerSize.MEDIUM, compactNodes = true, accent = Color.Blue)
            state.previewPalette(AppearancePalette.MINT)
            state.updateOptions(frosted)
            state.previewPalette(AppearancePalette.TRANSPARENT)
            assertEquals(clearDefaults, state.options)
            state.updateOptions(clear)
            state.previewPalette(AppearancePalette.SAKURA)
            val shared = frosted.copy(corners = clear.corners, compactNodes = true, accent = Color.Blue)
            assertEquals(shared, state.options)
            state.previewPalette(AppearancePalette.TRANSPARENT)
            assertEquals(clear, state.options)
            assertEquals(defaults, AppearanceState(context, prefs).options)
            state.cancelPreview()
            assertEquals(defaults, state.options)
            state.previewPalette(AppearancePalette.TRANSPARENT)
            assertEquals(clearDefaults, state.options)

            state.updateOptions(clear)
            state.previewPalette(AppearancePalette.MINT)
            state.updateOptions(shared)
            state.selectPalette(AppearancePalette.MINT)
            assertEquals(shared, AppearanceState(context, prefs).options)
            state.previewPalette(AppearancePalette.TRANSPARENT)
            assertEquals(clearDefaults.copy(corners = clear.corners, compactNodes = true, accent = Color.Blue), state.options)
        } finally {
            prefs.edit().clear().apply()
        }
    }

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

    @Test fun onlyZeroBlurCanDisplayTheOriginalWhileSamplesArriveOutOfOrder() = runBlocking {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLACK)
        for (y in 0 until 64) for (x in 32 until 64) bitmap.setPixel(x, y, android.graphics.Color.WHITE)
        val scene = WallpaperScene(listOf(Color.Blue, Color.Blue), dark = false, plain = true,
            photo = bitmap.asImageBitmap(), size = IntSize(64, 64))
        fun pixel(frame: WallpaperFrame): Int {
            val result = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(result.asImageBitmap()), Size(64f, 64f)) {
                paintWallpaper(frame.scene, frame.backdrop)
            }
            return result.getPixel(32, 32)
        }
        suspend fun sample(dp: Int) = WallpaperSample(requireNotNull(frostedSample(scene.sampleSource(), 1f, dp)), dp)
        val backdrop = sample(12)
        val oldCard = sample(3)
        val newCard = sample(15)
        for (card in listOf(null, oldCard, newCard)) {
            val pending = scene.displayFrame(12, null, card)
            assertNull(pending.scene.photo) // Both settings thumbnails take their image from this scene.
            assertNull(pending.card)
            assertEquals(android.graphics.Color.BLUE, pixel(pending))
        }
        val ready = scene.displayFrame(12, backdrop, oldCard)
        assertSame(backdrop.image, ready.scene.photo)
        assertNull(ready.card)
        assertTrue(android.graphics.Color.red(pixel(ready)) in 1..254)
        val dragging = scene.displayFrame(16, backdrop, newCard)
        assertSame(newCard.image, dragging.card)
        assertEquals(pixel(ready), pixel(dragging))
        val clear = scene.displayFrame(0, backdrop, oldCard)
        assertSame(scene.photo, clear.scene.photo)
        assertSame(oldCard.image, clear.card)
        assertEquals(android.graphics.Color.WHITE, pixel(clear))
    }

    @Test fun liveDimmingKeepsTheBlurredPhotoAndUsesEachTintExactlyOnce() = runBlocking {
        val photo = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        photo.eraseColor(android.graphics.Color.RED)
        val scene = WallpaperScene(listOf(Color.Blue, Color.Blue), dark = false, plain = true,
            photo = photo.asImageBitmap(), size = IntSize(64, 64))
        val source = scene.sampleSource()
        val sample = requireNotNull(frostedSample(source, 1f, 9))
        assertEquals(source, scene.copy(dark = true, accent = Color.Magenta).sampleSource())
        fun center(frame: WallpaperScene, blurred: ImageBitmap?): Int {
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap.asImageBitmap()), Size(64f, 64f)) {
                paintWallpaper(frame, blurred)
            }
            return bitmap.getPixel(32, 32)
        }
        for (dim in listOf(0, 24, 76, 100, 50)) {
            val frame = scene.copy(dim = dim, origin = Offset(1f, 2f), scrim = Color.Blue.copy(alpha = .5f))
            assertEquals(source, frame.sampleSource())
            val visible = frame.displayFrame(9, WallpaperSample(sample, 9), null)
            val pixel = center(visible.scene, visible.backdrop)
            assertEquals(center(frame, null), pixel)
            assertEquals((100 - dim) * 1.275f, android.graphics.Color.red(pixel).toFloat(), 2f)
            assertTrue(android.graphics.Color.blue(pixel) in 126..129)
        }
        assertNotEquals(source, scene.copy(size = IntSize(65, 64)).sampleSource())
        assertNotEquals(source, scene.copy(photo = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).asImageBitmap()).sampleSource())
        assertNotEquals(source, scene.copy(photo = null).sampleSource())
        assertEquals(android.graphics.Color.BLUE, center(scene.copy(photo = null), null))
    }
}
