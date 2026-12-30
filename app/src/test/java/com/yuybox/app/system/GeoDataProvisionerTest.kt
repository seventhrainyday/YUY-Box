package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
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
    fun configRequiresGfwDetectsRouteAndDnsReferencesOnly() {
        for (config in listOf("GEOSITE,gfw,PROXY", "NOT,((GEOSITE,GFW)),DIRECT", "\"geosite:gfw\":", "[\"geosite:gfw\"]")) {
            assertTrue(config, GeoDataProvisioner.configRequiresGfw(config))
        }
        for (config in listOf("geosite-gfw", "geosite:geolocation-!cn", "geosite:gfw-other", "geoip:gfw", "n-geosite,gfw,")) {
            assertFalse(config, GeoDataProvisioner.configRequiresGfw(config))
        }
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

    @Test
    fun markerKindClassifiesMissingKnownAndUnknownMarkers() {
        val meta = GeoDataMeta(
            version = "v2fly-20261228-aaaa",
            dataDate = "2026-12-28",
            updatedAtMs = 1L,
            geositeSha256 = "a".repeat(64),
            geoipSha256 = "b".repeat(64),
        )
        assertEquals(GeoDataMarkerKind.MISSING, GeoDataProvisioner.markerKind("", null))
        assertEquals(GeoDataMarkerKind.MISSING, GeoDataProvisioner.markerKind("   ", meta))
        assertEquals(GeoDataMarkerKind.KNOWN, GeoDataProvisioner.markerKind(GeoDataProvisioner.VERSION, null))
        assertEquals(GeoDataMarkerKind.KNOWN, GeoDataProvisioner.markerKind(meta.version, meta))
        // marker 就是当前 VERSION 时即使 meta 是别的版本也按已知处理（按固定常量校验）。
        assertEquals(GeoDataMarkerKind.KNOWN, GeoDataProvisioner.markerKind(GeoDataProvisioner.VERSION, meta))
        assertEquals(GeoDataMarkerKind.UNKNOWN, GeoDataProvisioner.markerKind("legacy-unknown-marker", null))
        // marker 版本不识别且 meta 不匹配（meta 版本 != marker）→ 未知。
        assertEquals(GeoDataMarkerKind.UNKNOWN, GeoDataProvisioner.markerKind("legacy-unknown-marker", meta))
    }

    @Test
    fun recoveryForUnknownMarkerIsOnlineSelfHealButKnownMarkerIsFailClosed() {
        val meta = GeoDataMeta(
            version = "v2fly-20261228-aaaa",
            dataDate = "2026-12-28",
            updatedAtMs = 1L,
            geositeSha256 = "a".repeat(64),
            geoipSha256 = "b".repeat(64),
        )
        assertEquals(GeoDataRecovery.FIRST_DOWNLOAD, GeoDataProvisioner.recoveryFor("", null))
        assertEquals(GeoDataRecovery.SELF_HEAL_ONLINE, GeoDataProvisioner.recoveryFor("legacy-unknown-marker", null))
        assertEquals(GeoDataRecovery.SELF_HEAL_ONLINE, GeoDataProvisioner.recoveryFor("legacy-unknown-marker", meta))
        assertEquals(GeoDataRecovery.FAIL_CLOSED, GeoDataProvisioner.recoveryFor(GeoDataProvisioner.VERSION, null))
        assertEquals(GeoDataRecovery.FAIL_CLOSED, GeoDataProvisioner.recoveryFor(meta.version, meta))
    }

    @Test
    fun unknownMarkerWithMissingBundledAssetsThrowsUnknownMarkerExceptionUnwrapped() {
        val filesDir = tempDir("geodata-unknown-marker-throw-test")
        val marker = File(filesDir, ".geodata-version").apply { writeText("legacy-unknown-marker") }
        val failedLogs = mutableListOf<String>()

        val error = assertThrows(GeoDataUnknownMarkerException::class.java) {
            GeoDataProvisioner.ensureLocked(
                filesDir = filesDir,
                openAsset = { path -> throw FileNotFoundException("missing $path") },
                geositeSha256 = sha256(geositeBytes),
                geoipSha256 = sha256(geoipBytes),
                onFailed = { failedLogs += it },
            )
        }

        // 原样抛出（不包成普通 IllegalStateException）：ensure() 才能识别未知 marker 并走在线自愈。
        assertTrue(error.message.orEmpty().contains("legacy-unknown-marker"))
        assertTrue(error.message.orEmpty().contains("missing geodata/geosite.dat"))
        assertTrue(error.cause is FileNotFoundException)
        assertEquals("legacy-unknown-marker", marker.readText())
        assertFalse(File(filesDir, "geosite.dat").exists())
        assertFalse(File(filesDir, "geoip.dat").exists())
        assertEquals(1, failedLogs.size)
        assertTrue(failedLogs.single().contains("failed to provision bundled geodata"))
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun unknownMarkerSelfHealsViaOnlineUpdateAndReplacesOldData() {
        val filesDir = tempDir("geodata-unknown-marker-selfheal-test")
        File(filesDir, "geosite.dat").writeBytes("legacy-geosite".toByteArray())
        File(filesDir, "geoip.dat").writeBytes("legacy-geoip".toByteArray())
        val marker = File(filesDir, ".geodata-version").apply { writeText("legacy-unknown-marker") }

        val transport = FakeTransport()
        val geosite = validDat("cn")
        val geoip = validDat("cn")
        transport.putChecksum(geositeChecksumUrl, geosite)
        transport.putChecksum(geoipChecksumUrl, geoip)
        transport.put(geositeUrl, geosite, lastModifiedMs = geodataDateMs)
        transport.put(geoipUrl, geoip, lastModifiedMs = geodataDateMs)
        val logs = mutableListOf<String>()

        GeoDataProvisioner.ensureWith(
            filesDir = filesDir,
            // 1.0.15 APK 不含内置 .dat：资产缺失是正常情况，必须走在线自愈。
            openAsset = { path -> throw FileNotFoundException("missing $path") },
            onlineUpdate = { dir -> updater(dir, transport).updateBlocking() },
            onLog = { level, message -> logs += "$level $message" },
        )

        assertBytes(geosite, File(filesDir, "geosite.dat"))
        assertBytes(geoip, File(filesDir, "geoip.dat"))
        assertBytes(geosite, File(filesDir, "mihomo/geosite.dat"))
        assertBytes(geoip, File(filesDir, "mihomo/geoip.dat"))
        assertTrue(marker.readText().startsWith("v2fly-"))
        assertEquals(marker.readText(), GeoDataProvisioner.readMeta(filesDir)?.version)
        assertEquals(GeoDataState.READY, GeoDataProvisioner.status(filesDir, verifySha = true).state)
        assertTrue(logs.any { it.startsWith("WARN") && it.contains("unknown marker 'legacy-unknown-marker'") })
        assertTrue(logs.any { it.contains("attempting self-heal via online update") })
        assertTrue(transport.calls.contains(geositeUrl))
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun unknownMarkerOnlineUpdateFailureKeepsOldDataAndGivesClearHint() {
        val filesDir = tempDir("geodata-unknown-marker-selfheal-fail-test")
        val oldGeosite = "legacy-geosite".toByteArray()
        val oldGeoip = "legacy-geoip".toByteArray()
        File(filesDir, "geosite.dat").writeBytes(oldGeosite)
        File(filesDir, "geoip.dat").writeBytes(oldGeoip)
        val marker = File(filesDir, ".geodata-version").apply { writeText("legacy-unknown-marker") }
        val transport = FakeTransport() // 未配置任何路由：所有下载都失败。
        val logs = mutableListOf<String>()

        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.ensureWith(
                filesDir = filesDir,
                openAsset = { path -> throw FileNotFoundException("missing $path") },
                onlineUpdate = { dir -> updater(dir, transport).updateBlocking() },
                onLog = { level, message -> logs += "$level $message" },
            )
        }

        assertTrue(error.message.orEmpty().contains(GeoDataProvisioner.UNKNOWN_MARKER_HINT))
        assertTrue(error.message.orEmpty().contains("下载失败"))
        assertFalse(error is GeoDataUnknownMarkerException)
        // 失败保留旧数据与旧 marker（不静默覆盖、不给半截结果）。
        assertBytes(oldGeosite, File(filesDir, "geosite.dat"))
        assertBytes(oldGeoip, File(filesDir, "geoip.dat"))
        assertEquals("legacy-unknown-marker", marker.readText())
        assertTrue(logs.any { it.startsWith("WARN") && it.contains("unknown marker") })
        assertTrue(logs.any { it.startsWith("ERROR") && it.contains(GeoDataProvisioner.UNKNOWN_MARKER_HINT) })
        assertTrue(tmpFiles(filesDir).isEmpty())
    }

    @Test
    fun knownMarkerCorruptDataFailsClosedWithoutOnlineSelfHeal() {
        val filesDir = tempDir("geodata-known-marker-corrupt-test")
        provisionGood(filesDir) // 写入 VERSION marker 与四个目标文件。
        val main = File(filesDir, "geosite.dat")
        main.writeBytes(ByteArray(geositeBytes.size) { 'X'.code.toByte() })

        var onlineCalls = 0
        val error = assertThrows(IllegalStateException::class.java) {
            GeoDataProvisioner.ensureWith(
                filesDir = filesDir,
                openAsset = { path -> throw AssertionError("已知 marker 损坏必须 fail-closed，不应重装内置资产：$path") },
                onlineUpdate = { _ ->
                    onlineCalls += 1
                    GeoDataUpdateResult(success = true, message = "已知 marker 损坏不得被在线自愈掩盖")
                },
                geositeSha256 = sha256(geositeBytes),
                geoipSha256 = sha256(geoipBytes),
            )
        }

        assertEquals(0, onlineCalls)
        assertFalse(error is GeoDataUnknownMarkerException)
        assertTrue(error.message.orEmpty().contains("SHA256 校验失败"))
        assertTrue(error.message.orEmpty().contains("geosite.dat"))
        assertEquals(GeoDataState.INVALID, GeoDataProvisioner.status(filesDir, verifySha = true).state)
    }

    @Test
    fun unknownMarkerReprovisionsFromBundledAssetsBeforeOnlineSelfHeal() {
        val filesDir = tempDir("geodata-unknown-marker-asset-first-test")
        provisionGood(filesDir)
        File(filesDir, ".geodata-version").writeText("legacy-unknown-marker")

        var onlineCalls = 0
        GeoDataProvisioner.ensureWith(
            filesDir = filesDir,
            openAsset = assetOpener(),
            onlineUpdate = { _ ->
                onlineCalls += 1
                GeoDataUpdateResult(success = false, message = "不应走到在线路径")
            },
            geositeSha256 = sha256(geositeBytes),
            geoipSha256 = sha256(geoipBytes),
        )

        assertEquals(0, onlineCalls)
        assertBytes(geositeBytes, File(filesDir, "geosite.dat"))
        assertBytes(geoipBytes, File(filesDir, "geoip.dat"))
        assertEquals(GeoDataProvisioner.VERSION, File(filesDir, ".geodata-version").readText())
    }

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    private val geodataDateMs = 1_766_937_600_000L
    private val geositeUrl = "https://test.invalid/geosite.dat"
    private val geositeChecksumUrl = "https://test.invalid/geosite.sha256"
    private val geoipUrl = "https://test.invalid/geoip.dat"
    private val geoipChecksumUrl = "https://test.invalid/geoip.sha256"

    private fun updater(filesDir: File, transport: FakeTransport): GeoDataUpdater = GeoDataUpdater(
        filesDir = filesDir,
        transport = transport,
        nowMs = { geodataDateMs },
        sources = GeoDataSources(geositeUrl, geositeChecksumUrl, geoipUrl, geoipChecksumUrl),
        log = { _, _ -> },
    )

    /** 结构合法的最小 geosite/geoip 数据（GeoDataFormat.isValidDat 要求有 code=cn 的 entry）。 */
    private fun validDat(code: String): ByteArray {
        val entry = pbField(1, code.toByteArray()) + pbField(2, pbField(1, "x".toByteArray()))
        return pbField(1, entry)
    }

    private fun pbField(number: Int, body: ByteArray): ByteArray =
        pbVarint((number shl 3) or 2) + pbVarint(body.size) + body

    private fun pbVarint(value: Int): ByteArray {
        val out = ArrayList<Byte>()
        var remaining = value
        while (true) {
            if (remaining < 0x80) {
                out += remaining.toByte()
                break
            }
            out += ((remaining and 0x7F) or 0x80).toByte()
            remaining = remaining ushr 7
        }
        return out.toByteArray()
    }

    private class FakeTransport : GeoDataTransport {
        private val responses = HashMap<String, GeoDataHttpResponse>()
        val calls = ArrayList<String>()

        fun put(url: String, bytes: ByteArray, lastModifiedMs: Long? = null) {
            responses[url] = GeoDataHttpResponse(200, bytes, lastModifiedMs)
        }

        fun putChecksum(url: String, data: ByteArray) {
            put(url, "${GeoDataProvisioner.sha256Hex(data)}  file.dat".toByteArray())
        }

        override fun get(url: String, maxBytes: Long): GeoDataHttpResponse {
            calls += url
            val response = responses[url] ?: throw IOException("no route: $url")
            if (response.bytes.size.toLong() > maxBytes) throw IOException("too large: $url")
            return response
        }
    }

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
