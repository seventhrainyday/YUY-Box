package com.yuybox.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceModeTest {
    @Test fun previousSettingsKeepTheirServiceMode() {
        fun restore(text: String) = AppJson.decodeFromString(AppSettings.serializer(), text)
        assertEquals(ServiceMode.VPN, restore("{}").serviceMode)
        assertEquals(ServiceMode.VPN, restore("""{"serviceMode":"VPN"}""").serviceMode)
        assertEquals(ServiceMode.PROXY_ONLY, restore("""{"serviceMode":"PROXY_ONLY"}""").serviceMode)
    }

    @Test fun rootModesRoundTripWithoutChangingNetworkPreferences() {
        for (mode in ServiceMode.entries.filter { it.isRoot }) {
            val settings = AppSettings(
                serviceMode = mode, ipv6Mode = Ipv6Mode.AUTO,
                localMixedEnabled = true, lanShareEnabled = true,
            )
            val restored = AppJson.decodeFromString(AppSettings.serializer(),
                AppJson.encodeToString(AppSettings.serializer(), settings))
            assertEquals(settings, restored)
            assertTrue(restored.serviceMode.isRoot)
        }
        assertFalse(ServiceMode.VPN.isRoot)
        assertFalse(ServiceMode.PROXY_ONLY.isRoot)
        assertEquals(6, ServiceMode.entries.count { it.isRoot })
    }
}
