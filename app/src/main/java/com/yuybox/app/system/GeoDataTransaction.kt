package com.yuybox.app.system

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Properties

/** One process-wide lock and durable undo journal for every geodata reader/writer. */
internal object GeoDataTransaction {
    val lock = Any()
    private const val JOURNAL = "transaction.properties"
    private val targetNames = listOf("geosite.dat", "geoip.dat", "mihomo/geosite.dat", "mihomo/geoip.dat",
        ".geodata-meta", ".geodata-version")

    fun targets(root: File): List<File> = targetNames.map { File(root, it) }

    /** Backups and their checksums reach storage before any installed target is changed. */
    fun prepare(root: File, backup: File, meta: GeoDataMeta) {
        val properties = Properties().apply {
            setProperty("format", "1")
            setProperty("version", meta.version)
            setProperty("geosite", meta.geositeSha256)
            setProperty("geoip", meta.geoipSha256)
        }
        targets(root).forEachIndexed { index, file ->
            properties.setProperty("exists.$index", file.isFile.toString())
            if (file.isFile) {
                val copy = File(backup, "b$index")
                copy.outputStream().use { output ->
                    file.inputStream().use { it.copyTo(output) }
                    output.fd.sync()
                }
                properties.setProperty("sha.$index", GeoDataProvisioner.sha256Hex(copy))
            }
        }
        val temporary = File(backup, "$JOURNAL.tmp")
        temporary.outputStream().use { output ->
            properties.store(output, "geodata undo journal")
            output.fd.sync()
        }
        GeoDataProvisioner.moveReplace(temporary, File(backup, JOURNAL))
    }

    /** Re-entered at startup and before updates; an incomplete rollback always retains its journal. */
    fun recover(root: File, log: (String, String) -> Unit = { _, _ -> }) = synchronized(lock) {
        root.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith(".geodata-backup-") }
            .sortedBy { it.name }.forEach { backup ->
                val journal = File(backup, JOURNAL)
                if (!journal.isFile) return@forEach // pre-journal work never changed installed files
                val properties = Properties().apply { journal.inputStream().use { load(it) } }
                require(properties.getProperty("format") == "1") { "Unsupported geodata transaction journal" }
                val version = properties.getProperty("version") ?: throw IOException("Missing transaction version")
                val siteHash = properties.getProperty("geosite") ?: throw IOException("Missing transaction geosite hash")
                val ipHash = properties.getProperty("geoip") ?: throw IOException("Missing transaction geoip hash")
                val committed = runCatching {
                    check(File(root, ".geodata-version").readText().trim() == version)
                    val meta = GeoDataProvisioner.readMeta(root)
                    check(meta != null && meta.version == version && meta.geositeSha256 == siteHash && meta.geoipSha256 == ipHash)
                    GeoDataProvisioner.verifyAll(root, siteHash, ipHash)
                }.isSuccess
                if (!committed) {
                    // Validate the complete undo set before replacing even the first target.
                    val existed = targets(root).indices.map { index ->
                        when (properties.getProperty("exists.$index")) {
                            "true" -> true
                            "false" -> false
                            else -> throw IOException("Incomplete geodata transaction journal")
                        }
                    }
                    existed.forEachIndexed { index, present ->
                        if (present) {
                            val copy = File(backup, "b$index")
                            check(copy.isFile && GeoDataProvisioner.sha256Hex(copy) == properties.getProperty("sha.$index")) {
                                "Damaged geodata rollback backup; retained for recovery"
                            }
                        }
                    }
                    targets(root).forEachIndexed { index, target ->
                        if (existed[index]) {
                            target.parentFile?.mkdirs()
                            val temporary = File.createTempFile(target.name + ".", ".recovery.tmp", target.parentFile)
                            try {
                                temporary.outputStream().use { output ->
                                    File(backup, "b$index").inputStream().use { it.copyTo(output) }
                                    output.fd.sync()
                                }
                                GeoDataProvisioner.moveReplace(temporary, target)
                            } finally {
                                Files.deleteIfExists(temporary.toPath())
                            }
                        } else {
                            Files.deleteIfExists(target.toPath())
                        }
                    }
                    log("WARN", "[geodata] recovered interrupted transaction by restoring all previous files")
                } else {
                    log("INFO", "[geodata] recovered fully committed transaction")
                }
                // Clear the durable journal only after all targets are consistent.
                if (!journal.delete()) throw IOException("Cannot finalize geodata transaction recovery")
                backup.deleteRecursively()
            }
    }

    fun hasJournal(backup: File): Boolean = File(backup, JOURNAL).isFile
    fun complete(backup: File) {
        val journal = File(backup, JOURNAL)
        if (journal.exists() && !journal.delete()) throw IOException("Cannot finalize geodata transaction")
    }
}
