package com.yuybox.app.ui.theme

import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** Bound the working set even on tablets. Wallpaper has already been composited onto opaque colors. */
internal fun wallpaperSampleSize(size: IntSize): IntSize {
    if (size.width <= 0 || size.height <= 0) return IntSize.Zero
    val scale = minOf(0.25f, 384f / maxOf(size.width, size.height))
    return IntSize(maxOf(1, (size.width * scale).roundToInt()), maxOf(1, (size.height * scale).roundToInt()))
}

/** Three separable box passes approximate a Gaussian. Clamp edges instead of fading to black. */
internal fun blurWallpaper(pixels: IntArray, size: IntSize, radius: Int) {
    val (width, height) = size
    require(width > 0 && height > 0 && pixels.size == width * height && radius in 1..64)
    val scratch = IntArray(pixels.size)
    val count = 2 * radius + 1
    fun pass(src: IntArray, dst: IntArray, length: Int, lines: Int, stride: Int, pitch: Int) {
        repeat(lines) { line ->
            val start = line * pitch
            var red = 0
            var green = 0
            var blue = 0
            fun accumulate(index: Int, sign: Int) {
                val pixel = src[start + index.coerceIn(0, length - 1) * stride]
                red += ((pixel ushr 16) and 255) * sign
                green += ((pixel ushr 8) and 255) * sign
                blue += (pixel and 255) * sign
            }
            for (i in -radius..radius) accumulate(i, 1)
            repeat(length) { i ->
                dst[start + i * stride] = (255 shl 24) or ((red / count) shl 16) or
                    ((green / count) shl 8) or (blue / count)
                accumulate(i - radius, -1)
                accumulate(i + radius + 1, 1)
            }
        }
    }
    repeat(3) {
        pass(pixels, scratch, width, height, 1, width)
        pass(scratch, pixels, height, width, width, 1)
    }
}
