package com.yuybox.app.sub

import android.util.Log
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.RuleSetDefinition
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

data class RuleSetRefreshSummary(val updated: Int, val failed: Int, val messages: List<String>) {
    /** Number of actual cache replacements; unchanged bytes are successful but do not require reload. */
    val changed: Boolean get() = updated > 0
}

/**
 * 规则集缓存管理器：下载到 files/rulesets/<tag>.srs，先写 .tmp 后原子替换；
 * 下载失败保留旧文件，因此连接/重连永远使用最后一次成功的缓存。
 */
class RuleSetUpdater(
    private val filesDir: File,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build(),
    /** Allows tests to exercise validation without depending on the upstream network. */
    private val validateSrs: (ByteArray) -> Boolean = ::isValidSrs,
    private val urlForDefinition: (RuleSetDefinition) -> String = { it.url },
) {
    private data class DownloadResult(val success: Boolean, val changed: Boolean)
    val directory: File = File(filesDir, RULESET_DIR)

    fun directoryPath(): String {
        directory.mkdirs()
        return directory.absolutePath
    }

    /** 已成功缓存（存在且非空）的规则集 tag 集合，传给 ConfigGenerator.availableRuleSets。 */
    fun cachedTags(): Set<String> {
        val files = directory.listFiles() ?: return emptySet()
        return files.filter { it.isFile && it.name.endsWith(".srs") && it.length() in 1L..MAX_RULESET_BYTES &&
            runCatching { validateSrs(Files.readAllBytes(it.toPath())) }.getOrDefault(false) }
            .map { it.name.removeSuffix(".srs") }
            .toSet()
    }

    fun definitionForFileName(fileName: String): RuleSetDefinition? {
        if (!fileName.endsWith(".srs")) return null
        val tag = fileName.removeSuffix(".srs")
        val idx = tag.indexOf('-')
        if (idx <= 0) return null
        val kind = when (tag.substring(0, idx)) {
            RuleSetKind.GEOSITE.wire -> RuleSetKind.GEOSITE
            RuleSetKind.GEOIP.wire -> RuleSetKind.GEOIP
            else -> return null
        }
        return RuleSets.definition(kind, tag.substring(idx + 1))
    }

    fun cachedDefinitions(): List<RuleSetDefinition> {
        val files = directory.listFiles() ?: return emptyList()
        return files.mapNotNull { definitionForFileName(it.name) }.sortedBy { it.tag }
    }

    /** 为配置生成准备规则集：缺失的尝试下载；返回仍缺失（下载失败）的 tag 列表。 */
    suspend fun ensureAvailable(tags: Set<String>): List<String> = withContext(Dispatchers.IO) {
        val cached = cachedTags()
        val missing = tags.filter { it !in cached }
        val failed = ArrayList<String>()
        for (tag in missing) {
            val definition = tagToDefinition(tag) ?: continue
            if (!download(definition).success) failed += tag
        }
        failed
    }

    private fun tagToDefinition(tag: String): RuleSetDefinition? {
        val idx = tag.indexOf('-')
        if (idx <= 0) return null
        val kind = when (tag.substring(0, idx)) {
            RuleSetKind.GEOSITE.wire -> RuleSetKind.GEOSITE
            RuleSetKind.GEOIP.wire -> RuleSetKind.GEOIP
            else -> return null
        }
        return RuleSets.definition(kind, tag.substring(idx + 1))
    }

    private fun download(definition: RuleSetDefinition): DownloadResult {
        directory.mkdirs()
        val target = File(directory, definition.fileName)
        return synchronized(fileLocks.computeIfAbsent(target.absolutePath) { Any() }) {
          val tmp = File.createTempFile("${definition.fileName}.", ".tmp", directory)
          try {
            val request = Request.Builder()
                .url(urlForDefinition(definition))
                .header("User-Agent", "YUY-Box/1.0 (Android; sing-box 1.14.11)")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, LogRedactor.redact("ruleset ${definition.tag} HTTP ${response.code}"))
                    return DownloadResult(false, false)
                }
                val body = response.body ?: return DownloadResult(false, false)
                if (body.contentLength() > MAX_RULESET_BYTES || body.source().request(MAX_RULESET_BYTES + 1)) {
                    return DownloadResult(false, false)
                }
                val bytes = body.bytes()
                if (bytes.isEmpty()) {
                    return DownloadResult(false, false)
                }
                if (bytes.size > MAX_RULESET_BYTES) {
                    Log.w(TAG, LogRedactor.redact("ruleset ${definition.tag} too large: ${bytes.size}"))
                    return DownloadResult(false, false)
                }
                if (!validateSrs(bytes)) {
                    Log.w(TAG, LogRedactor.redact("ruleset ${definition.tag} invalid SRS format"))
                    return DownloadResult(false, false)
                }
                val oldHash = if (target.isFile && target.length() <= MAX_RULESET_BYTES) runCatching { sha256(Files.readAllBytes(target.toPath())) }.getOrNull() else null
                val newHash = sha256(bytes)
                if (oldHash == newHash) return DownloadResult(true, false)
                FileOutputStream(tmp).use { output ->
                    output.write(bytes)
                    output.flush()
                    output.fd.sync()
                }
                if (!validateSrs(Files.readAllBytes(tmp.toPath()))) return DownloadResult(false, false)
                // Same-directory ATOMIC_MOVE only. If the filesystem cannot guarantee atomicity,
                // fail and retain the previous target rather than silently downgrading the write.
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                Log.i(TAG, LogRedactor.redact("ruleset ${definition.tag} updated (${bytes.size} bytes)"))
                DownloadResult(true, true)
            }
          } catch (t: Throwable) {
            Log.w(TAG, LogRedactor.redact("ruleset ${definition.tag} download failed: ${t.javaClass.simpleName}"))
            DownloadResult(false, false)
          } finally {
              runCatching { Files.deleteIfExists(tmp.toPath()) }
          }
        }
    }

    /** 刷新所有已缓存规则集（不会主动新增未使用的规则集）。 */
    suspend fun refreshCached(): RuleSetRefreshSummary = withContext(Dispatchers.IO) {
        val definitions = cachedDefinitions()
        var updated = 0
        var failed = 0
        val messages = ArrayList<String>()
        for (definition in definitions) {
            val result = download(definition)
            if (result.changed) updated++
            if (!result.success) {
                failed++
                messages += "${definition.tag} 更新失败，继续使用旧缓存"
            }
        }
        RuleSetRefreshSummary(updated, failed, messages)
    }

    companion object {
        private const val TAG = "RuleSetUpdater"
        private const val RULESET_DIR = "rulesets"
        private const val MAX_RULESET_BYTES = 32L * 1024 * 1024
        private val fileLocks = ConcurrentHashMap<String, Any>()

        /** sing-box 1.14.11 common/srs: magic, version, zlib stream with uvarint count. */
        internal fun isValidSrs(bytes: ByteArray): Boolean {
            if (bytes.size < 12 || bytes.size > MAX_RULESET_BYTES || bytes[0].toInt() != 83 ||
                bytes[1].toInt() != 82 || bytes[2].toInt() != 83 || bytes[3].toInt() !in 1..5) return false
            val z = java.util.zip.Inflater()
            return try {
                z.setInput(bytes, 4, bytes.size - 4)
                val buffer = ByteArray(8192)
                var count = 0L
                var header = 0
                var complete = false
                var total = 0L
                while (!z.finished()) {
                    val size = z.inflate(buffer)
                    if (size == 0 && !z.finished()) return false
                    total += size
                    if (total > 128L * 1024 * 1024) return false
                    for (i in 0 until size) {
                        if (complete) break
                        if (header >= 4) return false
                        val b = buffer[i].toInt() and 255
                        count = count or ((b and 127).toLong() shl (7 * header++))
                        complete = b < 128
                    }
                }
                z.remaining == 0 && complete && count > 0 && total - header >= 3 * count
            } catch (_: java.util.zip.DataFormatException) {
                false
            } finally {
                z.end()
            }
        }

        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
