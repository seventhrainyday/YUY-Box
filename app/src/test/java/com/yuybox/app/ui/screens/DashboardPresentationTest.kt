package com.yuybox.app.ui.screens

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ThemeMode
import org.junit.Assert.*
import org.junit.Test

class DashboardPresentationTest {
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
