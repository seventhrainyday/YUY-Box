package com.yuybox.app.engine.xray

import com.yuybox.app.engine.EngineSession
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 纯 JVM 测试：queryStats 解析、速率换算、tag 映射、stats 配置探测（不触碰 JNI）。 */
class StatsParserTest {
    @Test
    fun parsesPerOutboundStatsAndIgnoresInvalidEntries() {
        val raw = """
            {
              "p_a": {"uplink": 10, "downlink": 20},
              "g_b": {"uplink": "30", "downlink": 40},
              "empty": {},
              "bad": 5,
              "neg": {"uplink": -1, "downlink": -2}
            }
        """.trimIndent()
        val stats = StatsParser.parse(raw)
        assertEquals(XrayStats(10, 20), stats["p_a"])
        assertEquals(XrayStats(30, 40), stats["g_b"])
        assertEquals(XrayStats(0, 0), stats["empty"])
        assertEquals(XrayStats(0, 0), stats["neg"])
        assertFalse(stats.containsKey("bad"))
        assertEquals(XrayStatsTotals(uplink = 40, downlink = 60), StatsParser.total(stats))
    }

    @Test
    fun parseOrNullDistinguishesEmptyObjectFromInvalidInput() {
        assertNull(StatsParser.parseOrNull(null))
        assertNull(StatsParser.parseOrNull(""))
        assertNull(StatsParser.parseOrNull("not json"))
        assertNull(StatsParser.parseOrNull("[]"))
        assertNull(StatsParser.parseOrNull("\"str\""))
        val empty = StatsParser.parseOrNull("{}")
        assertNotNull(empty)
        assertTrue(empty!!.isEmpty())
        assertTrue(StatsParser.parse(null).isEmpty())
        assertTrue(StatsParser.parse("not json").isEmpty())
    }

    @Test
    fun detectsRequiredStatsPolicyConfiguration() {
        val ok = """
            {
              "stats": {},
              "policy": {"system": {"statsOutboundUplink": true, "statsOutboundDownlink": true}}
            }
        """.trimIndent()
        assertTrue(StatsParser.hasStatsConfiguration(ok))
        assertFalse(StatsParser.hasStatsConfiguration("""{"stats":{}}"""))
        assertFalse(
            StatsParser.hasStatsConfiguration(
                """{"stats":{},"policy":{"system":{"statsOutboundUplink":true}}}""",
            ),
        )
        assertFalse(
            StatsParser.hasStatsConfiguration(
                """{"stats":{},"policy":{"system":{"statsOutboundUplink":true,"statsOutboundDownlink":false}}}""",
            ),
        )
        assertFalse(StatsParser.hasStatsConfiguration("""{"stats":[],"policy":{"system":{}}}"""))
        assertFalse(StatsParser.hasStatsConfiguration("not json"))
        assertFalse(StatsParser.hasStatsConfiguration(null))
    }

    @Test
    fun accumulatorComputesRatesFromDeltasAndHandlesReset() {
        val accumulator = XrayStatsAccumulator()
        // 首次采样只建立基线。
        assertEquals(XrayRates(), accumulator.next(uplink = 100, downlink = 50, nowMs = 1_000))
        // 1 秒内 +200 / +100 B → 200 / 100 bps。
        assertEquals(XrayRates(200, 100), accumulator.next(uplink = 300, downlink = 150, nowMs = 2_000))
        // 0.5 秒内 +100 / +50 B → 200 / 100 bps。
        assertEquals(XrayRates(200, 100), accumulator.next(uplink = 400, downlink = 200, nowMs = 2_500))
        // 计数器回退（内核重启）按新值重新起算：2 秒内 50 / 20 B → 25 / 10 bps。
        assertEquals(XrayRates(25, 10), accumulator.next(uplink = 50, downlink = 20, nowMs = 4_500))
        // 同一时刻再次采样：不产生虚假 bps，但更新基线。
        assertEquals(XrayRates(), accumulator.next(uplink = 150, downlink = 70, nowMs = 4_500))
        assertEquals(XrayRates(100, 50), accumulator.next(uplink = 200, downlink = 90, nowMs = 5_000))
        // reset 后重新从基线开始。
        accumulator.reset()
        assertEquals(XrayRates(), accumulator.next(uplink = 1_000, downlink = 2_000, nowMs = 6_000))
    }

    @Test
    fun mapsGeneratorTagsAndProfileGroupChainIds() {
        val session = EngineSession(
            engine = KernelEngine.XRAY,
            config = "{}",
            format = ConfigFormat.XRAY_JSON,
            configPath = "/files/active/config.json",
            workingDir = "/files",
            settings = AppSettings(),
            profileTags = mapOf("profile-1" to "p_a"),
            tagProfiles = mapOf("p_a" to "profile-1"),
            finalTag = "p_a",
            chainHopTags = mapOf("chain-1" to listOf("c_1_0", "c_1_1")),
            groupTags = mapOf("group-1" to "g_b"),
        )
        // 已是生成器 tag：原样透传。
        assertEquals("p_a", XrayTagMapper.resolve("p_a", session))
        assertEquals("g_b", XrayTagMapper.resolve("g_b", session))
        assertEquals("c_1_1", XrayTagMapper.resolve("c_1_1", session))
        // 原生层若返回配置对象 id：反查为生成器 tag。
        assertEquals("p_a", XrayTagMapper.resolve("profile-1", session))
        assertEquals("g_b", XrayTagMapper.resolve("group-1", session))
        assertEquals("c_1_0", XrayTagMapper.resolve("chain-1", session))
        // 未知 tag 保持原样，不丢弃。
        assertEquals("direct", XrayTagMapper.resolve("direct", session))
        assertEquals("unknown", XrayTagMapper.resolve("unknown", null))
    }
}
