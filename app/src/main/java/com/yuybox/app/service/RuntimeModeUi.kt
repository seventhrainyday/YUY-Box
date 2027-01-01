package com.yuybox.app.service

import com.yuybox.app.root.RootPhase
import com.yuybox.app.root.RootStatus
import com.yuybox.core.model.ServiceMode

/** Root owns its own state and telemetry; only presentation combines the two controllers. */
object RuntimeModeUi {
    fun connectionStatus(vpn: ConnectionStatus, root: RootStatus): ConnectionStatus = when (root.phase) {
        RootPhase.STOPPED -> vpn
        RootPhase.PROBING, RootPhase.BLOCKING, RootPhase.STARTING -> ConnectionStatus.STARTING
        RootPhase.RUNNING -> ConnectionStatus.STARTED
        RootPhase.STOPPING -> ConnectionStatus.STOPPING
        RootPhase.FAILED_UNOWNED, RootPhase.FAILED_BLOCKED -> ConnectionStatus.FAILED
    }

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
