package com.yuybox.app.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class TrafficPoint(val up: Long, val down: Long)

internal const val TRAFFIC_WINDOW_SAMPLES = 30
private const val SWEEP_FRACTION = .16f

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

/** Only measured, non-idle paths can carry a highlight. */
internal fun trafficHasMotion(points: List<TrafficPoint>, rate: (TrafficPoint) -> Long): Boolean =
    points.size > 1 && points.any { rate(it) > 0L }

/** Both directions use the same linear scale. */
@Composable
internal fun TrafficChart(
    points: List<TrafficPoint>,
    guide: Color,
    upload: Color,
    download: Color,
    modifier: Modifier = Modifier,
    animate: Boolean = false,
) {
    val sweep = if (animate && (trafficHasMotion(points, TrafficPoint::up) || trafficHasMotion(points, TrafficPoint::down))) {
        rememberInfiniteTransition(label = "traffic").animateFloat(
            initialValue = 0f, targetValue = 1f + SWEEP_FRACTION,
            animationSpec = infiniteRepeatable(tween(3000, easing = LinearEasing)), label = "sweep",
        )
    } else null
    // Rebuild the paths only when data or layout changes. Read animation state during draw only.
    Spacer(modifier.drawWithCache {
        val inset = 2.dp.toPx()
        if (size.width <= inset * 2 || size.height <= inset * 2) return@drawWithCache onDrawBehind {}
        val left = inset
        val right = size.width - inset
        val bottom = size.height - inset
        val height = bottom - inset
        val step = (right - left) / (TRAFFIC_WINDOW_SAMPLES - 1)
        val dash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
        val peak = trafficPeak(points)
        val first = TRAFFIC_WINDOW_SAMPLES - points.size
        val line = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round)
        val glow = Stroke(7.dp.toPx(), cap = StrokeCap.Round)
        fun series(color: Color, rate: (TrafficPoint) -> Long): DrawScope.() -> Unit {
            if (points.isEmpty()) return {}
            val positions = points.mapIndexed { index, point ->
                Offset(left + (index + first) * step, bottom - height * trafficFraction(rate(point), peak))
            }
            val path = Path().apply {
                moveTo(positions.first().x, positions.first().y)
                positions.zipWithNext().forEach { (a, b) ->
                    val mid = (a.x + b.x) / 2
                    cubicTo(mid, a.y, mid, b.y, b.x, b.y)
                }
            }
            val endpoint = positions.last()
            val area = Path().apply {
                addPath(path)
                lineTo(endpoint.x, bottom)
                lineTo(positions.first().x, bottom)
                close()
            }
            val fill = Brush.verticalGradient(listOf(color.copy(alpha = .30f), Color.Transparent))
            val radius = 7.dp.toPx()
            val halo = Brush.radialGradient(listOf(color.copy(alpha = .8f), Color.Transparent), endpoint, radius)
            val measure = if (sweep != null && trafficHasMotion(points, rate)) {
                PathMeasure().apply { setPath(path, false) }
            } else null
            val segment = Path()
            return {
                if (positions.size > 1) {
                    drawPath(area, fill)
                    drawPath(path, color.copy(alpha = .13f), style = glow)
                    drawPath(path, color, style = line)
                }
                if (measure != null && sweep != null) {
                    // Trace a short section of the *existing* curve. Never move the measured endpoint.
                    val end = sweep.value
                    segment.reset()
                    if (measure.getSegment((end - SWEEP_FRACTION).coerceAtLeast(0f) * measure.length,
                            end.coerceAtMost(1f) * measure.length, segment, true)) {
                        drawPath(segment, color.copy(alpha = .32f), style = glow)
                        drawPath(segment, Color.White.copy(alpha = .44f), style = line)
                    }
                }
                drawCircle(halo, radius, endpoint)
                drawCircle(color, 2.5.dp.toPx(), endpoint)
                drawCircle(Color.White.copy(alpha = .9f), 1.dp.toPx(), endpoint)
            }
        }
        val down = series(download, TrafficPoint::down)
        val up = series(upload, TrafficPoint::up)
        onDrawBehind {
            for (index in 0..5) {
                val y = bottom - height * index / 5f
                drawLine(guide, Offset(left, y), Offset(right, y), strokeWidth = .7.dp.toPx(),
                    pathEffect = if (index == 0) null else dash)
            }
            down()
            up()
        }
    })
}
