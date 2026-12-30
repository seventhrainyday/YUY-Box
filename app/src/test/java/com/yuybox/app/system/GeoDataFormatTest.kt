package com.yuybox.app.system

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GeoDataFormatTest {
    @Test fun readsPopulatedTagsFromReferenceFilesWithDistinctScopes() {
        val dir = listOf(File("src/main/assets/geodata"), File("app/src/main/assets/geodata")).first { it.isDirectory }
        val sites = requireNotNull(GeoDataFormat.codes(File(dir, "geosite.dat")))
        val ips = requireNotNull(GeoDataFormat.codes(File(dir, "geoip.dat")))
        assertTrue(sites.containsAll(setOf("cn", "gfw", "youtube", "spotify", "geolocation-!cn")))
        assertTrue("cn" in ips)
        assertFalse("youtube" in ips)
    }

    @Test fun rejectsAmbiguousTruncatedEmptyAndOverflowingEntries() {
        val cn = byteArrayOf(10, 7, 10, 2, 67, 78, 18, 1, 1)
        val empty = byteArrayOf(10, 4, 10, 2, 85, 83)
        assertTrue(GeoDataFormat.isValidDat(cn + empty, "cN"))
        assertFalse(GeoDataFormat.isValidDat(cn + empty, "us"))
        assertFalse(GeoDataFormat.isValidDat(cn + cn))
        assertFalse(GeoDataFormat.isValidDat(cn.copyOfRange(0, cn.size - 1)))
        assertFalse(GeoDataFormat.isValidDat(cn + byteArrayOf(10, -1, -1, -1, -1, 127)))
        assertFalse(GeoDataFormat.isValidDat(cn + byteArrayOf(10, 1, 10, 1, 65)))
    }
}
