package com.yuybox.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficChartTest {
    @Test
    fun `history keeps only the newest samples and clamps negative rates`() {
        val history = (1L..40L).fold(emptyList<TrafficPoint>()) { points, rate ->
            appendTrafficPoint(points, rate, -rate)
        }
        assertEquals(TRAFFIC_WINDOW_SAMPLES, history.size)
        assertEquals(TrafficPoint(11, 0), history.first())
        assertEquals(TrafficPoint(40, 0), history.last())
    }

    @Test
    fun `both directions use the same nonnegative scale even for empty or very large samples`() {
        val points = listOf(TrafficPoint(500, 40), TrafficPoint(30, 1_000))
        val peak = trafficPeak(points)
        assertEquals(1_000L, peak)
        assertEquals(0.5f, trafficFraction(500, peak), 0f)
        assertEquals(1f, trafficFraction(1_000, peak), 0f)
        assertEquals(0L, trafficPeak(emptyList()))
        assertEquals(0f, trafficFraction(0, 0), 0f)
        assertEquals(1f, trafficFraction(Long.MAX_VALUE, Long.MAX_VALUE), 0f)
    }
}
