package com.yuybox.app.sub

import com.yuybox.app.system.RoutingSrs
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun srsContainer(vararg payload: Byte): ByteArray = ByteArrayOutputStream().apply {
    write(byteArrayOf(83, 82, 83, 5))
    DeflaterOutputStream(this).use { it.write(payload) }
}.toByteArray()

// One GeoSite keyword ("test") and one sorted IPv4 range (192.0.2.0/24).
internal val siteFixture = srsContainer(1, 0, 3, 1, 4, 116, 101, 115, 116, -1, 0)
internal val ipFixture = srsContainer(1, 0, 6, 1, 0, 0, 0, 0, 0, 0, 0, 1, 4, -64, 0, 2, 0, 4, -64, 0, 2, -1, -1, 0)

class SrsContainerTest {
    @Test fun rejectsCorruptionTruncationAndUnknownVersions() {
        for ((data, ip) in listOf(siteFixture to false, ipFixture to true)) {
            for (v in 1..5) assertTrue(RoutingSrs.validate(data.clone().apply { this[3] = v.toByte() }, ip))
            for (n in data.indices) assertFalse(RoutingSrs.validate(data.copyOf(n), ip))
            assertFalse(RoutingSrs.validate(data + 0.toByte(), ip))
            assertFalse(RoutingSrs.validate(data.clone().apply { this[3] = 6 }, ip))
            assertFalse(RoutingSrs.validate(data.clone().apply { this[lastIndex] = (last() + 1).toByte() }, ip))
            assertFalse(RoutingSrs.validate(data, !ip))
        }
    }

    @Test fun zlibAndRuleCountAreNotSufficientProof() {
        for (payload in listOf(
            srsContainer(1, 0, -1, 0), // Empty rule previously accepted by the cache.
            srsContainer(1, 0, 3, 1, 1, 97, -1, 0, 0), // Trailing decoded byte.
            srsContainer(1, 0, 3, 1, 1, 97, -1, 2), // Invalid invert flag.
            srsContainer(1, 0, 4, 1, 1, 91, -1, 0), // Unclosed regex character class.
            srsContainer(1, 0, 6, 1, 0, 0, 0, 0, 0, 0, 0, 1, 4), // Missing range.
            srsContainer(2, 0, 3, 1, 1, 97, -1, 0), // One of two declared rules missing.
        )) {
            assertFalse(RoutingSrs.validate(payload, false))
            assertFalse(RoutingSrs.validate(payload, true))
        }
    }
}
