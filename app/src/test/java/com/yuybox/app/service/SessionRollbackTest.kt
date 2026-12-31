package com.yuybox.app.service

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * reload/切内核失败回滚：ServiceState 的 engine/version/tags/profileName 与磁盘 active meta/config
 * 必须一起回到旧会话；失败引擎恢复由服务的 fake Engine 测试覆盖（EngineSessionSwitchTest）。
 */
class SessionRollbackTest {
    private lateinit var dir: File
    private lateinit var store: ActiveSessionStore

    private val oldMeta = ActiveMeta(
        profileTags = mapOf("p1" to "p_p1"),
        tagProfiles = mapOf("p_p1" to "p1"),
        groupTags = mapOf("g1" to "g_g1"),
        chainHopTags = mapOf("c1" to listOf("c_c1_0", "c_c1_1")),
        finalTag = "p_p1",
        profileName = "旧节点",
        groupName = "旧分组",
        engine = KernelEngine.SING_BOX,
        format = ConfigFormat.SING_BOX_JSON,
        version = "1.14.12",
    )
    private val newMeta = ActiveMeta(
        profileTags = mapOf("p2" to "p_p2"),
        tagProfiles = mapOf("p_p2" to "p2"),
        finalTag = "p_p2",
        profileName = "新节点",
        groupName = "新分组",
        engine = KernelEngine.MIHOMO,
        format = ConfigFormat.MIHOMO_YAML,
        version = "1.19.36",
    )

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("yuybox-rollback").toFile()
        store = testActiveStore(dir)
        ServiceState.clearLogs()
        ServiceState.resetSession()
        ServiceState.resetSessionMetadata()
    }

    @After
    fun tearDown() {
        ServiceState.resetSession()
        ServiceState.resetSessionMetadata()
        ServiceState.clearLogs()
        dir.deleteRecursively()
    }

    @Test
    fun entryPolicyUsesHotReloadWheneverEngineIsRunning() {
        // ACTION_START / ACTION_RELOAD 在服务已运行时都走热重载，不拆 TUN/旧会话
        assertEquals(SessionEntryPolicy.Mode.HOT_RELOAD, SessionEntryPolicy.mode(hasRunningEngine = true))
        assertEquals(SessionEntryPolicy.Mode.COLD_START, SessionEntryPolicy.mode(hasRunningEngine = false))
    }

    @Test
    fun snapshotCapturesAndRestoresAllSessionStateFields() {
        SessionRollback.applyMetaToState(oldMeta)
        assertEquals(KernelEngine.SING_BOX, ServiceState.engine.value)
        assertEquals("旧节点", ServiceState.connectedProfileName.value)
        assertEquals("旧分组", ServiceState.connectedGroupName.value)
        val snapshot = SessionStateSnapshot.capture()

        // 模拟切内核尝试：新 meta 先被提交
        SessionRollback.applyMetaToState(newMeta)
        assertEquals(KernelEngine.MIHOMO, ServiceState.engine.value)
        assertEquals("1.19.36", ServiceState.engineVersion.value)
        assertEquals("新节点", ServiceState.connectedProfileName.value)
        assertEquals("新分组", ServiceState.connectedGroupName.value)
        assertEquals("p_p2", ServiceState.profileTags.value["p2"])

        // 失败回滚
        snapshot.restore()
        assertEquals(KernelEngine.SING_BOX, ServiceState.engine.value)
        assertEquals("1.14.12", ServiceState.engineVersion.value)
        assertEquals("旧节点", ServiceState.connectedProfileName.value)
        assertEquals("旧分组", ServiceState.connectedGroupName.value)
        assertEquals(mapOf("p1" to "p_p1"), ServiceState.profileTags.value)
        assertEquals(mapOf("p_p1" to "p1"), ServiceState.tagProfiles.value)
        assertEquals(mapOf("g1" to "g_g1"), ServiceState.groupTags.value)
        assertEquals(mapOf("c1" to listOf("c_c1_0", "c_c1_1")), ServiceState.chainHopTags.value)
    }

    @Test fun rollbackRestoresNetworkProbeAndAppBindingsTogether() {
        val settings = AppSettings(localMixedEnabled = false)
        val probe = checkNotNull(sessionProbe(settings, null) { 20001 })
        val meta = oldMeta.copy(network = SessionNetwork(true, listOf("192.168.42.1")),
            routeProbe = probe, appRouteUids = mapOf("test.package" to 10001))
        val snapshot = SessionRollbackSnapshot(meta, "config", settings, "old", SessionStateSnapshot.capture(),
            appliedConfigHash = "old", appliedGeneration = 3)
        ServiceState.commitRouting(settings, newMeta)
        SessionRollback.restoreState(snapshot)
        val restored = checkNotNull(ServiceState.committedRouting)
        assertEquals(meta.network, restored.network)
        assertEquals(meta.appRouteUids, restored.appUids)
        assertTrue(restored.proxy is com.yuybox.app.system.GeoDataProxyRoute.Unavailable)
        assertTrue(restored.routeProbe === probe)
        assertEquals(meta.finalTag, restored.finalTag)
        assertEquals("old", ServiceState.appliedConfigHash.value)
        assertEquals(3L, ServiceState.appliedGeneration.value)
        ServiceState.resetSessionMetadata()
        assertNull(ServiceState.committedRouting)
    }

    @Test
    fun failedSwitchRollsBackDiskStateAndServiceStateTogether() {
        // 旧会话已提交到磁盘与 ServiceState
        store.write(oldMeta, """{"outbounds":[]}""")
        SessionRollback.applyMetaToState(oldMeta)
        val snapshot = SessionRollbackSnapshot(
            meta = oldMeta,
            config = """{"outbounds":[]}""",
            settings = AppSettings(),
            configHash = "old-hash",
            state = SessionStateSnapshot.capture(),
        )
        // ConnectionManager 在动作前已写入新 active，并在尝试切换时提交了部分新状态
        store.write(newMeta, "mixed-port: 7890\n")
        SessionRollback.applyMetaToState(newMeta)

        // 切内核失败：回滚磁盘 + ServiceState
        assertNull(SessionRollback.restoreDisk(store, snapshot))
        SessionRollback.restoreState(snapshot)

        // 磁盘 active 回到旧会话（进程重建/重试仍指向旧内核+旧配置）
        val load = store.load()
        assertTrue(load is ActiveLoadResult.Ready)
        load as ActiveLoadResult.Ready
        assertEquals(oldMeta, load.meta)
        assertEquals(KernelEngine.SING_BOX, load.meta.engine)
        assertEquals(ConfigFormat.SING_BOX_JSON, load.meta.format)
        assertEquals("""{"outbounds":[]}""", load.config)

        // ServiceState 的 engine/version/tags/name 一致回到旧会话
        assertEquals(KernelEngine.SING_BOX, ServiceState.engine.value)
        assertEquals("1.14.12", ServiceState.engineVersion.value)
        assertEquals(mapOf("p1" to "p_p1"), ServiceState.profileTags.value)
        assertEquals(mapOf("p_p1" to "p1"), ServiceState.tagProfiles.value)
        assertEquals(mapOf("g1" to "g_g1"), ServiceState.groupTags.value)
        assertEquals(mapOf("c1" to listOf("c_c1_0", "c_c1_1")), ServiceState.chainHopTags.value)
        assertEquals("旧节点", ServiceState.connectedProfileName.value)
        assertEquals("旧分组", ServiceState.connectedGroupName.value)
    }
}
