package com.yuybox.app.ui.theme

import android.graphics.Bitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal data class WallpaperScene(
    val colors: List<Color>, val dark: Boolean, val plain: Boolean,
    val photo: ImageBitmap? = null, val scrim: Color = Color.Transparent,
    val size: IntSize = IntSize.Zero, val origin: Offset = Offset.Zero,
    val accent: Color = Color(0xFF36D9FF), val accent2: Color = Color(0xFF8A51F5),
    val dim: Int = 0,
)
internal val LocalWallpaper = compositionLocalOf<WallpaperScene?> { null }

/** Only pixels that enter the blur belong in the cache key. Photo colors don't depend on the
 * palette, and the image crop depends on the size, not the position of the viewport. */
internal fun WallpaperScene.sampleSource() = if (photo == null) copy(origin = Offset.Zero)
    else WallpaperScene(emptyList(), dark = false, plain = true, photo = photo, size = size)

internal data class WallpaperSample(val image: ImageBitmap, val blurDp: Int)

internal data class WallpaperFrame(val scene: WallpaperScene, val backdrop: ImageBitmap?, val card: ImageBitmap?)

/** Only the sampler needs the original photo when blur is enabled. Keep the palette visible
 * until the first sample arrives, including in thumbnails that read LocalWallpaper. */
internal fun WallpaperScene.displayFrame(
    photoBlur: Int, backdrop: WallpaperSample?, card: WallpaperSample?,
): WallpaperFrame {
    if (photo == null || photoBlur == 0) return WallpaperFrame(this, null, card?.image)
    // The two workers finish independently. A stale, sharper card would expose extra detail.
    val safeCard = card?.takeIf { backdrop != null && it.blurDp >= backdrop.blurDp }
    return WallpaperFrame(copy(photo = backdrop?.image), backdrop?.image, safeCard?.image)
}

/** The backdrop and its frosted samples share exactly the same scene and root coordinates. */
internal fun DrawScope.paintWallpaper(scene: WallpaperScene, sample: ImageBitmap? = null) {
    val w = scene.size.width.toFloat().coerceAtLeast(1f)
    val h = scene.size.height.toFloat().coerceAtLeast(1f)
    val bounds = Size(w, h)
    if (sample != null) {
        drawImage(sample, dstSize = scene.size)
    } else if (scene.photo != null) {
        val bitmap = scene.photo
        val scale = maxOf(w / bitmap.width, h / bitmap.height)
        val target = IntSize((bitmap.width * scale).roundToInt(), (bitmap.height * scale).roundToInt())
        drawImage(bitmap, dstOffset = IntOffset(((w - target.width) / 2).roundToInt(), ((h - target.height) / 2).roundToInt()), dstSize = target)
    }
    if (scene.photo != null) {
        if (scene.dim > 0) drawRect(Color.Black.copy(alpha = scene.dim.coerceIn(0, 100) / 100f), size = bounds)
        if (scene.scrim.alpha > 0f) drawRect(scene.scrim, size = bounds)
        return
    }
    if (sample != null) return
    drawRect(Brush.verticalGradient(scene.colors, endY = h), size = bounds)
    if (!scene.plain) {
        fun orb(x: Float, y: Float, r: Float, color: Color) {
            val center = Offset(w*x, h*y)
            drawCircle(Brush.radialGradient(listOf(color, color.copy(alpha=0f)), center, w*r), w*r, center)
        }
        if (scene.dark) {
            orb(.78f, .16f, .42f, Color(0x976329EE))
            orb(.02f, .23f, .25f, Color(0xAA00BEFF))
            orb(.75f, .80f, .42f, scene.accent2.copy(alpha = .30f))
            orb(.28f, .85f, .38f, scene.accent.copy(alpha = .21f))
        } else {
            orb(.08f, .48f, .68f, Color(0x77C9FBFF))
            orb(.95f, .68f, .72f, Color(0x788267FF))
            orb(.88f, .97f, .55f, Color(0xA9FFA6DC))
        }
        // Soft refracted edges fade into the wallpaper on both sides of the rim.
        fun lens(x: Float, y: Float, radius: Float, strength: Float) {
            val center = Offset(w * x, h * y)
            val r = w * radius
            val edge = Brush.radialGradient(
                0f to Color.Transparent, .74f to Color.Transparent,
                .89f to scene.accent2.copy(alpha = .15f),
                .94f to Color(0x66BEDFFF), .96f to Color(0xBFFFFFFF),
                .97f to scene.accent.copy(alpha = .23f), 1f to Color.Transparent,
                center = center, radius = r,
            )
            drawCircle(edge, r, center, alpha = strength)
        }
        if (scene.dark) {
            lens(.50f, .71f, .82f, .09f)
        } else {
            lens(1.16f, .22f, .66f, .76f)
            lens(-.20f, .74f, .64f, .52f)
        }
    }
}

/** Render and blur once per scene off the UI thread. Scrolling only changes sample coordinates. */
internal suspend fun frostedSample(scene: WallpaperScene, density: Float, blurDp: Int): ImageBitmap? = withContext(Dispatchers.Default) {
    if (blurDp <= 0) return@withContext null
    val sample = wallpaperSampleSize(scene.size)
    if (sample == IntSize.Zero) return@withContext null
    val (width, height) = sample
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val image = bitmap.asImageBitmap()
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, androidx.compose.ui.graphics.Canvas(image),
        Size(width.toFloat(), height.toFloat())) {
        paintWallpaper(scene.copy(size = sample))
    }
    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
    val radius = (blurDp * density * width / scene.size.width).roundToInt().coerceIn(1, 64)
    blurWallpaper(pixels, sample, radius)
    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
    image
}

internal val LocalFrostedSample = compositionLocalOf<ImageBitmap?> { null }

@Composable
internal fun FrostedGlass(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.extraLarge,
    selected: Boolean = false,
    minimumPhotoOpacity: Float = 0f,
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalGlass.current
    val scheme = MaterialTheme.colorScheme
    val scene = LocalWallpaper.current
    var position by remember { mutableStateOf(Offset.Zero) }
    val fill = glass.card(scheme, selected)
    val rim = glass.outline(scheme, selected)
    val glow = if (selected) glass.accent(scheme) else Color(0xFF243A76)
    val border = if (selected) listOf(rim, Color.White.copy(alpha = .28f).compositeOver(rim), rim)
        else listOf(Color.White.copy(alpha=.85f),Color.White.copy(alpha=.16f),Color(0xFFB4D3FF).copy(alpha=.65f))
    Box(modifier.onGloballyPositioned { position=it.positionInRoot() }
        .shadow(if(selected) 14.dp else 8.dp, shape, ambientColor = glow, spotColor = glow)
        .clip(shape).border(if(selected) 1.5.dp else .8.dp, Brush.linearGradient(border),shape)) {
        val sample = LocalFrostedSample.current
        if (scene != null && sample != null) {
            Canvas(Modifier.matchParentSize()) {
                val offset = scene.origin - position
                translate(offset.x, offset.y) { paintWallpaper(scene, sample) }
            }
        }
        val highlight = when {
            glass.clear -> .035f
            glass.dark -> .045f
            else -> .19f
        }
        val backing = glass.photoBacking(scene?.photo != null, minimumPhotoOpacity)
        val underlay = if (backing == Color.Transparent) Modifier else Modifier.drawBehind {
            drawRect(backing, blendMode = if (glass.dark) BlendMode.Darken else BlendMode.Lighten)
        }
        Box(Modifier.matchParentSize().then(underlay).background(fill).background(Brush.linearGradient(listOf(
            Color.White.copy(alpha = highlight), Color.Transparent, Color.White.copy(alpha = .04f),
        ))))
        content()
    }
}
