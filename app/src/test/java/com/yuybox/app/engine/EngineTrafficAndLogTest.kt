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

    private fun logs(vararg pairs: Pair<String, Long>): List<EngineLog> =
        pairs.map { (message, seq) -> EngineLog(level = EngineLogLevel.INFO, message = message, seq = seq) }
}
