package com.yuybox.app.engine.xray

import com.yuybox.app.engine.EngineLogLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class XrayLogParserTest {
    @Test
    fun mapsDebugInfoWarningAndErrorHeaders() {
        val ts = "2026/12/27 00:00:01.123456 "
        assertEquals(EngineLogLevel.DEBUG, XrayLogParser.level(ts + "[Debug] [1] debug", EngineLogLevel.INFO))
        assertEquals(EngineLogLevel.INFO, XrayLogParser.level(ts + "[Info] [2] info", EngineLogLevel.WARN))
        assertEquals(EngineLogLevel.WARN, XrayLogParser.level(ts + "[Warning] [3] warn", EngineLogLevel.INFO))
        assertEquals(EngineLogLevel.WARN, XrayLogParser.level(ts + "[Warn] [4] warn", EngineLogLevel.INFO))
        assertEquals(EngineLogLevel.ERROR, XrayLogParser.level(ts + "[Error] [5] error", EngineLogLevel.INFO))
    }

    @Test
    fun infoLineInErrorFileIsNotForcedToWarn() {
        val line = "2026/12/27 00:00:01 [Info] [123456] proxy/vless/inbound: accepted"
        assertEquals(EngineLogLevel.INFO, XrayLogParser.level(line, defaultLevel = EngineLogLevel.WARN))
    }

    @Test
    fun accessLineWithoutHeaderDefaultsToInfo() {
        val line = "2026/12/27 00:00:00 from 172.19.0.1:1 accepted tcp:example.com:443 [tun-in >> direct]"
        assertEquals(EngineLogLevel.INFO, XrayLogParser.level(line, defaultLevel = EngineLogLevel.INFO))
        // error 源文件里没有级别头的未知行才回退到普通级别
        assertEquals(EngineLogLevel.WARN, XrayLogParser.level("2026/12/27 00:00:00 unknown", EngineLogLevel.WARN))
    }
}
