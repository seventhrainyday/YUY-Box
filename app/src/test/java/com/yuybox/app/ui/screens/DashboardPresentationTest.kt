package com.yuybox.app.ui.screens

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ThemeMode
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.DarkColors
import com.yuybox.app.ui.theme.LightColors
import com.yuybox.app.ui.theme.AppearancePalette
import com.yuybox.app.ui.theme.contrastRatio
import com.yuybox.app.ui.theme.customAccents
import com.yuybox.app.ui.theme.withAccents
import com.yuybox.app.ui.theme.presetColorScheme
import androidx.compose.ui.graphics.Color
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.*
import org.junit.Test

class DashboardPresentationTest {
    @Test fun fullBuildIdentitySharesTheAvailableHeightWithTheChart() {
        val oldBudget = 50 + dashboardChartHeight(740, 50)
        assertEquals(oldBudget, 72 + dashboardChartHeight(740, 72))
        assertEquals(40, dashboardChartHeight(480, 110))
    }

    @Test fun motionRequiresALiveSessionAnInteractiveDeviceAndFullPower() {
        val started = ConnectionStatus.STARTED
        assertTrue(dashboardMotionAllowed(started, interactive = true, powerSave = false, animationsEnabled = true))
        for (status in ConnectionStatus.entries.filterNot { it == started }) {
            assertFalse(status.name, dashboardMotionAllowed(status, true, false, true))
        }
        assertFalse(dashboardMotionAllowed(started, interactive = false, powerSave = false, animationsEnabled = true))
        assertFalse(dashboardMotionAllowed(started, interactive = true, powerSave = true, animationsEnabled = true))
        assertFalse(dashboardMotionAllowed(started, interactive = true, powerSave = false, animationsEnabled = false))
    }

    @Test fun userAccentReachesBothTrafficDirectionsWithoutWashingOutSegmentLabels() {
        for (palette in AppearancePalette.entries) for (dark in listOf(false, true)) {
            for (accent in listOf(Color.White, Color.Black, Color.Yellow, Color.Blue, Color.Red)) {
                val scheme = presetColorScheme(palette, dark).withAccents(palette, dark, customAccents(accent))
                assertEquals(scheme.primary, TrafficColors(scheme).download)
                assertEquals(scheme.tertiary, TrafficColors(scheme).upload)
                for (color in dashboardSegmentFill(scheme, dark)) {
                    assertTrue("$palette dark=$dark accent=$accent", contrastRatio(Color.White, color) >= 4.5f)
                }
            }
        }
    }

    @Test fun selectedControlsKeepWhiteLabelsReadableAcrossAllPresets() {
        for (palette in AppearancePalette.entries) for (dark in listOf(false, true)) {
            val scheme = presetColorScheme(palette, dark)
            for (color in dashboardSegmentFill(scheme, dark)) {
                assertTrue("$palette dark=$dark", contrastRatio(Color.White, color) >= 4.5f)
            }
        }
    }

    @Test fun chartLeavesRoomForPowerAndStopsGrowingOnTablets() {
        assertEquals(40, dashboardChartHeight(530))
        assertEquals(40, dashboardChartHeight(670))
        assertEquals(71, dashboardChartHeight(726))
        assertEquals(94, dashboardChartHeight(1100))
    }

    @Test fun nodeMetadataRequiresTheSameRouteAndSession() {
        assertTrue(dashboardShowsNode(false, false, true, false, "a", "a"))
        assertFalse(dashboardShowsNode(false, false, true, true, "a", "a"))
        assertFalse(dashboardShowsNode(false, false, true, false, "b", "a"))
        assertFalse(dashboardShowsNode(true, false, false, false, "a", ""))
        assertFalse(dashboardShowsNode(false, true, false, false, "a", ""))
        assertEquals("直连", dashboardNodeLabel("direct", "直连", "阻断"))
        assertEquals("direct-1", dashboardNodeLabel("direct-1", "直连", "阻断"))
    }

    @Test fun onlyTheRunningSingBoxVpnIncludesTheHostProbe() {
        val ui = UiState(serviceStatus = com.yuybox.app.service.ConnectionStatus.STARTED,
            settings = AppSettings(defaultEngine = KernelEngine.XRAY))
        for (running in KernelEngine.entries) {
            assertEquals(running == KernelEngine.SING_BOX, dashboardProbeUsesVpn(ui, running))
            assertFalse(dashboardProbeUsesVpn(ui.copy(connectedServiceMode = "PROXY_ONLY"), running))
            assertFalse(dashboardProbeUsesVpn(UiState(), running))
        }
    }

    @Test fun liveEngineWinsOverProfileOverrideAndDefault() {
        val ui = UiState(settings = AppSettings(defaultEngine = KernelEngine.MIHOMO, selectedProfileId = "a"))
        assertEquals(KernelEngine.MIHOMO, dashboardEngine(ui, null))
        val selected = ui.copy(profiles = listOf(ProxyProfile("a", "vmess", engineOverride = KernelEngine.XRAY)))
        assertEquals(KernelEngine.XRAY, dashboardEngine(selected, null))
        assertEquals(KernelEngine.SING_BOX, dashboardEngine(selected, KernelEngine.SING_BOX))
    }

    @Test fun rootDashboardUsesItsConfirmedEngineWithoutBorrowingVpnState() {
        val ui = UiState(settings = AppSettings(defaultEngine = KernelEngine.MIHOMO),
            rootStatus = com.yuybox.app.root.RootStatus(com.yuybox.app.root.RootPhase.RUNNING, engine = "XRAY"))
        assertEquals(KernelEngine.XRAY, dashboardEngine(ui, KernelEngine.SING_BOX))
        val unknown = ui.copy(rootStatus = com.yuybox.app.root.RootStatus(com.yuybox.app.root.RootPhase.FAILED_BLOCKED))
        assertEquals(KernelEngine.MIHOMO, dashboardEngine(unknown, KernelEngine.SING_BOX))
    }

    @Test fun directionsUseTheSamePaletteAsTheGraph() {
        for (scheme in listOf(DarkColors, LightColors)) {
            assertEquals(scheme.primary, TrafficColors(scheme).download)
            assertEquals(scheme.tertiary, TrafficColors(scheme).upload)
        }
    }

    @Test fun uptimeRequiresAnActiveServiceAndAValidClock() {
        assertEquals("—", dashboardUptime(false, 1000, 5000))
        assertEquals("—", dashboardUptime(true, 0, 5000))
        assertEquals("—", dashboardUptime(true, 6000, 5000))
        assertEquals("00:04", dashboardUptime(true, 1000, 5000))
        assertEquals("1:00:00", dashboardUptime(true, 1000, 3601000))
    }
    @Test fun freshInstallUsesDarkNeonWithoutDynamicColorOverridingIt() {
        assertEquals(ThemeMode.DARK, AppSettings().themeMode)
        assertFalse(AppSettings().dynamicColor)
    }
}
