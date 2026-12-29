package com.yuybox.app

import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import com.yuybox.app.logging.LogExports
import com.yuybox.app.service.ActiveLoadResult
import com.yuybox.app.service.ActiveMeta
import com.yuybox.app.service.ActiveSessionStore
import com.yuybox.app.ui.screens.sensitiveProfileClip
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveStorageTest {
    @Test fun literalEncryptionPrefixDoesNotBypassSealing() {
        val cipher = ApplicationProvider.getApplicationContext<YuyBoxApp>().cipher
        val plain = "enc1:literal-password"
        val sealed = cipher.encrypt(plain)
        assertTrue(cipher.isEncrypted(sealed))
        assertFalse(sealed == plain)
        assertEquals(plain, cipher.decrypt(sealed))
        assertThrows(IllegalStateException::class.java) { cipher.decrypt("enc1:?") }
    }

    @Test fun realCipherAndShareBoundaries() {
        val app = ApplicationProvider.getApplicationContext<YuyBoxApp>()
        val dir = Files.createTempDirectory(app.cacheDir.toPath(), "active-test").toFile()
        val exported = LogExports.create(app.cacheDir)
        try {
            val store = ActiveSessionStore(dir, app.cipher)
            val config = """{"password":"fixture-secret"}"""
            val meta = store.writeCommitted(ActiveMeta(finalTag = "fixture"), config)
            val stored = store.configFile(meta).readText()
            assertTrue(stored.startsWith("enc1:"))
            assertFalse(stored.contains("fixture-secret"))
            assertEquals(config, (store.load() as ActiveLoadResult.Ready).config)
            val authority = "${app.packageName}.files"
            assertEquals("content", FileProvider.getUriForFile(app, authority, exported).scheme)
            for (blocked in listOf(store.configFile(meta), File(app.filesDir, "active/config.json"))) {
                assertThrows(IllegalArgumentException::class.java) { FileProvider.getUriForFile(app, authority, blocked) }
            }
            val clip = sensitiveProfileClip("fixture")
            assertTrue(clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        } finally {
            exported.delete()
            dir.deleteRecursively()
        }
    }
}
