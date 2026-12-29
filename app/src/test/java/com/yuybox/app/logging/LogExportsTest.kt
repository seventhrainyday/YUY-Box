package com.yuybox.app.logging

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogExportsTest {
    @Test fun cleanupExpiresOnlyGeneratedLogsAndRemovesLegacyCopies() {
        val cache = Files.createTempDirectory("exports-test").toFile()
        try {
            val recent = LogExports.create(cache)
            val now = recent.lastModified()
            val other = File(cache, "exports/other.txt").apply { writeText("keep") }
            val legacy = File(cache, "exports/yuybox-logs-123.txt").apply { writeText("old") }
            LogExports.cleanup(cache, now)
            assertFalse(legacy.exists())
            assertTrue(recent.exists())
            LogExports.cleanup(cache, now + LogExports.TTL_MS)
            assertFalse(recent.exists())
            assertTrue(other.exists())
        } finally {
            cache.deleteRecursively()
        }
    }
}
