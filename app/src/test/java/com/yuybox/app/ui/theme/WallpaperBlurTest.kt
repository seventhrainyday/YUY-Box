package com.yuybox.app.ui.theme

import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperBlurTest {
    @Test fun sampleIsBoundedAndPreservesAspectRatio() {
        assertEquals(IntSize.Zero, wallpaperSampleSize(IntSize.Zero))
        assertEquals(IntSize(192, 384), wallpaperSampleSize(IntSize(1440, 2880)))
        assertEquals(IntSize(200, 100), wallpaperSampleSize(IntSize(800, 400)))
    }

    @Test fun clampedEdgesKeepSolidColorsEvenOnNarrowSurfaces() {
        val solid = 0xff1267ab.toInt()
        val pixels = IntArray(9) { solid }
        blurWallpaper(pixels, IntSize(1, 9), 16)
        assertTrue(pixels.all { it == solid })
    }

    @Test fun lightSpreadsAcrossBothAxesWithoutTintingOtherChannels() {
        val pixels = IntArray(81) { 0xff000000.toInt() }
        pixels[40] = 0xffff0000.toInt()
        blurWallpaper(pixels, IntSize(9, 9), 1)
        for (i in listOf(31, 39, 40, 41, 49)) {
            assertTrue(((pixels[i] ushr 16) and 255) in 1..254)
            assertEquals(0, pixels[i] and 65535)
        }
        assertEquals(pixels[31], pixels[49])
        assertEquals(pixels[39], pixels[41])
    }
}
