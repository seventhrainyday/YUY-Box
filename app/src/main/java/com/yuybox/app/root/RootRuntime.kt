package com.yuybox.app.root

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.yuybox.core.config.root.RootError
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** Separate from ServiceState: never present root telemetry as VPN telemetry. */
object RootRuntime {
    internal val commands = RootCommandGate()
    val status = MutableStateFlow(RootStatus())
    fun directory(context: Context) = File(context.filesDir, "root-tproxy")
    internal val ownershipMarkers = listOf(
        "claimed", "owned", "probe.owned", "network.state", "network.state.next",
        "bpf.state", "core.pid", "bridge.pid", "supervisor.pid",
    )
    fun hasResidual(context: Context): Boolean = ownershipMarkers.any { File(directory(context), it).exists() }
    fun hasNetworkOwnership(context: Context): Boolean = ownershipMarkers.any {
        it != "probe.owned" && File(directory(context), it).exists()
    }
    fun blocksVpn(context: Context): Boolean = hasResidual(context) || status.value.blocksVpn
    fun restore(context: Context) {
        if (hasResidual(context) && !status.value.blocksVpn) {
            if (!hasNetworkOwnership(context)) {
                status.value = status.value.copy(phase = RootPhase.FAILED_UNOWNED,
                    error = status.value.error ?: RootError.ROOT_PROBE_CLEANUP_FAILED, probePassed = false)
                return
            }
            val metadata = runCatching { File(directory(context), "session.meta").takeIf { it.length() <= 128 }?.readLines() }.getOrNull().orEmpty()
            val mode = metadata.getOrNull(0)?.takeIf { name -> com.yuybox.core.model.ServiceMode.entries.any { it.isRoot && it.name == name } }.orEmpty()
            val engine = metadata.getOrNull(1)?.takeIf { name -> com.yuybox.core.model.KernelEngine.entries.any { it.name == name } }.orEmpty()
            status.value = RootStatus(RootPhase.FAILED_BLOCKED, error = status.value.error, mode = mode, engine = engine)
        }
    }
    internal fun serviceDestroyed(context: Context) {
        if (hasNetworkOwnership(context)) {
            // A lost controller cannot remove a persistent session's firewall responsibility.
            File(directory(context), "heartbeat").delete()
            status.value = status.value.copy(phase = RootPhase.FAILED_BLOCKED,
                error = status.value.error ?: RootError.ROOT_PROCESS_DIED, probePassed = false)
        } else if (hasResidual(context)) {
            // Unattached probe chains never prove interception; keep the original diagnostic.
            status.value = status.value.copy(phase = RootPhase.FAILED_UNOWNED,
                error = status.value.error ?: RootError.ROOT_PROBE_CLEANUP_FAILED, probePassed = false)
        }
    }
    fun dispatch(context: Context, action: String, userInitiated: Boolean = true, automaticRestore: Boolean = false) {
        restore(context)
        if (action == RootTproxyService.START && automaticRestore && com.yuybox.app.system.ProcessRestart.hasUserStopMarker(context)) return
        if (action == RootTproxyService.START && !commands.start(userInitiated, automaticRestore)) return
        if (action == RootTproxyService.STOP) commands.stop()
        if (action == RootTproxyService.STOP) com.yuybox.app.system.ProcessRestart.recordUserStop(context)
        if (action == RootTproxyService.STOP) status.value = RootStatus(RootPhase.STOPPING)
        if (action == RootTproxyService.START && !hasResidual(context)) status.value = RootStatus(RootPhase.PROBING)
        try { ContextCompat.startForegroundService(context, Intent(context, RootTproxyService::class.java).setAction(action).putExtra(RootTproxyService.USER_INITIATED, userInitiated)) }
        catch (failure: Exception) {
            status.value = status.value.copy(phase = if (hasNetworkOwnership(context)) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED,
                probePassed = false)
            throw failure
        }
    }
}
