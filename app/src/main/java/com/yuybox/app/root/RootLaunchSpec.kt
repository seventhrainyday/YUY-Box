package com.yuybox.app.root

import com.yuybox.core.config.root.RootPolicy
import com.yuybox.core.config.root.RootError
import com.yuybox.core.config.root.RootFailure
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ServiceMode

/** The selected backend is explicit; an unavailable executable never selects another backend. */
internal data class RootLaunchSpec(val mode: ServiceMode, val engine: KernelEngine, val mtu: Int = 1500) {
    init {
        if (!mode.isRoot) throw RootFailure(RootError.ROOT_MODE_UNSUPPORTED)
        if (mode == ServiceMode.ROOT_EBPF && engine == KernelEngine.XRAY) {
            throw RootFailure(RootError.ROOT_ENGINE_UNSUPPORTED)
        }
        if (mtu !in 1280..65535) throw RootFailure(RootError.ROOT_CONFIG_INVALID)
    }
    val coreName: String get() = when (engine) {
        KernelEngine.SING_BOX -> "libyuyroot.so"
        KernelEngine.MIHOMO -> "libyuyroot_mihomo.so"
        KernelEngine.XRAY -> "libyuyroot_xray.so"
    }
    val configName: String get() = "config." + RootPolicy.extension(engine)
    val bridge: Boolean get() = RootPolicy.usesBridge(mode, engine)
    val bpf: Boolean get() = mode == ServiceMode.ROOT_EBPF || mode == ServiceMode.ROOT_BPF2SOCKS
    val requiredExecutables: List<String> get() = buildList {
        add(coreName)
        if (bridge) add(BRIDGE_NAME)
        if (bpf) add(BPF_NAME)
    }
    /** The bridge owns its TUN and talks only to the private root SOCKS listener. */
    val bridgeConfig: String get() = """
            tunnel:
              name: yuyrtun
              mtu: $mtu
              ipv4: 172.19.0.1
              multi-queue: false
            socks5:
              address: 127.0.0.1
              port: 12380
              udp: 'udp'
            misc:
              log-file: '/dev/null'
              log-level: error
        """.trimIndent() + "\n"
    companion object {
        const val BRIDGE_NAME = "libyuyroot_bridge.so"
        const val BPF_NAME = "libyuyroot_bpf.so"
        const val BRIDGE_CONFIG_NAME = "bridge.yaml"
    }
}
