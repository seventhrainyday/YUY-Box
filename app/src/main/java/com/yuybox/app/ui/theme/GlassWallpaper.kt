package com.yuybox.app.ui.theme

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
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
)
internal val LocalWallpaper = staticCompositionLocalOf<WallpaperScene?> { null }

/** The backdrop and its frosted samples share exactly the same scene and root coordinates. */
internal fun DrawScope.paintWallpaper(scene: WallpaperScene) {
    val w = scene.size.width.toFloat().coerceAtLeast(1f)
    val h = scene.size.height.toFloat().coerceAtLeast(1f)
    val bounds = Size(w, h)
    drawRect(Brush.verticalGradient(scene.colors, endY = h), size = bounds)
    if (!scene.plain) {
        fun orb(x: Float, y: Float, r: Float, color: Color) {
            val center = Offset(w*x, h*y)
            drawCircle(Brush.radialGradient(listOf(color, color.copy(alpha=0f)), center, w*r), w*r, center)
        }
        orb(.95f, .28f, .85f, scene.accent2.copy(alpha=if(scene.dark) .40f else .30f))
        orb(.0f, .64f, .65f, scene.accent.copy(alpha=if(scene.dark) .24f else .35f))
        orb(.9f, .92f, .80f, scene.accent2.copy(alpha=if(scene.dark) .30f else .25f))
        val ribbon = Path().apply {
            moveTo(w*.78f, -h*.12f)
            cubicTo(w*.15f, h*.32f, w*1.60f, h*.40f, w*.40f, h*.70f)
            cubicTo(-w*.22f, h*.86f, w*.32f, h*.94f, w*1.1f, h*1.02f)
        }
        drawPath(ribbon, Brush.linearGradient(listOf(scene.accent.copy(alpha=.08f), scene.accent2.copy(alpha=.24f), scene.accent.copy(alpha=.08f))), style=Stroke(w*.19f))
        drawPath(ribbon, Color.White.copy(alpha=if(scene.dark) .06f else .26f), style=Stroke(w*.008f))
        drawPath(ribbon, Color(0xFF64DFFF).copy(alpha=if(scene.dark) .12f else .32f), style=Stroke(w*.003f))
        if (!scene.dark) {
            val bubble = Offset(w*1.18f, h*.32f)
            drawCircle(Brush.radialGradient(listOf(Color.Transparent, Color(0x227B6DFF), Color(0x88D5F5FF)), bubble, w*.71f), w*.71f, bubble)
            drawCircle(Color.White.copy(alpha=.30f), w*.71f, bubble, style=Stroke(w*.008f))
        }
    }
    scene.photo?.let { bitmap ->
        val scale = maxOf(w/bitmap.width, h/bitmap.height)
        val target = IntSize((bitmap.width*scale).roundToInt(), (bitmap.height*scale).roundToInt())
        drawImage(bitmap, dstOffset=IntOffset(((w-target.width)/2).roundToInt(), ((h-target.height)/2).roundToInt()), dstSize=target)
        drawRect(scene.scrim, size=bounds)
    }
}

/** API31+ blurs a registered sample of the wallpaper, never the text/controls on top.
 * API24–30 keep the same translucent fill, specular gradient and border without blur. */
@Composable
internal fun FrostedGlass(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(28.dp),
    selected: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalGlass.current
    val scheme = MaterialTheme.colorScheme
    val scene = LocalWallpaper.current
    var position by remember { mutableStateOf(Offset.Zero) }
    val tint = scheme.surfaceContainerHigh
    val opacity = ((glass.alpha-.45f)/.55f).coerceIn(0f,1f)
    val fill = tint.copy(alpha=if(glass.dark) .27f+opacity*.55f else .14f+opacity*.65f)
    val border = if(selected) listOf(Color(0xFF27E6FA),Color(0xFF9CEEFF),Color(0xFF45C9F7))
        else listOf(Color.White.copy(alpha=.85f),Color.White.copy(alpha=.16f),Color(0xFFB4D3FF).copy(alpha=.65f))
    Box(modifier.onGloballyPositioned { position=it.positionInRoot() }
        .shadow(if(selected) 14.dp else 8.dp, shape, ambientColor=if(selected) Color.Cyan else Color(0xFF243A76), spotColor=if(selected) Color.Cyan else Color(0xFF243A76))
        .clip(shape).border(if(selected) 1.5.dp else .8.dp, Brush.linearGradient(border),shape)) {
        if(scene != null) {
            Canvas(Modifier.matchParentSize().then(if(Build.VERSION.SDK_INT>=31) Modifier.blur(18.dp) else Modifier)) {
                val offset=position-scene.origin
                translate(-offset.x,-offset.y) { paintWallpaper(scene) }
            }
        }
        Box(Modifier.matchParentSize().background(fill).background(Brush.linearGradient(listOf(Color.White.copy(alpha=if(glass.dark) .10f else .19f),Color.Transparent,Color.White.copy(alpha=.04f)))))
        content()
    }
}
