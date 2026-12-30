package com.yuybox.app.ui.theme

import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private const val DAY = 24 * 60

internal data class SolarLocation(val latitude: Double, val longitude: Double) {
    init { require(latitude in -90.0..90.0 && longitude in -180.0..180.0) }

    companion object {
        /** Store city-scale coordinates only. East and north are positive. */
        fun parse(latitude: String, longitude: String): SolarLocation? {
            val lat = latitude.trim().toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
            val lon = longitude.trim().toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
            return SolarLocation((lat * 10).roundToInt() / 10.0, (lon * 10).roundToInt() / 10.0)
        }
    }
}

internal data class ThemeSchedule(
    val lightAt: Int = 7 * 60,
    val darkAt: Int = 19 * 60,
    val location: SolarLocation? = null,
) {
    init { require(lightAt in 0 until DAY && darkAt in 0 until DAY && lightAt != darkAt) }

    fun daylight(now: ZonedDateTime): Daylight {
        val point = location ?: return Daylight(lightAt, darkAt)
        // Noon uses today's offset even on the morning before a daylight saving change.
        val date = now.toLocalDate()
        val noonOffset = date.atTime(12, 0).atZone(now.zone).offset.totalSeconds / 60
        return solarDaylight(date, point, noonOffset)
    }
}

internal data class Daylight(val start: Int, val end: Int, val polarNight: Boolean? = null) {
    fun darkAt(minute: Int): Boolean = polarNight ?: when {
        start < end -> minute !in start until end
        else -> minute in end until start
    }
}

internal fun clockLabel(minute: Int): String = String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)

/** NOAA General Solar Position Calculations, fractional-year estimate at local noon.
 * 90.833 degrees includes atmospheric refraction and the Sun's apparent radius. */
private fun solarDaylight(date: LocalDate, point: SolarLocation, offset: Int): Daylight {
    val year = 2 * PI * (date.dayOfYear - 1) / date.lengthOfYear()
    val equation = 229.18 * (0.000075 + 0.001868 * cos(year) - 0.032077 * sin(year) -
        0.014615 * cos(2 * year) - 0.040849 * sin(2 * year))
    val declination = 0.006918 - 0.399912 * cos(year) + 0.070257 * sin(year) -
        0.006758 * cos(2 * year) + 0.000907 * sin(2 * year) -
        0.002697 * cos(3 * year) + 0.00148 * sin(3 * year)
    val lat = Math.toRadians(point.latitude)
    val hourCosine = (cos(Math.toRadians(90.833)) - sin(lat) * sin(declination)) / (cos(lat) * cos(declination))
    if (hourCosine !in -1.0..1.0) return Daylight(0, 0, polarNight = hourCosine > 1)
    val halfDay = 4 * Math.toDegrees(acos(hourCosine))
    val solarNoon = 720 + offset - 4 * point.longitude - equation
    val dawn = Math.floorMod((solarNoon - halfDay).roundToInt(), DAY)
    val dusk = Math.floorMod((solarNoon + halfDay).roundToInt(), DAY)
    return Daylight(dawn, dusk, if (dawn == dusk) halfDay < DAY / 4 else null)
}
