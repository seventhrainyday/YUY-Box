package com.yuybox.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 流量连续账本与日志 seq 高水位去重的纯逻辑单测（跨 reload / 跨内核切换）。 */
class EngineTrafficAndLogTest {
    @Test
    fun trafficStaysContinuousAcrossEngineSwitch() {
        val tracker = EngineTrafficTracker()
        val first = tracker.onTraffic(uploadTotal = 100, downloadTotal = 200)
        assertEquals(100L, first.uploadTotal)
        assertEquals(200L, first.downloadTotal)
        val second = tracker.onTraffic(uploadTotal = 150, downloadTotal = 260)
        assertEquals(150L, second.uploadTotal)
        assertEquals(260L, second.downloadTotal)
        // 切换内核/新引擎从 0 开始：旧累计值计入基线，会话总量不归零。
        val afterSwitch = tracker.onTraffic(uploadTotal = 0, downloadTotal = 0)
        assertEquals(150L, afterSwitch.uploadTotal)
        assertEquals(260L, afterSwitch.downloadTotal)
        val next = tracker.onTraffic(uploadTotal = 40, downloadTotal = 90)
        assertEquals(190L, next.uploadTotal)
        assertEquals(350L, next.downloadTotal)
    }

    @Test
    fun reloadCounterResetKeepsSessionTotalsMonotonic() {
        val tracker = EngineTrafficTracker()
        tracker.onTraffic(uploadTotal = 10, downloadTotal = 20)
        tracker.onTraffic(uploadTotal = 30, downloadTotal = 40)
        // 同引擎 reload 后内核累计值变小：基线 += 旧累计值。
        val afterReload = tracker.onTraffic(uploadTotal = 5, downloadTotal = 7)
        assertEquals(35L, afterReload.uploadTotal)
        assertEquals(47L, afterReload.downloadTotal)
    }

    @Test
    fun resetClearsLedgerForNewSession() {
        val tracker = EngineTrafficTracker()
        tracker.onTraffic(uploadTotal = 100, downloadTotal = 200)
        tracker.reset()
        val fresh = tracker.onTraffic(uploadTotal = 1, downloadTotal = 2)
        assertEquals(1L, fresh.uploadTotal)
        assertEquals(2L, fresh.downloadTotal)
    }

    @Test
    fun logGateDropsReplayedSequences() {
        val gate = EngineLogSeqGate()
        assertEquals(2, gate.filter(logs("a" to 1L, "b" to 2L)).size)
        // 重连重放同 seq：全部丢弃
        assertTrue(gate.filter(logs("a" to 1L, "b" to 2L)).isEmpty())
        assertEquals(listOf("c"), gate.filter(logs("c" to 3L)).map { it.message })
        // seq=0 表示未编号：直接放行，不参与高水位
        assertEquals(1, gate.filter(logs("x" to 0L)).size)
        assertEquals(listOf("d"), gate.filter(logs("d" to 4L)).map { it.message })
        // 收内核 LogsCleared / 切换引擎后 reset：新引擎 seq 从 1 重新计数仍能进入
        gate.reset()
        assertEquals(listOf("a", "b"), gate.filter(logs("a" to 1L, "b" to 2L)).map { it.message })
    }

    @Test
    fun logGateDeduplicatesReplayedConnectionLogsEvenWithNewSeq() {
        val gate = EngineLogSeqGate()
        val xray = "2026/12/27 00:00:01 [Warning] [123456] proxy/vless/outbound: connection refused"
        val xrayReplay = "2026/12/27 00:00:02 [Warning] [123456] proxy/vless/outbound: connection refused"
        val sameIdDifferentContent = "2026/12/27 00:00:03 [Warning] [123456] proxy/vless/outbound: i/o timeout"
        val otherIdSameContent = "2026/12/27 00:00:04 [Warning] [654321] proxy/vless/outbound: connection refused"
        val singBox = "2026-12-27 00:00:00 INFO[0000] [999 12ms] inbound/tun[tun-in]: inbound connection from 172.19.0.1:1"
        val singBoxReplay = "2026-12-27 00:00:03 INFO[0003] [999 25ms] inbound/tun[tun-in]: inbound connection from 172.19.0.1:1"
        val passThrough = "2026/12/27 00:00:05 from 172.19.0.1:1 accepted tcp:example.com:443 [tun-in >> direct]"

        val accepted = gate.filter(
            listOf(
                EngineLog(EngineLogLevel.WARN, xray, seq = 1),
                // 重放时引擎重新编号（seq 是新的），不能只靠 seq 高水位
                EngineLog(EngineLogLevel.WARN, xrayReplay, seq = 2),
                EngineLog(EngineLogLevel.WARN, sameIdDifferentContent, seq = 3),
                EngineLog(EngineLogLevel.WARN, otherIdSameContent, seq = 4),
                EngineLog(EngineLogLevel.INFO, singBox, seq = 5),
                EngineLog(EngineLogLevel.INFO, singBoxReplay, seq = 6),
                EngineLog(EngineLogLevel.INFO, passThrough, seq = 7),
                EngineLog(EngineLogLevel.INFO, passThrough, seq = 8),
            ),
        )
        // 同连接同内容只留一次；不同连接/同连接不同内容/无连接 ID 的行都保留。
        assertEquals(
            listOf(xray, sameIdDifferentContent, otherIdSameContent, singBox, passThrough, passThrough),
            accepted.map { it.message },
        )
        gate.reset()
        assertEquals("reset 后新会话重放可从 0 重新接收", 1, gate.filter(listOf(EngineLog(EngineLogLevel.WARN, xray, seq = 1))).size)
    }

    private fun logs(vararg pairs: Pair<String, Long>): List<EngineLog> =
        pairs.map { (message, seq) -> EngineLog(level = EngineLogLevel.INFO, message = message, seq = seq) }
}
