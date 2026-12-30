package com.yuybox.app.sub

import com.yuybox.app.system.GeoDataHttpResponse
import com.yuybox.app.system.GeoDataProxyRoute
import com.yuybox.app.system.GeoDataTransfer
import com.yuybox.app.system.GeoDataTransport
import com.yuybox.core.model.GeoDataMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.DeflaterOutputStream

class RuleSetTransferTest {
    @get:Rule val files = TemporaryFolder()
    private val tags = setOf("geosite-gfw", "geoip-cn")
    private val bytes = ByteArrayOutputStream().apply {
        write(byteArrayOf(83, 82, 83, 5))
        DeflaterOutputStream(this).use { it.write(byteArrayOf(1, 0, -1, 0)) }
    }.toByteArray()
    private val calls = mutableListOf<String>()
    private var route: GeoDataProxyRoute = GeoDataProxyRoute.Disconnected
    private var systemAvailable = true
    private var content = bytes
    private fun transport(name: String) = object : GeoDataTransport {
        override fun get(url: String, maxBytes: Long): GeoDataHttpResponse {
            assertTrue(url.startsWith("https://raw.githubusercontent.com/"))
            calls += name
            if (!systemAvailable && name == "system") throw IOException("offline")
            return GeoDataHttpResponse(200, content, null)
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
}
