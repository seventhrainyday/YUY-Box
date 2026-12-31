package com.yuybox.app.service

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteMode
import com.yuybox.app.data.SecretCipher
import com.yuybox.app.data.SecretCipherKeys
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

// The production cipher runs with JVM AES-GCM; only the Android key provider is supplied here.
internal fun testActiveStore(dir: File) = ActiveSessionStore(
    dir,
    SecretCipher(SecretCipherKeys(
        readFallback = { null }, persistFallback = { error("unexpected fallback") },
        loadOrCreateKeystore = { javax.crypto.spec.SecretKeySpec(ByteArray(32) { 7 }, "AES") },
        loadExistingKeystore = { null },
    )),
)

/** active 会话落盘/读取：损坏或缺失必须显式失败（不静默回退），写回旧 meta/config 即完成磁盘回滚。 */
class ActiveSessionStoreTest {
    private lateinit var dir: File
    private lateinit var store: ActiveSessionStore

    private val oldMeta = ActiveMeta(
        profileTags = mapOf("p1" to "p_p1"),
        tagProfiles = mapOf("p_p1" to "p1"),
        groupTags = mapOf("g1" to "g_g1"),
        chainHopTags = mapOf("chain1" to listOf("c_chain1_0", "c_chain1_1")),
        finalTag = "p_p1",
        profileName = "旧节点",
        engine = KernelEngine.SING_BOX,
        format = ConfigFormat.SING_BOX_JSON,
        version = "1.14.12",
    )
    private val newMeta = ActiveMeta(
        profileTags = mapOf("p2" to "p_p2"),
        tagProfiles = mapOf("p_p2" to "p2"),
        finalTag = "p_p2",
        profileName = "新节点",
        engine = KernelEngine.MIHOMO,
        format = ConfigFormat.MIHOMO_YAML,
        version = "1.19.36",
    )

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("yuybox-active").toFile()
        store = testActiveStore(dir)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun legacyConfigsAndRollbackNeverLeavePlaintext() {
        val secret = "private-demo-value"
        store.writeCommitted(oldMeta, secret)
        assertTrue(!store.configFile(oldMeta).readText().contains(secret))
        store.configFile(oldMeta).writeText(secret)
        store.configFile(newMeta).writeText(secret)
        val tmp = File(dir, "config.yaml.tmp").apply { writeText(secret) }
        store.migrateLegacyConfigs()
        assertTrue(!tmp.exists())
        assertEquals(secret, (store.load() as ActiveLoadResult.Ready).config)
        store.write(newMeta, secret)
        for (meta in listOf(oldMeta, newMeta)) {
            val stored = store.configFile(meta).readText()
            assertTrue(stored.startsWith("enc1:") && !stored.contains(secret))
        }
        store.configFile(newMeta).writeText("enc1:broken!")
        assertTrue(store.load() is ActiveLoadResult.Unavailable)
    }

    @Test
    fun rejectOldAddressExceptionsAndProtectTheNewListenerAcrossReloads() {
        store.writeCommitted(oldMeta, "old")
        assertEquals(null, (store.load() as ActiveLoadResult.Ready).meta.routeProbe)
        store.writeCommitted(newMeta.copy(routeProbeSource = "127.1.2.3"), "legacy")
        assertTrue(store.load() is ActiveLoadResult.Unavailable)
        val probe = checkNotNull(sessionProbe(AppSettings(localMixedEnabled = true), null) { 20001 })
        val config = "listener: " + probe.password + ":other:fields:" + probe.healthPassword
        store.writeCommitted(newMeta.copy(routeProbe = probe), config)
        val loaded = store.load() as ActiveLoadResult.Ready
        assertEquals(config, loaded.config)
        assertEquals(probe.port, loaded.meta.routeProbe?.port)
        assertTrue(probe.password == loaded.meta.routeProbe?.password)
        assertTrue(probe.healthPassword == loaded.meta.routeProbe?.healthPassword)
        store.rewriteMeta { it.copy(profileName = "changed") }
        val updated = (store.load() as ActiveLoadResult.Ready).meta
        assertTrue(updated.routeProbe?.password == probe.password)
        assertTrue(probe.password !in updated.toString())
        assertTrue(dir.listFiles()!!.none { probe.password in it.readText() || probe.healthPassword in it.readText() })
        store.write(oldMeta, "old")
        store.write(updated, config)
        assertTrue((store.load() as ActiveLoadResult.Ready).meta.routeProbe?.password == probe.password)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { store.write(updated, "mismatched") }
    }

    @Test
    fun onlyCurrentAuthenticatedSessionsCanReuseAListener() {
        val settings = AppSettings(localMixedEnabled = true, localSocksPort = 20000)
        var port = settings.localSocksPort
        val first = checkNotNull(sessionProbe(settings, null) { port++ })
        assertEquals(20001, first.port)
        assertTrue(first === sessionProbe(settings, first) { error("unexpected new port") })
        val cold = checkNotNull(sessionProbe(settings, null) { port++ })
        assertTrue(cold.password != first.password)
        val changed = checkNotNull(sessionProbe(settings.copy(localSocksPort = first.port), first) { port++ })
        assertTrue(changed.password != first.password && changed.port != first.port)
        val privateOnly = settings.copy(localMixedEnabled = false)
        assertTrue(first === sessionProbe(privateOnly, first) { error("unexpected new port") })
        val privateCold = checkNotNull(sessionProbe(privateOnly, null) { port++ })
        assertTrue(privateCold.password != first.password && privateCold.port != privateOnly.localSocksPort)
        for (engine in KernelEngine.entries) {
            assertEquals(null, sessionProbe(privateOnly.copy(routeMode = RouteMode.DIRECT), first, engine))
            val global = privateOnly.copy(routeMode = RouteMode.GLOBAL)
            assertEquals(engine == KernelEngine.XRAY, sessionProbe(global, first, engine) === first)
            val meta = newMeta.copy(engine = engine, routeProbe = first, network = SessionNetwork(false, emptyList()))
            assertEquals(engine == KernelEngine.XRAY, ServiceState.RoutingSession(global, meta).routeProbe === first)
        }
    }

    @Test
    fun writesAndLoadsRoundTripWithFormatSpecificConfigFile() {
        store.write(newMeta, "mixed-port: 7890\n")
        assertTrue(File(dir, "config.yaml").isFile)
        val load = store.load()
        assertTrue(load is ActiveLoadResult.Ready)
        load as ActiveLoadResult.Ready
        assertEquals(newMeta, load.meta)
        assertEquals("mixed-port: 7890\n", load.config)
    }

    @Test
    fun missingMetaIsExplicitUnavailableNotSilentLegacyFallback() {
        val load = store.load()
        assertTrue(load is ActiveLoadResult.Unavailable)
        val message = (load as ActiveLoadResult.Unavailable).message
        assertTrue(message.contains("meta.json") && message.contains("缺失"))
    }

    @Test
    fun corruptMetaJsonIsExplicitUnavailable() {
        store.metaFile().writeText("{not-json")
        val load = store.load()
        assertTrue(load is ActiveLoadResult.Unavailable)
        val message = (load as ActiveLoadResult.Unavailable).message
        assertTrue(message.contains("meta.json") && message.contains("损坏"))
    }

    @Test
    fun metaMissingFinalTagOrInconsistentEngineFormatIsUnavailable() {
        store.metaFile().writeText("""{"engine":"SING_BOX","format":"SING_BOX_JSON"}""")
        var load = store.load()
        assertTrue(load is ActiveLoadResult.Unavailable)
        assertTrue((load as ActiveLoadResult.Unavailable).message.contains("不完整或不自洽"))

        // 只写 engine 没写 format：默认 format 与 engine 不自洽
        store.metaFile().writeText("""{"finalTag":"p_x","engine":"XRAY"}""")
        load = store.load()
        assertTrue(load is ActiveLoadResult.Unavailable)
        assertTrue((load as ActiveLoadResult.Unavailable).message.contains("不一致"))
    }

    @Test
    fun missingOrEmptyConfigFileIsUnavailableWithExplicitMessage() {
        store.write(newMeta, "mixed-port: 7890\n")
        assertTrue(File(dir, "config.yaml").delete())
        var load = store.load()
        assertTrue(load is ActiveLoadResult.Unavailable)
        assertTrue((load as ActiveLoadResult.Unavailable).message.contains("config.yaml"))

        store.write(newMeta, "   \n")
        load = store.load()
        assertTrue(load is ActiveLoadResult.Unavailable)
        assertTrue((load as ActiveLoadResult.Unavailable).message.contains("为空"))
    }

    @Test
    fun writingOldMetaAndConfigAgainRollsBackDisk() {
        store.write(oldMeta, """{"outbounds":[]}""")
        store.write(newMeta, "mixed-port: 7890\n")
        // 失败回滚：把旧 meta/config 写回（与 SessionRollback.restoreDisk 相同路径）
        store.write(oldMeta, """{"outbounds":[]}""")
        val load = store.load()
        assertTrue(load is ActiveLoadResult.Ready)
        load as ActiveLoadResult.Ready
        assertEquals(oldMeta, load.meta)
        assertEquals(KernelEngine.SING_BOX, load.meta.engine)
        assertEquals("""{"outbounds":[]}""", load.config)
        assertTrue(File(dir, "config.json").isFile)
    }
}
