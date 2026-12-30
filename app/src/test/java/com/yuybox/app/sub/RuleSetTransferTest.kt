package com.yuybox.app.sub

import com.yuybox.app.engine.mihomo.FakeHttpResponse
import com.yuybox.app.engine.mihomo.FakeHttpServer
import com.yuybox.app.system.GeoDataHttpResponse
import com.yuybox.app.system.GeoDataProxyRoute
import com.yuybox.app.system.GeoDataTransfer
import com.yuybox.app.system.GeoDataTransport
import com.yuybox.app.system.RoutingSrs
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.GeoDataMode
import com.yuybox.core.model.RuleSets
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
        assertEquals(2, updater.refreshCached(GeoDataMode.PROXY, tags).failed)
        assertTrue(calls.isEmpty())
        route = GeoDataProxyRoute.Ready(LocalProxyEndpoint(port = 2080))
        systemAvailable = false
        val refreshed = updater.refreshCached(GeoDataMode.AUTO, tags)
        assertEquals(0, refreshed.failed)
        assertFalse(refreshed.changed)
        assertEquals(listOf("system", "proxy", "proxy"), calls)
        calls.clear()
        assertEquals(0, updater.refreshCached(GeoDataMode.DIRECT, tags).failed)
        assertEquals(listOf("direct", "direct"), calls)
    }

    @Test fun invalidDataCannotSwitchRoutesOrReplaceACache() = runBlocking {
        route = GeoDataProxyRoute.Ready(LocalProxyEndpoint(port = 2080))
        val updater = updater()
        assertTrue(updater.ensureAvailable(tags, GeoDataMode.PROXY).isEmpty())
        assertEquals(listOf("proxy", "proxy"), calls)
        calls.clear()
        content = "bad response".toByteArray()
        assertEquals(2, updater.refreshCached(GeoDataMode.AUTO, tags).failed)
        assertEquals(listOf("system", "system"), calls)
        assertEquals(tags, updater.cachedTags())
        assertEquals(2, updater.directory.listFiles()?.count { it.extension == "srs" })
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
            val result = updater.refreshCached(GeoDataMode.AUTO, tags)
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
        assertEquals(1, updater.refreshCached(GeoDataMode.AUTO, tags).updated)
        assertEquals(tags, updater.cachedTags())
        assertArrayEquals(siteFixture, site.readBytes())
    }

    private val alternateSite = srsContainer(1, 0, 3, 1, 4, 115, 105, 116, 101, -1, 0)

    @Test fun sameFamilySwapsAreRejectedAcrossRestartsEvenWithCopiedReceipts() = runBlocking {
        val updater = updater()
        val siteTags = setOf("geosite-gfw", "geosite-google")
        assertTrue(updater.ensureAvailable(setOf("geosite-gfw"), GeoDataMode.AUTO).isEmpty())
        content = alternateSite
        assertTrue(updater.ensureAvailable(siteTags, GeoDataMode.AUTO).isEmpty())
        val gfw = updater.directory.resolve("geosite-gfw.srs")
        val marker = updater.directory.resolve("geosite-gfw.srs.sha256")
        val modified = gfw.lastModified()
        val verified = checkNotNull(updater.readCached("geosite-gfw"))
        assertEquals(siteFixture.size, alternateSite.size)
        gfw.writeBytes(alternateSite)
        assertTrue(gfw.setLastModified(modified))
        assertTrue(updater.readCached("geosite-gfw") == null)
        assertEquals(mapOf("test" to true, "site" to false), RoutingSrs.match(verified.bytes, listOf("test", "site")))
        assertEquals(setOf("geosite-google"), updater.cachedTags())
        assertEquals(setOf("geosite-google"), updater().cachedTags())
        marker.writeBytes(updater.directory.resolve("geosite-google.srs.sha256").readBytes())
        assertEquals(setOf("geosite-google"), updater().cachedTags())
        calls.clear()
        content = siteFixture
        assertTrue(updater().ensureAvailable(siteTags, GeoDataMode.DIRECT).isEmpty())
        assertEquals(listOf("direct"), calls)
        assertEquals(siteTags, updater().cachedTags())
        assertArrayEquals(siteFixture, gfw.readBytes())
    }

    @Test fun validLegacyBytesNeedOneSuccessfulSourceCheckBeforeOfflineReuse() = runBlocking {
        val updater = updater()
        updater.directory.mkdirs()
        val site = updater.directory.resolve("geosite-gfw.srs").apply { writeBytes(siteFixture) }
        val marker = updater.directory.resolve("geosite-gfw.srs.sha256")
        val request = setOf("geosite-gfw")
        systemAvailable = false
        assertTrue(updater.cachedTags().isEmpty())
        assertEquals(request.toList(), updater.ensureAvailable(request, GeoDataMode.AUTO))
        assertEquals(listOf("system"), calls)
        assertFalse(marker.exists())
        assertArrayEquals(siteFixture, site.readBytes())
        assertTrue(updater.ensureAvailable(request, GeoDataMode.DIRECT).isEmpty())
        assertTrue(updater().ensureAvailable(request, GeoDataMode.PROXY).isEmpty())
        assertEquals(listOf("system", "direct"), calls)
        assertEquals(request, updater().cachedTags())
        val outside = files.newFile().apply { writeBytes(marker.readBytes()) }
        Files.delete(marker.toPath())
        Files.createSymbolicLink(marker.toPath(), outside.toPath())
        assertTrue(updater.cachedTags().isEmpty())
        assertTrue(updater.ensureAvailable(request, GeoDataMode.DIRECT).isEmpty())
        assertFalse(Files.isSymbolicLink(marker.toPath()))
        marker.writeBytes(marker.readBytes() + 0.toByte())
        assertTrue(updater.cachedTags().isEmpty())
    }

    @Test fun interruptedReplacementKeepsEitherVerifiedVersionAndNormalRefreshRetiresTheOldOne() = runBlocking {
        val updater = updater()
        val request = setOf("geosite-gfw")
        assertTrue(updater.ensureAvailable(request, GeoDataMode.AUTO).isEmpty())
        val site = updater.directory.resolve("geosite-gfw.srs")
        val marker = updater.directory.resolve("geosite-gfw.srs.sha256")
        val before = marker.readBytes()
        content = alternateSite
        assertTrue(updater.refreshCached(GeoDataMode.AUTO, tags).changed)
        val after = marker.readBytes()
        assertEquals(32, after.size)
        site.writeBytes(siteFixture)
        assertTrue(updater().cachedTags().isEmpty())
        // Simulate interruption immediately before and after the atomic data rename.
        marker.writeBytes(before + after)
        assertEquals(request, updater().cachedTags())
        site.writeBytes(alternateSite)
        assertEquals(request, updater().cachedTags())
        assertFalse(updater().refreshCached(GeoDataMode.AUTO, tags).changed)
        assertArrayEquals(after, marker.readBytes())
        site.writeBytes(siteFixture)
        assertTrue(updater().cachedTags().isEmpty())
    }

    @Test fun savedSessionsOnlyAcceptVerifiedLocalFilesWithTheCorrectTagAndPath() = runBlocking {
        val updater = updater()
        val cache = RuleSetCache(files.root)
        val site = updater.directory.resolve("geosite-gfw.srs")
        val config = """{"route":{"rule_set":[{"tag":"geosite-gfw","type":"local","format":"binary","path":"${site.absolutePath}"}]}}"""
        cache.checkConfig("{}")
        val parseFailure = runCatching { cache.checkConfig("""{"private":"not-for-errors","route":} """) }.exceptionOrNull()
        assertTrue(parseFailure is IllegalStateException)
        assertFalse(parseFailure?.message.orEmpty().contains("not-for-errors"))
        assertTrue(runCatching { cache.checkConfig(config) }.isFailure)
        assertTrue(updater.ensureAvailable(tags, GeoDataMode.AUTO).isEmpty())
        cache.checkConfig(config)
        for (bad in listOf(config.replace("local", "remote"), config.replace("binary", "source"),
            config.replace("geosite-gfw.srs", "geoip-cn.srs"), config.replace(".srs", ".srs.tmp"))) {
            assertTrue(runCatching { cache.checkConfig(bad) }.isFailure)
        }
        site.writeBytes(alternateSite)
        assertTrue(runCatching { cache.checkConfig(config) }.isFailure)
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
        assertFalse(updater.refreshCached(GeoDataMode.AUTO, tags).changed)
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
        assertEquals(0, updater.refreshCached(GeoDataMode.AUTO, requiredTags = emptySet()).failed)
        assertEquals(1, urls.size)
        assertTrue(urls.single().endsWith("/geoip-cn.srs"))
        assertEquals(tags, updater.cachedTags())
        urls.clear()
        assertEquals(0, updater.refreshCached(GeoDataMode.AUTO, requiredTags = tags).failed)
        assertEquals(2, urls.size)
        assertTrue(urls.any { it.endsWith("/gfw.srs") })
    }

    @Test fun removedGfwAttributesDoNotStayInRefreshesOrEnableTheBaseTag() = runBlocking {
        val updater = updater()
        val existing = setOf("geosite-gfw", "geosite-gfw@ads", "geosite-GFW@cn", "geosite-gfw-other", "geoip-gfw")
        assertTrue(updater.ensureAvailable(existing, GeoDataMode.AUTO).isEmpty())
        assertTrue(urls.any { it.endsWith("/MetaCubeX/meta-rules-dat/sing/geo/geosite/gfw.srs") })
        val dns = DnsRule("d", DnsRuleType.GEOSITE, "GFW@cn")
        for (enabled in listOf(true, false)) {
            val settings = AppSettings(dns = DnsSettings(rules = listOf(dns.copy(enabled = enabled))))
            val required = RuleSets.requiredTags(settings, emptyList())
            urls.clear()
            calls.clear()
            val result = updater.refreshCached(GeoDataMode.DIRECT, required)
            assertEquals(0, result.failed)
            val expected = setOf("geosite-gfw-other.srs", "geoip-gfw.srs") + required.map { "$it.srs" }
            assertEquals(expected, urls.map { it.substringAfterLast('/') }.toSet())
            assertTrue(urls.all { "/SagerNet/" in it })
            assertEquals(enabled, urls.any { it.endsWith("/sing-geosite/rule-set/geosite-GFW@cn.srs") })
            assertEquals(List(expected.size) { "direct" }, calls)
            assertEquals(existing, updater().cachedTags())
        }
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
