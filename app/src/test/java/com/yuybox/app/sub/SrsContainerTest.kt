package com.yuybox.app.sub

import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SrsContainerTest {
    @Test fun rejectsCorruptionTruncationAndUnknownVersions() {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(83, 82, 83, 5))
        DeflaterOutputStream(out).use { it.write(byteArrayOf(1, 0, -1, 0)) }
        val data = out.toByteArray()
        for (v in 1..5) assertTrue(RuleSetUpdater.isValidSrs(data.clone().apply { this[3] = v.toByte() }))
        for (n in data.indices) assertFalse(RuleSetUpdater.isValidSrs(data.copyOf(n)))
        assertFalse(RuleSetUpdater.isValidSrs(data + 0.toByte()))
        assertFalse(RuleSetUpdater.isValidSrs(data.clone().apply { this[3] = 6 }))
        data[data.lastIndex] = (data.last() + 1).toByte()
        assertFalse(RuleSetUpdater.isValidSrs(data))
    }
}
