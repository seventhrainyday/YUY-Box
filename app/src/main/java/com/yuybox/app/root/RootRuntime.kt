package com.yuybox.app.root

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** Separate from ServiceState: never present root telemetry as VPN telemetry. */
object RootRuntime {
    val status = MutableStateFlow(RootStatus())
    fun directory(context: Context) = File(context.filesDir, "root-tproxy")
    fun hasResidual(context: Context): Boolean = File(directory(context), "claimed").exists() || File(directory(context), "owned").exists()
    fun blocksVpn(context: Context): Boolean = hasResidual(context) || status.value.blocksVpn
    fun restore(context: Context) {
        if (hasResidual(context) && !status.value.blocksVpn) status.value = RootStatus(RootPhase.FAILED_BLOCKED)
    }
    fun dispatch(context: Context, action: String) {
        restore(context)
        ContextCompat.startForegroundService(context, Intent(context, RootTproxyService::class.java).setAction(action))
    }
}
