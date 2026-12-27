package com.yuybox.app.system

import android.content.Context
import com.yuybox.app.logging.PersistentLog
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * 离线 geodata 供应器（Mihomo/Xray 共用一套 Xray v26.9.30 官方 geosite.dat/geoip.dat）：
 * - 资产随 APK 打包（app/src/main/assets/geodata），首次使用或版本标记变化时解压到 files/ 与 files/mihomo/；
 * - 运行时完全离线，不触发 Mihomo/Xray 的 geodata 在线下载；
 * - Xray 读取 files/geosite.dat + files/geoip.dat（xray.location.asset=filesDir）；
 * - Mihomo 读取 files/mihomo/geosite.dat + geoip.dat（大小写不敏感匹配，config 使用 geodata-mode:true）。
 */
object GeoDataProvisioner {
    const val VERSION = "xray-v26.9.30-geodata-20261227"
    private const val GEOSITE_FILE = "geosite.dat"
    private const val GEOIP_FILE = "geoip.dat"
    private const val GEOSITE_ASSET = "geodata/geosite.dat"
    private const val GEOIP_ASSET = "geodata/geoip.dat"
    private const val MARKER_FILE = ".geodata-version"
    private const val MIHOMO_DIR = "mihomo"
    const val GEOSITE_SHA256 = "51211fde21696bbde05d1102f47f586261e98987a3cae23f7dd1cd742c62c2d2"
    const val GEOIP_SHA256 = "3cf2236c19063c1c80803368cca5ff589c5033129fdf9ba154230c689b81fc2a"

    private val lock = Any()

    fun ensure(context: Context) {
        synchronized(lock) {
            val assets = context.assets
            ensureLocked(
                filesDir = context.filesDir,
                openAsset = { path -> assets.open(path) },
                onProvisioned = { message -> PersistentLog.append("INFO", message) },
                onFailed = { message -> PersistentLog.append("ERROR", message) },
            )
        }
    }

    /**
     * 可单测的供应入口（不依赖 Android Context/AssetManager）：
     * - marker 命中当前 VERSION 时，每次启动都对 4 个目标文件做真实 SHA256 校验，缺失/损坏直接抛错；
     * - marker 缺失/版本变化或首次安装时，从资产复制到临时文件并校验 SHA256，通过后才原子替换目标；
     * - 任一步失败都抛 IllegalStateException，调用方必须拒绝启动 Mihomo/Xray（fail-closed）。
     */
    internal fun ensureLocked(
        filesDir: File,
        openAsset: (String) -> InputStream,
        geositeSha256: String = GEOSITE_SHA256,
        geoipSha256: String = GEOIP_SHA256,
        onProvisioned: (String) -> Unit = {},
        onFailed: (String) -> Unit = {},
    ) {
        try {
            ensureOrThrow(filesDir, openAsset, geositeSha256, geoipSha256, onProvisioned)
        } catch (t: Throwable) {
            runCatching {
                onFailed("[geodata] failed to provision bundled geodata: ${t.javaClass.name}: ${t.message}")
            }
            throw IllegalStateException(
                "离线 geodata 资产缺失或无法解压（Mihomo/Xray 绕过大陆需要 geosite.dat/geoip.dat）：${t.message}",
                t,
            )
        }
    }

    private fun ensureOrThrow(
        filesDir: File,
        openAsset: (String) -> InputStream,
        geositeSha256: String,
        geoipSha256: String,
        onProvisioned: (String) -> Unit,
    ) {
        val mihomoDir = File(filesDir, MIHOMO_DIR)
        val marker = File(filesDir, MARKER_FILE)
        val xrayGeoSite = File(filesDir, GEOSITE_FILE)
        val xrayGeoIp = File(filesDir, GEOIP_FILE)

        if (runCatching { marker.readText().trim() }.getOrNull() == VERSION) {
            // marker 只代表“上次完整供应过”。每次启动仍须逐字节 SHA256 校验，绝不能只看 length>0；
            // 缺失、截断、被替换都 fail-closed，不静默回退到复制或直接启动。
            verifyOrThrow(xrayGeoSite, geositeSha256, GEOSITE_FILE)
            verifyOrThrow(xrayGeoIp, geoipSha256, GEOIP_FILE)
            verifyOrThrow(File(mihomoDir, GEOSITE_FILE), geositeSha256, "$MIHOMO_DIR/$GEOSITE_FILE")
            verifyOrThrow(File(mihomoDir, GEOIP_FILE), geoipSha256, "$MIHOMO_DIR/$GEOIP_FILE")
            return
        }

        // 崩溃可能留下上次的临时文件；只清理本供应器自己的 .tmp 名称，不碰目标文件和其他文件。
        cleanupStaleTempFiles(filesDir)
        cleanupStaleTempFiles(mihomoDir)
        if (!mihomoDir.isDirectory && !mihomoDir.mkdirs()) {
            throw IOException("无法创建目录：$mihomoDir")
        }
        // 资产先写临时文件并验 SHA256，校验通过后才原子替换目标；损坏资产不会覆盖现有目标。
        installAsset(openAsset, GEOSITE_ASSET, xrayGeoSite, geositeSha256, "assets/$GEOSITE_ASSET")
        installAsset(openAsset, GEOIP_ASSET, xrayGeoIp, geoipSha256, "assets/$GEOIP_ASSET")
        installVerifiedCopy(
            xrayGeoSite,
            File(mihomoDir, GEOSITE_FILE),
            geositeSha256,
            "$MIHOMO_DIR/$GEOSITE_FILE",
        )
        installVerifiedCopy(
            xrayGeoIp,
            File(mihomoDir, GEOIP_FILE),
            geoipSha256,
            "$MIHOMO_DIR/$GEOIP_FILE",
        )
        // marker 最后原子写入：任何中断都留下旧/缺失 marker，下次启动重新完整供应并校验。
        writeMarkerAtomically(marker, VERSION)
        runCatching {
            onProvisioned(
                "[geodata] provisioned offline geodata: geosite=${xrayGeoSite.length()} geoip=${xrayGeoIp.length()} version=$VERSION",
            )
        }
    }

    internal fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun verifyOrThrow(file: File, expectedSha256: String, label: String) {
        if (!file.isFile || file.length() <= 0L) {
            throw IllegalStateException("离线 geodata 缺失：$label（拒绝启动 Mihomo/Xray 绕过大陆）")
        }
        val actual = sha256Hex(file)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw IllegalStateException(
                "离线 geodata SHA256 校验失败：$label（期望 $expectedSha256，实际 $actual）；拒绝以损坏数据启动，请更新/重装 APK",
            )
        }
    }

    private fun installAsset(
        openAsset: (String) -> InputStream,
        assetPath: String,
        target: File,
        expectedSha256: String,
        label: String,
    ) {
        installAtomically(target, expectedSha256, label) { output ->
            openAsset(assetPath).use { input -> input.copyTo(output) }
        }
    }

    private fun installVerifiedCopy(
        source: File,
        target: File,
        expectedSha256: String,
        label: String,
    ) {
        installAtomically(target, expectedSha256, label) { output ->
            source.inputStream().use { input -> input.copyTo(output) }
        }
    }

    private fun installAtomically(
        target: File,
        expectedSha256: String,
        label: String,
        write: (FileOutputStream) -> Unit,
    ) {
        val parent = target.parentFile ?: throw IOException("无法确定目标目录：$target")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("无法创建目录：$parent")
        }
        // 临时文件与目标同目录，保证后续 move 不跨文件系统且可原子替换；随机后缀避免与崩溃残留冲突。
        val tmp = File.createTempFile("${target.name}.", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { output ->
                write(output)
                output.flush()
                output.fd.sync()
            }
            verifyOrThrow(tmp, expectedSha256, label)
            moveReplace(tmp, target)
        } finally {
            // 只删本次创建的临时文件；move 成功后它已不存在，失败/校验不通过时也不会留下半截文件。
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    private fun writeMarkerAtomically(marker: File, version: String) {
        val parent = marker.parentFile ?: throw IOException("无法确定标记目录：$marker")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IOException("无法创建目录：$parent")
        }
        val tmp = File.createTempFile("${marker.name}.", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { output ->
                output.write(version.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            moveReplace(tmp, marker)
        } finally {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    private fun moveReplace(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun cleanupStaleTempFiles(dir: File) {
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            val name = file.name
            if (!name.endsWith(".tmp")) continue
            val mine = name.startsWith("$GEOSITE_FILE.") ||
                name.startsWith("$GEOIP_FILE.") ||
                name.startsWith("$MARKER_FILE.")
            if (mine) runCatching { file.delete() }
        }
    }
}
