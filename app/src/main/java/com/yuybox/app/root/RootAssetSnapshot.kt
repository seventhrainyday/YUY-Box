package com.yuybox.app.root

import com.yuybox.app.system.GeoDataProvisioner
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** A running core never observes replacement of the application's shared routing data. */
internal class RootAssetSnapshot private constructor(val directory: File) {
    val ruleSetDirectory: File get() = File(directory, "rulesets")

    fun ruleSet(tag: String, bytes: ByteArray) {
        require(TAG.matches(tag))
        check(ruleSetDirectory.isDirectory || ruleSetDirectory.mkdir())
        privateDirectory(ruleSetDirectory)
        val target = File(ruleSetDirectory, "$tag.srs")
        FileOutputStream(target).use { output -> output.write(bytes); output.fd.sync() }
        privateFile(target)
        check(GeoDataProvisioner.sha256Hex(target) == GeoDataProvisioner.sha256Hex(bytes))
    }

    /** The caller holds GeoDataTransaction.lock and supplies the validated installed hashes. */
    fun geoData(source: File, siteHash: String, ipHash: String) {
        for ((name, digest) in listOf("geosite.dat" to siteHash, "geoip.dat" to ipHash)) {
            val target = File(directory, name)
            GeoDataProvisioner.installFromFile(File(source, name), target, digest, "root geodata")
            privateFile(target)
        }
    }

    fun discard() { deleteTree(directory) }

    companion object {
        private val NAME = Regex("assets-[a-f0-9-]{36}")
        private val TAG = Regex("(?:geosite|geoip)-[a-zA-Z0-9_@.!-]{1,128}")

        fun create(root: File): RootAssetSnapshot {
            check(root.isDirectory || root.mkdirs())
            val directory = File(root, "assets-" + UUID.randomUUID())
            check(directory.mkdir())
            privateDirectory(directory)
            return RootAssetSnapshot(directory)
        }

        /** Only called after privileged backends have confirmed that they are stopped. */
        fun discardOthers(root: File, keep: File? = null) {
            root.listFiles().orEmpty().filter { NAME.matches(it.name) && it != keep }.forEach { file ->
                check(Files.isDirectory(file.toPath(), NOFOLLOW_LINKS))
                deleteTree(file)
            }
        }

        private fun privateDirectory(file: File) {
            check(file.setReadable(false, false) && file.setWritable(false, false) && file.setExecutable(false, false))
            check(file.setReadable(true, true) && file.setWritable(true, true) && file.setExecutable(true, true))
        }

        private fun privateFile(file: File) {
            check(file.setReadable(false, false) && file.setWritable(false, false))
            check(file.setReadable(true, true) && file.setWritable(true, true))
        }

        private fun deleteTree(file: File) {
            Files.walk(file.toPath()).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }
}
