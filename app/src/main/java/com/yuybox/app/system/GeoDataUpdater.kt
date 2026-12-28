package com.yuybox.app.system

import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.app.sub.SubscriptionHttpClients
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

data class GeoDataUpdateResult(
    val success: Boolean,
    val changed: Boolean = false,
    val version: String? = null,
    val dataDate: String? = null,
    val message: String = "",
)

internal class GeoDataHttpResponse(
    val code: Int,
    val bytes: ByteArray,
    val lastModifiedMs: Long?,
)

internal interface GeoDataTransport {
    fun get(url: String, maxBytes: Long): GeoDataHttpResponse
}

internal data class GeoDataSources(
    val geositeUrl: String,
    val geositeChecksumUrl: String,
    val geoipUrl: String,
    val geoipChecksumUrl: String,
    val maxBytes: Long = 64L * 1024 * 1024,
) {
    companion object {
        /**
         * 官方 v2fly 数据（Xray/Mihomo 使用的 geosite/geoip 格式）。只允许 HTTPS。
         * 下载前先取 `.sha256sum` 边车文件；哈希未变化时不下载 27MB 主文件。
         */
        val V2FLY = GeoDataSources(
            geositeUrl = "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat",
            geositeChecksumUrl =
                "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat.sha256sum",
            geoipUrl = "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat",
            geoipChecksumUrl = "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat.sha256sum",
        )
    }
}

/**
 * geodata 在线更新通道（Mihomo/Xray 的 geosite.dat/geoip.dat）：
 * - 先取 SHA256 边车；与已安装哈希一致则跳过主文件下载（12h 定时刷新不反复下 27MB）。
 * - 主文件下载后校验 SHA256 + protobuf 顶层结构，写 staging 并再次校验。
 * - 4 个目标（files/ 与 files/mihomo/）全部用同目录临时文件原子替换；任何一步失败
 *   立即按备份回滚，保留旧数据和旧 marker/meta，错误通过返回值与日志上报。
 *   回滚本身失败时不再删除备份目录（保留现场 + 记 ERROR 日志并在返回消息里给出备份路径）。
 * - 路径：默认直连；[proxyRoute] 返回 [GeoDataProxyRoute.Ready] 时主文件与 .sha256 边车都经
 *   当前代理的本地 mixed HTTP 入站（同 `SubscriptionHttpClients.viaProxy`），并在日志/失败消息里
 *   标注 `route=proxy endpoint=...`；返回 [GeoDataProxyRoute.Unavailable] 时明确失败、不回退直连。
 * - 数据日期取 HTTP Last-Modified（没有则用本机日期），写入 `.geodata-meta` 供设置页展示。
 * - 不持 WakeLock，由 WorkManager 12h 周期调度（见 Workers.kt）。
 */
internal class GeoDataUpdater(
    private val filesDir: File,
    private val transport: GeoDataTransport = OkHttpGeoDataTransport(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val sources: GeoDataSources = GeoDataSources.V2FLY,
    private val log: (level: String, message: String) -> Unit = { _, _ -> },
    /** 测试注入：在第 idx 个目标替换前调用，抛错可验证回滚。 */
    private val beforeTargetCommit: (Int) -> Unit = {},
    /** 下载路由解析：null = 直连；非 null 时每次更新前解析（默认直连 / 可经代理 / 不可用明确失败）。 */
    private val proxyRoute: (() -> GeoDataProxyRoute)? = null,
    /** 经代理时构造传输（测试可注入 FakeTransport）。 */
    private val proxyTransportFactory: (LocalProxyEndpoint) -> GeoDataTransport = {
        OkHttpGeoDataTransport.viaProxy(it)
    },
    /** 测试注入：在回滚还原第 idx 个目标前调用，抛错可验证“回滚失败保留备份”。 */
    private val beforeRollbackRestore: (Int) -> Unit = {},
) {
    suspend fun update(): GeoDataUpdateResult = withContext(Dispatchers.IO) { updateBlocking() }

    fun updateBlocking(): GeoDataUpdateResult = synchronized(updateLock) {
        // 路由解析失败也按“已要求经代理但不可用”处理，不静默回退直连。
        val route: GeoDataProxyRoute = runCatching { proxyRoute?.invoke() }.getOrElse { t ->
            GeoDataProxyRoute.Unavailable(
                "解析 geodata 下载路径失败：${t.message ?: t.javaClass.simpleName}（不会回退直连）",
            )
        } ?: GeoDataProxyRoute.Direct
        val pathLog = GeoDataUpdatePolicy.logPath(route)
        try {
            if (route is GeoDataProxyRoute.Unavailable) {
                // 已要求经代理但本地入口不可用：明确失败，绝不回退直连下载。
                throw IOException(route.reason)
            }
            val activeTransport = when (route) {
                GeoDataProxyRoute.Direct -> transport
                is GeoDataProxyRoute.Ready -> proxyTransportFactory(route.endpoint)
                is GeoDataProxyRoute.Unavailable -> error("unreachable")
            }
            log("INFO", "[geodata] update path: $pathLog")
            doUpdate(activeTransport)
        } catch (t: Throwable) {
            val message = t.message ?: t.javaClass.simpleName
            log("ERROR", "[geodata] update failed, keeping existing data ($pathLog): $message")
            GeoDataUpdateResult(success = false, message = "$message（$pathLog）")
        }
    }

    private fun doUpdate(activeTransport: GeoDataTransport): GeoDataUpdateResult {
        requireHttps(sources.geositeUrl, "geosite")
        requireHttps(sources.geositeChecksumUrl, "geosite-checksum")
        requireHttps(sources.geoipUrl, "geoip")
        requireHttps(sources.geoipChecksumUrl, "geoip-checksum")

        val currentMeta = GeoDataProvisioner.readMeta(filesDir)
        val markerText = runCatching {
            val marker = File(filesDir, GeoDataProvisioner.MARKER_FILE)
            if (marker.isFile) marker.readText().trim() else ""
        }.getOrNull().orEmpty()
        val currentUsable = currentMeta != null && markerText == currentMeta.version

        // 先取两边的 SHA256 边车（很小），哈希没变就不下载主文件。边车与主文件走同一路径（直连/经代理）。
        val geositeSum = fetchChecksum(activeTransport, sources.geositeChecksumUrl, "geosite")
        val geoipSum = fetchChecksum(activeTransport, sources.geoipChecksumUrl, "geoip")

        val localGeosite = File(filesDir, GeoDataProvisioner.GEOSITE_FILE)
        val localGeoip = File(filesDir, GeoDataProvisioner.GEOIP_FILE)
        val reusableMeta = if (currentUsable) currentMeta else null
        val geositeSame = reusableMeta != null &&
            reusableMeta.geositeSha256 == geositeSum &&
            localGeosite.isFile &&
            GeoDataProvisioner.sha256Hex(localGeosite) == geositeSum
        val geoipSame = reusableMeta != null &&
            reusableMeta.geoipSha256 == geoipSum &&
            localGeoip.isFile &&
            GeoDataProvisioner.sha256Hex(localGeoip) == geoipSum

        if (geositeSame && geoipSame && reusableMeta != null) {
            val mihomoDir = File(filesDir, GeoDataProvisioner.MIHOMO_DIR)
            // 副本校验按 SHA256（不是只看长度 > 0）：副本缺失、被截断或同长度篡改都从 files/ 主文件原子重装。
            val copiesOk = listOf(GeoDataProvisioner.GEOSITE_FILE, GeoDataProvisioner.GEOIP_FILE)
                .all { name ->
                    val copy = File(mihomoDir, name)
                    val expected = if (name == GeoDataProvisioner.GEOSITE_FILE) {
                        reusableMeta.geositeSha256
                    } else {
                        reusableMeta.geoipSha256
                    }
                    copy.isFile && copy.length() > 0L &&
                        runCatching { GeoDataProvisioner.sha256Hex(copy) }.getOrNull()
                            ?.equals(expected, ignoreCase = true) == true
                }
            if (!copiesOk) {
                // 主文件完好但 mihomo 副本缺失：从 files/ 重新原子安装，仍算一次修复。
                GeoDataProvisioner.installFromFile(
                    localGeosite,
                    File(mihomoDir, GeoDataProvisioner.GEOSITE_FILE),
                    reusableMeta.geositeSha256,
                    "${GeoDataProvisioner.MIHOMO_DIR}/${GeoDataProvisioner.GEOSITE_FILE}",
                )
                GeoDataProvisioner.installFromFile(
                    localGeoip,
                    File(mihomoDir, GeoDataProvisioner.GEOIP_FILE),
                    reusableMeta.geoipSha256,
                    "${GeoDataProvisioner.MIHOMO_DIR}/${GeoDataProvisioner.GEOIP_FILE}",
                )
                log("INFO", "[geodata] restored missing mihomo copies; version=${reusableMeta.version}")
                return GeoDataUpdateResult(
                    success = true,
                    changed = true,
                    version = reusableMeta.version,
                    dataDate = reusableMeta.dataDate,
                    message = "已修复 Mihomo geodata 副本",
                )
            }
            log("INFO", "[geodata] already up to date: date=${reusableMeta.dataDate}")
            return GeoDataUpdateResult(
                success = true,
                changed = false,
                version = reusableMeta.version,
                dataDate = reusableMeta.dataDate,
                message = "已是最新数据",
            )
        }

        cleanupStaleWorkDirs()
        val workId = UUID.randomUUID().toString()
        val stagingDir = File(filesDir, ".geodata-staging-$workId")
        val backupDir = File(filesDir, ".geodata-backup-$workId")
        if (!stagingDir.mkdirs() || !backupDir.mkdirs()) {
            throw IOException("无法创建 geodata 临时目录")
        }
        // 回滚失败时必须保留备份目录（取证现场）；只有本次正常结束/回滚成功才清理。
        var keepBackupDir = false
        try {
            val lastModified = ArrayList<Long>()
            val stagedGeosite = File(stagingDir, GeoDataProvisioner.GEOSITE_FILE)
            if (geositeSame) {
                Files.copy(localGeosite.toPath(), stagedGeosite.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } else {
                downloadToFile(activeTransport, sources.geositeUrl, geositeSum, "geosite", stagedGeosite)?.let(lastModified::add)
            }
            val stagedGeoip = File(stagingDir, GeoDataProvisioner.GEOIP_FILE)
            if (geoipSame) {
                Files.copy(localGeoip.toPath(), stagedGeoip.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } else {
                downloadToFile(activeTransport, sources.geoipUrl, geoipSum, "geoip", stagedGeoip)?.let(lastModified::add)
            }
            // staging 落盘后再校验一次（防止写入/磁盘问题）。
            GeoDataProvisioner.verifyOrThrow(stagedGeosite, geositeSum, "staging/geosite.dat")
            GeoDataProvisioner.verifyOrThrow(stagedGeoip, geoipSum, "staging/geoip.dat")

            val dataDate = pickDate(lastModified)
            val version = buildVersion(dataDate, geositeSum, geoipSum)
            val meta = GeoDataMeta(
                version = version,
                dataDate = dataDate,
                updatedAtMs = nowMs(),
                geositeSha256 = geositeSum,
                geoipSha256 = geoipSum,
            )

            val mihomoDir = File(filesDir, GeoDataProvisioner.MIHOMO_DIR)
            val targets = listOf(
                File(filesDir, GeoDataProvisioner.GEOSITE_FILE) to stagedGeosite,
                File(filesDir, GeoDataProvisioner.GEOIP_FILE) to stagedGeoip,
                File(mihomoDir, GeoDataProvisioner.GEOSITE_FILE) to stagedGeosite,
                File(mihomoDir, GeoDataProvisioner.GEOIP_FILE) to stagedGeoip,
            )
            val metaFile = File(filesDir, GeoDataProvisioner.META_FILE)
            val markerFile = File(filesDir, GeoDataProvisioner.MARKER_FILE)
            val backupPaths = targets.map { it.first } + listOf(metaFile, markerFile)

            val existed = BooleanArray(backupPaths.size)
            backupPaths.forEachIndexed { idx, path ->
                if (path.isFile) {
                    Files.copy(
                        path.toPath(),
                        File(backupDir, "b$idx").toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                    existed[idx] = true
                }
            }

            try {
                targets.forEachIndexed { idx, (target, source) ->
                    beforeTargetCommit(idx)
                    val expected = if (idx == 0 || idx == 2) geositeSum else geoipSum
                    val label = target.relativeTo(filesDir).path
                    GeoDataProvisioner.installFromFile(source, target, expected, label)
                }
                // meta 先写、marker 最后写：marker 是提交点。
                GeoDataProvisioner.writeMetaAtomically(filesDir, meta)
                GeoDataProvisioner.writeMarkerAtomically(markerFile, version)
                GeoDataProvisioner.verifyAll(filesDir, geositeSum, geoipSum)
            } catch (t: Throwable) {
                val failures = rollback(backupPaths, existed, backupDir)
                if (failures.isNotEmpty()) {
                    // 回滚失败：不删备份目录，保留现场并记 ERROR；返回消息带上备份路径供人工恢复。
                    keepBackupDir = true
                    val message = "geodata 更新失败且回滚不完整：${t.message ?: t.javaClass.simpleName}；" +
                        "未能还原：${failures.joinToString("; ")}；" +
                        "备份保留于 ${backupDir.absolutePath}（未删除，供取证/手动恢复）"
                    log("ERROR", "[geodata] $message")
                    throw IOException(message, t)
                }
                throw t
            }

            log(
                "INFO",
                "[geodata] updated: version=$version date=$dataDate " +
                    "geosite=${stagedGeosite.length()} geoip=${stagedGeoip.length()}",
            )
            return GeoDataUpdateResult(
                success = true,
                changed = true,
                version = version,
                dataDate = dataDate,
                message = "已更新到 $dataDate 数据",
            )
        } finally {
            runCatching { stagingDir.deleteRecursively() }
            runCatching { if (!keepBackupDir) backupDir.deleteRecursively() }
        }
    }

    /**
     * 按备份还原目标文件并返回失败项（不吞错）：任何一项还原失败都记 ERROR 并返回给调用方，
     * 由调用方保留备份目录（不要在回滚失败后删除现场）。
     */
    private fun rollback(backupPaths: List<File>, existed: BooleanArray, backupDir: File): List<String> {
        val failures = ArrayList<String>()
        backupPaths.forEachIndexed { idx, path ->
            val outcome = runCatching {
                beforeRollbackRestore(idx)
                if (existed[idx]) {
                    val parent = path.parentFile
                    if (parent != null && !parent.isDirectory) parent.mkdirs()
                    val tmp = File.createTempFile("${path.name}.", ".restore.tmp", parent)
                    try {
                        Files.copy(
                            File(backupDir, "b$idx").toPath(),
                            tmp.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                        GeoDataProvisioner.moveReplace(tmp, path)
                    } finally {
                        runCatching { Files.deleteIfExists(tmp.toPath()) }
                    }
                } else {
                    Files.deleteIfExists(path.toPath())
                }
            }
            val error = outcome.exceptionOrNull()
            if (error != null) {
                val label = runCatching { path.relativeTo(filesDir).path }.getOrDefault(path.name)
                val detail = "${error.javaClass.simpleName}: ${error.message ?: ""}"
                failures += "$label ($detail)"
                runCatching { log("ERROR", "[geodata] rollback failed for $label: $detail") }
            }
        }
        return failures
    }

    private fun downloadToFile(
        activeTransport: GeoDataTransport,
        url: String,
        expectedSha256: String,
        label: String,
        target: File,
    ): Long? {
        val response = activeTransport.get(url, sources.maxBytes)
        if (response.code !in 200..299) throw IOException("$label HTTP ${response.code}")
        if (response.bytes.isEmpty()) throw IOException("$label 下载内容为空")
        if (response.bytes.size.toLong() > sources.maxBytes) {
            throw IOException("$label 下载内容过大：${response.bytes.size} bytes")
        }
        val actual = GeoDataProvisioner.sha256Hex(response.bytes)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw IOException("$label SHA256 校验失败（期望 $expectedSha256，实际 $actual）")
        }
        if (!GeoDataFormat.isValidDat(response.bytes, requiredCode = "cn")) {
            throw IOException("$label 不是有效的 geosite/geoip 数据（protobuf 结构校验失败）")
        }
        target.outputStream().use { output ->
            output.write(response.bytes)
            output.flush()
            output.fd.sync()
        }
        return response.lastModifiedMs
    }

    private fun fetchChecksum(activeTransport: GeoDataTransport, url: String, label: String): String {
        val response = activeTransport.get(url, 64 * 1024)
        if (response.code !in 200..299) throw IOException("$label checksum HTTP ${response.code}")
        val text = String(response.bytes, Charsets.UTF_8).trim()
        val match = Regex("^([0-9a-fA-F]{64})").find(text)
            ?: throw IOException("$label checksum 文件格式无效")
        return match.groupValues[1].lowercase(Locale.US)
    }

    private fun requireHttps(url: String, label: String) {
        if (!url.startsWith("https://")) throw IOException("$label 更新地址必须使用 HTTPS：$url")
    }

    private fun pickDate(lastModified: List<Long>): String {
        val latest = lastModified.maxOrNull()
        if (latest != null && latest > 0L) return formatDate(latest)
        return formatDate(nowMs())
    }

    private fun buildVersion(dataDate: String, geositeSha256: String, geoipSha256: String): String =
        "v2fly-${dataDate.replace("-", "")}-${geositeSha256.take(8)}${geoipSha256.take(8)}"

    private fun formatDate(epochMs: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(epochMs))
    }

    private fun cleanupStaleWorkDirs() {
        val files = filesDir.listFiles() ?: return
        for (file in files) {
            if (!file.isDirectory) continue
            val name = file.name
            if (name.startsWith(".geodata-staging-")) {
                runCatching { file.deleteRecursively() }
            } else if (name.startsWith(".geodata-backup-")) {
                // 回滚失败保留的备份是取证现场：不在下次更新时立刻删掉，只清理超过保留期的旧备份。
                if (nowMs() - file.lastModified() > BACKUP_RETENTION_MS) {
                    runCatching { file.deleteRecursively() }
                }
            }
        }
    }

    companion object {
        private val updateLock = Any()

        /** 回滚失败保留的备份目录保留期（7 天）；未过期不自动清理。 */
        internal const val BACKUP_RETENTION_MS: Long = 7L * 24 * 60 * 60 * 1000
    }
}

/** geosite.dat/geoip.dat 的最小 protobuf 顶层结构校验（Data 列表，entry 含 code 与重复条目）。 */
internal object GeoDataFormat {
    fun isValidDat(bytes: ByteArray, requiredCode: String? = null): Boolean {
        var i = 0
        var records = 0
        var foundRequired = requiredCode == null
        while (i < bytes.size) {
            val tag = readVarint(bytes, i) ?: return false
            i = tag.second
            // 顶层为 repeated GeoSite/GeoIP entry = 1（length-delimited）。
            if (tag.first != 0x0A) return false
            val length = readVarint(bytes, i) ?: return false
            i = length.second
            if (length.first <= 0 || length.first > bytes.size - i) return false
            val code = entryCode(bytes, i, length.first) ?: return false
            if (!foundRequired && code.equals(requiredCode, ignoreCase = true)) foundRequired = true
            i += length.first
            records++
            if (records > 100_000) return false
        }
        return records > 0 && foundRequired
    }

    private fun entryCode(bytes: ByteArray, start: Int, length: Int): String? {
        var i = start
        val end = start + length
        var code: String? = null
        while (i < end) {
            val tag = readVarint(bytes, i) ?: return null
            i = tag.second
            val field = tag.first ushr 3
            val wireType = tag.first and 7
            // entry 的字段 1（code 字符串）与字段 2（重复子消息）都是 length-delimited。
            if (wireType != 2) return null
            val size = readVarint(bytes, i) ?: return null
            i = size.second
            if (size.first <= 0 || size.first > end - i) return null
            when (field) {
                1 -> {
                    if (code != null || size.first > 64) return null
                    code = String(bytes, i, size.first, Charsets.UTF_8)
                }
                2 -> Unit
                else -> return null
            }
            i += size.first
        }
        return code?.takeIf { it.isNotEmpty() }
    }

    private fun readVarint(bytes: ByteArray, start: Int): Pair<Int, Int>? {
        var result = 0
        var shift = 0
        var i = start
        while (i < bytes.size && shift <= 28) {
            val current = bytes[i].toInt() and 0xFF
            result = result or ((current and 0x7F) shl shift)
            i++
            if (current and 0x80 == 0) return result to i
            shift += 7
        }
        return null
    }
}

internal class OkHttpGeoDataTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS)
        .followRedirects(true)
        .build(),
) : GeoDataTransport {
    override fun get(url: String, maxBytes: Long): GeoDataHttpResponse {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "YUY-Box/1.0 (Android) geodata-updater")
            .build()
        client.newCall(request).execute().use { response ->
            val code = response.code
            val lastModified = response.header("Last-Modified")?.let { parseHttpDate(it) }
                ?: response.sentRequestAtMillis.takeIf { code in 200..299 }
            val body = response.body
            if (body == null) return GeoDataHttpResponse(code, ByteArray(0), lastModified)
            val length = body.contentLength()
            if (length > maxBytes) throw IOException("响应过大：$length bytes")
            val bytes = body.byteStream().use { readLimited(it, maxBytes) }
            return GeoDataHttpResponse(code, bytes, lastModified)
        }
    }

    private fun readLimited(input: InputStream, maxBytes: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw IOException("响应超过上限：$maxBytes bytes")
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun parseHttpDate(value: String): Long? = runCatching {
        java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant()
            .toEpochMilli()
    }.getOrNull()

    companion object {
        /**
         * 经当前代理本地 mixed HTTP 入站下载 geodata（主文件与 .sha256 边车同一客户端）：
         * 复用订阅下载的代理客户端构造（`SubscriptionHttpClients.viaProxy`：Proxy.Type.HTTP +
         * 可选的 Proxy-Authorization），只把读/总超时调到 geodata 需要的大文件值。
         * 显式 Proxy 不会在代理不通时回退直连；失败由调用方按 `route=proxy` 明确上报。
         */
        fun viaProxy(endpoint: LocalProxyEndpoint): OkHttpGeoDataTransport =
            OkHttpGeoDataTransport(
                SubscriptionHttpClients.viaProxy(endpoint).newBuilder()
                    .readTimeout(90, TimeUnit.SECONDS)
                    .callTimeout(240, TimeUnit.SECONDS)
                    .build(),
            )
    }
}
