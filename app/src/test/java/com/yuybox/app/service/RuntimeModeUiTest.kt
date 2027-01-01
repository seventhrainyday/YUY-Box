package com.yuybox.app.service

import com.yuybox.app.root.RootPhase
import com.yuybox.app.root.RootStatus
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ServiceMode
import org.junit.Assert.*
import org.junit.Test

class RuntimeModeUiTest {
    @Test fun everyRootModeDisplaysTheAppliedSelection() {
        for (mode in ServiceMode.entries.filter { it.isRoot }) {
            val root = RootStatus(RootPhase.RUNNING, mode = mode.name, engine = "XRAY")
            assertEquals(ConnectionStatus.STARTED, RuntimeModeUi.connectionStatus(ConnectionStatus.STOPPED, root))
            assertEquals(mode, RuntimeModeUi.connectedMode(ServiceMode.VPN, root))
            assertEquals(mode, RuntimeModeUi.rootMode(root))
            assertEquals(KernelEngine.XRAY, RuntimeModeUi.rootEngine(root))
            assertTrue(RuntimeModeUi.label(mode).contains("ROOT"))
        }
    }

    @Test fun rootNeverUsesPreviousVpnTrafficOrEngine() {
        val traffic = TrafficStats(uploadTotal = 1234, available = true)
        for (phase in RootPhase.entries) {
            val root = RootStatus(phase, engine = "MIHOMO")
            if (root.blocksVpn) {
                assertFalse(RuntimeModeUi.traffic(traffic, root).available)
                assertEquals(0L, RuntimeModeUi.traffic(traffic, root).uploadTotal)
                assertEquals(KernelEngine.MIHOMO, RuntimeModeUi.rootEngine(root))
            } else {
                assertSame(traffic, RuntimeModeUi.traffic(traffic, root))
                assertNull(RuntimeModeUi.rootEngine(root))
            }
        }
        assertNull(RuntimeModeUi.rootEngine(RootStatus(RootPhase.FAILED_BLOCKED)))
    }

    @Test fun unsuccessfulUnclaimedRootRequestKeepsAnExistingVpnVisible() {
        val root = RootStatus(RootPhase.FAILED_UNOWNED)
        assertEquals(ConnectionStatus.STARTED, RuntimeModeUi.connectionStatus(ConnectionStatus.STARTED, root))
        assertEquals(ConnectionStatus.FAILED, RuntimeModeUi.connectionStatus(ConnectionStatus.STOPPED, root))
        assertEquals(ServiceMode.VPN, RuntimeModeUi.connectedMode(ServiceMode.VPN, root))
    }
}
