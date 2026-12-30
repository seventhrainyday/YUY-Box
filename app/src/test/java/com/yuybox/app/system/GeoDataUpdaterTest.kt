package com.yuybox.app.system

import com.yuybox.app.sub.LocalProxyEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant

class GeoDataUpdaterTest {
    private val sources = GeoDataSources(
        geositeUrl = "https://test.invalid/geosite.dat",
        geositeChecksumUrl = "https://test.invalid/geosite.sha256",
        geoipUrl = "https://test.invalid/geoip.dat",
        geoipChecksumUrl = "https://test.invalid/geoip.sha256",
    )

    private val dateMs = Instant.parse("2026-12-28T00:00:00Z").toEpochMilli()

    @Test fun templateIndexUsesInstalledTagsAndRejectsADamagedMihomoCopy() {
        val filesDir = tempDir("installed-geo-tags")
        try {
            assertThrows(IllegalStateException::class.java) { availableGeoTags(filesDir) }
            val transport = FakeTransport()
            val sites = validDat("CN") + validDat("GitHub") + validDat("geolocation-!cn")
            val ips = validDat("CN") + validDat("JP")
            transport.putChecksum(sources.geositeChecksumUrl, sites, "dlc.dat")
            transport.putChecksum(sources.geoipChecksumUrl, ips, "geoip.dat")
            transport.put(sources.geositeUrl, sites, lastModifiedMs = dateMs)
            transport.put(sources.geoipUrl, ips, lastModifiedMs = dateMs)
            assertTrue(updater(filesDir, transport).updateBlocking().success)
            assertEquals(setOf("geosite-cn", "geosite-github", "geosite-geolocation-!cn", "geoip-cn", "geoip-jp"),
                availableGeoTags(filesDir))
            File(filesDir, "mihomo/geosite.dat").writeBytes(validDat("CN"))
            assertThrows(IllegalStateException::class.java) { availableGeoTags(filesDir) }
        } finally {
            filesDir.deleteRecursively()
        }
    }

    @Test
    fun updateDownloadsValidatesAndInstallsAllFourTargetsWithDate() {
        val filesDir = tempDir("geodata-updater-ok")
        val transport = FakeTransport()
        val geosite = validDat("CN")
        val geoip = validDat("CN")
        transport.putChecksum(sources.geositeChecksumUrl, geosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, geoip, "geoip.dat")
        transport.put(sources.geositeUrl, geosite, lastModifiedMs = dateMs)
        transport.put(sources.geoipUrl, geoip, lastModifiedMs = dateMs)
        val logs = mutableListOf<String>()

        val result = updater(filesDir, transport, logs).updateBlocking()

        assertTrue(result.success)
        assertTrue(result.changed)
        assertEquals("2026-12-28", result.dataDate)
        assertBytes(geosite, File(filesDir, "geosite.dat"))
        assertBytes(geoip, File(filesDir, "geoip.dat"))
        assertBytes(geosite, File(filesDir, "mihomo/geosite.dat"))
        assertBytes(geoip, File(filesDir, "mihomo/geoip.dat"))
        assertEquals(result.version, File(filesDir, ".geodata-version").readText())
        assertEquals(result.version, GeoDataProvisioner.readMeta(filesDir)?.version)
        val status = GeoDataProvisioner.status(filesDir, verifySha = true)
        assertEquals(GeoDataState.READY, status.state)
        assertEquals("2026-12-28", status.dataDate)
        assertEquals("在线更新", status.source)
        assertNoWorkLeftovers(filesDir)
        assertTrue(logs.any { it.contains("updated:") })
    }

    @Test
    fun unchangedChecksumsSkipMainFileDownload() {
        val filesDir = tempDir("geodata-updater-unchanged")
        val transport = FakeTransport()
        val geosite = validDat("CN")
        val geoip = validDat("CN")
        transport.putChecksum(sources.geositeChecksumUrl, geosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, geoip, "geoip.dat")
        transport.put(sources.geositeUrl, geosite, lastModifiedMs = dateMs)
        transport.put(sources.geoipUrl, geoip, lastModifiedMs = dateMs)
        val first = updater(filesDir, transport).updateBlocking()
        assertTrue(first.success && first.changed)

        transport.calls.clear()
        val second = updater(filesDir, transport).updateBlocking()

        assertTrue(second.success)
        assertFalse(second.changed)
        assertEquals("2026-12-28", second.dataDate)
        assertFalse("哈希未变不应下载 geosite 主文件", transport.calls.any { it == sources.geositeUrl })
        assertFalse("哈希未变不应下载 geoip 主文件", transport.calls.any { it == sources.geoipUrl })
        assertBytes(geosite, File(filesDir, "geosite.dat"))
        assertBytes(geoip, File(filesDir, "geoip.dat"))
    }

    @Test
    fun checksumMismatchFailsAndKeepsOldDataAndDate() {
        val filesDir = tempDir("geodata-updater-corrupt")
        val transport = FakeTransport()
        val oldGeosite = validDat("CN")
        val oldGeoip = validDat("CN")
        transport.putChecksum(sources.geositeChecksumUrl, oldGeosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, oldGeoip, "geoip.dat")
        transport.put(sources.geositeUrl, oldGeosite, lastModifiedMs = dateMs)
        transport.put(sources.geoipUrl, oldGeoip, lastModifiedMs = dateMs)
        val first = updater(filesDir, transport).updateBlocking()
        assertTrue(first.success)
        val oldMarker = File(filesDir, ".geodata-version").readText()

        // 新版本边车哈希已变，但下载到的内容与哈希不符（传输损坏/被替换）。
        val newGeosite = validDat("CN", "y")
        val newGeoip = validDat("CN", "y")
        transport.putChecksum(sources.geositeChecksumUrl, newGeosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, newGeoip, "geoip.dat")
        transport.put(sources.geositeUrl, "corrupted-body".toByteArray(), lastModifiedMs = dateMs + 86_400_000L)
        transport.put(sources.geoipUrl, newGeoip, lastModifiedMs = dateMs + 86_400_000L)
        val logs = mutableListOf<String>()

        val result = updater(filesDir, transport, logs).updateBlocking()

        assertFalse(result.success)
        assertTrue(result.message.contains("SHA256 校验失败"))
        assertBytes(oldGeosite, File(filesDir, "geosite.dat"))
        assertBytes(oldGeoip, File(filesDir, "geoip.dat"))
        assertBytes(oldGeosite, File(filesDir, "mihomo/geosite.dat"))
        assertBytes(oldGeoip, File(filesDir, "mihomo/geoip.dat"))
        assertEquals(oldMarker, File(filesDir, ".geodata-version").readText())
        assertEquals("2026-12-28", GeoDataProvisioner.readMeta(filesDir)?.dataDate)
        assertEquals(GeoDataState.READY, GeoDataProvisioner.status(filesDir, verifySha = true).state)
        assertTrue(logs.any { it.contains("keeping existing data") })
        assertNoWorkLeftovers(filesDir)
    }

    @Test
    fun matchingChecksumButInvalidStructureIsRejected() {
        val filesDir = tempDir("geodata-updater-bad-structure")
        val transport = FakeTransport()
        val oldGeosite = validDat("CN")
        val oldGeoip = validDat("CN")
        transport.putChecksum(sources.geositeChecksumUrl, oldGeosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, oldGeoip, "geoip.dat")
        transport.put(sources.geositeUrl, oldGeosite, lastModifiedMs = dateMs)
        transport.put(sources.geoipUrl, oldGeoip, lastModifiedMs = dateMs)
        assertTrue(updater(filesDir, transport).updateBlocking().success)

        val garbage = "not-a-protobuf-geodata".toByteArray()
        transport.putChecksum(sources.geositeChecksumUrl, garbage, "dlc.dat")
        transport.put(sources.geositeUrl, garbage, lastModifiedMs = dateMs + 86_400_000L)

        val result = updater(filesDir, transport).updateBlocking()

        assertFalse(result.success)
        assertTrue(result.message.contains("不是有效"))
        assertBytes(oldGeosite, File(filesDir, "geosite.dat"))
        assertBytes(oldGeoip, File(filesDir, "geoip.dat"))
        assertEquals("2026-12-28", GeoDataProvisioner.readMeta(filesDir)?.dataDate)
    }

    @Test
    fun commitFailureRollsBackAllTargetsAndMarker() {
        val filesDir = tempDir("geodata-updater-rollback")
        val transport = FakeTransport()
        val oldGeosite = validDat("CN")
        val oldGeoip = validDat("CN")
        transport.putChecksum(sources.geositeChecksumUrl, oldGeosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, oldGeoip, "geoip.dat")
        transport.put(sources.geositeUrl, oldGeosite, lastModifiedMs = dateMs)
        transport.put(sources.geoipUrl, oldGeoip, lastModifiedMs = dateMs)
        assertTrue(updater(filesDir, transport).updateBlocking().success)
        val oldMarker = File(filesDir, ".geodata-version").readText()

        val newGeosite = validDat("CN", "y")
        val newGeoip = validDat("CN", "y")
        transport.putChecksum(sources.geositeChecksumUrl, newGeosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, newGeoip, "geoip.dat")
        transport.put(sources.geositeUrl, newGeosite, lastModifiedMs = dateMs + 86_400_000L)
        transport.put(sources.geoipUrl, newGeoip, lastModifiedMs = dateMs + 86_400_000L)
        val failing = updater(
            filesDir,
            transport,
            beforeTargetCommit = { idx -> if (idx == 2) throw IOException("simulated commit failure") },
        )

        val result = failing.updateBlocking()

        assertFalse(result.success)
        assertTrue(result.message.contains("simulated commit failure"))
        assertBytes(oldGeosite, File(filesDir, "geosite.dat"))
        assertBytes(oldGeoip, File(filesDir, "geoip.dat"))
        assertBytes(oldGeosite, File(filesDir, "mihomo/geosite.dat"))
        assertBytes(oldGeoip, File(filesDir, "mihomo/geoip.dat"))
        assertEquals(oldMarker, File(filesDir, ".geodata-version").readText())
        assertEquals("2026-12-28", GeoDataProvisioner.readMeta(filesDir)?.dataDate)
        assertEquals(GeoDataState.READY, GeoDataProvisioner.status(filesDir, verifySha = true).state)
        assertNoWorkLeftovers(filesDir)
    }

    @Test
    fun failedFirstInstallLeavesNoPartialTargetsOrMarker() {
        val filesDir = tempDir("geodata-updater-first-rollback")
        val transport = FakeTransport()
        val geosite = validDat("CN")
        val geoip = validDat("CN")
        transport.putChecksum(sources.geositeChecksumUrl, geosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, geoip, "geoip.dat")
        transport.put(sources.geositeUrl, geosite, lastModifiedMs = dateMs)
        transport.put(sources.geoipUrl, geoip, lastModifiedMs = dateMs)
        val failing = updater(
            filesDir,
            transport,
            beforeTargetCommit = { idx -> if (idx == 1) throw IOException("simulated first-install failure") },
        )

        val result = failing.updateBlocking()

        assertFalse(result.success)
        assertFalse(File(filesDir, "geosite.dat").exists())
        assertFalse(File(filesDir, "geoip.dat").exists())
        assertFalse(File(filesDir, "mihomo/geosite.dat").exists())
        assertFalse(File(filesDir, "mihomo/geoip.dat").exists())
        assertFalse(File(filesDir, ".geodata-version").exists())
        assertFalse(File(filesDir, ".geodata-meta").exists())
        assertEquals(GeoDataState.MISSING, GeoDataProvisioner.status(filesDir).state)
        assertNoWorkLeftovers(filesDir)
    }

    @Test
    fun offlineFirstStartFailsCleanlyWithoutFiles() {
        val filesDir = tempDir("geodata-updater-offline")
        val transport = FakeTransport()
        val logs = mutableListOf<String>()

        val result = updater(filesDir, transport, logs).updateBlocking()

        assertFalse(result.success)
        assertTrue(result.message.isNotBlank())
        assertFalse(File(filesDir, "geosite.dat").exists())
        assertFalse(File(filesDir, "geoip.dat").exists())
        assertFalse(File(filesDir, ".geodata-version").exists())
        assertEquals(GeoDataState.MISSING, GeoDataProvisioner.status(filesDir).state)
        assertTrue(logs.any { it.contains("keeping existing data") })
        assertNoWorkLeftovers(filesDir)
    }

    @Test
    fun formatValidatorRejectsNonProtobufAndAcceptsGeoSiteGeoIpShapes() {
        assertTrue(GeoDataFormat.isValidDat(validDat("CN")))
        assertTrue(GeoDataFormat.isValidDat(validDat("CN"), requiredCode = "cn"))
        assertFalse(GeoDataFormat.isValidDat(validDat("US"), requiredCode = "cn"))
        assertFalse(GeoDataFormat.isValidDat(ByteArray(0)))
        assertFalse(GeoDataFormat.isValidDat("not-protobuf".toByteArray()))
        // 缺少 code 字段的 entry 不接受。
        val noCode = field(1, field(2, field(2, "x".toByteArray())))
        assertFalse(GeoDataFormat.isValidDat(noCode))
    }

    @Test
    fun corruptMihomoCopyWithSameLengthIsHealedFromMainFileWhenChecksumsUnchanged() {
        val filesDir = tempDir("geodata-updater-copy-heal")
        val transport = FakeTransport()
        val geosite = validDat("CN")
        val geoip = validDat("CN")
        transport.putChecksum(sources.geositeChecksumUrl, geosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, geoip, "geoip.dat")
        transport.put(sources.geositeUrl, geosite, lastModifiedMs = dateMs)
        transport.put(sources.geoipUrl, geoip, lastModifiedMs = dateMs)
        assertTrue(updater(filesDir, transport).updateBlocking().success)

        // mihomo 副本同长度篡改：不能只看 length > 0，应按 SHA256 发现并自愈。
        val copy = File(filesDir, "mihomo/geosite.dat")
        copy.writeBytes(ByteArray(geosite.size) { 'Z'.code.toByte() })
        assertEquals(geosite.size.toLong(), copy.length())
        transport.calls.clear()

        val result = updater(filesDir, transport).updateBlocking()

        assertTrue(result.success)
        assertTrue(result.changed)
        assertTrue(result.message.contains("已修复 Mihomo geodata 副本"))
        assertBytes(geosite, copy)
        assertFalse("自愈不应重新下载主文件", transport.calls.any { it == sources.geositeUrl })
        assertNoWorkLeftovers(filesDir)
    }

    @Test
    fun rollbackFailureKeepsBackupDirAndLogsInsteadOfDeletingIt() {
        val filesDir = tempDir("geodata-updater-rollback-fail")
        val transport = FakeTransport()
        val oldGeosite = validDat("CN")
        val oldGeoip = validDat("CN")
        transport.putChecksum(sources.geositeChecksumUrl, oldGeosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, oldGeoip, "geoip.dat")
        transport.put(sources.geositeUrl, oldGeosite, lastModifiedMs = dateMs)
        transport.put(sources.geoipUrl, oldGeoip, lastModifiedMs = dateMs)
        assertTrue(updater(filesDir, transport).updateBlocking().success)
        val oldMarker = File(filesDir, ".geodata-version").readText()

        val newGeosite = validDat("CN", "y")
        val newGeoip = validDat("CN", "y")
        transport.putChecksum(sources.geositeChecksumUrl, newGeosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, newGeoip, "geoip.dat")
        transport.put(sources.geositeUrl, newGeosite, lastModifiedMs = dateMs + 86_400_000L)
        transport.put(sources.geoipUrl, newGeoip, lastModifiedMs = dateMs + 86_400_000L)
        val logs = mutableListOf<String>()
        val failing = updater(
            filesDir,
            transport,
            logs = logs,
            beforeTargetCommit = { idx ->
                if (idx == 1) {
                    // 提交阶段删掉一个备份文件，让后面的回滚还原失败（模拟磁盘/权限故障）。
                    val backupDir = filesDir.listFiles()
                        ?.firstOrNull { it.isDirectory && it.name.startsWith(".geodata-backup-") }
                        ?: error("backup dir missing")
                    File(backupDir, "b2").delete()
                    throw IOException("simulated commit failure")
                }
            },
        )

        val result = failing.updateBlocking()

        assertFalse(result.success)
        assertTrue(result.message.contains("simulated commit failure"))
        assertTrue(result.message.contains("回滚不完整"))
        assertTrue(result.message.contains("备份保留于"))
        val backupDir = filesDir.listFiles()
            ?.firstOrNull { it.isDirectory && it.name.startsWith(".geodata-backup-") }
            ?: error("回滚失败时必须保留备份目录")
        assertTrue(File(backupDir, "b0").isFile)
        assertTrue(logs.any { it.contains("rollback failed") })
        assertTrue(logs.any { it.contains("备份保留于") })
        // 部分目标虽已还原，但 undo 集不完整，不能把未完成的事务报告为 READY。
        assertBytes(oldGeosite, File(filesDir, "geosite.dat"))
        assertBytes(oldGeoip, File(filesDir, "geoip.dat"))
        assertEquals(oldMarker, File(filesDir, ".geodata-version").readText())
        repeat(2) {
            val status = GeoDataProvisioner.status(filesDir, verifySha = true)
            assertEquals(GeoDataState.INVALID, status.state)
            assertTrue(status.detail.orEmpty().contains("恢复失败"))
            assertTrue(GeoDataTransaction.hasJournal(backupDir))
            assertTrue(File(backupDir, "b0").isFile)
        }
        // 补回正确备份后，生产恢复入口才能完成事务并解除 INVALID。
        File(backupDir, "b2").writeBytes(oldGeosite)
        assertEquals(GeoDataState.READY, GeoDataProvisioner.status(filesDir, verifySha = true).state)
        assertFalse(backupDir.exists())
    }

    @Test
    fun proxyRouteUnavailableFailsExplicitlyWithoutFallingBackToDirect() {
        val filesDir = tempDir("geodata-updater-proxy-unavailable")
        val transport = FakeTransport()
        val geosite = validDat("CN")
        val geoip = validDat("CN")
        transport.putChecksum(sources.geositeChecksumUrl, geosite, "dlc.dat")
        transport.putChecksum(sources.geoipChecksumUrl, geoip, "geoip.dat")
        transport.put(sources.geositeUrl, geosite, lastModifiedMs = dateMs)
        transport.put(sources.geoipUrl, geoip, lastModifiedMs = dateMs)
        val logs = mutableListOf<String>()

        val result = GeoDataUpdater(
            filesDir = filesDir,
            transport = transport,
            nowMs = { dateMs },
            sources = sources,
            log = { level, message -> logs += "$level $message" },
            proxyRoute = { GeoDataProxyRoute.Unavailable("本地入站未开启") },
        ).updateBlocking()

        assertFalse(result.success)
        assertTrue(result.message.contains("本地入站未开启"))
        assertTrue(result.message.contains("route=proxy endpoint=unavailable"))
        assertTrue("经代理不可用时绝不能回退直连请求", transport.calls.isEmpty())
        assertFalse(File(filesDir, ".geodata-version").exists())
        assertTrue(logs.any { it.contains("route=proxy endpoint=unavailable") })
        assertTrue(logs.any { it.contains("keeping existing data") })
    }

    @Test
    fun proxyRouteReadyUsesProxyTransportForChecksumsAndMainFiles() {
        val filesDir = tempDir("geodata-updater-proxy-ready")
        val direct = FakeTransport()
        val proxied = FakeTransport()
        val geosite = validDat("CN")
        val geoip = validDat("CN")
        proxied.putChecksum(sources.geositeChecksumUrl, geosite, "dlc.dat")
        proxied.putChecksum(sources.geoipChecksumUrl, geoip, "geoip.dat")
        proxied.put(sources.geositeUrl, geosite, lastModifiedMs = dateMs)
        proxied.put(sources.geoipUrl, geoip, lastModifiedMs = dateMs)
        val endpoint = LocalProxyEndpoint(port = 2080)
        var usedEndpoint: LocalProxyEndpoint? = null
        val logs = mutableListOf<String>()

        val result = GeoDataUpdater(
            filesDir = filesDir,
            transport = direct,
            nowMs = { dateMs },
            sources = sources,
            log = { level, message -> logs += "$level $message" },
            proxyRoute = { GeoDataProxyRoute.Ready(endpoint) },
            proxyTransportFactory = { e ->
                usedEndpoint = e
                proxied
            },
        ).updateBlocking()

        assertTrue(result.success)
        assertEquals(endpoint, usedEndpoint)
        assertTrue("直连 transport 不应被调用", direct.calls.isEmpty())
        assertTrue(proxied.calls.contains(sources.geositeChecksumUrl))
        assertTrue(proxied.calls.contains(sources.geoipChecksumUrl))
        assertTrue(proxied.calls.contains(sources.geositeUrl))
        assertTrue(proxied.calls.contains(sources.geoipUrl))
        assertTrue(logs.any { it.contains("route=proxy endpoint=127.0.0.1:2080") })
        assertBytes(geosite, File(filesDir, "geosite.dat"))
        assertBytes(geoip, File(filesDir, "geoip.dat"))
        assertNoWorkLeftovers(filesDir)
    }

    private fun updater(
        filesDir: File,
        transport: FakeTransport,
        logs: MutableList<String> = mutableListOf(),
        beforeTargetCommit: (Int) -> Unit = {},
    ): GeoDataUpdater = GeoDataUpdater(
        filesDir = filesDir,
        transport = transport,
        nowMs = { dateMs },
        sources = sources,
        log = { level, message -> logs += "$level $message" },
        beforeTargetCommit = beforeTargetCommit,
    )

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    private fun assertNoWorkLeftovers(filesDir: File) {
        val leftovers = filesDir.walkTopDown().filter { file ->
            file.name.startsWith(".geodata-staging-") ||
                file.name.startsWith(".geodata-backup-") ||
                file.name.endsWith(".tmp")
        }.toList()
        assertTrue("不应残留临时目录/文件：$leftovers", leftovers.isEmpty())
    }

    private fun assertBytes(expected: ByteArray, actual: File) {
        assertTrue("${actual.name} 内容不一致", expected.contentEquals(actual.readBytes()))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 构造一个最小但结构合法的 geosite/geoip Data 列表。 */
    private fun validDat(code: String, payload: String = "x"): ByteArray {
        val entry = field(1, code.toByteArray()) + field(2, field(1, payload.toByteArray()))
        return field(1, entry)
    }

    private fun field(number: Int, body: ByteArray): ByteArray {
        val tag = varint((number shl 3) or 2)
        return tag + varint(body.size) + body
    }

    private fun varint(value: Int): ByteArray {
        var remaining = value
        val out = ArrayList<Byte>()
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

        fun put(url: String, bytes: ByteArray, lastModifiedMs: Long? = null, code: Int = 200) {
            responses[url] = GeoDataHttpResponse(code, bytes, lastModifiedMs)
        }

        fun putChecksum(url: String, data: ByteArray, name: String) {
            put(url, "${sha256(data)}  $name".toByteArray())
        }

        override fun get(url: String, maxBytes: Long): GeoDataHttpResponse {
            calls += url
            val response = responses[url] ?: throw IOException("no route: $url")
            if (response.bytes.size.toLong() > maxBytes) throw IOException("too large: $url")
            return response
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
