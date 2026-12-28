package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.Files

class GeoDataProvisionerTest {
    private val geositeBytes = "good-geosite-geodata".toByteArray()
    private val geoipBytes = "good-geoip-geodata".toByteArray()

    @Test
    fun sha256MatchesBundledGeodataConstantsAndRejectsMismatch() {
        val dir = Files.createTempDirectory("geodata-sha-test").toFile()
        val good = File(dir, "geosite.dat").apply { writeText("good-geodata") }
        val expected = GeoDataProvisioner.sha256Hex(good)
        assertEquals(64, expected.length)
        GeoDataProvisioner.verifyOrThrow(good, expected, "good")
        val bad = File(dir, "geoip.dat").apply { writeText("corrupted-geodata") }
        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.verifyOrThrow(bad, expected, "corrupted")
        }
        assertTrue(error.message.orEmpty().contains("SHA256 校验失败"))
        assertTrue(error.message.orEmpty().contains("拒绝"))
    }

    @Test
    fun missingFileIsRejected() {
        val dir = Files.createTempDirectory("geodata-missing-test").toFile()
        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.verifyOrThrow(File(dir, "absent.dat"), "0".repeat(64), "absent")
        }
        assertTrue(error.message.orEmpty().contains("缺失"))
    }

    @Test
    fun referenceGeodataAssetsMatchSha256Constants() {
        // 1.0.15 起这两个 .dat 不进入 APK（build.gradle.kts sourceSets 排除），
        // 仅作为 scripts/fetch-geodata.sh、validate-kernel-configs.sh 与旧版升级数据校验的参考资产。
        val dir = listOf(
            File("src/main/assets/geodata"),
            File("app/src/main/assets/geodata"),
        ).firstOrNull { File(it, "geosite.dat").isFile && File(it, "geoip.dat").isFile }
            ?: error("bundled geodata assets not found from ${File(".").absolutePath}")
        assertEquals(
            GeoDataProvisioner.GEOSITE_SHA256,
            GeoDataProvisioner.sha256Hex(File(dir, "geosite.dat")),
        )
        assertEquals(
            GeoDataProvisioner.GEOIP_SHA256,
            GeoDataProvisioner.sha256Hex(File(dir, "geoip.dat")),
        )
    }

    @Test
    fun markerMissingProvisionsAllFourFilesAndWritesMarker() {
        val filesDir = tempDir("geodata-provision-test")
        val opened = mutableListOf<String>()
        val provisionedLogs = mutableListOf<String>()
        val failedLogs = mutableListOf<String>()

        GeoDataProvisioner.ensureLocked(
            filesDir = filesDir,
            openAsset = assetOpener(opened = opened),
            geositeSha256 = sha256(geositeBytes),
            geoipSha256 = sha256(geoipBytes),
            onProvisioned = { provisionedLogs += it },
            onFailed = { failedLogs += it },
        )

        assertEquals(listOf("geodata/geosite.dat", "geodata/geoip.dat"), opened)
        assertBytes(geositeBytes, File(filesDir, "geosite.dat"))
        assertBytes(geoipBytes, File(filesDir, "geoip.dat"))
        assertBytes(geositeBytes, File(filesDir, "mihomo/geosite.dat"))
        assertBytes(geoipBytes, File(filesDir, "mihomo/geoip.dat"))
        assertEquals(GeoDataProvisioner.VERSION, File(filesDir, ".geodata-version").readText())
        assertEquals(1, provisionedLogs.size)
        assertTrue(provisionedLogs.single().contains("version=${GeoDataProvisioner.VERSION}"))
        assertTrue(failedLogs.isEmpty())
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun markerHitRevalidatesAllTargetsWithoutReopeningAssets() {
        val filesDir = tempDir("geodata-marker-hit-test")
        provisionGood(filesDir)

        var opened = 0
        val failedLogs = mutableListOf<String>()
        GeoDataProvisioner.ensureLocked(
            filesDir = filesDir,
            openAsset = {
                opened += 1
                throw AssertionError("marker 命中时不应重新读取资产")
            },
            geositeSha256 = sha256(geositeBytes),
            geoipSha256 = sha256(geoipBytes),
            onFailed = { failedLogs += it },
        )

        assertEquals(0, opened)
        assertTrue(failedLogs.isEmpty())
    }

    @Test
    fun markerHitHealsTamperedMihomoCopyFromMainFileEvenWhenLengthIsUnchanged() {
        val filesDir = tempDir("geodata-tampered-copy-test")
        provisionGood(filesDir)
        val copy = File(filesDir, "mihomo/geosite.dat")
        copy.writeBytes(ByteArray(geositeBytes.size) { 'X'.code.toByte() })
        assertEquals(geositeBytes.size.toLong(), copy.length())

        var opened = 0
        val failedLogs = mutableListOf<String>()
        val provisionedLogs = mutableListOf<String>()
        // 副本同长度篡改：校验 SHA256 发现不一致，从已校验的 files/ 主文件原子重装（不重新读资产）。
        GeoDataProvisioner.ensureLocked(
            filesDir = filesDir,
            openAsset = {
                opened += 1
                throw AssertionError("副本自愈应从 files 主文件重装，不应重新读取资产")
            },
            geositeSha256 = sha256(geositeBytes),
            geoipSha256 = sha256(geoipBytes),
            onProvisioned = { provisionedLogs += it },
            onFailed = { failedLogs += it },
        )

        assertEquals(0, opened)
        assertTrue(failedLogs.isEmpty())
        assertBytes(geositeBytes, copy)
        assertBytes(geoipBytes, File(filesDir, "mihomo/geoip.dat"))
        assertTrue(provisionedLogs.single().contains("restored mihomo copies"))
        assertTrue(provisionedLogs.single().contains("mihomo/geosite.dat"))
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun markerHitHealsMissingMihomoCopyFromMainFile() {
        val filesDir = tempDir("geodata-missing-copy-test")
        provisionGood(filesDir)
        File(filesDir, "mihomo/geoip.dat").delete()

        var opened = 0
        GeoDataProvisioner.ensureLocked(
            filesDir = filesDir,
            openAsset = {
                opened += 1
                throw AssertionError("副本缺失应从 files 主文件重装，不应重新读取资产")
            },
            geositeSha256 = sha256(geositeBytes),
            geoipSha256 = sha256(geoipBytes),
        )

        assertEquals(0, opened)
        assertBytes(geoipBytes, File(filesDir, "mihomo/geoip.dat"))
        assertBytes(geositeBytes, File(filesDir, "mihomo/geosite.dat"))
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun mainFileTamperedFailsClosedEvenWhenMihomoCopiesIntact() {
        val filesDir = tempDir("geodata-main-tampered-test")
        provisionGood(filesDir)
        val main = File(filesDir, "geosite.dat")
        main.writeBytes(ByteArray(geositeBytes.size) { 'X'.code.toByte() })
        assertEquals(geositeBytes.size.toLong(), main.length())
        val copyBefore = File(filesDir, "mihomo/geosite.dat").readBytes()

        var opened = 0
        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.ensureLocked(
                filesDir = filesDir,
                openAsset = {
                    opened += 1
                    throw AssertionError("主文件损坏必须 fail-closed，不能静默重装")
                },
                geositeSha256 = sha256(geositeBytes),
                geoipSha256 = sha256(geoipBytes),
            )
        }

        assertEquals(0, opened)
        assertTrue(error.message.orEmpty().contains("SHA256 校验失败"))
        assertTrue(error.message.orEmpty().contains("geosite.dat"))
        // 主文件保持损坏现场，未被副本或资产覆盖；副本也没被动过。
        assertTrue(geositeBytes.contentEquals(copyBefore))
        assertEquals(GeoDataState.INVALID, GeoDataProvisioner.status(filesDir, verifySha = true).state)
    }

    @Test
    fun configRequiresGeoDataMatchesOnlyRealGeoReferences() {
        // 不引用 geodata 的 Mihomo 配置：只有 geodata-mode / geo-auto-update 和普通规则。
        val noGeo = """
            mode: rule
            geodata-mode: true
            geo-auto-update: false
            rules:
              - DOMAIN-SUFFIX,example.com,DIRECT
              - IP-CIDR,198.18.0.0/15,REJECT,no-resolve
              - MATCH,PROXY
        """.trimIndent()
        assertFalse(GeoDataProvisioner.configRequiresGeoData(noGeo))

        val mihomoBypassCn = "rules:\n  - GEOSITE,cn,DIRECT\n  - GEOIP,cn,DIRECT,no-resolve\n"
        assertTrue(GeoDataProvisioner.configRequiresGeoData(mihomoBypassCn))

        val mihomoDnsPolicy = "nameserver-policy:\n  geosite:cn:\n    - udp://223.5.5.5:53\n"
        assertTrue(GeoDataProvisioner.configRequiresGeoData(mihomoDnsPolicy))

        val xrayRoute = """{"routing":{"rules":[{"domain":["geosite:cn"],"outboundTag":"direct"}]}}"""
        assertTrue(GeoDataProvisioner.configRequiresGeoData(xrayRoute))

        val xrayGeoip = """{"routing":{"rules":[{"ip":["geoip:cn"],"outboundTag":"direct"}]}}"""
        assertTrue(GeoDataProvisioner.configRequiresGeoData(xrayGeoip))

        // 名字里带 geo 的节点/分组不算引用。
        val nodeNames = "proxies:\n  - name: geoip-hk-node\n  - name: mygeosite\nrules:\n  - MATCH,geo\n"
        assertFalse(GeoDataProvisioner.configRequiresGeoData(nodeNames))
    }

    @Test
    fun markerHitRejectsMissingOrEmptyTarget() {
        for (makeBad in listOf<(File) -> Unit>(
            { dir: File ->
                File(dir, "geoip.dat").delete()
                Unit
            },
            { dir: File -> File(dir, "geoip.dat").writeBytes(ByteArray(0)) },
        )) {
            val filesDir = tempDir("geodata-marker-missing-test")
            provisionGood(filesDir)
            makeBad(filesDir)
            val error = assertThrows(IllegalStateException::class.java) {
                GeoDataProvisioner.ensureLocked(
                    filesDir = filesDir,
                    openAsset = {
                        throw AssertionError("marker 命中但目标缺失时必须拒绝启动")
                    },
                    geositeSha256 = sha256(geositeBytes),
                    geoipSha256 = sha256(geoipBytes),
                )
            }
            assertTrue(error.message.orEmpty().contains("离线 geodata 缺失：geoip.dat"))
        }
    }

    @Test
    fun staleMarkerVersionForcesReprovision() {
        val filesDir = tempDir("geodata-stale-marker-test")
        provisionGood(filesDir)
        File(filesDir, ".geodata-version").writeText("old-version")

        val newGeosite = "new-geosite-geodata".toByteArray()
        val newGeoip = "new-geoip-geodata".toByteArray()
        provisionGood(filesDir, newGeosite, newGeoip)

        assertBytes(newGeosite, File(filesDir, "geosite.dat"))
        assertBytes(newGeoip, File(filesDir, "geoip.dat"))
        assertBytes(newGeosite, File(filesDir, "mihomo/geosite.dat"))
        assertBytes(newGeoip, File(filesDir, "mihomo/geoip.dat"))
        assertEquals(GeoDataProvisioner.VERSION, File(filesDir, ".geodata-version").readText())
    }

    @Test
    fun corruptAssetFailsClosedWithoutReplacingExistingTargetsOrWritingMarker() {
        val filesDir = tempDir("geodata-corrupt-asset-test")
        val oldGeosite = "old-geosite".toByteArray()
        val oldGeoip = "old-geoip".toByteArray()
        File(filesDir, "geosite.dat").writeBytes(oldGeosite)
        File(filesDir, "geoip.dat").writeBytes(oldGeoip)
        val marker = File(filesDir, ".geodata-version").apply { writeText("old-version") }
        val corruptGeosite = "corrupt-geosite".toByteArray()
        val goodGeoip = "asset-geoip".toByteArray()
        val failedLogs = mutableListOf<String>()

        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.ensureLocked(
                filesDir = filesDir,
                openAsset = assetOpener(geosite = corruptGeosite, geoip = goodGeoip),
                geositeSha256 = sha256(geositeBytes),
                geoipSha256 = sha256(goodGeoip),
                onFailed = { failedLogs += it },
            )
        }

        assertTrue(error.message.orEmpty().contains("SHA256 校验失败"))
        assertTrue(error.message.orEmpty().contains("assets/geodata/geosite.dat"))
        assertEquals("old-version", marker.readText())
        assertBytes(oldGeosite, File(filesDir, "geosite.dat"))
        assertBytes(oldGeoip, File(filesDir, "geoip.dat"))
        assertFalse(File(filesDir, "mihomo/geosite.dat").exists())
        assertFalse(File(filesDir, "mihomo/geoip.dat").exists())
        assertTrue(failedLogs.single().contains("failed to provision bundled geodata"))
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun missingAssetFailsClosedWithoutMarkerOrTempLeftovers() {
        val filesDir = tempDir("geodata-missing-asset-test")
        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.ensureLocked(
                filesDir = filesDir,
                openAsset = { path -> throw FileNotFoundException("missing $path") },
                geositeSha256 = sha256(geositeBytes),
                geoipSha256 = sha256(geoipBytes),
            )
        }

        assertTrue(error.message.orEmpty().contains("missing geodata/geosite.dat"))
        assertFalse(File(filesDir, ".geodata-version").exists())
        assertFalse(File(filesDir, "geosite.dat").exists())
        assertFalse(File(filesDir, "geoip.dat").exists())
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun halfWrittenMihomoDirectoryIsRebuiltWhenMarkerMissing() {
        val filesDir = tempDir("geodata-half-mihomo-test")
        val mihomoDir = File(filesDir, "mihomo").apply { mkdirs() }
        File(mihomoDir, "geosite.dat").writeBytes(geositeBytes)
        File(mihomoDir, "geoip.dat").writeBytes("partial".toByteArray())

        provisionGood(filesDir)

        assertBytes(geositeBytes, File(mihomoDir, "geosite.dat"))
        assertBytes(geoipBytes, File(mihomoDir, "geoip.dat"))
        assertBytes(geositeBytes, File(filesDir, "geosite.dat"))
        assertBytes(geoipBytes, File(filesDir, "geoip.dat"))
        assertEquals(GeoDataProvisioner.VERSION, File(filesDir, ".geodata-version").readText())
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun staleTempCleanupOnlyRemovesProvisionerTempFiles() {
        val filesDir = tempDir("geodata-temp-cleanup-test")
        val mihomoDir = File(filesDir, "mihomo").apply { mkdirs() }
        val ownTemps = listOf(
            File(filesDir, "geosite.dat.123.tmp"),
            File(filesDir, "geoip.dat.tmp"),
            File(filesDir, ".geodata-version.456.tmp"),
            File(mihomoDir, "geosite.dat.789.tmp"),
            File(mihomoDir, "geoip.dat.tmp"),
        )
        ownTemps.forEach { it.writeText("stale") }
        val foreignTemps = listOf(
            File(filesDir, "keep.tmp"),
            File(filesDir, "unrelated.dat.tmp"),
        )
        foreignTemps.forEach { it.writeText("keep") }

        provisionGood(filesDir)

        ownTemps.forEach { assertFalse("应清理 ${it.name}", it.exists()) }
        foreignTemps.forEach { assertTrue("不应清理 ${it.name}", it.exists()) }
    }

    @Test
    fun statusReportsMissingWithoutCreatingFilesOrMarker() {
        val filesDir = tempDir("geodata-status-missing-test")

        val status = GeoDataProvisioner.status(filesDir, verifySha = false)

        assertEquals(GeoDataState.MISSING, status.state)
        assertTrue(status.detail.orEmpty().contains("尚未下载"))
        assertFalse(File(filesDir, ".geodata-version").exists())
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun metaBackedUpdateVerifiesFourTargetsAndReportsDataDate() {
        val filesDir = tempDir("geodata-meta-verify-test")
        installMetaBackedData(filesDir, "2026-12-28")

        var opened = 0
        GeoDataProvisioner.ensureLocked(
            filesDir = filesDir,
            openAsset = {
                opened += 1
                throw AssertionError("meta 命中时不应重新读取资产")
            },
            geositeSha256 = "0".repeat(64),
            geoipSha256 = "0".repeat(64),
        )

        assertEquals(0, opened)
        val status = GeoDataProvisioner.status(filesDir, verifySha = true)
        assertEquals(GeoDataState.READY, status.state)
        assertEquals("2026-12-28", status.dataDate)
        assertEquals("在线更新", status.source)
        assertTrue(status.version.orEmpty().startsWith("v2fly-20261228-"))
    }

    @Test
    fun metaBackedTamperedTargetFailsClosedAndKeepsMarker() {
        val filesDir = tempDir("geodata-meta-tampered-test")
        installMetaBackedData(filesDir, "2026-12-28")
        File(filesDir, "geoip.dat").writeBytes(ByteArray(geoipBytes.size) { 'X'.code.toByte() })
        val markerBefore = File(filesDir, ".geodata-version").readText()

        var opened = 0
        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.ensureLocked(
                filesDir = filesDir,
                openAsset = {
                    opened += 1
                    throw AssertionError("数据被篡改时应拒绝启动，而不是静默重下/复制")
                },
                geositeSha256 = sha256(geositeBytes),
                geoipSha256 = sha256(geoipBytes),
            )
        }

        assertEquals(0, opened)
        assertTrue(error.message.orEmpty().contains("SHA256 校验失败"))
        assertTrue(error.message.orEmpty().contains("geoip.dat"))
        assertEquals(markerBefore, File(filesDir, ".geodata-version").readText())
        assertEquals(GeoDataState.INVALID, GeoDataProvisioner.status(filesDir, verifySha = true).state)
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    private fun sha256(bytes: ByteArray): String {
        val file = Files.createTempFile("geodata-sha", ".bin").toFile()
        try {
            file.writeBytes(bytes)
            return GeoDataProvisioner.sha256Hex(file)
        } finally {
            file.delete()
        }
    }

    private fun assetOpener(
        geosite: ByteArray = geositeBytes,
        geoip: ByteArray = geoipBytes,
        opened: MutableList<String> = mutableListOf(),
    ): (String) -> InputStream = { path ->
        opened += path
        when (path) {
            "geodata/geosite.dat" -> ByteArrayInputStream(geosite)
            "geodata/geoip.dat" -> ByteArrayInputStream(geoip)
            else -> throw FileNotFoundException("missing asset $path")
        }
    }

    private fun provisionGood(
        filesDir: File,
        geosite: ByteArray = geositeBytes,
        geoip: ByteArray = geoipBytes,
        opened: MutableList<String> = mutableListOf(),
    ) {
        GeoDataProvisioner.ensureLocked(
            filesDir = filesDir,
            openAsset = assetOpener(geosite, geoip, opened),
            geositeSha256 = sha256(geosite),
            geoipSha256 = sha256(geoip),
        )
    }

    private fun assertBytes(expected: ByteArray, actual: File) {
        assertTrue("${actual.name} 内容不一致", expected.contentEquals(actual.readBytes()))
    }

    private fun installMetaBackedData(filesDir: File, date: String) {
        val mihomoDir = File(filesDir, "mihomo").apply { mkdirs() }
        File(filesDir, "geosite.dat").writeBytes(geositeBytes)
        File(filesDir, "geoip.dat").writeBytes(geoipBytes)
        File(mihomoDir, "geosite.dat").writeBytes(geositeBytes)
        File(mihomoDir, "geoip.dat").writeBytes(geoipBytes)
        val version = "v2fly-${date.replace("-", "")}-${sha256(geositeBytes).take(8)}${sha256(geoipBytes).take(8)}"
        GeoDataProvisioner.writeMetaAtomically(
            filesDir,
            GeoDataMeta(
                version = version,
                dataDate = date,
                updatedAtMs = 1_766_937_600_000L,
                geositeSha256 = sha256(geositeBytes),
                geoipSha256 = sha256(geoipBytes),
            ),
        )
        GeoDataProvisioner.writeMarkerAtomically(File(filesDir, ".geodata-version"), version)
    }

    private fun tmpFiles(dir: File): List<File> =
        dir.walkTopDown().filter { it.isFile && it.name.endsWith(".tmp") }.toList()
}
