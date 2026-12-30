package com.yuybox.app.sub

import com.yuybox.app.engine.mihomo.FakeHttpResponse
import com.yuybox.app.engine.mihomo.FakeHttpServer
import com.yuybox.app.system.GeoDataHttpResponse
import com.yuybox.app.system.GeoDataProxyRoute
import com.yuybox.app.system.GeoDataTransfer
import com.yuybox.app.system.GeoDataTransport
import com.yuybox.core.model.GeoDataMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files

class RuleSetTransferTest {
    @get:Rule val files = TemporaryFolder()
    private val tags = setOf("geosite-gfw", "geoip-cn")
    private val calls = mutableListOf<String>()
    private var route: GeoDataProxyRoute = GeoDataProxyRoute.Disconnected
    private var systemAvailable = true
    private var content: ByteArray? = null
    private val urls = mutableListOf<String>()
    private fun transport(name: String) = object : GeoDataTransport {
        override fun get(url: String, maxBytes: Long): GeoDataHttpResponse {
            assertTrue(url.startsWith("https://raw.githubusercontent.com/"))
            calls += name
            urls += url
            if (!systemAvailable && name == "system") throw IOException("offline")
            val bytes = content ?: if ("/sing-geoip/" in url) ipFixture else siteFixture
            return GeoDataHttpResponse(200, bytes, null)
        }
    }
    private fun updater() = RuleSetUpdater(files.root, transferFor = { mode ->
        GeoDataTransfer(mode, { transport("system") }, { transport("direct") }, { route }, { transport("proxy") })
    }, log = { _, _ -> })

    @Test fun templateInstallsAndWorkerRechecksUseSamePolicyWithNoMirror() = runBlocking {
        val updater = updater()
        assertTrue(updater.ensureAvailable(tags, GeoDataMode.AUTO).isEmpty())
        assertEquals(listOf("system", "system"), calls)
        assertEquals(tags, updater.cachedTags())
        calls.clear()
        assertEquals(2, updater.refreshCached(GeoDataMode.PROXY).failed)
        assertTrue(calls.isEmpty())
        route = GeoDataProxyRoute.Ready(LocalProxyEndpoint(port = 2080))
        systemAvailable = false
        val refreshed = updater.refreshCached(GeoDataMode.AUTO)
        assertEquals(0, refreshed.failed)
        assertFalse(refreshed.changed)
        assertEquals(listOf("system", "proxy", "proxy"), calls)
        calls.clear()
        assertEquals(0, updater.refreshCached(GeoDataMode.DIRECT).failed)
        assertEquals(listOf("direct", "direct"), calls)
    }

    @Test fun invalidDataCannotSwitchRoutesOrReplaceACache() = runBlocking {
        route = GeoDataProxyRoute.Ready(LocalProxyEndpoint(port = 2080))
        val updater = updater()
        assertTrue(updater.ensureAvailable(tags, GeoDataMode.PROXY).isEmpty())
        assertEquals(listOf("proxy", "proxy"), calls)
        calls.clear()
        content = "bad response".toByteArray()
        assertEquals(2, updater.refreshCached(GeoDataMode.AUTO).failed)
        assertEquals(listOf("system", "system"), calls)
        assertEquals(tags, updater.cachedTags())
        assertEquals(2, updater.directory.listFiles()?.size)
        assertEquals(listOf("invalid"), updater.ensureAvailable(setOf("invalid"), GeoDataMode.AUTO))
    }

    @Test fun wellCompressedGarbageAndWrongFamilyCannotReplaceKnownGoodData() = runBlocking {
        route = GeoDataProxyRoute.Ready(LocalProxyEndpoint(port = 2080))
        val updater = updater()
        assertTrue(updater.ensureAvailable(tags, GeoDataMode.AUTO).isEmpty())
        val site = updater.directory.resolve("geosite-gfw.srs")
        val ip = updater.directory.resolve("geoip-cn.srs")
        for ((bad, rejected) in listOf(srsContainer(1, 0, -1, 0) to 2, ipFixture to 1, siteFixture to 1)) {
            content = bad
            calls.clear()
            val result = updater.refreshCached(GeoDataMode.AUTO)
            assertEquals(rejected, result.failed)
            assertFalse(result.changed)
            assertEquals(listOf("system", "system"), calls)
            assertArrayEquals(siteFixture, site.readBytes())
            assertArrayEquals(ipFixture, ip.readBytes())
            assertEquals(tags, updater.cachedTags())
        }
    }

    @Test fun poisonedLegacyOrReplacedFilesAreUnavailableUntilAValidDownloadRepairsThem() = runBlocking {
        val updater = updater()
        assertTrue(updater.ensureAvailable(tags, GeoDataMode.AUTO).isEmpty())
        val site = updater.directory.resolve("geosite-gfw.srs")
        val modified = site.lastModified()
        site.writeBytes(siteFixture.clone().apply { this[lastIndex] = (last() + 1).toByte() })
        assertTrue(site.setLastModified(modified))
        assertEquals(setOf("geoip-cn"), updater.cachedTags())
        content = srsContainer(1, 0, -1, 0)
        site.writeBytes(checkNotNull(content))
        assertEquals(listOf("geosite-gfw"), updater.ensureAvailable(tags, GeoDataMode.AUTO))
        assertEquals(setOf("geoip-cn"), updater.cachedTags())
        content = null
        assertEquals(1, updater.refreshCached(GeoDataMode.AUTO).updated)
        assertEquals(tags, updater.cachedTags())
        assertArrayEquals(siteFixture, site.readBytes())
    }

    @Test fun onlyRegularCanonicalRuleFilesCanBeReusedOrRefreshed() = runBlocking {
        val updater = updater()
        val external = files.newFile().apply { writeBytes(siteFixture) }
        updater.directory.mkdirs()
        Files.createSymbolicLink(updater.directory.resolve("geosite-gfw.srs").toPath(), external.toPath())
        for (name in listOf("unknown.srs", "geosite-a..b.srs", "geosite-GFW.srs", "geosite-c.srs.tmp")) {
            updater.directory.resolve(name).writeBytes(siteFixture)
        }
        assertTrue(updater.cachedTags().isEmpty())
        assertFalse(updater.refreshCached(GeoDataMode.AUTO).changed)
        assertTrue(calls.isEmpty())
        assertTrue(updater.ensureAvailable(tags, GeoDataMode.AUTO).isEmpty())
        assertEquals(tags, updater.cachedTags())
        assertFalse(Files.isSymbolicLink(updater.directory.resolve("geosite-gfw.srs").toPath()))
        assertArrayEquals(siteFixture, external.readBytes())
    }

    @Test fun unusedGfwDoesNotFetchSupplementOrDiscardVerifiedData() = runBlocking {
        val updater = updater()
        assertTrue(updater.ensureAvailable(tags, GeoDataMode.AUTO).isEmpty())
        urls.clear()
        assertEquals(0, updater.refreshCached(GeoDataMode.AUTO, includeGfw = false).failed)
        assertEquals(1, urls.size)
        assertTrue(urls.single().endsWith("/geoip-cn.srs"))
        assertEquals(tags, updater.cachedTags())
        urls.clear()
        assertEquals(0, updater.refreshCached(GeoDataMode.AUTO, includeGfw = true).failed)
        assertEquals(2, urls.size)
        assertTrue(urls.any { it.endsWith("/gfw.srs") })
    }

    @Test fun rawRuleSourceCannotRedirectToAnUnverifiedMirror() {
        FakeHttpServer().use { server ->
            server.responder = { request ->
                if (request.path == "/rules") FakeHttpResponse(302, headers = mapOf("Location" to "/mirror"))
                else FakeHttpResponse(200, "unverified")
            }
            val transport = RuleSetUpdater.transport(SubscriptionHttpClients.direct())
            assertEquals(302, transport.get(server.baseUrl + "/rules", 1024).code)
            assertEquals(listOf("/rules"), server.requests.map { it.path })
        }
    }
}
