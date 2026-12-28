package com.yuybox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeTrafficAccumulatorTest {
    @Test
    fun positiveDeltasAreAttributedAndCounterResetDoesNotDoubleCount() {
        val acc = NodeTrafficAccumulator()
        acc.bind(mapOf("p_a" to "node-a", "c_chain_0" to "node-b"), resetBaseline = true)
        var out = acc.onCumulative("p_a", 100, 200)
        assertEquals(mapOf("node-a" to Pair(100L, 200L)), out)
        out = acc.onCumulative("p_a", 150, 260)
        assertEquals(mapOf("node-a" to Pair(50L, 60L)), out)
        // 引擎重启：计数器从 0 重新增长，只计新增，不清零已有累计
        out = acc.onCumulative("p_a", 20, 30)
        assertEquals(mapOf("node-a" to Pair(20L, 30L)), out)
        // 链式跳 tag 归到对应节点
        out = acc.onCumulative("c_chain_0", 10, 10)
        assertEquals(mapOf("node-b" to Pair(10L, 10L)), out)
        // 未映射 tag（direct/block）不归到节点
        assertTrue(acc.onCumulative("direct", 999, 999).isEmpty())
    }

    @Test
    fun rebindWithoutResetKeepsBaselineAndWithResetDropsIt() {
        val acc = NodeTrafficAccumulator()
        acc.bind(mapOf("t" to "p"), resetBaseline = true)
        assertEquals(mapOf("p" to Pair(100L, 100L)), acc.onCumulative("t", 100, 100))
        acc.bind(mapOf("t" to "p"), resetBaseline = false)
        assertEquals(mapOf("p" to Pair(5L, 5L)), acc.onCumulative("t", 105, 105))
        acc.bind(mapOf("t" to "p"), resetBaseline = true)
        assertEquals(mapOf("p" to Pair(7L, 7L)), acc.onCumulative("t", 7, 7))
    }

    @Test
    fun trafficSplitTracksDirectAndProxyAndFallsBackWhenNoOutboundData() {
        val tracker = TrafficSplitTracker()
        val total = TrafficStats(uplinkBps = 3000, downlinkBps = 5000, uploadTotal = 10_000, downloadTotal = 20_000, available = true)
        assertTrue(!tracker.snapshot(total, 1000).available)
        tracker.onOutbound("direct", 1000, 2000)
        tracker.onOutbound("p_node", 9000, 18000)
        val split = tracker.snapshot(total, 2000)
        assertTrue(split.available)
        assertEquals(1000L, split.directUploadTotal)
        assertEquals(2000L, split.directDownloadTotal)
        assertEquals(9000L, split.proxyUploadTotal)
        assertEquals(18000L, split.proxyDownloadTotal)
        assertTrue(split.proxyUpBps >= 0 && split.directUpBps >= 0)
    }

    @Test
    fun staleGenerationCumulativeEventsAreDiscarded() {
        val acc = NodeTrafficAccumulator()
        acc.bind(mapOf("t" to "p"), resetBaseline = true, generation = 3L)
        assertTrue(
            "旧代次事件不得累计到节点",
            acc.onCumulative("t", 100, 100, generation = 2L).isEmpty(),
        )
        assertEquals(
            mapOf("p" to Pair(50L, 60L)),
            acc.onCumulative("t", 50, 60, generation = 3L),
        )

        acc.beginGeneration(4L)
        assertTrue(
            "reload/换代后旧代次累计值必须丢弃",
            acc.onCumulative("t", 999, 999, generation = 3L).isEmpty(),
        )
        assertEquals(
            mapOf("p" to Pair(25L, 25L)),
            acc.onCumulative("t", 75, 85, generation = 4L),
        )
    }
}
