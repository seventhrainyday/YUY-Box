package com.yuybox.app.service

import com.yuybox.app.engine.EngineConnection
import com.yuybox.app.engine.EngineDelay
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineGroup
import com.yuybox.app.engine.EngineLog
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineLogSeqGate
import com.yuybox.app.engine.EngineTraffic
import com.yuybox.app.engine.EngineTrafficTracker
import com.yuybox.app.engine.xray.XrayEngine
import com.yuybox.app.data.latencyTargetKey
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Engine 事件 → ServiceState 映射、日志 seq 去重、内核切换时流量连续/日志不重复/会话重置。 */
class ServiceEventMapperTest {
    private lateinit var gate: EngineLogSeqGate
    private lateinit var tracker: EngineTrafficTracker
    private val engine = XrayEngine()

    @Before
    fun setUp() {
        gate = EngineLogSeqGate()
        tracker = EngineTrafficTracker()
        ServiceState.clearLogs()
        ServiceState.configureLogs(maxLines = 500, level = ServiceState.LEVEL_TRACE)
        ServiceState.resetSession()
        ServiceState.profileTags.value = emptyMap()
        ServiceState.tagProfiles.value = emptyMap()
        ServiceState.groupTags.value = emptyMap()
        ServiceState.chainHopTags.value = emptyMap()
        engine.advanceGeneration()
        EngineCommands.engine = engine
        ServiceState.commitRouting(AppSettings(), ActiveMeta(engine = engine.id))
        ServiceState.status.value = ConnectionStatus.STARTED
    }

    @After
    fun tearDown() {
        EngineCommands.engine = null
        ServiceState.status.value = ConnectionStatus.STOPPED
        ServiceState.resetSessionMetadata()
        ServiceState.clearLogs()
        ServiceState.resetSession()
    }

    private fun apply(event: EngineEvent): Boolean = ServiceEventMapper.applyTelemetry(event, gate, tracker)

    @Test fun defaultInfoSkipsDebugWithoutLosingPinnedEventsOrVisibleReplayKeys() {
        val defaultLevel = AppSettings().logLevel
        assertEquals(ServiceState.LEVEL_INFO, ServiceState.thresholdFor(defaultLevel))
        ServiceState.applyLogLevel(defaultLevel, 100)
        val small = EngineLogSeqGate(replayDedupMaxEntries = 1)
        val first = EngineLog(EngineLogLevel.INFO, "[21 1ms] connection ready", 1)
        val debug = EngineLog(EngineLogLevel.DEBUG, "[22 1ms] dns exchange", 2)
        ServiceEventMapper.applyLogs(listOf(first, debug, first.copy(seq = 3), debug.copy(seq = 4)), small)
        assertEquals(listOf(first.message), ServiceState.logs.value.map { it.message })
        ServiceEventMapper.applyLogs(listOf(debug.copy(seq = 5, pinned = true)), small)
        assertTrue(ServiceState.logs.value.last().pinned)
        ServiceEventMapper.applyLogs(listOf(debug.copy(message = "filtered", seq = 6)), small)
        ServiceState.configureLogs(100, ServiceState.LEVEL_DEBUG)
        ServiceEventMapper.applyLogs(listOf(debug.copy(message = "stale", seq = 6), debug.copy(message = "new", seq = 7)), small)
        assertEquals(listOf(first.message, debug.message, "new"), ServiceState.logs.value.map { it.message })
    }

    @Test fun committedTargetsSurviveRecreationAndRejectLateOrReplayedSamplesOnReload() {
        val before = ProxyProfile("node", Protocols.VLESS, "local", "before.example", 443)
        val after = before.copy(server = "after.example", latencyGeneration = 42)
        val dir = Files.createTempDirectory("latency-identity").toFile()
        val store = testActiveStore(dir)
        try {
            fun commit(profile: ProxyProfile) {
                val snapshot = SessionNetwork(false, emptyList(), mapOf("node" to profile.latencyTargetKey()))
                val meta = ActiveMeta(engine = engine.id, format = engine.format, finalTag = "p_a",
                    profileTags = mapOf("node" to "p_a"), network = snapshot)
                store.writeCommitted(meta, "{}")
                assertFalse(store.metaFile().readText().contains(profile.latencyTargetKey()))
                val loaded = (store.load() as ActiveLoadResult.Ready).meta
                assertEquals(snapshot, loaded.network)
                ServiceState.commitRouting(AppSettings(), loaded)
            }
            commit(before)
            val first = checkNotNull(ServiceState.activeUrlSession())
            val late = EngineEvent.Delays(mapOf("p_a" to EngineDelay("p_a", delayMs = 50, timeSeconds = first.startedSeconds + 1)), first.generation)
            apply(late)
            val sample = ServiceState.outboundDelays.value.getValue("p_a")
            assertEquals("node", first.profileId(sample))
            assertEquals(null, first.tagFor(after))
            engine.advanceGeneration()
            assertEquals(null, ServiceState.activeUrlSession())
            commit(after)
            val current = checkNotNull(ServiceState.activeUrlSession())
            assertEquals(null, current.profileId(sample))
            assertEquals("p_a", current.tagFor(after))
            apply(late)
            apply(late.copy(generation = 0L))
            assertTrue(ServiceState.outboundDelays.value.isEmpty())
            fun replay(time: Long) = apply(EngineEvent.Delays(mapOf("p_a" to EngineDelay("p_a",
                delayMs = 30, timeSeconds = time)), current.generation, history = true))
            replay(current.startedSeconds)
            assertTrue(ServiceState.outboundDelays.value.isEmpty())
            replay(current.startedSeconds + 1)
            assertEquals(30, ServiceState.outboundDelays.value.getValue("p_a").delayMs)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mapsTrafficGroupsDelaysConnectionsAndOutboundTraffic() {
        assertTrue(
            apply(
                EngineEvent.Traffic(
                    EngineTraffic(
                        uplinkBps = 10,
                        downlinkBps = 20,
                        uploadTotal = 100,
                        downloadTotal = 200,
                        connectionsIn = 1,
                        connectionsOut = 2,
                        memory = 3,
                        goroutines = 4,
                        available = true,
                    ),
                ),
            ),
        )
        val traffic = ServiceState.traffic.value
        assertEquals(100L, traffic.uploadTotal)
        assertEquals(200L, traffic.downloadTotal)
        assertTrue(traffic.available)

        assertTrue(apply(EngineEvent.Groups(mapOf("g1" to EngineGroup(tag = "g_g1", type = "Selector", selectedTag = "p_p1", selectable = true)))))
        assertEquals("p_p1", ServiceState.groups.value["g1"]?.selectedTag)
        assertEquals("g_g1", ServiceState.groups.value["g1"]?.tag)

        assertTrue(apply(EngineEvent.Delays(mapOf("p_p1" to EngineDelay(tag = "p_p1", type = "VLESS", delayMs = 88, timeSeconds = 123)), engine.generation)))
        assertEquals(88, ServiceState.outboundDelays.value["p_p1"]?.delayMs)

        assertTrue(
            apply(
                EngineEvent.Connections(
                    upsert = listOf(
                        EngineConnection(id = "c1", outbound = "p_p1", uploadTotal = 5, downloadTotal = 6),
                        EngineConnection(id = "c2", outbound = "p_p2", uploadTotal = 7, downloadTotal = 8),
                    ),
                ),
            ),
        )
        assertEquals(setOf("c1", "c2"), ServiceState.connections.value.keys)
        assertTrue(apply(EngineEvent.OutboundTraffic(tag = "p_p1", uplinkTotal = 5, downloadTotal = 6)))
        assertEquals(5L, ServiceState.outboundTraffic.value["p_p1"]?.uplinkTotal)

        assertTrue(apply(EngineEvent.Connections(closedIds = listOf("c1"))))
        assertEquals(setOf("c2"), ServiceState.connections.value.keys)
        assertTrue(apply(EngineEvent.Connections(reset = true)))
        assertTrue(ServiceState.connections.value.isEmpty())

        // 服务编排事件不由遥测映射处理
        assertFalse(apply(EngineEvent.TunRegistered("tun0")))
        assertFalse(apply(EngineEvent.Failed("boom")))
        assertFalse(apply(EngineEvent.StopRequested(generation = 3L)))
        assertFalse(apply(EngineEvent.ReloadRequested))
    }

    @Test
    fun logsAreDeduplicatedBySeqAndPinnedSurvivesKernelClear() {
        apply(
            EngineEvent.Logs(
                listOf(
                    EngineLog(level = EngineLogLevel.INFO, message = "sing-box started: source=ACTION_START", seq = 1, pinned = true),
                    EngineLog(level = EngineLogLevel.INFO, message = "kernel-1", seq = 2),
                ),
            ),
        )
        // 重连重放同 seq：不重复
        apply(
            EngineEvent.Logs(
                listOf(
                    EngineLog(level = EngineLogLevel.INFO, message = "kernel-1", seq = 2),
                    EngineLog(level = EngineLogLevel.INFO, message = "kernel-2", seq = 3),
                ),
            ),
        )
        assertEquals(listOf("sing-box started: source=ACTION_START", "kernel-1", "kernel-2"), ServiceState.logs.value.map { it.message })

        // 内核启动/reload 发 clearLogs：只清内核日志，pinned 生命周期行保留
        apply(EngineEvent.LogsCleared)
        assertEquals(listOf("sing-box started: source=ACTION_START"), ServiceState.logs.value.map { it.message })
        assertTrue(ServiceState.logs.value.single().pinned)

        // clear 后内核缓冲重放，seq 从 1 重新计数也能进入（高水位已重置），且只进入一次
        apply(EngineEvent.Logs(listOf(EngineLog(level = EngineLogLevel.INFO, message = "kernel-1", seq = 1))))
        apply(EngineEvent.Logs(listOf(EngineLog(level = EngineLogLevel.INFO, message = "kernel-1", seq = 1))))
        assertEquals(
            listOf("sing-box started: source=ACTION_START", "kernel-1"),
            ServiceState.logs.value.map { it.message },
        )
    }

    @Test
    fun replayedConnectionLogsAreRecordedOnceButDistinctConnectionsAndContentStay() {
        val xray = "2026/12/27 00:00:01 [Warning] [123456] proxy/vless/outbound: connection refused"
        val xrayReplay = "2026/12/27 00:00:02 [Warning] [123456] proxy/vless/outbound: connection refused"
        val sameIdOtherContent = "2026/12/27 00:00:03 [Warning] [123456] proxy/vless/outbound: i/o timeout"
        val otherIdSameContent = "2026/12/27 00:00:04 [Warning] [654321] proxy/vless/outbound: connection refused"
        apply(
            EngineEvent.Logs(
                listOf(
                    EngineLog(level = EngineLogLevel.WARN, message = xray, seq = 1),
                    // 重连重放会拿到新的 seq：seq 高水位拦不住，必须按连接 ID + 内容幂等去重。
                    EngineLog(level = EngineLogLevel.WARN, message = xrayReplay, seq = 2),
                    EngineLog(level = EngineLogLevel.WARN, message = sameIdOtherContent, seq = 3),
                    EngineLog(level = EngineLogLevel.WARN, message = otherIdSameContent, seq = 4),
                ),
            ),
        )
        assertEquals(
            listOf(xray, sameIdOtherContent, otherIdSameContent),
            ServiceState.logs.value.map { it.message },
        )

        // 内核 clearLogs + 重放：内存先清后重放一次，不会在缓冲里出现两行。
        apply(EngineEvent.LogsCleared)
        apply(EngineEvent.Logs(listOf(EngineLog(level = EngineLogLevel.WARN, message = xray, seq = 1))))
        apply(EngineEvent.Logs(listOf(EngineLog(level = EngineLogLevel.WARN, message = xrayReplay, seq = 2))))
        assertEquals(listOf(xray), ServiceState.logs.value.map { it.message })
    }

    @Test
    fun engineSwitchKeepsTrafficContinuousResetsSessionAndDoesNotDuplicateLogs() {
        apply(EngineEvent.Traffic(EngineTraffic(uploadTotal = 100, downloadTotal = 200, connectionsIn = 3, connectionsOut = 4)))
        apply(
            EngineEvent.Logs(
                listOf(
                    EngineLog(level = EngineLogLevel.INFO, message = "sing-box started: source=ACTION_START", seq = 1, pinned = true),
                    EngineLog(level = EngineLogLevel.INFO, message = "old-kernel-log", seq = 2),
                ),
            ),
        )
        apply(EngineEvent.Connections(upsert = listOf(EngineConnection(id = "old-c", outbound = "p_old"))))
        apply(EngineEvent.Groups(mapOf("g1" to EngineGroup(tag = "g_g1"))))
        apply(EngineEvent.Delays(mapOf("p_old" to EngineDelay(tag = "p_old", delayMs = 40, timeSeconds = 1)), engine.generation))
        apply(EngineEvent.OutboundTraffic(tag = "p_old", uplinkTotal = 1, downloadTotal = 2))
        ServiceState.startedAt.value = 12345L
        val startedAtBefore = ServiceState.startedAt.value

        // 运行中切内核（服务在 sessionMutex 内的固定顺序：stop 旧引擎 → closeTun → prepareEngineSwitch → 新引擎 start）
        EngineSwitchPolicy.prepareEngineSwitch(gate)

        // 会话级状态重置、非 pinned 日志清空、pinned 生命周期行保留
        assertEquals(listOf("sing-box started: source=ACTION_START"), ServiceState.logs.value.map { it.message })
        assertTrue(ServiceState.logs.value.single().pinned)
        assertTrue(ServiceState.connections.value.isEmpty())
        assertTrue(ServiceState.groups.value.isEmpty())
        assertTrue(ServiceState.outboundDelays.value.isEmpty())
        assertTrue(ServiceState.outboundTraffic.value.isEmpty())
        // 会话总流量与计时不被清零
        assertEquals(100L, ServiceState.traffic.value.uploadTotal)
        assertEquals(200L, ServiceState.traffic.value.downloadTotal)
        assertEquals(startedAtBefore, ServiceState.startedAt.value)

        // 新内核（Mihomo 等）累计流量从 0 开始：会话总流量继续增长而不是归零
        apply(EngineEvent.Traffic(EngineTraffic(uploadTotal = 0, downloadTotal = 0)))
        assertEquals(100L, ServiceState.traffic.value.uploadTotal)
        assertEquals(200L, ServiceState.traffic.value.downloadTotal)
        apply(EngineEvent.Traffic(EngineTraffic(uploadTotal = 50, downloadTotal = 80)))
        assertEquals(150L, ServiceState.traffic.value.uploadTotal)
        assertEquals(280L, ServiceState.traffic.value.downloadTotal)

        // 新引擎日志 seq 从 1 重新计数：能进入且重放不重复；旧日志不会回来
        apply(EngineEvent.Logs(listOf(EngineLog(level = EngineLogLevel.INFO, message = "new-kernel-log", seq = 1))))
        apply(EngineEvent.Logs(listOf(EngineLog(level = EngineLogLevel.INFO, message = "new-kernel-log", seq = 1))))
        assertEquals(
            listOf("sing-box started: source=ACTION_START", "new-kernel-log"),
            ServiceState.logs.value.map { it.message },
        )
    }
}
