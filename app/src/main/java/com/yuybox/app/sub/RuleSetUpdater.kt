package com.yuybox.app.sub

import com.yuybox.app.system.GeoDataTransfer
import com.yuybox.app.system.OkHttpGeoDataTransport
import com.yuybox.app.system.RoutingSrs
import com.yuybox.app.system.fetch
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.GeoDataMode
import com.yuybox.core.model.RuleSetDefinition
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

data class RuleSetRefreshSummary(val updated: Int, val failed: Int, val messages: List<String>) {
    /** Number of actual cache replacements; unchanged bytes are successful but do not require reload. */
    val changed: Boolean get() = updated > 0
}

/** Only validated GeoSite/GeoIP files may enter the cache or be offered to the generator. */
class RuleSetUpdater internal constructor(
    filesDir: File,
    private val transferFor: (GeoDataMode) -> GeoDataTransfer,
    private val log: (String, String) -> Unit,
) {
    private data class DownloadResult(val success: Boolean, val changed: Boolean)
    val directory: File = File(filesDir, RULESET_DIR)

    // Repeated preflight and connection checks may skip decoding identical content. Length and
    // mtime alone cannot distinguish a corrupt replacement from the previously validated file.
    private val verified = ConcurrentHashMap<String, ByteArray>()

    fun directoryPath(): String {
        directory.mkdirs()
        return directory.absolutePath
    }

    fun cachedTags(): Set<String> = cachedDefinitions().mapNotNullTo(mutableSetOf()) { definition ->
        val file = File(directory, definition.fileName)
        try {
            if (file.length() !in 1L..MAX_RULESET_BYTES) return@mapNotNullTo null
            val bytes = Files.readAllBytes(file.toPath())
            val digest = sha256(bytes)
            if (!digest.contentEquals(verified[definition.tag])) {
                if (!RoutingSrs.validate(bytes, definition.kind == RuleSetKind.GEOIP)) return@mapNotNullTo null
                verified[definition.tag] = digest
            }
            definition.tag
        } catch (_: Exception) {
            null
        }
    }

    /** Include broken files here so a later refresh can repair them, but never publish them as usable. */
    private fun cachedDefinitions(): List<RuleSetDefinition> {
        if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return emptyList()
        val files = directory.listFiles() ?: return emptyList()
        return files.mapNotNull { file ->
            if (!file.name.endsWith(".srs") || !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) null
            else tagToDefinition(file.name.removeSuffix(".srs"))
        }.sortedBy { it.tag }
    }

    /** 为配置生成准备规则集：缺失的尝试下载；返回仍缺失（下载失败）的 tag 列表。 */
    suspend fun ensureAvailable(tags: Set<String>, mode: GeoDataMode): List<String> = withContext(Dispatchers.IO) {
        val transfer = transferFor(mode)
        val missing = tags - cachedTags()
        missing.filter { tag ->
            val definition = tagToDefinition(tag)
            definition == null || !download(definition, transfer).success
        }
    }

    private fun tagToDefinition(tag: String): RuleSetDefinition? {
        val kind = RuleSetKind.entries.firstOrNull { it.wire == tag.substringBefore('-') } ?: return null
        return RuleSets.definition(kind, tag.substringAfter('-', ""))?.takeIf { it.tag == tag }
    }

    private fun download(definition: RuleSetDefinition, transfer: GeoDataTransfer): DownloadResult {
        val target = File(directory, definition.fileName)
        return synchronized(fileLocks.computeIfAbsent(target.absolutePath) { Any() }) {
            try {
                directory.mkdirs()
                check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
                val bytes = transfer.run { it.fetch(definition.url, MAX_RULESET_BYTES, "SRS").bytes }
                // Keep content errors out of network fallback. Reject empty rules, wrong families,
                // invalid matcher data and trailing payloads even when the zlib checksum is valid.
                if (!RoutingSrs.validate(bytes, definition.kind == RuleSetKind.GEOIP)) {
                    log("WARN", LogRedactor.redact("ruleset ${definition.tag} invalid SRS content or type via ${transfer.path}"))
                    return@synchronized DownloadResult(false, false)
                }
                val digest = sha256(bytes)
                val unchanged = Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS) &&
                    target.length() == bytes.size.toLong() && digest.contentEquals(sha256(target))
                if (!unchanged) {
                    install(target, bytes, digest)
                    log("INFO", LogRedactor.redact("ruleset ${definition.tag} updated via ${transfer.path} (${bytes.size} bytes)"))
                }
                verified[definition.tag] = digest
                DownloadResult(true, !unchanged)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("WARN", LogRedactor.redact("ruleset ${definition.tag} update failed via ${transfer.path}: ${e.javaClass.simpleName}"))
                DownloadResult(false, false)
            }
        }
    }

    private fun install(target: File, bytes: ByteArray, digest: ByteArray) {
        val tmp = File.createTempFile("${target.name}.", ".tmp", directory)
        try {
            FileOutputStream(tmp).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
            // A different well-formed file must not pass the read-back check either.
            check(digest.contentEquals(sha256(tmp)))
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    /** Keep an unused GFW cache available offline without contacting the supplemental source. */
    suspend fun refreshCached(mode: GeoDataMode, includeGfw: Boolean = true): RuleSetRefreshSummary = withContext(Dispatchers.IO) {
        val transfer = transferFor(mode)
        var updated = 0
        var failed = 0
        val messages = ArrayList<String>()
        for (definition in cachedDefinitions()) {
            if (!includeGfw && definition.tag == "geosite-gfw") continue
            val result = download(definition, transfer)
            if (result.changed) updated++
            if (!result.success) {
                failed++
                messages += "${definition.tag} 更新失败，已保留原文件，未通过校验的规则集不可用"
            }
        }
        RuleSetRefreshSummary(updated, failed, messages)
    }

    companion object {
        private const val RULESET_DIR = "rulesets"
        private const val MAX_RULESET_BYTES = 32L * 1024 * 1024
        private val fileLocks = ConcurrentHashMap<String, Any>()

        // No independent release digest is available for these raw files. Use only the fixed
        // HTTPS source selected by RuleSets, never a redirect or the user-configured DAT mirror.
        internal fun transport(client: OkHttpClient) =
            OkHttpGeoDataTransport(client.newBuilder().followRedirects(false).build())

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
