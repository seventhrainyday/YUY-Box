package com.yuybox.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

internal data class TrafficPoint(val up: Long, val down: Long)

internal const val TRAFFIC_WINDOW_SAMPLES = 30

internal fun appendTrafficPoint(history: List<TrafficPoint>, up: Long, down: Long): List<TrafficPoint> =
    history.takeLast(TRAFFIC_WINDOW_SAMPLES - 1) + TrafficPoint(up.coerceAtLeast(0L), down.coerceAtLeast(0L))

internal fun trafficPeak(points: List<TrafficPoint>): Long = points.maxOfOrNull { maxOf(it.up, it.down) } ?: 0L

internal fun trafficFraction(rate: Long, peak: Long): Float =
    if (peak <= 0L) 0f else (rate.coerceIn(0L, peak).toDouble() / peak.toDouble()).toFloat()

/** Both directions use the same linear scale. Dashes distinguish upload without relying on hue. */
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
        for (fraction in listOf(0f, 0.5f, 1f)) {
            val y = bottom - height * fraction
            drawLine(guide, Offset(left, y), Offset(right, y), strokeWidth = 1.dp.toPx())
        }
        if (points.isEmpty()) return@Canvas
        val peak = trafficPeak(points)
        val first = TRAFFIC_WINDOW_SAMPLES - points.size
        fun series(color: Color, dashed: Boolean, rate: (TrafficPoint) -> Long) {
            val path = Path()
            points.forEachIndexed { index, point ->
                val x = left + (index + first) * step
                val y = bottom - height * trafficFraction(rate(point), peak)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            if (points.size == 1) {
                drawCircle(color, radius = if (dashed) 1.dp.toPx() else inset,
                    center = Offset(right, bottom - height * trafficFraction(rate(points.single()), peak)))
            } else {
                drawPath(path, color, style = Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round,
                    pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 5.dp.toPx())) else null,
                ))
            }
        }
        series(download, dashed = false, TrafficPoint::down)
        series(upload, dashed = true, TrafficPoint::up)
    }
}
