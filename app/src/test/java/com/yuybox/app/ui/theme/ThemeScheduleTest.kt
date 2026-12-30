package com.yuybox.app.ui.theme

import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class ThemeScheduleTest {
    private val winter = ZonedDateTime.parse("2026-12-21T13:01:00+08:00[Asia/Shanghai]")

    @Test fun exactBoundariesAndWrappingIntervals() {
        val day = ThemeSchedule().daylight(winter)
        assertTrue(day.darkAt(419))
        assertFalse(day.darkAt(420))
        assertFalse(day.darkAt(1139))
        assertTrue(day.darkAt(1140))
        val wrapped = ThemeSchedule(1200, 300).daylight(winter)
        assertFalse(wrapped.darkAt(0))
        assertTrue(wrapped.darkAt(300))
        assertFalse(wrapped.darkAt(1200))
        assertEquals("00:02", clockLabel(2))
        assertEquals("23:59", clockLabel(1439))
        assertThrows(IllegalArgumentException::class.java) { ThemeSchedule(100, 100) }
        assertThrows(IllegalArgumentException::class.java) { ThemeSchedule(-1, 1440) }
    }

    @Test fun sunsetUsesDateCoordinatesAndLocalTimeZone() {
        val schedule = ThemeSchedule(location = SolarLocation(39.9, 116.4))
        val december = schedule.daylight(winter)
        val june = schedule.daylight(winter.minusMonths(6))
        assertTrue(december.start in 443..460 && december.end in 1001..1020)
        assertTrue(june.start in 275..293 && june.end in 1177..1195)
        assertTrue(december.darkAt(18 * 60))
        assertFalse(june.darkAt(18 * 60))
        assertEquals(december.end - 480, schedule.daylight(winter.withZoneSameInstant(java.time.ZoneOffset.UTC)).end)
    }

    @Test fun polarConditionsAndCoordinateValidation() {
        val arctic = ThemeSchedule(location = SolarLocation(80.0, 5.0))
        assertTrue(arctic.daylight(winter).darkAt(720))
        assertFalse(arctic.daylight(winter.minusMonths(6)).darkAt(0))
        assertNull(SolarLocation.parse("NaN", "-180"))
        assertNull(SolarLocation.parse("91", "0"))
        assertNull(SolarLocation.parse("0", "-180.1"))
        assertEquals(SolarLocation(-22.9, -43.2), SolarLocation.parse(" -22.91 ", "-43.21"))
    }
}
