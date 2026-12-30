package com.yuybox.app.service

import com.yuybox.app.util.Hashes
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 25：Active 两文件（config + meta）加 config hash / generation 校验，防新旧混搭；
 * 正常发布走两阶段（config → generation → meta 提交点）后可以正常加载。
 */
class ActiveSessionStoreConsistencyTest {
    private lateinit var dir: File
    private lateinit var store: ActiveSessionStore

    private val meta = ActiveMeta(
        profileTags = mapOf("p1" to "p_p1"),
        tagProfiles = mapOf("p_p1" to "p1"),
        finalTag = "p_p1",
        profileName = "节点",
        engine = KernelEngine.SING_BOX,
        format = ConfigFormat.SING_BOX_JSON,
        version = "1.14.12",
    )
    private val config = """{"outbounds":[]}"""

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
    fun committedWriteIsReadableAndCarriesHashAndGeneration() {
        val committed = store.writeCommitted(meta, config, generation = 42L)
        assertEquals(Hashes.sha256Hex(config), committed.configHash)
        assertEquals(42L, committed.generation)
        val loaded = store.load()
        assertTrue(loaded is ActiveLoadResult.Ready)
        loaded as ActiveLoadResult.Ready
        assertEquals(committed, loaded.meta)
        assertEquals(config, loaded.config)
    }

    @Test fun networkIsSealedAndBoundToTheSamePublicationEvenWhenConfigBytesMatch() {
        val dns = "192.168.42.1"
        val first = SessionNetwork(true, listOf(dns, "fd00::53"))
        val second = SessionNetwork(false, emptyList())
        store.writeCommitted(meta.copy(network = first), config, generation = 41)
        val old = store.configFile(meta).readText()
        assertTrue(dns !in old && dns !in store.metaFile().readText() && dns !in first.toString())
        store.rewriteMeta { it.copy(profileName = "edited") }
        assertEquals(first, (store.load() as ActiveLoadResult.Ready).meta.network)
        store.writeCommitted(meta.copy(network = second), config, generation = 42)
        assertEquals(second, (store.load() as ActiveLoadResult.Ready).meta.network)
        store.configFile(meta).writeText(old)
        assertTrue(store.load() is ActiveLoadResult.Unavailable)
    }

    @Test
    fun configHashMismatchIsRejectedAsMixedOldAndNewFiles() {
        val committed = store.writeCommitted(meta, config, generation = 42L)
        // 模拟只覆盖了 config 文件（旧 meta 配新 config）
        store.configFile(committed).writeText("""{"outbounds":[{"tag":"new"}]}""")
        val loaded = store.load()
        assertTrue(loaded is ActiveLoadResult.Unavailable)
        assertTrue((loaded as ActiveLoadResult.Unavailable).message.contains("config hash"))
    }

    @Test
    fun generationMarkerMismatchIsRejected() {
        store.writeCommitted(meta, config, generation = 42L)
        // 模拟 generation 标记与 meta 不同（新旧混搭）
        store.generationFile().writeText("41")
        val loaded = store.load()
        assertTrue(loaded is ActiveLoadResult.Unavailable)
        assertTrue((loaded as ActiveLoadResult.Unavailable).message.contains("generation"))

        // 标记缺失同样拒绝（meta 写了新格式但标记丢了）
        store.generationFile().delete()
        assertTrue(store.load() is ActiveLoadResult.Unavailable)
    }

    @Test
    fun legacyMetaWithoutHashOrGenerationStillLoads() {
        // 旧版 meta（无 configHash/generation）保持兼容，不做额外校验
        store.write(meta, config)
        val loaded = store.load()
        assertTrue(loaded is ActiveLoadResult.Ready)
    }
}
