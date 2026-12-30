package com.yuybox.app.util

import java.io.File
import java.nio.file.Files
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import org.junit.Assert.*
import org.junit.Test

class ConfigDataFingerprintTest {
    @Test fun changedRuleSetWithSamePathSizeAndTimestampCannotHitHealthyReloadSkip() {
        val root = Files.createTempDirectory("config-data-rules").toFile()
        try {
            val file = File(root, "rulesets/geosite-cn.srs").apply { parentFile!!.mkdirs(); writeText("old-data") }
            val timestamp = file.lastModified()
            val previous = ConfigDataFingerprint.of(root)
            val config = "ruleset uses fixed path"
            val previousHash = ConfigHash.of(KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON, config, dataFingerprint = previous)
            file.writeText("new-data")
            file.setLastModified(timestamp)
            val current = ConfigDataFingerprint.of(root)
            assertNotEquals(previous, current)
            assertNotEquals(previousHash, ConfigHash.of(KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON, config, dataFingerprint = current))
        } finally { root.deleteRecursively() }
    }

    @Test fun geodataVersionChangesIdentityAndUnchangedBytesRemainStable() {
        val root = Files.createTempDirectory("config-data-geo").toFile()
        try {
            val marker = File(root, ".geodata-version").apply { writeText("version-one") }
            val first = ConfigDataFingerprint.of(root)
            assertEquals(first, ConfigDataFingerprint.of(root))
            marker.writeText("version-two")
            assertNotEquals(first, ConfigDataFingerprint.of(root))
        } finally { root.deleteRecursively() }
    }

    @Test fun temporaryDownloadsDoNotCauseSpuriousReloadAndRemovalDoesChangeIdentity() {
        val root = Files.createTempDirectory("config-data-temp").toFile()
        try {
            val initial = ConfigDataFingerprint.of(root)
            val cache = File(root, "rulesets").apply { mkdirs() }
            File(cache, "ruleset.partial.tmp").writeText("incomplete")
            assertEquals(initial, ConfigDataFingerprint.of(root))
            val committed = File(cache, "ruleset.srs").apply { writeText("committed") }
            val installed = ConfigDataFingerprint.of(root)
            assertNotEquals(initial, installed)
            committed.delete()
            assertEquals(initial, ConfigDataFingerprint.of(root))
        } finally { root.deleteRecursively() }
    }
}
