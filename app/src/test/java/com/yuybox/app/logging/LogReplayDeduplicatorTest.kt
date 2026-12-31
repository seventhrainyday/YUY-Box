package com.yuybox.app.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.regex.PatternSyntaxException

class LogReplayDeduplicatorTest {
    @Test
    fun proxyTransportAndFirstResponseStagesSurvivePersistentReplayDeduplication() {
        val dedup = LogReplayDeduplicator()
        // The native pre/post-dial text is identical and therefore cannot
        // serve as transport progress evidence in an exported phone log.
        val dial = "INFO[0000] [123456 5ms] outbound/vless[p_node]: outbound connection to cdn.example:443"
        assertTrue(dedup.accept(dial))
        assertFalse(dedup.accept(dial.replace("5ms", "400ms")))
        for (stage in listOf("transport outcome=ready", "tls-client-payload outcome=sent", "tls-first-response outcome=timeout")) {
            val raw = "INFO[0000] [123456 15s] connection: [proxy-stage] stage=$stage outbound=p_node destination=domain"
            val classified = NetworkLogClassifier.classify(raw)
            assertTrue(stage, dedup.accept(classified))
            assertFalse(stage, dedup.accept(classified))
        }
    }

    @Test
    fun unsupportedReplayPatternRetainsLogsAndKeepsCompatibleParser() {
        var first = true
        var compilations = 0
        val patterns by lazy {
            LogReplayPatterns { pattern, option ->
                compilations++
                if (first) {
                    first = false
                    throw PatternSyntaxException("unsupported test pattern", pattern, 0)
                }
                Regex(pattern, option)
            }
        }
        val dedup = LogReplayDeduplicator(maxEntries = 2, patterns = { patterns })
        assertEquals(0, compilations)
        val xray = "[Info] [1] alpha"
        assertTrue(dedup.accept(xray))
        assertTrue(dedup.accept(xray))
        assertEquals(0, dedup.sizeForTest())
        val singBox = "INFO[0000] [2 1ms] beta"
        assertTrue(dedup.accept(singBox))
        assertFalse(dedup.accept(singBox))
        assertEquals(2, compilations)
    }

    @Test
    fun xraySameConnectionIdSameContentIsAcceptedOnce() {
        val dedup = LogReplayDeduplicator()
        val line = "2026/12/27 00:00:01.123456 [Warning] [123456] proxy/vless/outbound: connection refused"
        assertTrue(dedup.accept(line))
        // 完全相同的一行重放
        assertFalse(dedup.accept(line))
        // 同一连接 ID、同一正文但时间戳/级别前缀不同（Xray 重新编号重放）
        assertFalse(
            dedup.accept("2026/12/27 00:00:02.000000 [Warning] [123456] proxy/vless/outbound: connection refused"),
        )
    }

    @Test
    fun differentConnectionIdOrDifferentContentIsKept() {
        val dedup = LogReplayDeduplicator()
        assertTrue(dedup.accept("[Info] [1] proxy/vless/outbound: connection refused"))
        assertTrue(dedup.accept("[Info] [1] proxy/vless/outbound: i/o timeout"))
        assertTrue(dedup.accept("[Info] [2] proxy/vless/outbound: connection refused"))
        assertEquals(3, dedup.sizeForTest())
    }

    @Test
    fun singBoxReplayWithDifferentElapsedIsDeduplicated() {
        val dedup = LogReplayDeduplicator()
        val first = "2026-12-27 00:00:00 INFO[0000] [123456789 12ms] inbound/tun[tun-in]: inbound connection from 172.19.0.1:1234"
        val replay = "2026-12-27 00:00:03 INFO[0003] [123456789 25ms] inbound/tun[tun-in]: inbound connection from 172.19.0.1:1234"
        assertTrue(dedup.accept(first))
        assertFalse(dedup.accept(replay))
        assertTrue(
            dedup.accept(
                "2026-12-27 00:00:03 INFO[0003] [123456790 25ms] inbound/tun[tun-in]: inbound connection from 172.19.0.1:1234",
            ),
        )
        assertTrue(
            dedup.accept(
                "2026-12-27 00:00:03 INFO[0003] [123456789 25ms] inbound/tun[tun-in]: inbound connection to 1.2.3.4:443",
            ),
        )
    }

    @Test
    fun linesWithoutConnectionIdAreNeverDropped() {
        val dedup = LogReplayDeduplicator()
        val line = "2026/12/27 00:00:00 from 172.19.0.1:1 accepted tcp:example.com:443 [tun-in >> direct]"
        assertTrue(dedup.accept(line))
        assertTrue(dedup.accept(line))
        assertTrue(dedup.accept("plain message"))
        assertTrue(dedup.accept("plain message"))
        assertEquals(0, dedup.sizeForTest())
    }

    @Test
    fun cacheIsBoundedAndEvictsOldestEntry() {
        val dedup = LogReplayDeduplicator(maxEntries = 2)
        val a = "[Info] [1] alpha"
        val b = "[Info] [2] beta"
        val c = "[Info] [3] gamma"
        assertTrue(dedup.accept(a))
        assertTrue(dedup.accept(b))
        assertEquals(2, dedup.sizeForTest())
        assertFalse("容量内重复仍去重", dedup.accept(a))
        assertTrue(dedup.accept(c))
        assertEquals("超过容量必须淘汰旧条目，内存不增长", 2, dedup.sizeForTest())
        assertFalse("剩余条目仍然去重", dedup.accept(c))
        assertTrue("被淘汰的最旧条目可重新进入，避免永久黑名单", dedup.accept(a))
        assertEquals(2, dedup.sizeForTest())
    }

    @Test
    fun resetClearsSeenEntries() {
        val dedup = LogReplayDeduplicator()
        val line = "[Error] [42] proxy/vless/inbound: failed"
        assertTrue(dedup.accept(line))
        assertFalse(dedup.accept(line))
        dedup.reset()
        assertEquals(0, dedup.sizeForTest())
        assertTrue(dedup.accept(line))
    }

    @Test
    fun classifierPrefixStillAllowsReplayDeduplication() {
        val dedup = LogReplayDeduplicator()
        val raw = "2026/12/27 00:00:01 [Warning] [77] outbound/vless[p_a]: connection refused to example.com:443"
        val replay = "2026/12/27 00:00:02 [Warning] [77] outbound/vless[p_a]: connection refused to example.com:443"
        val first = NetworkLogClassifier.classify(raw)
        val second = NetworkLogClassifier.classify(replay)
        assertTrue(first.contains("；原始："))
        assertTrue(dedup.accept(first))
        assertFalse(dedup.accept(second))
    }

    @Test
    fun ansiColoredReplayIsStillDeduplicated() {
        val dedup = LogReplayDeduplicator()
        val first = "\u001B[1m\u001B[33m2026/12/27 00:00:01 [Warning]\u001B[0m [555] " +
            "proxy/vless/outbound: failed to process outbound traffic"
        val replay = "\u001B[33m2026/12/27 00:00:02 [Warning] [555] " +
            "proxy/vless/outbound: failed to process outbound traffic\u001B[0m"
        assertTrue(dedup.accept(first))
        assertFalse("彩色重放行（相同连接 ID 与正文）应被视为重复", dedup.accept(replay))
    }
}
