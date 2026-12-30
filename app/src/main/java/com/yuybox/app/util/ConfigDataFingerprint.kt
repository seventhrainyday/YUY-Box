package com.yuybox.app.util

import com.yuybox.app.system.GeoDataTransaction
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Fixed config paths can contain new data; config text alone cannot establish reload identity. */
object ConfigDataFingerprint {
    fun of(root: File): String = synchronized(GeoDataTransaction.lock) {
        GeoDataTransaction.recover(root)
        val ruleSets = File(root, "rulesets")
        val cached = if (!ruleSets.exists()) emptyList() else
            (ruleSets.listFiles() ?: throw IOException("Cannot read rule-set cache for reload identity"))
                .filter { it.isFile && it.extension == "srs" }.sortedBy { it.name }
        val files = listOf(File(root, ".geodata-version"), File(root, ".geodata-meta")) + cached
        val digest = MessageDigest.getInstance("SHA-256")
        files.forEach { file ->
            digest.update(file.relativeTo(root).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            if (file.exists()) {
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > 0) digest.update(buffer, 0, count)
                    }
                }
            }
            digest.update(0.toByte())
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
}
