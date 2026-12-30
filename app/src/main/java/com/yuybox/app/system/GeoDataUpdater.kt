package com.yuybox.app.system

import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.app.sub.SubscriptionHttpClients
import com.yuybox.core.model.GeoDataMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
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
    val path: GeoDataPath? = null,
    val usedMirror: Boolean = false,
    val usedApi: Boolean = false,
    val failure: GeoDataFailure? = null,
    val check: GeoDataCheck? = null,
)

/** Only an HTTP/transport failure may trigger a different download path. */
internal class GeoDataNetworkFailure(
    message: String,
    cause: Throwable? = null,
    val httpCode: Int? = (cause as? GeoDataNetworkFailure)?.httpCode,
) : IOException(message, cause)

private class GeoDataProxyFailure(val issue: GeoDataIssue, message: String) : IllegalStateException(message)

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
    // The lite archive omits GFW. Use the same provider as the sing-box GFW rule set.
    val gfwUrl: String = "https://github.com/MetaCubeX/meta-rules-dat/releases/download/latest/geosite.dat",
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
 * - 自动使用系统网络，传输失败时可从头经已连接的 mixed 入站重试一次。强制模式绝不换路。
 * - 数据日期取官方 Last-Modified 或发布信息（没有则标记未知），写入 `.geodata-meta` 供设置页展示。
 * - 不持 WakeLock，由 WorkManager 12h 周期调度（见 Workers.kt）。
 */
internal class GeoDataUpdater(
    private val filesDir: File,
    private val transport: GeoDataTransport? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val sources: GeoDataSources = GeoDataSources.V2FLY,
    private val log: (level: String, message: String) -> Unit = { _, _ -> },
    /** 测试注入：在第 idx 个目标替换前调用，抛错可验证回滚。 */
    private val beforeTargetCommit: (Int) -> Unit = {},
    private val proxyRoute: () -> GeoDataProxyRoute = { GeoDataProxyRoute.Disconnected },
    private val directTransportFactory: () -> GeoDataTransport = { error("未配置强制直连通道") },
    /** 经代理时构造传输（测试可注入 FakeTransport）。 */
    private val proxyTransportFactory: (LocalProxyEndpoint) -> GeoDataTransport = {
        OkHttpGeoDataTransport.viaProxy(it)
    },
    /** 测试注入：在回滚还原第 idx 个目标前调用，抛错可验证“回滚失败保留备份”。 */
    private val beforeRollbackRestore: (Int) -> Unit = {},
) {
    private val _lastUpdate = MutableStateFlow<GeoDataUpdateResult?>(null)
    val lastUpdate = _lastUpdate.asStateFlow()

    suspend fun update(includeGfw: Boolean, mode: GeoDataMode, mirror: String): GeoDataUpdateResult =
        withContext(Dispatchers.IO) { updateBlocking(includeGfw, mode, mirror) }

    fun updateBlocking(
        includeGfw: Boolean = false,
        mode: GeoDataMode = GeoDataMode.AUTO,
        mirror: String = "",
    ): GeoDataUpdateResult =
        synchronized(GeoDataTransaction.lock) {
            var path = when (mode) {
                GeoDataMode.AUTO -> GeoDataPath.SYSTEM
                GeoDataMode.DIRECT -> GeoDataPath.DIRECT
                GeoDataMode.PROXY -> GeoDataPath.PROXY
            }
            var systemError: GeoDataNetworkFailure? = null
            val outcome = try {
                GeoDataTransaction.recover(filesDir, log)
                log("INFO", "[geodata] update route=${path.name.lowercase()}")
                val origin = geoMirrorOrigin(mirror) ?: throw IOException("镜像地址无效，请填写 HTTPS 域名或清空")
                fun attempt(client: GeoDataTransport): GeoDataUpdateResult {
                    val downloads = GeoDataDownloads(client, origin)
                    val result = doUpdate(downloads, includeGfw)
                    // The install has already committed. A status write cannot undo it or suppress reload.
                    val check = GeoDataCheck(checkNotNull(result.version), nowMs(), path, downloads.usedApi, downloads.usedMirror)
                    try {
                        check.save(filesDir)
                    } catch (e: Exception) {
                        log("WARN", "[geodata] cannot record successful check (${e.javaClass.simpleName})")
                    }
                    log("INFO", "[geodata] verified route=${path.name.lowercase()} api=${downloads.usedApi} mirror=${downloads.usedMirror}")
                    return result.copy(
                        dataDate = result.dataDate?.takeUnless { it == GeoDataProvisioner.UNKNOWN_DATE },
                        path = path, usedApi = downloads.usedApi, usedMirror = downloads.usedMirror, check = check,
                    )
                }
                when (mode) {
                    GeoDataMode.DIRECT -> attempt(directTransportFactory())
                    GeoDataMode.PROXY -> attempt(proxyTransport(proxyRoute()))
                    GeoDataMode.AUTO -> try {
                        // A fresh pool cannot reuse an old socket after the user changes VPNs.
                        attempt(transport ?: OkHttpGeoDataTransport())
                    } catch (e: GeoDataNetworkFailure) {
                        // Consult the live session after the failure. Restart the entire batch so
                        // no checksum from the failed channel is paired with a different source.
                        val route = proxyRoute()
                        if (route === GeoDataProxyRoute.Disconnected) throw e
                        systemError = e
                        path = GeoDataPath.SYSTEM_THEN_PROXY
                        log("WARN", "[geodata] route=system failed (${e.message}), retry route=proxy")
                        attempt(proxyTransport(route))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val label = when (path) {
                    GeoDataPath.SYSTEM -> "系统网络"
                    GeoDataPath.DIRECT -> "强制直连"
                    GeoDataPath.PROXY -> "YUY-Box 代理（不回退直连）"
                    GeoDataPath.SYSTEM_THEN_PROXY -> "系统网络：${systemError?.message}；YUY-Box 代理"
                }
                val message = "$label：${e.message ?: e.javaClass.simpleName}"
                log("ERROR", "[geodata] update failed, keeping existing data (route=${path.name.lowercase()}): $message")
                val issue = when (e) {
                    is GeoDataProxyFailure -> e.issue
                    is GeoDataNetworkFailure -> GeoDataIssue.NETWORK
                    else -> GeoDataIssue.OTHER
                }
                val failure = GeoDataFailure(path, issue, (e as? GeoDataNetworkFailure)?.httpCode, systemError?.httpCode)
                GeoDataUpdateResult(success = false, message = message, path = path, failure = failure)
            }
            _lastUpdate.value = outcome
            outcome
        }

    private fun proxyTransport(route: GeoDataProxyRoute): GeoDataTransport {
        val client = when (route) {
            GeoDataProxyRoute.Disconnected -> throw GeoDataProxyFailure(GeoDataIssue.DISCONNECTED, "当前未连接代理，请先连接 YUY-Box 并开启本地入站")
            is GeoDataProxyRoute.Unavailable -> throw GeoDataProxyFailure(route.issue, route.reason)
            is GeoDataProxyRoute.Ready -> proxyTransportFactory(route.endpoint)
        }
        return object : GeoDataTransport {
            override fun get(url: String, maxBytes: Long): GeoDataHttpResponse {
                if (proxyRoute() !== route) throw GeoDataProxyFailure(GeoDataIssue.SESSION_CHANGED, "代理会话已更换，请重新更新")
                return client.get(url, maxBytes)
            }
        }
    }

    private fun doUpdate(downloads: GeoDataDownloads, includeGfw: Boolean): GeoDataUpdateResult {
        requireHttps(sources.geositeUrl, "geosite")
        requireHttps(sources.geositeChecksumUrl, "geosite-checksum")
        requireHttps(sources.geoipUrl, "geoip")
        requireHttps(sources.geoipChecksumUrl, "geoip-checksum")

        val currentMeta = GeoDataProvisioner.readMeta(filesDir)
        val markerText = GeoDataProvisioner.readMarkerText(filesDir)
        val currentUsable = currentMeta != null && markerText == currentMeta.version

        // 先取两边的 SHA256 边车（很小），哈希没变就不下载主文件。边车与主文件走同一路径（直连/经代理）。
        val baseSum = downloads.checksum(sources.geositeUrl, sources.geositeChecksumUrl, "geosite")
        val geoipSum = downloads.checksum(sources.geoipUrl, sources.geoipChecksumUrl, "geoip")
        // Ordinary DLC installations have no dependency on the supplemental provider. Once
        // selected, keep GFW on subsequent scheduled updates, even when only the DLC changed.
        val gfwSum = if (includeGfw || currentMeta?.gfwSourceSha256 != null || markerText.startsWith(GFW_VERSION)) {
            requireHttps(sources.gfwUrl, "GFW")
            downloads.checksum(sources.gfwUrl, sources.gfwUrl + ".sha256sum", "GFW")
        } else null

        val localGeosite = File(filesDir, GeoDataProvisioner.GEOSITE_FILE)
        val localGeoip = File(filesDir, GeoDataProvisioner.GEOIP_FILE)
        val reusableMeta = if (currentUsable) currentMeta else null
        val geositeSame = reusableMeta != null &&
            reusableMeta.baseGeositeSha256 == baseSum && reusableMeta.gfwSourceSha256 == gfwSum &&
            localGeosite.isFile &&
            GeoDataProvisioner.sha256Hex(localGeosite) == reusableMeta.geositeSha256
        val geoipSame = reusableMeta != null &&
            reusableMeta.geoipSha256 == geoipSum &&
            localGeoip.isFile &&
            GeoDataProvisioner.sha256Hex(localGeoip) == geoipSum

        if (geositeSame && geoipSame) {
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
            val geositeSum = if (geositeSame) {
                Files.copy(localGeosite.toPath(), stagedGeosite.toPath(), StandardCopyOption.REPLACE_EXISTING)
                reusableMeta.geositeSha256
            } else {
                // Adding GFW to a verified plain DLC does not require another base download.
                if (reusableMeta?.geositeSha256 == baseSum && localGeosite.isFile &&
                    GeoDataProvisioner.sha256Hex(localGeosite) == baseSum) {
                    Files.copy(localGeosite.toPath(), stagedGeosite.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } else {
                    downloadToFile(downloads, sources.geositeUrl, "geosite", stagedGeosite)?.let(lastModified::add)
                }
                if (gfwSum == null) baseSum else {
                    GeoDataProvisioner.verifyOrThrow(stagedGeosite, baseSum, "staging/dlc.dat")
                    val supplement = downloads.download(sources.gfwUrl, sources.maxBytes, "GFW")
                    supplement.lastModifiedMs?.let(lastModified::add)
                    appendGfw(stagedGeosite, supplement.bytes)
                }
            }
            val stagedGeoip = File(stagingDir, GeoDataProvisioner.GEOIP_FILE)
            if (geoipSame) {
                Files.copy(localGeoip.toPath(), stagedGeoip.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } else {
                downloadToFile(downloads, sources.geoipUrl, "geoip", stagedGeoip)?.let(lastModified::add)
            }
            // staging 落盘后再校验一次（防止写入/磁盘问题）。
            GeoDataProvisioner.verifyOrThrow(stagedGeosite, geositeSum, "staging/geosite.dat")
            GeoDataProvisioner.verifyOrThrow(stagedGeoip, geoipSum, "staging/geoip.dat")

            // MetaCubeX republishes the whole archive when unrelated lists change. Record the
            // new source hash without replacing identical files or restarting a live tunnel.
            if (geoipSame && gfwSum != null && reusableMeta.gfwSourceSha256 != gfwSum &&
                reusableMeta.baseGeositeSha256 == baseSum && reusableMeta.geositeSha256 == geositeSum &&
                runCatching { GeoDataProvisioner.verifyAll(filesDir, geositeSum, geoipSum) }.isSuccess) {
                GeoDataProvisioner.writeMetaAtomically(filesDir, reusableMeta.copy(gfwSourceSha256 = gfwSum))
                return GeoDataUpdateResult(success = true, version = reusableMeta.version,
                    dataDate = reusableMeta.dataDate, message = "已是最新数据")
            }

            val dataDate = pickDate(lastModified)
            val version = buildVersion(dataDate, geositeSum, geoipSum, gfwSum != null)
            val meta = GeoDataMeta(
                version = version,
                dataDate = dataDate,
                updatedAtMs = nowMs(),
                geositeSha256 = geositeSum,
                geoipSha256 = geoipSum,
                baseGeositeSha256 = baseSum,
                gfwSourceSha256 = gfwSum,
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

            val existed = BooleanArray(backupPaths.size) { backupPaths[it].isFile }
            GeoDataTransaction.prepare(filesDir, backupDir, meta)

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
                GeoDataTransaction.complete(backupDir)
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
                GeoDataTransaction.complete(backupDir)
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
                message = if (dataDate == GeoDataProvisioner.UNKNOWN_DATE) "已更新数据" else "已更新到 $dataDate 数据",
            )
        } finally {
            runCatching { stagingDir.deleteRecursively() }
            runCatching { if (!keepBackupDir && !GeoDataTransaction.hasJournal(backupDir)) backupDir.deleteRecursively() }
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

    /** Keep all V2fly categories byte-for-byte. Replacing the entire DLC would also change
     * CN, ads and other lists. Detect a conflicting record before committing either copy. */
    private fun appendGfw(base: File, source: ByteArray): String {
        val record = GeoDataFormat.gfwEntry(source)
            ?: throw IOException("MetaCubeX GeoSite 数据损坏或缺少有效 GFW 条目")
        if (base.length() + record.size > sources.maxBytes) throw IOException("合并 GFW 后 GeoSite 数据过大")
        val expected = GeoDataProvisioner.sha256Hex(base, record)
        FileOutputStream(base, true).use { output ->
            output.write(record)
            output.fd.sync()
        }
        if (GeoDataFormat.codes(base)?.containsAll(listOf("cn", "gfw")) != true) {
            throw IOException("合并 GFW 后 GeoSite 数据无效或标签重复")
        }
        return expected
    }

    private fun downloadToFile(
        downloads: GeoDataDownloads,
        url: String,
        label: String,
        target: File,
    ): Long? {
        val response = downloads.download(url, sources.maxBytes, label)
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

    private fun requireHttps(url: String, label: String) {
        if (!url.startsWith("https://")) throw IOException("$label 更新地址必须使用 HTTPS")
    }

    private fun pickDate(lastModified: List<Long>): String {
        val latest = lastModified.maxOrNull()
        if (latest != null && latest > 0L) return formatDate(latest)
        return GeoDataProvisioner.UNKNOWN_DATE
    }

    private fun buildVersion(dataDate: String, geositeSha256: String, geoipSha256: String, gfw: Boolean): String =
        (if (gfw) GFW_VERSION else "v2fly-") + dataDate.replace("-", "") + "-" + geositeSha256.take(8) + geoipSha256.take(8)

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
                if (!GeoDataTransaction.hasJournal(file) && nowMs() - file.lastModified() > BACKUP_RETENTION_MS) {
                    runCatching { file.deleteRecursively() }
                }
            }
        }
    }

    companion object {
        private const val GFW_VERSION = "v2fly-gfw-"
        /** 回滚失败保留的备份目录保留期（7 天）；未过期不自动清理。 */
        internal const val BACKUP_RETENTION_MS: Long = 7L * 24 * 60 * 60 * 1000
    }
}

internal class OkHttpGeoDataTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(false)
        .build(),
) : GeoDataTransport {
    override fun get(url: String, maxBytes: Long): GeoDataHttpResponse {
        val request = Request.Builder()
            .url(url)
            .apply {
                if (url.startsWith("https://api.github.com/repos/") && "/releases/assets/" in url) {
                    header("Accept", "application/octet-stream")
                }
            }
            .header("User-Agent", "YUY-Box/1.0 (Android) geodata-updater")
            .build()
        client.newCall(request).execute().use { response ->
            val code = response.code
            val lastModified = response.header("Last-Modified")?.let { parseHttpDate(it) }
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
            forLargeFiles(SubscriptionHttpClients.viaProxy(endpoint))

        fun forLargeFiles(client: OkHttpClient): OkHttpGeoDataTransport =
            OkHttpGeoDataTransport(
                client.newBuilder()
                    .readTimeout(90, TimeUnit.SECONDS)
                    .callTimeout(240, TimeUnit.SECONDS)
                    .build(),
            )
    }
}
