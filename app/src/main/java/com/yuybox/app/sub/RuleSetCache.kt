package com.yuybox.app.sub

import com.yuybox.app.system.RoutingSrs
import com.yuybox.core.model.RuleSetDefinition
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** The fixed HTTPS source establishes provenance on download. This local receipt detects later
 * damage or swaps (even within one family). It is not an independent upstream signature. */
internal class RuleSetCache(filesDir: File) {
    val directory = File(filesDir, "rulesets")
    private val decoded = mutableMapOf<String, ByteArray>()

    /** Include broken files for repair, but only expose tags with a valid source receipt and payload. */
    fun definitions(): List<RuleSetDefinition> {
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return emptyList()
        val files = directory.listFiles() ?: return emptyList()
        return files.mapNotNull { file ->
            if (file.extension != "srs" || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) null
            else definition(file.nameWithoutExtension)
        }.sortedBy { it.tag }
    }

    class Snapshot(val bytes: ByteArray, val lastModifiedMs: Long)

    fun usable(definition: RuleSetDefinition): Boolean = read(definition) != null

    fun read(definition: RuleSetDefinition): Snapshot? = synchronized(commitLock) {
        val file = File(directory, definition.fileName)
        try {
            if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS) || !regular(file)) return@synchronized null
            val bytes = Files.readAllBytes(file.toPath())
            val digest = sha256(bytes)
            if (!hasReceipt(file, receipt(definition, digest))) return@synchronized null
            if (!digest.contentEquals(decoded[definition.tag])) {
                if (!RoutingSrs.validate(bytes, definition.kind == RuleSetKind.GEOIP)) return@synchronized null
                decoded[definition.tag] = digest
            }
            Snapshot(bytes, file.lastModified())
        } catch (_: Exception) {
            null
        }
    }

    /** Saved session recovery can bypass the config generator. Validate the actual file references
     * before handing them to the kernel, including reloads and rollback to a previous session. */
    fun checkConfig(config: String) {
        val definitions = try {
            val route = Json.parseToJsonElement(config).jsonObject["route"]?.jsonObject ?: return
            val sets = route["rule_set"]?.jsonArray ?: return
            sets.map { entry ->
                val obj = entry.jsonObject
                val definition = requireNotNull(obj["tag"]?.jsonPrimitive?.content?.let(::definition))
                require(obj["type"]?.jsonPrimitive?.content == "local" && obj["format"]?.jsonPrimitive?.content == "binary")
                require(obj["path"]?.jsonPrimitive?.content == File(directory, definition.fileName).absolutePath)
                definition
            }
        } catch (_: IllegalArgumentException) {
            // Serialization errors can include neighboring config text, including credentials.
            error("sing-box 规则集引用无效，请重新生成配置")
        }
        for (definition in definitions) {
            check(usable(definition)) { "规则集 ${definition.tag} 未通过来源或内容校验，请在「我的 → 数据与更新」更新规则集后重试" }
        }
    }

    /** Caller has verified the type and contents fetched from this definition's fixed source.
     * Never issue a receipt for unverified legacy bytes just because they decode successfully. */
    fun install(definition: RuleSetDefinition, bytes: ByteArray): Boolean = synchronized(commitLock) {
        check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
        val target = File(directory, definition.fileName)
        val marker = marker(target)
        val digest = sha256(bytes)
        val next = receipt(definition, digest)
        val old = if (regular(target)) sha256(target) else null
        val changed = !digest.contentEquals(old)
        val previous = old?.let { receipt(definition, it) }?.takeIf { hasReceipt(target, it) }
        // Persist both known-good identities before the data rename. An interruption on either
        // side leaves the exact installed bytes readable offline. Never trust an unbound old hash.
        if (changed || previous == null || marker.length() != HASH_BYTES.toLong()) {
            val prepared = if (changed && previous != null) previous + next else next
            replace(marker, prepared, sha256(prepared))
            if (changed) {
                replace(target, bytes, digest)
                // The data rename is the commit point. Interrupted cleanup is retried on refresh.
                if (previous != null) runCatching { replace(marker, next, sha256(next)) }
            }
        }
        decoded[definition.tag] = digest
        changed
    }

    private fun marker(file: File) = File(directory, file.name + ".sha256")

    private fun receipt(definition: RuleSetDefinition, digest: ByteArray): ByteArray =
        sha256((definition.tag + "\n" + definition.url + "\n").toByteArray() + digest)

    private fun hasReceipt(file: File, expected: ByteArray): Boolean {
        val marker = marker(file)
        if (!Files.isRegularFile(marker.toPath(), NOFOLLOW_LINKS)) return false
        val length = marker.length()
        if (length != HASH_BYTES.toLong() && length != HASH_BYTES * 2L) return false
        val data = Files.readAllBytes(marker.toPath())
        return if (data.size == HASH_BYTES * 2) {
            expected.contentEquals(data.copyOfRange(0, HASH_BYTES)) || expected.contentEquals(data.copyOfRange(HASH_BYTES, data.size))
        } else expected.contentEquals(data)
    }

    private fun regular(file: File) = Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() in 1L..MAX_BYTES

    private fun replace(target: File, bytes: ByteArray, digest: ByteArray) {
        val tmp = File.createTempFile(target.name + ".", ".tmp", directory)
        try {
            FileOutputStream(tmp).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            check(digest.contentEquals(sha256(tmp)))
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    companion object {
        const val MAX_BYTES = 32L * 1024 * 1024
        private const val HASH_BYTES = 32
        // Shared with cold-start readers, never held during network I/O.
        private val commitLock = Any()

        fun definition(tag: String): RuleSetDefinition? {
            val kind = RuleSetKind.entries.firstOrNull { it.wire == tag.substringBefore('-') } ?: return null
            return RuleSets.definition(kind, tag.substringAfter('-', ""))?.takeIf { it.tag == tag }
        }

        private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun sha256(file: File): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    digest.update(buffer, 0, size)
                }
            }
            return digest.digest()
        }
    }
}
