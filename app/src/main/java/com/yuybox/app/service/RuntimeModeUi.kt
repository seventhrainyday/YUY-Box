package com.yuybox.app.service

import com.yuybox.app.root.RootPhase
import com.yuybox.app.root.RootStatus
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.KernelEngine

/** Root owns its own state and telemetry; only presentation combines the two controllers. */
object RuntimeModeUi {
    fun connectionStatus(vpn: ConnectionStatus, root: RootStatus): ConnectionStatus = when (root.phase) {
        RootPhase.STOPPED -> vpn
        RootPhase.PROBING, RootPhase.BLOCKING, RootPhase.STARTING -> ConnectionStatus.STARTING
        RootPhase.RUNNING -> ConnectionStatus.STARTED
        RootPhase.STOPPING -> ConnectionStatus.STOPPING
        RootPhase.FAILED_UNOWNED -> if (vpn in setOf(ConnectionStatus.STARTED, ConnectionStatus.STARTING, ConnectionStatus.STOPPING)) vpn else ConnectionStatus.FAILED
        RootPhase.FAILED_BLOCKED -> ConnectionStatus.FAILED
    }

    fun connectedMode(vpn: ServiceMode, root: RootStatus): ServiceMode =
        if (root.blocksVpn) ServiceMode.entries.firstOrNull { it.isRoot && it.name == root.mode } ?: vpn else vpn

    /** A confirmed root session cannot borrow the previous VPN engine or telemetry. */
    fun rootMode(root: RootStatus): ServiceMode? =
        ServiceMode.entries.firstOrNull { it.isRoot && it.name == root.mode }

    fun rootEngine(root: RootStatus): KernelEngine? =
        if (root.blocksVpn) KernelEngine.entries.firstOrNull { it.name == root.engine } else null

    fun traffic(vpn: TrafficStats, root: RootStatus): TrafficStats = if (root.blocksVpn) TrafficStats() else vpn

    fun keepConnectingAfterStop(status: ConnectionStatus, connecting: Boolean, userStopped: Boolean): Boolean =
        status == ConnectionStatus.STOPPED && connecting && !userStopped

    fun label(mode: ServiceMode): String = when (mode) {
        ServiceMode.VPN -> "VPN Service"
        ServiceMode.PROXY_ONLY -> "SOCKS / HTTP"
        ServiceMode.ROOT_TPROXY -> "TPROXY (ROOT)"
        ServiceMode.ROOT_TUN -> "TUN (ROOT)"
        ServiceMode.ROOT_EBPF -> "eBPF (ROOT)"
        ServiceMode.ROOT_TUN2SOCKS -> "TUN2SOCKS (ROOT)"
        ServiceMode.ROOT_BPF2SOCKS -> "BPF2SOCKS (ROOT)"
        ServiceMode.ROOT_REDIRECT -> "REDIRECT (ROOT)"
    }
}
