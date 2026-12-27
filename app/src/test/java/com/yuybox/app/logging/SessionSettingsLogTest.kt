package com.yuybox.app.logging

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.RouteMode
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSettingsLogTest {
    @Test
    fun disabledIpv6IsExplicitlyLoggedAsUserSetting() {
        val text = SessionSettingsLog.describe(AppSettings(ipv6Mode = Ipv6Mode.DISABLED, routeMode = RouteMode.RULE, bypassCn = true))
        assertTrue(text.contains("IPv6 mode=disabled by setting"))
        assertTrue(text.contains("user-selected"))
        assertTrue(text.contains("routeMode=rule"))
        assertTrue(text.contains("bypassCn=true"))
    }

    @Test
    fun enabledAndProxyOnlyIpv6AreDistinct() {
        assertTrue(SessionSettingsLog.describe(AppSettings(ipv6Mode = Ipv6Mode.ENABLED)).contains("IPv6 mode=enabled by setting"))
        assertTrue(SessionSettingsLog.describe(AppSettings(ipv6Mode = Ipv6Mode.PROXY_ONLY)).contains("IPv6 mode=proxy-only by setting"))
    }
}
