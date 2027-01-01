package com.yuybox.app.root

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** Separate from ServiceState: never present root telemetry as VPN telemetry. */
object RootRuntime {
    internal val commands = RootCommandGate()
    val status = MutableStateFlow(RootStatus())
    fun directory(context: Context) = File(context.filesDir, "root-tproxy")
    fun hasResidual(context: Context): Boolean = listOf("claimed", "owned", "probe.owned", "bpf.state").any { File(directory(context), it).exists() }
    fun blocksVpn(context: Context): Boolean = hasResidual(context) || status.value.blocksVpn
    fun restore(context: Context) {
        if (hasResidual(context) && !status.value.blocksVpn) {
            val metadata = runCatching { File(directory(context), "session.meta").takeIf { it.length() <= 128 }?.readLines() }.getOrNull().orEmpty()
            val mode = metadata.getOrNull(0)?.takeIf { name -> com.yuybox.core.model.ServiceMode.entries.any { it.isRoot && it.name == name } }.orEmpty()
            val engine = metadata.getOrNull(1)?.takeIf { name -> com.yuybox.core.model.KernelEngine.entries.any { it.name == name } }.orEmpty()
            status.value = RootStatus(RootPhase.FAILED_BLOCKED, mode = mode, engine = engine)
        }
    }
    fun dispatch(context: Context, action: String, userInitiated: Boolean = true) {
        restore(context)
        if (action == RootTproxyService.START && !commands.start(userInitiated)) return
        if (action == RootTproxyService.STOP) commands.stop()
        if (action == RootTproxyService.STOP) status.value = RootStatus(RootPhase.STOPPING)
        if (action == RootTproxyService.START && !hasResidual(context)) status.value = RootStatus(RootPhase.PROBING)
        try { ContextCompat.startForegroundService(context, Intent(context, RootTproxyService::class.java).setAction(action).putExtra(RootTproxyService.USER_INITIATED, userInitiated)) }
        catch (failure: Exception) {
            status.value = RootStatus(if (hasResidual(context)) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED)
            throw failure
        }
    }
}
