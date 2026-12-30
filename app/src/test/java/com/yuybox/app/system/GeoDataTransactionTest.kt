package com.yuybox.app.system

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class GeoDataTransactionTest {
    private fun meta(version: String, site: ByteArray, ip: ByteArray) = GeoDataMeta(
        version, "2026-12-30", 1L, GeoDataProvisioner.sha256Hex(site), GeoDataProvisioner.sha256Hex(ip))

    private fun install(root: File, version: String, site: ByteArray, ip: ByteArray): GeoDataMeta {
        GeoDataTransaction.targets(root).take(4).forEachIndexed { index, file ->
            file.parentFile?.mkdirs()
            file.writeBytes(if (index % 2 == 0) site else ip)
        }
        val value = meta(version, site, ip)
        GeoDataProvisioner.writeMetaAtomically(root, value)
        GeoDataProvisioner.writeMarkerAtomically(File(root, GeoDataProvisioner.MARKER_FILE), version)
        return value
    }

    @Test fun interruptedCommitRestoresEveryFileBeforeEnsureValidatesOldMarker() {
        val root = Files.createTempDirectory("geodata-crash").toFile()
        try {
            val oldSite = "old-site".toByteArray()
            val oldIp = "old-ip".toByteArray()
            val previous = install(root, "old", oldSite, oldIp)
            val oldBytes = GeoDataTransaction.targets(root).map { it.readBytes() }
            val backup = File(root, ".geodata-backup-crash").apply { mkdirs() }
            GeoDataTransaction.prepare(root, backup, meta("new", "new-site".toByteArray(), "new-ip".toByteArray()))
            // Abrupt death after replacing two targets: no catch/finally ran.
            File(root, "geosite.dat").writeText("new-site")
            File(root, "geoip.dat").writeText("new-ip")
            GeoDataProvisioner.ensureWith(root,
                openAsset = { error("must restore old files, not download assets") },
                onlineUpdate = { error("must restore old files, not download online") },
                geositeSha256 = previous.geositeSha256, geoipSha256 = previous.geoipSha256)
            GeoDataTransaction.targets(root).forEachIndexed { index, file -> assertArrayEquals(oldBytes[index], file.readBytes()) }
            assertFalse(backup.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun committedSetSurvivesCrashBeforeJournalCleanup() {
        val root = Files.createTempDirectory("geodata-committed").toFile()
        try {
            install(root, "old", "old-site".toByteArray(), "old-ip".toByteArray())
            val site = "new-site".toByteArray()
            val ip = "new-ip".toByteArray()
            val backup = File(root, ".geodata-backup-committed").apply { mkdirs() }
            GeoDataTransaction.prepare(root, backup, meta("new", site, ip))
            install(root, "new", site, ip)
            GeoDataTransaction.recover(root)
            assertEquals("new", File(root, ".geodata-version").readText())
            assertArrayEquals(site, File(root, "geosite.dat").readBytes())
            assertFalse(backup.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun corruptBackupDoesNotPartiallyRestoreOrDisappearOnRetry() {
        val root = Files.createTempDirectory("geodata-backup-bad").toFile()
        try {
            install(root, "old", "old-site".toByteArray(), "old-ip".toByteArray())
            val backup = File(root, ".geodata-backup-bad").apply { mkdirs() }
            GeoDataTransaction.prepare(root, backup, meta("new", "new-site".toByteArray(), "new-ip".toByteArray()))
            File(root, "geosite.dat").writeText("partial-new")
            File(backup, "b3").writeText("damaged-backup")
            repeat(2) {
                assertTrue(runCatching { GeoDataTransaction.recover(root) }.isFailure)
                assertEquals("partial-new", File(root, "geosite.dat").readText())
                assertTrue(GeoDataTransaction.hasJournal(backup))
            }
            assertEquals(GeoDataState.INVALID, GeoDataProvisioner.status(root).state)
        } finally { root.deleteRecursively() }
    }

    @Test fun interruptedFirstInstallDeletesPartialTargetsAndIsIdempotent() {
        val root = Files.createTempDirectory("geodata-first-crash").toFile()
        try {
            val backup = File(root, ".geodata-backup-first").apply { mkdirs() }
            GeoDataTransaction.prepare(root, backup, meta("new", "site".toByteArray(), "ip".toByteArray()))
            File(root, "geosite.dat").writeText("site")
            GeoDataTransaction.recover(root)
            GeoDataTransaction.recover(root)
            assertTrue(GeoDataTransaction.targets(root).none { it.exists() })
            assertFalse(backup.exists())
        } finally { root.deleteRecursively() }
    }
}
