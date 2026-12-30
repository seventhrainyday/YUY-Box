package com.yuybox.app.system

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoutingSrsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun bytes(version: Int = 5, count: Int = 1, write: DataOutputStream.() -> Unit): ByteArray {
        val data = ByteArrayOutputStream()
        data.write("SRS".toByteArray())
        data.write(version)
        DataOutputStream(DeflaterOutputStream(data)).use { out ->
            out.writeByte(count)
            out.write()
        }
        return data.toByteArray()
    }

    private fun match(data: ByteArray, vararg hosts: String): List<Boolean?> {
        val file = folder.newFile().also { it.writeBytes(data) }
        return RoutingSrs.match(file, hosts.toList()).values.toList()
    }

    // A one-key succinct trie is a chain of 01 pairs followed by a childless leaf.
    private fun DataOutputStream.domain(key: String, invert: Boolean = false) {
        val n = key.length
        write(byteArrayOf(0, 2, 0, 1))
        writeLong(1L shl n)
        writeByte(1)
        var bits = 1L shl (n * 2)
        repeat(n) { bits = bits or (2L shl (it * 2)) }
        writeLong(bits)
        writeByte(n)
        writeBytes(key.reversed())
        writeByte(255)
        writeBoolean(invert)
    }

    @Test fun suffixBoundariesAndLegacyExactOrSubdomainRules() {
        val hosts = arrayOf("example.org", "sub.example.org", "notexample.org", "example.org.net")
        val suffix = bytes { domain("\nexample.org") }
        val old = bytes(1, 2) { domain("example.org"); domain("\r.example.org") }
        for (data in listOf(suffix, old)) {
            assertTrue(RoutingSrs.validate(data, ip = false))
            assertFalse(RoutingSrs.validate(data, ip = true))
            assertEquals(listOf(true, true, false, false), match(data, *hosts))
        }
        assertEquals(listOf(false, true, false, false), match(bytes { domain("\r.example.org") }, *hosts))
        assertEquals(listOf(false, true, true, true), match(bytes { domain("example.org", invert = true) }, *hosts))
    }

    @Test fun keywordAndRegexUseOrSemanticsAndUnsupportedPatternsAreUnknown() {
        fun expressions(pattern: String) = bytes {
            write(byteArrayOf(0, 3, 1, 4))
            writeBytes("test")
            write(byteArrayOf(4, 1, pattern.length.toByte()))
            writeBytes(pattern)
            writeByte(255)
            writeBoolean(false)
        }
        val hosts = arrayOf("a.test", "cdn12.example.org", "cdn.example.org")
        assertEquals(listOf(true, true, false), match(expressions("""^cdn[0-9]{2}\.example\.org$"""), *hosts))
        for (pattern in listOf("(a+)+$", "(?=a)", "a{99999}")) {
            assertEquals(listOf(null), match(expressions(pattern), "a.example.org"))
        }
        assertTrue(RoutingSrs.validate(expressions("(a+)+$"), ip = false))
        assertFalse(RoutingSrs.validate(expressions("(?=a)"), ip = false))
        assertFalse(RoutingSrs.validate(expressions("abc["), ip = false))
    }

    @Test fun inclusiveSortedRangesKeepAddressFamilyAndOriginalBatchOrder() {
        val data = bytes {
            write(byteArrayOf(0, 6, 1))
            writeLong(2)
            for (end in listOf(127, 255)) write(byteArrayOf(4, -64, 0, 2, end.toByte()))
            for (end in listOf(1, 3)) {
                writeByte(16)
                write(byteArrayOf(32, 1, 13, -72) + ByteArray(11) + end.toByte())
            }
            writeByte(255)
            writeBoolean(false)
        }
        assertTrue(RoutingSrs.validate(data, ip = true))
        assertFalse(RoutingSrs.validate(data, ip = false))
        assertEquals(listOf(true, false, true, false, true, true, false), match(data,
            "2001:db8::3", "192.0.2.126", "192.0.2.127", "::ffff:192.0.2.127", "192.0.2.255", "2001:db8::1", "2001:db8::4"))
    }

    @Test fun neverTrustPartialCorruptOrOversizedInputEvenAfterAMatch() {
        val good = bytes { domain("example.org") }
        val broken = listOf(
            good.copyOf(good.size - 1), good + 0.toByte(),
            good.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() },
            bytes(6) { domain("example.org") },
            bytes { domain("example.org"); writeByte(0) },
            bytes(count = 2) { domain("example.org"); writeByte(1) },
            bytes { write(byteArrayOf(0, 2, 0, -1, -1, -1, -1, 127)) },
            bytes { write(byteArrayOf(0, 2, 0, 1)); writeLong(2); writeByte(1); writeLong(0); writeByte(1); writeByte(65) },
            bytes { write(byteArrayOf(0, 6, 1)); writeLong(Long.MAX_VALUE) },
        )
        for (data in broken) {
            assertFalse(RoutingSrs.validate(data, ip = false))
            assertFalse(RoutingSrs.validate(data, ip = true))
            assertEquals(listOf(null), match(data, "example.org"))
        }
        assertEquals(listOf(null), match(broken.last(), "192.0.2.1"))
    }
}
