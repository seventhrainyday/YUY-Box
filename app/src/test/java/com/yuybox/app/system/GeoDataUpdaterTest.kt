package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
