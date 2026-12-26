package com.yuybox.app.service

import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.Engine
import com.yuybox.app.engine.EngineConnection
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLog
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineLogSeqGate
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.EngineTraffic
import com.yuybox.app.engine.EngineTrafficTracker
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.engine.TunRequest
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.PerAppVpnMode
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 用 fake Engine / EngineHost 验证会话重建与运行中切内核的逻辑不变量：
 * - 旧引擎 stop（关闭 TUN）一定先于新引擎 start（打开新 TUN），同一时刻最多一个 TUN；
 * - EngineSession 携带生成器 tag 映射（profileTags/groupTags/chainHopTags/finalTag）与格式；
 * - 切换后会话总流量连续、旧日志清空、新引擎日志不重复。
 * （真实服务编排在 Android Service 中，这里覆盖它依赖的纯逻辑：EngineSwitchPolicy + ServiceEventMapper。）
 */
class EngineSessionSwitchTest {
    private class FakeEngine(override val id: KernelEngine, override val format: ConfigFormat) : Engine {
        override val version: String = "fake"
        private val channel = Channel<EngineEvent>(Channel.UNLIMITED)
        override val events: Flow<EngineEvent> = channel.receiveAsFlow()
        var startedSession: EngineSession? = null
        var stopped = false
        var reloadCount = 0
        var failNextReload = false
        var failStart = false
        private var host: EngineHost? = null

        override suspend fun start(session: EngineSession, host: EngineHost) {
            if (failStart) {
                failStart = false
                throw IllegalStateException("start failed")
            }
            startedSession = session
            this.host = host
            host.openTun(
                TunRequest(
                    sessionName = "YUY-Box",
                    mtu = session.settings.tunMtu,
                    ipv4Addresses = listOf(Cidr("172.19.0.1", 30)),
                    dnsServers = listOf("1.1.1.1"),
                    perApp = session.settings.takeIf { it.perAppVpnEnabled }?.let {
                        PerAppPolicy(it.perAppVpnMode, it.perAppVpnPackages)
                    },
                ),
            )
        }

        override suspend fun reload(session: EngineSession) {
            if (failNextReload) {
                failNextReload = false
                throw IllegalStateException("bad config")
            }
            reloadCount++
            startedSession = session
        }

        override suspend fun stop() {
            stopped = true
            host?.closeTun()
            host = null
        }

        override suspend fun selectOutbound(groupTag: String, outboundTag: String) = Unit
        override suspend fun urlTest(targetTag: String, url: String?, timeoutMs: Int?) = Unit
        override suspend fun closeConnection(id: String) = Unit
        override suspend fun closeConnections() = Unit
        override suspend fun clearLogs() = Unit

        fun emit(event: EngineEvent) {
            channel.trySend(event)
        }
    }

    private class FakeHost : EngineHost {
        var openCount = 0
        var closeCount = 0
        var active = false
        var maxConcurrent = 0
        var lastRequest: TunRequest? = null

        override fun openTun(request: TunRequest): Int {
            check(!active) { "Builder.establish 同时只能有一个 TUN" }
            active = true
            openCount++
            maxConcurrent = maxOf(maxConcurrent, openCount - closeCount)
            lastRequest = request
            return 10
        }

        override fun closeTun() {
            if (active) {
                active = false
                closeCount++
            }
        }

        override fun protectSocket(fd: Int): Boolean = true
        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String,
            sourcePort: Int,
            destinationAddress: String,
            destinationPort: Int,
        ): SocketOwner? = null
        override fun interfaces(): List<HostInterface> = emptyList()
        override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
        override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
        override fun registerTunInterface(name: String) = Unit
        override fun underlyingNetwork(): HostNetwork? = null
    }

    private lateinit var gate: EngineLogSeqGate
    private lateinit var tracker: EngineTrafficTracker

    @Before
    fun setUp() {
        gate = EngineLogSeqGate()
        tracker = EngineTrafficTracker()
        ServiceState.clearLogs()
        ServiceState.configureLogs(maxLines = 500, level = ServiceState.LEVEL_TRACE)
        ServiceState.resetSession()
        ServiceState.resetSessionMetadata()
    }

    @After
    fun tearDown() {
        ServiceState.clearLogs()
        ServiceState.resetSession()
        ServiceState.resetSessionMetadata()
    }

    private suspend fun consume(engine: FakeEngine, count: Int): List<EngineEvent> =
        engine.events.take(count).toList()

    private fun applyAll(events: List<EngineEvent>) {
        events.forEach { ServiceEventMapper.applyTelemetry(it, gate, tracker) }
    }

    private fun session(
        engine: KernelEngine = KernelEngine.SING_BOX,
        format: ConfigFormat = ConfigFormat.SING_BOX_JSON,
        config: String = """{"outbounds":[]}""",
    ): EngineSession = EngineSession(
        engine = engine,
        config = config,
        format = format,
        configPath = "/files/active/config.json",
        workingDir = "/files",
        settings = AppSettings(),
        profileTags = mapOf("p1" to "p_p1"),
        tagProfiles = mapOf("p_p1" to "p1"),
        finalTag = "p_p1",
        chainHopTags = mapOf("chain1" to listOf("c_chain1_0", "c_chain1_1")),
        groupTags = mapOf("g1" to "g_g1"),
    )

    @Test
    fun actionStartWithChangedConfigHotReloadsWithoutTearingDownTunAndRestoresOldOnFailure() = runBlocking {
        // 服务已在运行：ACTION_START / ACTION_RELOAD 都必须走热重载（不 stop 旧引擎、不关闭/重建 TUN）
        assertEquals(SessionEntryPolicy.Mode.HOT_RELOAD, SessionEntryPolicy.mode(hasRunningEngine = true))
        assertEquals(SessionEntryPolicy.Mode.COLD_START, SessionEntryPolicy.mode(hasRunningEngine = false))
        val host = FakeHost()
        val engine = FakeEngine(KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON)
        val oldSession = session(config = """{"outbounds":[]}""")
        engine.start(oldSession, host)
        assertEquals(1, host.openCount)

        // 配置变化：同引擎走 engine.reload（热重载），保留旧 TUN/旧会话
        val changed = oldSession.copy(config = """{"outbounds":[{"type":"direct"}]}""")
        engine.reload(changed)
        assertEquals(1, engine.reloadCount)
        assertFalse(engine.stopped)
        assertTrue(host.active)
        assertEquals(1, host.openCount)
        assertEquals(changed, engine.startedSession)

        // 新配置 reload 失败：旧会话/旧配置保持（服务侧随后用 engine.reload(oldSession) 恢复）
        engine.failNextReload = true
        val thrown = runCatching {
            engine.reload(oldSession.copy(config = """{"bad":true}"""))
        }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals(changed, engine.startedSession)
        assertEquals(1, engine.reloadCount)
        assertFalse(engine.stopped)
        assertEquals(1, host.openCount)

        // 失败后恢复旧配置：再次热重载成功，TUN 仍未拆
        engine.reload(changed)
        assertEquals(2, engine.reloadCount)
        assertEquals(changed, engine.startedSession)
        assertFalse(engine.stopped)
        assertTrue(host.active)
        assertEquals(1, host.openCount)
    }

    @Test
    fun failedEngineSwitchRestoresOldEngineSessionAndDiskAndServiceState() = runBlocking {
        val host = FakeHost()
        val oldSession = session()
        val oldMeta = ActiveMeta(
            profileTags = oldSession.profileTags,
            tagProfiles = oldSession.tagProfiles,
            groupTags = oldSession.groupTags,
            chainHopTags = oldSession.chainHopTags,
            finalTag = oldSession.finalTag,
            profileName = "旧节点",
            engine = KernelEngine.SING_BOX,
            format = ConfigFormat.SING_BOX_JSON,
            version = "1.14.11",
        )
        val newMeta = oldMeta.copy(
            profileTags = mapOf("p2" to "p_p2"),
            tagProfiles = mapOf("p_p2" to "p2"),
            profileName = "新节点",
            finalTag = "p_p2",
            engine = KernelEngine.MIHOMO,
            format = ConfigFormat.MIHOMO_YAML,
            version = "1.19.0",
        )
        val dir = Files.createTempDirectory("yuybox-switch").toFile()
        try {
            val store = ActiveSessionStore(dir)
            store.write(oldMeta, oldSession.config)
            SessionRollback.applyMetaToState(oldMeta)
            val snapshot = SessionRollbackSnapshot(
                meta = oldMeta,
                config = oldSession.config,
                settings = oldSession.settings,
                configHash = "old-hash",
                state = SessionStateSnapshot.capture(),
            )
            // 旧引擎运行中
            val oldEngine = FakeEngine(KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON)
            oldEngine.start(oldSession, host)
            assertEquals(1, host.openCount)

            // ConnectionManager 已把新 active 写盘（服务失败时需回滚）
            store.write(newMeta, "mixed-port: 7890\n")

            // 运行中切内核：先停旧引擎（关闭 TUN），新引擎启动失败
            oldEngine.stop()
            EngineSwitchPolicy.prepareEngineSwitch(gate)
            val newEngine = FakeEngine(KernelEngine.MIHOMO, ConfigFormat.MIHOMO_YAML).apply { failStart = true }
            val switchOk = runCatching {
                newEngine.start(
                    oldSession.copy(
                        engine = KernelEngine.MIHOMO,
                        format = ConfigFormat.MIHOMO_YAML,
                        config = "mixed-port: 7890\n",
                    ),
                    host,
                )
            }.isSuccess
            assertFalse(switchOk)
            assertTrue(oldEngine.stopped)

            // 服务 catch：回滚磁盘 active → 重建旧引擎会话 → 回滚 ServiceState
            val diskError = SessionRollback.restoreDisk(store, snapshot)
            assertTrue(diskError == null)
            val restoredEngine = FakeEngine(KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON)
            restoredEngine.start(oldSession, host)
            SessionRollback.restoreState(snapshot)

            // 旧引擎会话恢复、TUN 顺序依然最多一个并发
            assertEquals(2, host.openCount)
            assertEquals(1, host.maxConcurrent)
            assertTrue(host.active)
            assertFalse(restoredEngine.stopped)
            assertEquals(oldSession, restoredEngine.startedSession)
            // 磁盘 active 与 ServiceState 回到旧内核/旧会话
            val load = store.load()
            assertTrue(load is ActiveLoadResult.Ready)
            load as ActiveLoadResult.Ready
            assertEquals(oldMeta, load.meta)
            assertEquals(KernelEngine.SING_BOX, load.meta.engine)
            assertEquals(oldSession.config, load.config)
            assertEquals(KernelEngine.SING_BOX, ServiceState.engine.value)
            assertEquals("1.14.11", ServiceState.engineVersion.value)
            assertEquals("旧节点", ServiceState.connectedProfileName.value)
            assertEquals(oldSession.profileTags, ServiceState.profileTags.value)
            assertEquals(oldSession.tagProfiles, ServiceState.tagProfiles.value)
            assertEquals(oldSession.groupTags, ServiceState.groupTags.value)
            assertEquals(oldSession.chainHopTags, ServiceState.chainHopTags.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun engineSwitchStopsOldEngineBeforeStartingNewOneAndKeepsTrafficAndLogsClean() = runBlocking {
        val host = FakeHost()
        val settings = AppSettings(
            perAppVpnEnabled = true,
            perAppVpnMode = PerAppVpnMode.DENYLIST,
            perAppVpnPackages = listOf("com.example.bypass"),
        )
        val oldSession = EngineSession(
            engine = KernelEngine.SING_BOX,
            config = """{"outbounds":[]}""",
            format = ConfigFormat.SING_BOX_JSON,
            configPath = "/files/active/config.json",
            workingDir = "/files",
            settings = settings,
            profileTags = mapOf("p1" to "p_p1"),
            tagProfiles = mapOf("p_p1" to "p1"),
            finalTag = "p_p1",
            chainHopTags = mapOf("chain1" to listOf("c_chain1_0", "c_chain1_1")),
            groupTags = mapOf("g1" to "g_g1"),
        )
        val old = FakeEngine(KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON)
        old.start(oldSession, host)
        assertEquals(oldSession, old.startedSession)
        assertEquals(1, host.openCount)
        // TUN 请求保留地址/MTU/DNS/分应用策略原样
        val request = host.lastRequest
        assertTrue(request != null)
        assertEquals(listOf(Cidr("172.19.0.1", 30)), request!!.ipv4Addresses)
        assertEquals(listOf("1.1.1.1"), request.dnsServers)
        assertEquals(PerAppPolicy(PerAppVpnMode.DENYLIST, listOf("com.example.bypass")), request.perApp)

        old.emit(
            EngineEvent.Logs(
                listOf(
                    EngineLog(level = EngineLogLevel.INFO, message = "sing-box started: source=ACTION_START", seq = 1, pinned = true),
                    EngineLog(level = EngineLogLevel.INFO, message = "old-kernel-log", seq = 2),
                ),
            ),
        )
        old.emit(EngineEvent.Traffic(EngineTraffic(uploadTotal = 100, downloadTotal = 200)))
        applyAll(consume(old, 2))
        ServiceEventMapper.applyTelemetry(
            EngineEvent.Connections(upsert = listOf(EngineConnection(id = "old-c", outbound = "p_p1"))),
            gate,
            tracker,
        )
        assertEquals(100L, ServiceState.traffic.value.uploadTotal)

        // 运行中切内核：停旧引擎（关闭 TUN）→ 清理状态 → 启动新引擎（打开新 TUN）
        old.stop()
        EngineSwitchPolicy.prepareEngineSwitch(gate)
        val new = FakeEngine(KernelEngine.MIHOMO, ConfigFormat.MIHOMO_YAML)
        val newSession = oldSession.copy(
            engine = KernelEngine.MIHOMO,
            format = ConfigFormat.MIHOMO_YAML,
            configPath = "/files/active/config.yaml",
            config = "mixed-port: 7890\n",
        )
        new.start(newSession, host)
        assertTrue(old.stopped)
        assertFalse(new.stopped)
        assertEquals(2, host.openCount)
        assertEquals(1, host.maxConcurrent)
        assertEquals(KernelEngine.MIHOMO, new.startedSession?.engine)
        assertEquals(ConfigFormat.MIHOMO_YAML, new.startedSession?.format)
        assertEquals("c_chain1_0", new.startedSession?.chainHopTags?.get("chain1")?.first())
        assertEquals("g_g1", new.startedSession?.groupTags?.get("g1"))

        // 新引擎上报流量从 0 开始：会话总流量连续；旧连接/旧日志不保留
        new.emit(EngineEvent.Traffic(EngineTraffic(uploadTotal = 0, downloadTotal = 0)))
        new.emit(EngineEvent.Traffic(EngineTraffic(uploadTotal = 50, downloadTotal = 80)))
        applyAll(consume(new, 2))
        assertEquals(150L, ServiceState.traffic.value.uploadTotal)
        assertEquals(280L, ServiceState.traffic.value.downloadTotal)
        assertTrue(ServiceState.connections.value.isEmpty())
        assertEquals(listOf("sing-box started: source=ACTION_START"), ServiceState.logs.value.map { it.message })

        // 新引擎日志 seq 从 1 重新计数：进入一次，重放不重复
        new.emit(EngineEvent.Logs(listOf(EngineLog(level = EngineLogLevel.INFO, message = "mihomo-log", seq = 1))))
        new.emit(EngineEvent.Logs(listOf(EngineLog(level = EngineLogLevel.INFO, message = "mihomo-log", seq = 1))))
        applyAll(consume(new, 2))
        assertEquals(
            listOf("sing-box started: source=ACTION_START", "mihomo-log"),
            ServiceState.logs.value.map { it.message },
        )
    }
}
