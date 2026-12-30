package com.yuybox.app.ui.screens

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.core.config.LogRedactor

internal fun dashboardMotionAllowed(
    status: ConnectionStatus,
    interactive: Boolean,
    powerSave: Boolean,
    animationsEnabled: Boolean,
): Boolean = status == ConnectionStatus.STARTED && interactive && !powerSave && animationsEnabled

/** One observer shared by both effects. No timer or broadcast receiver survives a paused dashboard. */
@Composable
internal fun dashboardMotionEnabled(status: ConnectionStatus): Boolean {
    if (status != ConnectionStatus.STARTED) return false
    val context = LocalContext.current
    var enabled by remember(context) { mutableStateOf(false) }
    LifecycleResumeEffect(context) {
        val power = context.getSystemService(PowerManager::class.java)
        fun refresh(screenOff: Boolean = false) {
            enabled = dashboardMotionAllowed(
                status = status,
                interactive = !screenOff && power?.isInteractive == true,
                powerSave = power?.isPowerSaveMode != false,
                animationsEnabled = ValueAnimator.areAnimatorsEnabled(),
            )
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                refresh(screenOff = intent.action == Intent.ACTION_SCREEN_OFF)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        val observing = try {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        } catch (_: SecurityException) {
            Log.w("DashboardMotion", LogRedactor.redact("Power state broadcasts unavailable, keeping dashboard static"))
            false
        }
        if (observing) refresh()
        onPauseOrDispose {
            enabled = false
            if (observing) context.unregisterReceiver(receiver)
        }
    }
    // A notification shade or another focused window can leave this activity resumed.
    return enabled && LocalWindowInfo.current.isWindowFocused
}
