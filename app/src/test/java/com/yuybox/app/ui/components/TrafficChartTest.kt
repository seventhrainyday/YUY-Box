package com.yuybox.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrafficChartTest {
    @Test fun highlightsOnlyFollowExistingPathsWithMeasuredTrafficInThatDirection() {
        val idle = TrafficPoint(0, 0)
        val download = TrafficPoint(0, 12)
        assertFalse(trafficHasMotion(emptyList(), TrafficPoint::down))
        assertFalse(trafficHasMotion(listOf(download), TrafficPoint::down))
        assertFalse(trafficHasMotion(listOf(idle, idle), TrafficPoint::down))
        assertFalse(trafficHasMotion(listOf(idle, download), TrafficPoint::up))
        assertTrue(trafficHasMotion(listOf(idle, download), TrafficPoint::down))
        assertTrue(trafficHasMotion(listOf(TrafficPoint(Long.MAX_VALUE, 0), idle), TrafficPoint::up))
    }

    @Test fun trendsUseOnlyAdjacentSamplesAndNeverExtrapolateFromMissingOrZeroRates() {
        val baseline = TrafficPoint(200, 100)
        val points = listOf(TrafficPoint(1, 1), baseline, TrafficPoint(150, 112))
        assertNull(trafficChange(emptyList(), TrafficPoint::up))
        assertNull(trafficChange(listOf(baseline), TrafficPoint::down))
        assertNull(trafficChange(listOf(TrafficPoint(0, 1), baseline), TrafficPoint::up))
        assertEquals("↓ 25%", trafficChange(points, TrafficPoint::up))
        assertEquals("↑ 12%", trafficChange(points, TrafficPoint::down))
        assertEquals("0%", trafficChange(listOf(baseline, baseline), TrafficPoint::down))
        assertEquals("↓ 100%", trafficChange(points + TrafficPoint(0, 0), TrafficPoint::up))
        assertEquals("↑ ≥1000%", trafficChange(points + TrafficPoint(Long.MAX_VALUE, 0), TrafficPoint::up))
        assertEquals("↓ <1%", trafficChange(listOf(baseline, TrafficPoint(199, 0)), TrafficPoint::up))
    }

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
