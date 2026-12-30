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
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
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
    private val cache = RuleSetCache(filesDir)
    val directory: File = cache.directory

    fun directoryPath(): String {
        directory.mkdirs()
        return directory.absolutePath
    }

    fun cachedTags(): Set<String> = cache.definitions().mapNotNullTo(mutableSetOf()) { definition ->
        if (cache.usable(definition)) definition.tag else null
    }

    /** Match the verified bytes themselves. A later path lookup could observe a different file. */
    internal fun readCached(tag: String): RuleSetCache.Snapshot? = RuleSetCache.definition(tag)?.let(cache::read)

    /** 为配置生成准备规则集：缺失的尝试下载；返回仍缺失（下载失败）的 tag 列表。 */
    suspend fun ensureAvailable(tags: Set<String>, mode: GeoDataMode): List<String> = withContext(Dispatchers.IO) {
        val transfer = transferFor(mode)
        tags.filter { tag ->
            val definition = RuleSetCache.definition(tag)
            definition == null || (!cache.usable(definition) && !download(definition, transfer).success)
        }
    }

    private fun download(definition: RuleSetDefinition, transfer: GeoDataTransfer): DownloadResult {
        val target = File(directory, definition.fileName)
        return synchronized(fileLocks.computeIfAbsent(target.absolutePath) { Any() }) {
            try {
                directory.mkdirs()
                check(Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS))
                val bytes = transfer.run { it.fetch(definition.url, RuleSetCache.MAX_BYTES, "SRS").bytes }
                // Keep content errors out of network fallback. Reject empty rules, wrong families,
                // invalid matcher data and trailing payloads even when the zlib checksum is valid.
                if (!RoutingSrs.validate(bytes, definition.kind == RuleSetKind.GEOIP)) {
                    log("WARN", LogRedactor.redact("ruleset ${definition.tag} invalid SRS content or type via ${transfer.path}"))
                    return@synchronized DownloadResult(false, false)
                }
                val changed = cache.install(definition, bytes)
                if (changed) {
                    log("INFO", LogRedactor.redact("ruleset ${definition.tag} updated via ${transfer.path} (${bytes.size} bytes)"))
                }
                DownloadResult(true, changed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("WARN", LogRedactor.redact("ruleset ${definition.tag} update failed via ${transfer.path}: ${e.javaClass.simpleName}"))
                DownloadResult(false, false)
            }
        }
    }

    /** Keep an unused GFW cache available offline without contacting the supplemental source. */
    suspend fun refreshCached(mode: GeoDataMode, requiredTags: Set<String>): RuleSetRefreshSummary = withContext(Dispatchers.IO) {
        val transfer = transferFor(mode)
        var updated = 0
        var failed = 0
        val messages = ArrayList<String>()
        for (definition in cache.definitions()) {
            if (RuleSets.isGfwTag(definition.tag) && definition.tag !in requiredTags) continue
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
        private val fileLocks = ConcurrentHashMap<String, Any>()

        // No independent release digest is available for these raw files. Use only the fixed
        // HTTPS source selected by RuleSets, never a redirect or the user-configured DAT mirror.
        internal fun transport(client: OkHttpClient) =
            OkHttpGeoDataTransport(client.newBuilder().followRedirects(false).build())
    }
}
