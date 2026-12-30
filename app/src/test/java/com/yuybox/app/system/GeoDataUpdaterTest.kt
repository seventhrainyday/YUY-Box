package com.yuybox.app.system

import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.GeoDataMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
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

    @Test fun referencedGfwAddsOnlyItsOwnRecordAndSurvivesScheduledUpdatesAndRestarts() {
        val dir = tempDir("geodata-gfw-upgrade")
        try {
            val base = validDat("CN") + validDat("geolocation-!cn")
            val gfw = gfwRecord("first.example", "second.example")
            val supplement = validDat("CN", "different") + gfw + validDat("extra")
            val http = FakeTransport()
            http.serve(sources.geositeUrl, sources.geositeChecksumUrl, base)
            http.serve(sources.geoipUrl, sources.geoipChecksumUrl, validDat("CN"))
            assertTrue(updater(dir, http).updateBlocking().success)
            assertFalse(http.calls.any { it.startsWith(sources.gfwUrl) })
            assertFalse("geosite-gfw" in availableGeoTags(dir))

            http.calls.clear()
            http.serve(sources.gfwUrl, sources.gfwUrl + ".sha256sum", supplement)
            val enabled = updater(dir, http).updateBlocking(includeGfw = true)
            assertTrue(enabled.message, enabled.success && enabled.changed)
            assertFalse(sources.geositeUrl in http.calls || sources.geoipUrl in http.calls)
            assertEquals(setOf("geosite-cn", "geosite-geolocation-!cn", "geosite-gfw", "geoip-cn"), availableGeoTags(dir))
            assertBytes(base + gfw, File(dir, "geosite.dat"))
            assertBytes(base + gfw, File(dir, "mihomo/geosite.dat"))
            val meta = requireNotNull(GeoDataProvisioner.readMeta(dir))
            assertEquals(sha256(base), meta.baseGeositeSha256)
            assertEquals(sha256(supplement), meta.gfwSourceSha256)
            assertEquals(sha256(base + gfw), meta.geositeSha256)

            http.calls.clear()
            val cached = updater(dir, http).updateBlocking(includeGfw = true)
            assertTrue(cached.success && !cached.changed)
            assertEquals(setOf(sources.geositeChecksumUrl, sources.geoipChecksumUrl, sources.gfwUrl + ".sha256sum"), http.calls.toSet())

            val unrelated = supplement + validDat("unrelated")
            http.serve(sources.gfwUrl, sources.gfwUrl + ".sha256sum", unrelated)
            val sameRules = updater(dir, http).updateBlocking(includeGfw = true)
            assertTrue(sameRules.success && !sameRules.changed)
            assertEquals(meta.copy(gfwSourceSha256 = sha256(unrelated)), GeoDataProvisioner.readMeta(dir))
            http.calls.clear()
            assertTrue(updater(dir, http).updateBlocking(includeGfw = true).success)
            assertFalse(sources.gfwUrl in http.calls)

            val updated = base + validDat("GitHub")
            http.serve(sources.geositeUrl, sources.geositeChecksumUrl, updated)
            assertTrue(updater(dir, http).updateBlocking(includeGfw = true).changed)
            assertBytes(updated + gfw, File(dir, "geosite.dat"))
            val newGfw = gfwRecord("replacement.example")
            http.serve(sources.gfwUrl, sources.gfwUrl + ".sha256sum", newGfw)
            assertTrue(updater(dir, http).updateBlocking(includeGfw = true).changed)
            assertBytes(updated + newGfw, File(dir, "mihomo/geosite.dat"))
            assertTrue("geosite-gfw" in availableGeoTags(dir))
            assertNoWorkLeftovers(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun removingLastGfwReferenceRevertsToVerifiedBaseEvenIfSupplementIsOffline() {
        val dir = tempDir("geodata-gfw-remove")
        try {
            val base = validDat("CN") + validDat("youtube")
            val gfw = gfwRecord("proxy.example")
            val http = FakeTransport()
            http.serve(sources.geositeUrl, sources.geositeChecksumUrl, base)
            http.serve(sources.geoipUrl, sources.geoipChecksumUrl, validDat("CN"))
            http.serve(sources.gfwUrl, sources.gfwUrl + ".sha256sum", gfw)
            val rule = RouteRule("r", RuleType.GEOSITE, "GFW")
            val dns = DnsRule("d", DnsRuleType.GEOSITE, "youtube, gfw")
            fun refresh(rules: List<RouteRule>, dnsRules: List<DnsRule>): GeoDataUpdateResult {
                val settings = AppSettings(dns = DnsSettings(rules = dnsRules))
                return updater(dir, http).updateBlocking(includeGfw = RuleSets.requiresGfw(settings, rules))
            }
            assertTrue(refresh(listOf(rule), emptyList()).changed)
            http.put(sources.gfwUrl + ".sha256sum", byteArrayOf(), code = 503)
            assertFalse(refresh(emptyList(), listOf(dns)).success)
            val previous = GeoDataProvisioner.readMeta(dir)
            assertTrue(previous?.gfwSourceSha256 != null)

            // A failed removal keeps the full working install, even when the supplement is offline.
            http.calls.clear()
            val failed = updater(dir, http, beforeTargetCommit = { if (it == 2) throw IOException("disk") })
                .updateBlocking(includeGfw = false)
            assertFalse(failed.success)
            assertEquals(previous, GeoDataProvisioner.readMeta(dir))
            assertBytes(base + gfw, File(dir, "geosite.dat"))
            assertBytes(base + gfw, File(dir, "mihomo/geosite.dat"))

            val removed = refresh(emptyList(), listOf(dns.copy(enabled = false)))
            assertTrue(removed.message, removed.success && removed.changed)
            assertFalse(removed.version.orEmpty().startsWith("v2fly-gfw-"))
            val clean = requireNotNull(GeoDataProvisioner.readMeta(dir))
            assertEquals(null, clean.gfwSourceSha256)
            assertEquals(sha256(base), clean.geositeSha256)
            assertEquals(removed.version, GeoDataProvisioner.readMarkerText(dir))
            assertBytes(base, File(dir, "geosite.dat"))
            assertBytes(base, File(dir, "mihomo/geosite.dat"))
            assertFalse("geosite-gfw" in availableGeoTags(dir))
            assertTrue(http.calls.all { it in setOf(sources.geositeChecksumUrl, sources.geoipChecksumUrl, sources.geositeUrl) })

            val unchanged = refresh(listOf(rule.copy(enabled = false)), emptyList())
            assertTrue(unchanged.success && !unchanged.changed)
            http.serve(sources.gfwUrl, sources.gfwUrl + ".sha256sum", gfw)
            assertTrue(refresh(emptyList(), listOf(dns)).changed)
            assertBytes(base + gfw, File(dir, "geosite.dat"))
            assertNoWorkLeftovers(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun staleGfwMarkerWithoutMetadataCannotEnableSupplementDuringRecovery() {
        val dir = tempDir("geodata-gfw-stale-marker")
        try {
            File(dir, GeoDataProvisioner.MARKER_FILE).writeText("v2fly-gfw-old")
            val http = FakeTransport()
            http.serve(sources.geositeUrl, sources.geositeChecksumUrl, validDat("CN"))
            http.serve(sources.geoipUrl, sources.geoipChecksumUrl, validDat("CN"))
            val result = updater(dir, http).updateBlocking(includeGfw = false)
            assertTrue(result.message, result.success && result.changed)
            assertFalse(http.calls.any { it.startsWith(sources.gfwUrl) })
            assertEquals(setOf("geosite-cn", "geoip-cn"), availableGeoTags(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun gfwFailuresNeverInstallPartialOrBroaderRulesOrLosePriorData() {
        val dir = tempDir("geodata-gfw-rejection")
        try {
            val http = FakeTransport()
            val base = validDat("CN")
            val previous = gfwRecord("old.example")
            val next = gfwRecord("new.example")
            http.serve(sources.geositeUrl, sources.geositeChecksumUrl, base)
            http.serve(sources.geoipUrl, sources.geoipChecksumUrl, validDat("CN"))
            val offline = updater(dir, http).updateBlocking(includeGfw = true)
            assertFalse(offline.success)
            assertTrue(offline.message, offline.message.contains("GFW"))
            assertFalse(offline.message.contains(sources.gfwUrl))
            assertFalse(File(dir, "geosite.dat").exists())
            http.serve(sources.gfwUrl, sources.gfwUrl + ".sha256sum", previous)
            assertTrue(updater(dir, http).updateBlocking(includeGfw = true).success)
            val meta = GeoDataProvisioner.readMeta(dir)
            fun reject() {
                val result = updater(dir, http).updateBlocking(includeGfw = true)
                assertFalse(result.message, result.success || result.changed)
                assertTrue(result.message, result.message.contains("GFW"))
                assertEquals(meta, GeoDataProvisioner.readMeta(dir))
                assertBytes(base + previous, File(dir, "geosite.dat"))
                assertBytes(base + previous, File(dir, "mihomo/geosite.dat"))
                assertTrue("geosite-gfw" in availableGeoTags(dir))
                assertNoWorkLeftovers(dir)
            }
            val checksum = sources.gfwUrl + ".sha256sum"
            http.put(checksum, byteArrayOf(), code = 503)
            reject()
            http.putChecksum(checksum, next, "geosite.dat")
            reject() // The body still has the previous hash.
            for (bad in listOf(validDat("geolocation-!cn"), gfwRecord(), validDat("GFW"), gfwRecord(""),
                    next + field(1, field(1, "gfw".toByteArray())), next + byteArrayOf(10, 100))) {
                http.serve(sources.gfwUrl, checksum, bad)
                reject()
            }
            http.serve(sources.gfwUrl, checksum, next)
            http.serve(sources.geositeUrl, sources.geositeChecksumUrl, base + next)
            reject() // A conflicting future DLC must not produce duplicate tags.
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun FakeTransport.serve(url: String, checksum: String, bytes: ByteArray) {
        putChecksum(checksum, bytes, url.substringAfterLast('/'))
        put(url, bytes, lastModifiedMs = dateMs)
    }

    private fun gfwRecord(vararg hosts: String): ByteArray {
        var body = field(1, "GFW".toByteArray())
        for (host in hosts) body += field(2, byteArrayOf(8, 2) + field(2, host.toByteArray()))
        return field(1, body)
    }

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

    private fun serving() = FakeTransport().apply {
        serve(sources.geositeUrl, sources.geositeChecksumUrl, validDat("CN"))
        serve(sources.geoipUrl, sources.geoipChecksumUrl, validDat("CN"))
    }

    @Test fun successfulRecheckSurvivesRestartWithoutChangingConfigIdentityOrDataDate() {
        val root = tempDir("geo-last-check")
        val platform = serving()
        var now = dateMs + 1000
        val updater = GeoDataUpdater(root, platform, nowMs = { now }, sources = sources,
            directTransportFactory = { platform })
        assertTrue(updater.updateBlocking().changed)
        val initial = GeoDataProvisioner.status(root)
        val meta = File(root, GeoDataProvisioner.META_FILE).readBytes()
        assertEquals(now, initial.lastSuccess?.timeMs)
        now += 86_400_000L
        val recheck = updater.updateBlocking(mode = GeoDataMode.DIRECT)
        assertTrue(recheck.success && !recheck.changed)
        val status = GeoDataProvisioner.status(root)
        assertEquals(initial.dataDate, status.dataDate)
        assertEquals(initial.updatedAtMs, status.updatedAtMs)
        assertEquals(now, status.lastSuccess?.timeMs)
        assertEquals(GeoDataPath.DIRECT, status.lastSuccess?.path)
        assertEquals(recheck, updater.lastUpdate.value)
        assertBytes(meta, File(root, GeoDataProvisioner.META_FILE))
        val failed = updater.updateBlocking(mode = GeoDataMode.PROXY)
        assertEquals(GeoDataIssue.DISCONNECTED, failed.failure?.issue)
        assertEquals(failed, updater.lastUpdate.value)
        assertEquals(status, GeoDataProvisioner.status(root))
        status.lastSuccess!!.copy(version = "foreign").save(root)
        assertEquals(null, GeoDataProvisioner.status(root).lastSuccess)
        File(root, GeoDataCheck.FILE).writeText("invalid")
        assertEquals(status.copy(lastSuccess = null), GeoDataProvisioner.status(root))
    }

    @Test fun automaticUsesPlatformTransportEvenWithAnotherVpnAndNeverSelectsTheUnderlay() {
        val platform = serving()
        val result = GeoDataUpdater(tempDir("geo-system"), platform, sources = sources,
            directTransportFactory = { error("unexpected network binding") },
            proxyRoute = { error("unexpected proxy lookup") }).updateBlocking()
        assertTrue(result.message, result.success)
        assertEquals(GeoDataPath.SYSTEM, result.path)
        assertEquals(4, platform.calls.size)
    }

    @Test fun disconnectedSystemFailureAndForcedProxyGiveDistinctActionableErrors() {
        val platform = FakeTransport()
        val updater = GeoDataUpdater(tempDir("geo-offline"), platform, sources = sources)
        val system = updater.updateBlocking()
        assertFalse(system.success)
        assertTrue(system.message.contains("系统网络"))
        assertFalse(system.message.contains("test.invalid"))
        assertEquals(GeoDataPath.SYSTEM, system.path)
        val proxy = updater.updateBlocking(mode = GeoDataMode.PROXY)
        assertFalse(proxy.success)
        assertTrue(proxy.message.contains("未连接代理"))
        assertTrue(proxy.message.contains("不回退直连"))
        assertEquals(GeoDataPath.PROXY, proxy.path)
        assertEquals(1, platform.calls.size)
    }

    @Test fun automaticRestartsTheWholeBatchViaTheConnectedEngineAfterNetworkFailure() {
        val platform = serving().apply { put(sources.geoipUrl, byteArrayOf(), code = 502) }
        val proxy = serving()
        val route = GeoDataProxyRoute.Ready(LocalProxyEndpoint(port = 2080))
        val result = GeoDataUpdater(tempDir("geo-auto"), platform, sources = sources,
            proxyRoute = { route }, proxyTransportFactory = { proxy }).updateBlocking()
        assertTrue(result.message, result.success)
        assertEquals(GeoDataPath.SYSTEM_THEN_PROXY, result.path)
        assertEquals(GeoDataPath.SYSTEM_THEN_PROXY, result.check?.path)
        assertEquals(4, platform.calls.size)
        assertEquals(platform.calls, proxy.calls)
    }

    @Test fun bothNetworkFailuresStayVisibleAndDoNotChangeInstalledFiles() {
        val dir = tempDir("geo-dual-error")
        assertTrue(updater(dir, serving()).updateBlocking().success)
        val meta = GeoDataProvisioner.readMeta(dir)
        val platform = FakeTransport().apply { put(sources.geositeChecksumUrl, byteArrayOf(), code = 502) }
        val proxy = FakeTransport().apply { put(sources.geositeChecksumUrl, byteArrayOf(), code = 504) }
        val route = GeoDataProxyRoute.Ready(LocalProxyEndpoint(port = 2080))
        val result = GeoDataUpdater(dir, platform, sources = sources,
            proxyRoute = { route }, proxyTransportFactory = { proxy }).updateBlocking()
        assertFalse(result.success)
        assertEquals(GeoDataFailure(GeoDataPath.SYSTEM_THEN_PROXY, GeoDataIssue.NETWORK, 504, 502), result.failure)
        listOf("系统网络", "502", "YUY-Box 代理", "504").forEach { assertTrue(result.message, it in result.message) }
        assertEquals(meta, GeoDataProvisioner.readMeta(dir))
        assertEquals(GeoDataState.READY, GeoDataProvisioner.status(dir, verifySha = true).state)
    }

    @Test fun explicitDirectDoesNotRetryOnPlatformOrProxy() {
        val platform = serving()
        val direct = FakeTransport()
        val result = GeoDataUpdater(tempDir("geo-direct"), platform, sources = sources,
            directTransportFactory = { direct }, proxyRoute = { error("unexpected proxy lookup") })
            .updateBlocking(mode = GeoDataMode.DIRECT)
        assertFalse(result.success)
        assertEquals(GeoDataPath.DIRECT, result.path)
        assertTrue(platform.calls.isEmpty())
        assertEquals(listOf(sources.geositeChecksumUrl), direct.calls)
    }

    @Test fun integrityAndLocalCommitFailuresNeverTriggerTransportFallback() {
        val platform = serving().apply { put(sources.geositeUrl, validDat("CN", "other")) }
        var lookups = 0
        val updater = GeoDataUpdater(tempDir("geo-invalid"), platform, sources = sources,
            beforeTargetCommit = { throw IOException("disk error") },
            proxyRoute = { lookups++; GeoDataProxyRoute.Disconnected })
        assertTrue(updater.updateBlocking().message.contains("SHA256"))
        platform.put(sources.geositeUrl, validDat("CN"))
        assertTrue(updater.updateBlocking().message.contains("disk error"))
        assertEquals(0, lookups)
    }

    @Test fun sessionReplacementStopsTheNextRequestEvenIfThePortIsReused() {
        val proxy = serving()
        val endpoint = LocalProxyEndpoint(port = 2080)
        val route = GeoDataProxyRoute.Ready(endpoint)
        val result = GeoDataUpdater(tempDir("geo-switch"), serving(), sources = sources,
            proxyRoute = { if (proxy.calls.isEmpty()) route else GeoDataProxyRoute.Ready(endpoint) },
            proxyTransportFactory = { proxy }).updateBlocking(mode = GeoDataMode.PROXY)
        assertFalse(result.success)
        assertTrue(result.message.contains("会话已更换"))
        assertEquals(listOf(sources.geositeChecksumUrl), proxy.calls)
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
        ).updateBlocking(mode = GeoDataMode.PROXY)

        assertFalse(result.success)
        assertTrue(result.message.contains("本地入站未开启"))
        assertTrue(result.message.contains("不回退直连"))
        assertTrue("经代理不可用时绝不能回退直连请求", transport.calls.isEmpty())
        assertFalse(File(filesDir, ".geodata-version").exists())
        assertTrue(logs.any { it.contains("route=proxy") })
        assertTrue(logs.any { it.contains("keeping existing data") })
    }

    @Test
    fun proxyRouteReadyUsesProxyTransportForChecksumsAndMainFiles() {
        val filesDir = tempDir("geodata-updater-proxy-ready")
        val direct = FakeTransport()
        val proxied = FakeTransport()
        val geosite = validDat("CN")
        val geoip = validDat("CN")
        val gfw = gfwRecord("proxy.example")
        proxied.serve(sources.gfwUrl, sources.gfwUrl + ".sha256sum", gfw)
        proxied.putChecksum(sources.geositeChecksumUrl, geosite, "dlc.dat")
        proxied.putChecksum(sources.geoipChecksumUrl, geoip, "geoip.dat")
        proxied.put(sources.geositeUrl, geosite, lastModifiedMs = dateMs)
        proxied.put(sources.geoipUrl, geoip, lastModifiedMs = dateMs)
        val endpoint = LocalProxyEndpoint(port = 2080)
        val route = GeoDataProxyRoute.Ready(endpoint)
        var usedEndpoint: LocalProxyEndpoint? = null
        val logs = mutableListOf<String>()

        val result = GeoDataUpdater(
            filesDir = filesDir,
            transport = direct,
            nowMs = { dateMs },
            sources = sources,
            log = { level, message -> logs += "$level $message" },
            proxyRoute = { route },
            proxyTransportFactory = { e ->
                usedEndpoint = e
                proxied
            },
        ).updateBlocking(includeGfw = true, mode = GeoDataMode.PROXY)

        assertTrue(result.success)
        assertEquals(endpoint, usedEndpoint)
        assertTrue("直连 transport 不应被调用", direct.calls.isEmpty())
        assertTrue(proxied.calls.contains(sources.geositeChecksumUrl))
        assertTrue(proxied.calls.contains(sources.geoipChecksumUrl))
        assertTrue(proxied.calls.contains(sources.geositeUrl))
        assertTrue(proxied.calls.contains(sources.geoipUrl))
        assertTrue(proxied.calls.contains(sources.gfwUrl + ".sha256sum"))
        assertTrue(proxied.calls.contains(sources.gfwUrl))
        assertTrue(logs.any { it.contains("route=proxy") })
        assertFalse(logs.any { endpoint.address in it })
        assertBytes(geosite + gfw, File(filesDir, "geosite.dat"))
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
