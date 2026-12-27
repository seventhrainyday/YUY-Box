package com.yuybox.app.system

import android.content.Context
import android.content.res.AssetManager
import com.yuybox.app.logging.PersistentLog
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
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
    private const val GEOSITE_ASSET = "geodata/geosite.dat"
    private const val GEOIP_ASSET = "geodata/geoip.dat"
    const val GEOSITE_SHA256 = "51211fde21696bbde05d1102f47f586261e98987a3cae23f7dd1cd742c62c2d2"
    const val GEOIP_SHA256 = "3cf2236c19063c1c80803368cca5ff589c5033129fdf9ba154230c689b81fc2a"

    private val lock = Any()

    fun ensure(context: Context) {
        synchronized(lock) {
            val filesDir = context.filesDir
            val mihomoDir = File(filesDir, "mihomo")
            val marker = File(filesDir, ".geodata-version")
            val targets = listOf(
                File(filesDir, "geosite.dat"),
                File(filesDir, "geoip.dat"),
                File(mihomoDir, "geosite.dat"),
                File(mihomoDir, "geoip.dat"),
            )
            if (runCatching { marker.readText().trim() }.getOrNull() == VERSION &&
                targets.all { it.isFile && it.length() > 0L }
            ) {
                // 每次启动前都真验 SHA256：文件被损坏/被替换时拒绝以坏数据启动绕过大陆。
                verifyOrThrow(xrayGeoSite, GEOSITE_SHA256, "geosite.dat")
                verifyOrThrow(xrayGeoIp, GEOIP_SHA256, "geoip.dat")
                verifyOrThrow(File(mihomoDir, "geosite.dat"), GEOSITE_SHA256, "mihomo/geosite.dat")
                verifyOrThrow(File(mihomoDir, "geoip.dat"), GEOIP_SHA256, "mihomo/geoip.dat")
                return
            }
            val assets = context.assets
            val xrayGeoSite = File(filesDir, "geosite.dat")
            val xrayGeoIp = File(filesDir, "geoip.dat")
            try {
                copyAssetAtomically(assets, GEOSITE_ASSET, xrayGeoSite)
                copyAssetAtomically(assets, GEOIP_ASSET, xrayGeoIp)
                // 随包资产也必须通过 SHA256：资产损坏/被改字节时明确报错，绝不使用。
                verifyOrThrow(xrayGeoSite, GEOSITE_SHA256, "assets/geodata/geosite.dat")
                verifyOrThrow(xrayGeoIp, GEOIP_SHA256, "assets/geodata/geoip.dat")
                mihomoDir.mkdirs()
                copyFileAtomically(xrayGeoSite, File(mihomoDir, "geosite.dat"))
                copyFileAtomically(xrayGeoIp, File(mihomoDir, "geoip.dat"))
                verifyOrThrow(File(mihomoDir, "geosite.dat"), GEOSITE_SHA256, "mihomo/geosite.dat")
                verifyOrThrow(File(mihomoDir, "geoip.dat"), GEOIP_SHA256, "mihomo/geoip.dat")
                marker.writeText(VERSION)
                PersistentLog.append(
                    "INFO",
                    "[geodata] provisioned offline geodata: geosite=${xrayGeoSite.length()} geoip=${xrayGeoIp.length()} version=$VERSION",
                )
            } catch (t: Throwable) {
                PersistentLog.append(
                    "ERROR",
                    "[geodata] failed to provision bundled geodata: ${t.javaClass.name}: ${t.message}",
                )
                throw IllegalStateException("离线 geodata 资产缺失或无法解压（Mihomo/Xray 绕过大陆需要 geosite.dat/geoip.dat）：${t.message}", t)
            }
        }
    }

    internal fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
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

    private fun copyAssetAtomically(assets: AssetManager, assetPath: String, target: File) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output ->
                input.copyTo(output)
                output.flush()
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun copyFileAtomically(source: File, target: File) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        source.inputStream().use { input ->
            FileOutputStream(tmp).use { output ->
                input.copyTo(output)
                output.flush()
            }
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }
}
