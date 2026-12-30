package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.time.Instant

class GeoDataDownloadsTest {
    private val mirror = "https://mirror.example"
    private val sources = GeoDataSources.V2FLY
    private val url = sources.geositeUrl
    private val sum = sources.geositeChecksumUrl
    private val api = "https://api.github.com/repos/v2fly/domain-list-community/releases/latest"
    private val alternate = "https://api.github.com/repos/v2fly/domain-list-community/releases/assets/31"
    private val data = byteArrayOf(10, 9, 10, 2, 67, 78, 18, 3, 10, 1, 120)
    private val hash = GeoDataProvisioner.sha256Hex(data)
    private val date = "2026-12-28T07:00:00Z"
    private val asset = """{"name":"dlc.dat","id":31,"digest":"sha256:$hash","updated_at":"$date","url":"https://other.invalid"}"""
    private val calls = mutableListOf<String>()
    private val replies = mutableMapOf<String, GeoDataHttpResponse>()
    private val transport = object : GeoDataTransport {
        override fun get(url: String, maxBytes: Long): GeoDataHttpResponse {
            calls.add(url)
            return replies[url] ?: throw IOException("private request $url")
        }
    }
    private fun put(url: String, text: String) {
        replies[url] = GeoDataHttpResponse(200, text.toByteArray(), null)
    }

    @Test fun originWithoutCredentialsOrQueryOnly() {
        assertEquals(mirror, geoMirrorOrigin(" HTTPS://MIRROR.EXAMPLE/ "))
        assertEquals("", geoMirrorOrigin(""))
        for (bad in listOf("/", "http://mirror.example", "https://u@mirror.example", "https://localhost",
                "https://-bad.example", "https://127.0.0.1", "$mirror:8443", "$mirror?x", "$mirror#x", "$mirror/github",
                "$mirror\\other.example", "$mirror\n.other")) assertNull(geoMirrorOrigin(bad))
        val dir = Files.createTempDirectory("geo-bad-address").toFile()
        val result = GeoDataUpdater(dir, transport).updateBlocking(mirror = "$mirror?x")
        assertFalse(result.success)
        assertFalse(mirror in result.message)
        assertTrue(calls.isEmpty())
    }

    @Test fun unavailableSidecarUsesOfficialDigestAndPinnedAssetEndpoint() {
        put(api, """{"assets":[$asset]}""")
        replies[alternate] = GeoDataHttpResponse(200, data, null)
        val downloads = GeoDataDownloads(transport, mirror)
        assertEquals(hash, downloads.checksum(url, sum, "site"))
        assertEquals(Instant.parse(date).toEpochMilli(), downloads.download(url, 100, "site").lastModifiedMs)
        assertEquals(listOf(sum, api, alternate), calls)
        assertTrue(downloads.usedApi)
        assertFalse(downloads.usedMirror)
    }

    @Test fun mirrorTransportsOnlyPayloadAndCannotForgeTheDataDateOrTheHash() {
        val dir = Files.createTempDirectory("geo-mirror").toFile()
        val updater = GeoDataUpdater(dir, transport)
        put(api, """{"assets":[$asset]}""")
        put(sources.geoipChecksumUrl, "$hash  geoip.dat")
        replies[sources.geoipUrl] = GeoDataHttpResponse(200, data, null)
        replies["$mirror/$url"] = GeoDataHttpResponse(200, data.reversedArray(), Long.MAX_VALUE)
        val rejected = updater.updateBlocking(mirror = mirror)
        assertFalse(rejected.success)
        assertTrue(rejected.message.contains("SHA256"))
        assertFalse(rejected.message.contains(mirror))
        assertEquals(GeoDataState.MISSING, GeoDataProvisioner.status(dir).state)
        replies["$mirror/$url"] = GeoDataHttpResponse(200, data, Long.MAX_VALUE)
        val installed = updater.updateBlocking(mirror = mirror)
        assertTrue(installed.message, installed.success && installed.changed && installed.usedMirror && installed.usedApi)
        assertEquals("2026-12-28", installed.dataDate)
        assertEquals(GeoDataState.READY, GeoDataProvisioner.status(dir, verifySha = true).state)
        calls.clear()
        assertFalse(updater.updateBlocking(mirror = mirror).changed)
        assertEquals(listOf(sum, api, sources.geoipChecksumUrl), calls)
    }

    @Test fun invalidOrUnreachableOfficialHashesNeverRequestAMirrorOrInstall() {
        for (contents in listOf("{}", """{"assets":[$asset,$asset]}""", """{"assets":[]}""",
                """{"assets":[$asset]}""".replace(hash, "ab"), """{"assets":[$asset]}""".replace("dlc.dat", "other.dat"))) {
            put(api, contents)
            assertThrows(IOException::class.java) { GeoDataDownloads(transport, mirror).checksum(url, sum, "site") }
        }
        replies.clear()
        assertThrows(GeoDataNetworkFailure::class.java) { GeoDataDownloads(transport, mirror).checksum(url, sum, "site") }
        assertTrue(calls.all { it == sum || it == api })
        calls.clear()
        for (contents in listOf(hash + "a", "$hash\n$hash", "<html>")) {
            put(sum, contents)
            assertThrows(IOException::class.java) { GeoDataDownloads(transport, mirror).checksum(url, sum, "site") }
        }
        assertTrue(calls.all { it == sum })
    }

    @Test fun officialPayloadFailureUsesMirrorForAllThreeArchivesButNeverRequestsItsChecksum() {
        for (file in listOf(url, sources.geoipUrl, sources.gfwUrl)) {
            val sidecar = "$file.sha256sum"
            put(sidecar, hash)
            replies["$mirror/$file"] = GeoDataHttpResponse(200, data, Long.MAX_VALUE)
            val downloads = GeoDataDownloads(transport, mirror)
            assertEquals(hash, downloads.checksum(file, sidecar, "geo"))
            assertNull(downloads.download(file, 100, "geo").lastModifiedMs)
            assertEquals(listOf(sidecar, file, "$mirror/$file"), calls)
            calls.clear()
        }
    }
}
