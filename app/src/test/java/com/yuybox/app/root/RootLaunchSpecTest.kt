package com.yuybox.app.root

import com.yuybox.core.config.root.RootError
import com.yuybox.core.config.root.RootFailure
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ServiceMode
import org.junit.Assert.*
import org.junit.Test

class RootLaunchSpecTest {
    @Test fun allSeventeenSupportedSelectionsChooseTheirOwnCoreAndRequiredHelpers() {
        var supported = 0
        for (mode in ServiceMode.entries.filter { it.isRoot }) for (engine in KernelEngine.entries) {
            if (mode == ServiceMode.ROOT_EBPF && engine == KernelEngine.XRAY) continue
            val spec = RootLaunchSpec(mode, engine)
            assertEquals(when (engine) {
                KernelEngine.SING_BOX -> "libyuyroot.so"
                KernelEngine.MIHOMO -> "libyuyroot_mihomo.so"
                KernelEngine.XRAY -> "libyuyroot_xray.so"
            }, spec.coreName)
            val bridge = mode in setOf(ServiceMode.ROOT_TUN2SOCKS, ServiceMode.ROOT_BPF2SOCKS) ||
                (mode == ServiceMode.ROOT_TUN && engine == KernelEngine.XRAY)
            val bpf = mode in setOf(ServiceMode.ROOT_EBPF, ServiceMode.ROOT_BPF2SOCKS)
            assertEquals(bridge, spec.bridge)
            assertEquals(bpf, spec.bpf)
            assertEquals(1 + (if (bridge) 1 else 0) + (if (bpf) 1 else 0), spec.requiredExecutables.size)
            assertEquals(bridge, RootLaunchSpec.BRIDGE_NAME in spec.requiredExecutables)
            assertEquals(bpf, RootLaunchSpec.BPF_NAME in spec.requiredExecutables)
            assertEquals(if (engine == KernelEngine.MIHOMO) "config.yaml" else "config.json", spec.configName)
            supported++
        }
        assertEquals(17, supported)
    }

    @Test fun unsupportedSelectionsFailWithoutChoosingAnotherBackend() {
        val invalid = listOf(
            ServiceMode.ROOT_EBPF to RootError.ROOT_ENGINE_UNSUPPORTED,
            ServiceMode.VPN to RootError.ROOT_MODE_UNSUPPORTED,
            ServiceMode.PROXY_ONLY to RootError.ROOT_MODE_UNSUPPORTED,
        )
        for ((mode, error) in invalid) {
            val failure = runCatching { RootLaunchSpec(mode, KernelEngine.XRAY) }.exceptionOrNull()
            assertEquals(error, (failure as? RootFailure)?.code)
        }
    }

    @Test fun bridgeUsesTheSessionMtuAndThePrivateSocksListener() {
        val spec = RootLaunchSpec(ServiceMode.ROOT_TUN, KernelEngine.XRAY, 9000)
        assertTrue(spec.bridgeConfig.contains("mtu: 9000"))
        assertTrue(spec.bridgeConfig.contains("name: yuyrtun"))
        assertTrue(spec.bridgeConfig.contains("address: 127.0.0.1"))
        assertTrue(spec.bridgeConfig.contains("port: 12380"))
        assertTrue(spec.bridgeConfig.contains("udp: 'udp'"))
        assertEquals(RootError.ROOT_CONFIG_INVALID,
            (runCatching { spec.copy(mtu = 1279) }.exceptionOrNull() as? RootFailure)?.code)
    }
}
