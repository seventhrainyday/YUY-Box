package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoutingDatTest {
    @get:Rule val folder = TemporaryFolder()

    private fun field(id: Int, value: ByteArray): ByteArray {
        require(value.size in 1..127)
        return byteArrayOf(id.toByte(), value.size.toByte()) + value
    }

    private fun record(name: String, vararg values: ByteArray) = field(10,
        values.fold(field(10, name.toByteArray())) { all, item -> all + field(18, item) })

    private fun domain(type: Int, value: String, vararg keys: String): ByteArray {
        val bytes = (if (type == 0) byteArrayOf() else byteArrayOf(8, type.toByte())) + field(18, value.toByteArray())
        return keys.fold(bytes) { all, key -> all + field(26, field(10, key.toByteArray())) }
    }

    private fun file(bytes: ByteArray) = folder.newFile().apply { writeBytes(bytes) }

    @Test fun suffixExactKeywordAndRegexUseTheirNativePredicates() {
        val bytes = record("YouTube", domain(2, "youtube.com"), domain(3, "cdn.example.org")) +
            record("Extra", domain(0, "-test"), domain(1, "^cdn[0-9]{2}[.]example[.]org$"))
        val hosts = listOf("youtube.com", "www.youtube.com", "notyoutube.com", "cdn.example.org",
            "sub.cdn.example.org", "cdn42.example.org", "api-test.example.net")
        val results = RoutingDat.match(file(bytes), false, setOf("geosite-youtube", "geosite-extra", "geosite-absent"), hosts)
        assertEquals(setOf("geosite-youtube", "geosite-extra"), results.keys)
        assertEquals(listOf(true, true, false, true, false, false, false), results.getValue("geosite-youtube").values.toList())
        assertEquals(listOf(false, false, false, false, false, true, true), results.getValue("geosite-extra").values.toList())
    }

    @Test fun selectAllLiteralAttributesAndNeverInterpretAnEmptySelectionAsAMiss() {
        val data = record("media", domain(2, "a.org", "!cn", "ads"), domain(2, "b.org", "!cn"), domain(2, "c.org"))
        val results = RoutingDat.match(file(data), false,
            setOf("geosite-media@!cn", "geosite-media@!cn@ads", "geosite-media@cn"), listOf("a.org", "b.org", "c.org"))
        assertEquals(listOf(true, true, false), results.getValue("geosite-media@!cn").values.toList())
        assertEquals(listOf(true, false, false), results.getValue("geosite-media@!cn@ads").values.toList())
        assertTrue("geosite-media@cn" !in results)
    }

    @Test fun unsupportedRegexOnlyInvalidatesUnprovenMisses() {
        val data = record("media", domain(1, "(a+)+$"), domain(2, "a.org"))
        val results = RoutingDat.match(file(data), false, setOf("geosite-media"), listOf("a.org", "b.org"))
        assertEquals(listOf(true, null), results.getValue("geosite-media").values.toList())
    }

    @Test fun cidrsSupportNonByteAlignedPrefixesAndNeverCrossAddressFamilies() {
        val data = record("CN", field(10, byteArrayOf(-64, 0, 2, -128)) + byteArrayOf(16, 25),
            field(10, byteArrayOf(32, 1, 13, -72) + ByteArray(12)) + byteArrayOf(16, 32))
        val hosts = listOf("192.0.2.127", "192.0.2.128", "::ffff:192.0.2.255", "2001:db8::1", "2001:db9::1")
        val results = RoutingDat.match(file(data), true, setOf("geoip-cn", "geoip-cn@extra"), hosts)
        assertEquals(setOf("geoip-cn"), results.keys)
        assertEquals(listOf(false, true, true, true, false), results.getValue("geoip-cn").values.toList())
    }

    @Test fun rejectTrailingDamageDuplicatesBadPrefixesAndInvalidUtf8() {
        val first = record("cn", domain(2, "example.com"))
        val corrupted = listOf(first + first, first + byteArrayOf(10, 2), first.copyOf(first.size - 1),
            first + byteArrayOf(10, -1, -1, -1, -1, 127), record("cn", field(18, byteArrayOf(-128))))
        for (bytes in corrupted) assertTrue(runCatching {
            RoutingDat.match(file(bytes), false, setOf("geosite-cn"), listOf("example.com"))
        }.isFailure)
        val bad = record("cn", field(10, byteArrayOf(-64, 0, 2, 0)) + byteArrayOf(16, 33))
        assertTrue(runCatching { RoutingDat.match(file(bad), true, setOf("geoip-cn"), listOf("192.0.2.1")) }.isFailure)
    }
}
