package com.yuybox.app.logging

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.LogLevel
import com.yuybox.core.model.RouteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSettingsLogTest {
    @Test
    fun activeLogLevelIsRecordedSoPersistedDebugPreferencesAreVisible() {
        assertTrue(SessionSettingsLog.describe(AppSettings()).contains("logLevel=info"))
        assertTrue(SessionSettingsLog.describe(AppSettings(logLevel = LogLevel.DEBUG)).contains("logLevel=debug"))
    }

    @Test
    fun disabledIpv6IsExplicitlyLoggedAsUserSetting() {
        val text = SessionSettingsLog.describe(AppSettings(ipv6Mode = Ipv6Mode.DISABLED, routeMode = RouteMode.RULE, bypassCn = true))
        assertTrue(text.contains("IPv6 mode=disabled by setting"))
        assertTrue(!text.contains("user-selected"))
        assertTrue(text.contains("routeMode=rule"))
        assertTrue(text.contains("bypassCn=true"))
    }

    @Test
    fun autoEffectiveModesAreDistinct() {
        assertEquals(
            true,
            SessionSettingsLog.describe(AppSettings(ipv6Mode = Ipv6Mode.AUTO), Ipv6Mode.AUTO, Ipv6Mode.ENABLED)
                .contains("IPv6 mode=auto (configured, effective=enabled"),
        )
        assertEquals(
            true,
            SessionSettingsLog.describe(AppSettings(ipv6Mode = Ipv6Mode.AUTO), Ipv6Mode.AUTO, Ipv6Mode.DISABLED)
                .contains("IPv6 mode=auto (configured, effective=disabled"),
        )
        assertEquals(
            true,
            SessionSettingsLog.describe(AppSettings(ipv6Mode = Ipv6Mode.ENABLED)).contains("IPv6 mode=enabled by setting"),
        )
        assertEquals(
            true,
            SessionSettingsLog.describe(AppSettings(ipv6Mode = Ipv6Mode.PROXY_ONLY)).contains("IPv6 mode=proxy-only by setting"),
        )
    }

    @Test
    fun noModeEverLogsTheLegacyUserSelectedWording() {
        for (mode in Ipv6Mode.values()) {
            val text = SessionSettingsLog.describe(AppSettings(ipv6Mode = mode), mode, mode)
            assertTrue("IPv6=$mode 日志不应再出现 user-selected：$text", !text.contains("user-selected"))
        }
    }

    @Test
    fun autoWithoutResolvedEffectiveModeDoesNotPretendDisabled() {
        val text = SessionSettingsLog.describe(AppSettings(ipv6Mode = Ipv6Mode.AUTO), Ipv6Mode.AUTO, Ipv6Mode.AUTO)
        assertTrue(text.contains("IPv6 mode=auto (configured, effective=auto"))
        assertTrue(!text.contains("effective=disabled"))
    }
}
