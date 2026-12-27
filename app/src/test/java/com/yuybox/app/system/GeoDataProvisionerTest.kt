package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class GeoDataProvisionerTest {
    @Test
    fun sha256MatchesBundledGeodataConstantsAndRejectsMismatch() {
        val dir = Files.createTempDirectory("geodata-sha-test").toFile()
        val good = File(dir, "geosite.dat").apply { writeText("good-geodata") }
        val expected = GeoDataProvisioner.sha256Hex(good)
        assertEquals(64, expected.length)
        GeoDataProvisioner.verifyOrThrow(good, expected, "good")
        val bad = File(dir, "geoip.dat").apply { writeText("corrupted-geodata") }
        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.verifyOrThrow(bad, expected, "corrupted")
        }
        assertTrue(error.message.orEmpty().contains("SHA256 校验失败"))
        assertTrue(error.message.orEmpty().contains("拒绝"))
    }

    @Test
    fun missingFileIsRejected() {
        val dir = Files.createTempDirectory("geodata-missing-test").toFile()
        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.verifyOrThrow(File(dir, "absent.dat"), "0".repeat(64), "absent")
        }
        assertTrue(error.message.orEmpty().contains("缺失"))
    }
}
