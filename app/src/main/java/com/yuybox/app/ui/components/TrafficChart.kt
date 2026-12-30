package com.yuybox.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class TrafficPoint(val up: Long, val down: Long)

internal const val TRAFFIC_WINDOW_SAMPLES = 30

internal fun appendTrafficPoint(history: List<TrafficPoint>, up: Long, down: Long): List<TrafficPoint> =
    history.takeLast(TRAFFIC_WINDOW_SAMPLES - 1) + TrafficPoint(up.coerceAtLeast(0L), down.coerceAtLeast(0L))

internal fun trafficPeak(points: List<TrafficPoint>): Long = points.maxOfOrNull { maxOf(it.up, it.down) } ?: 0L

/** Relative change between adjacent visible samples. Zero is not a valid denominator. */
internal fun trafficChange(points: List<TrafficPoint>, rate: (TrafficPoint) -> Long): String? {
    if (points.size < 2) return null
    val previous = rate(points[points.lastIndex - 1])
    val current = rate(points.last())
    if (previous <= 0 || current < 0) return null
    if (previous == current) return "0%"
    val percent = abs(current - previous).toDouble() * 100 / previous
    val change = when {
        percent < 1 -> "<1%"
        percent >= 1000 -> "≥1000%"
        else -> "${percent.roundToInt()}%"
    }
    return (if (current > previous) "↑ " else "↓ ") + change
}

internal fun trafficFraction(rate: Long, peak: Long): Float =
    if (peak <= 0L) 0f else (rate.coerceIn(0L, peak).toDouble() / peak.toDouble()).toFloat()

/** Both directions use the same linear scale. */
@Composable
internal fun TrafficChart(
    points: List<TrafficPoint>,
    guide: Color,
    upload: Color,
    download: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val inset = 2.dp.toPx()
        if (size.width <= inset * 2 || size.height <= inset * 2) return@Canvas
        val left = inset
        val right = size.width - inset
        val bottom = size.height - inset
        val height = bottom - inset
        val step = (right - left) / (TRAFFIC_WINDOW_SAMPLES - 1)
        val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
        for (line in 0..5) {
            val y = bottom - height * line / 5f
            drawLine(guide, Offset(left, y), Offset(right, y), strokeWidth = .7.dp.toPx(),
                pathEffect = if (line == 0) null else dash)
        }
        if (points.isEmpty()) return@Canvas
        val peak = trafficPeak(points)
        val first = TRAFFIC_WINDOW_SAMPLES - points.size
        fun series(color: Color, rate: (TrafficPoint) -> Long) {
            val positions=points.mapIndexed { index, point ->
                Offset(left+(index+first)*step,bottom-height*trafficFraction(rate(point),peak))
            }
            val path=Path().apply {
                moveTo(positions.first().x,positions.first().y)
                positions.zipWithNext().forEach { (a,b) ->
                    val mid=(a.x+b.x)/2
                    cubicTo(mid,a.y,mid,b.y,b.x,b.y)
                }
            }
            if(positions.size>1) {
                val area=Path().apply {
                    addPath(path)
                    lineTo(positions.last().x,bottom)
                    lineTo(positions.first().x,bottom)
                    close()
                }
                drawPath(area,Brush.verticalGradient(listOf(color.copy(alpha=.30f),Color.Transparent)))
                drawPath(path,color.copy(alpha=.13f),style=Stroke(7.dp.toPx(),cap=StrokeCap.Round))
                drawPath(path,color,style=Stroke(1.8.dp.toPx(),cap=StrokeCap.Round))
            }
            val endpoint=positions.last()
            drawCircle(Brush.radialGradient(listOf(color.copy(alpha=.8f),Color.Transparent),endpoint,7.dp.toPx()),7.dp.toPx(),endpoint)
            drawCircle(color,2.5.dp.toPx(),endpoint)
            drawCircle(Color.White.copy(alpha=.9f),1.dp.toPx(),endpoint)
        }
        series(download, TrafficPoint::down)
        series(upload, TrafficPoint::up)
    }
}
