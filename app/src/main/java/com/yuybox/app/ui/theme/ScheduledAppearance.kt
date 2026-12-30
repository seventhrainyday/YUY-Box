package com.yuybox.app.ui.theme

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.time.ZonedDateTime

internal val LocalSchedule = staticCompositionLocalOf<ScheduleState> { error("Missing theme schedule") }

/** The city and clock settings stay on this device alongside the wallpaper. */
internal class ScheduleState(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("yuybox_appearance", Context.MODE_PRIVATE)
    var schedule by mutableStateOf(ThemeSchedule(
        prefs.getInt("lightMinute", 420), prefs.getInt("darkMinute", 1140),
        SolarLocation.parse(prefs.getString("cityLat", null).orEmpty(), prefs.getString("cityLon", null).orEmpty()),
    ))
        private set
    var daylight by mutableStateOf(schedule.daylight(ZonedDateTime.now()))
        private set

    fun set(next: ThemeSchedule) {
        schedule = next
        prefs.edit().putInt("lightMinute", next.lightAt).putInt("darkMinute", next.darkAt)
            .putString("cityLat", next.location?.latitude?.toString())
            .putString("cityLon", next.location?.longitude?.toString()).apply()
    }

    @Composable
    fun isDark(): Boolean {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var now by remember { mutableStateOf(ZonedDateTime.now()) }
        // An immediate refresh on resume handles time zone and clock changes while away.
        LaunchedEffect(lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    now = ZonedDateTime.now()
                    delay(60_000L - (now.second * 1_000L + now.nano / 1_000_000L))
                }
            }
        }
        val today = schedule.daylight(now)
        androidx.compose.runtime.SideEffect { daylight = today }
        return today.darkAt(now.hour * 60 + now.minute)
    }
}
