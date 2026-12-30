package com.yuybox.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class GeoDataModeTest {
    @Test fun previousDefaultsFollowAndroidAndExplicitProxyStillCannotGoDirect() {
        fun restore(text: String) = AppJson.decodeFromString(AppSettings.serializer(), text)
        assertEquals(GeoDataMode.AUTO, restore("{}").geoDataMode)
        assertEquals(GeoDataMode.AUTO, restore("""{"geoDataUpdateViaProxy":false}""").geoDataMode)
        assertEquals(GeoDataMode.PROXY, restore("""{"geoDataUpdateViaProxy":true}""").geoDataMode)
        for (from in GeoDataMode.entries) for (to in GeoDataMode.entries) {
            val settings = AppSettings(geoDataMirror = "https://mirror.example").withGeoDataMode(from).withGeoDataMode(to)
            val stored = restore(AppJson.encodeToString(AppSettings.serializer(), settings))
            assertFalse(stored.geoDataForceDirect && stored.geoDataUpdateViaProxy)
            assertEquals(to, stored.geoDataMode)
            assertEquals("https://mirror.example", stored.geoDataMirror)
            assertFalse(stored.localMixedEnabled)
        }
    }
}
