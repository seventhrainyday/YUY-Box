package com.yuybox.app.engine.xray

import com.yuybox.app.engine.EngineLogLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class XrayLogParserTest {
    @Test
    fun localTunResetKeepsNativeSeverityWhileRemoteFailuresRemainWarnings() {
        val prefix = "2026/12/31 00:00:01.123456 "
        val reset = "[42] app/proxyman/outbound: failed to process outbound traffic > " +
            "proxy/vless/outbound: connection ends > proxy/vless/outbound: failed to transfer request payload > " +
            "proxy/tun: connection reset"
        for ((header, expected) in listOf(
            "Info" to EngineLogLevel.INFO, "Debug" to EngineLogLevel.DEBUG,
            "Warning" to EngineLogLevel.WARN, "Error" to EngineLogLevel.ERROR,
            "Fatal" to EngineLogLevel.FATAL, "Panic" to EngineLogLevel.PANIC,
        )) {
            assertEquals(expected, XrayLogParser.level("$prefix[$header] $reset", EngineLogLevel.WARN))
        }
        assertEquals(EngineLogLevel.INFO,
            XrayLogParser.level("\u001B[33m${prefix}[Info] $reset\u001B[0m  ", EngineLogLevel.WARN))
        // No recognized native header must keep the error file's WARN fallback.
        assertEquals(EngineLogLevel.WARN, XrayLogParser.level(reset, EngineLogLevel.WARN))
        for (cause in listOf(
            "proxy/tun: connection reset by peer", "read tcp: connection reset by peer",
            "dial tcp: connection refused", "dial tcp: i/o timeout",
            "proxy/tun: connection reset > dial tcp: i/o timeout",
        )) {
            val failure = "${prefix}[Info] [42] failed to process outbound traffic > $cause"
            assertEquals(cause, EngineLogLevel.WARN, XrayLogParser.level(failure, EngineLogLevel.INFO))
        }
    }

    @Test
    fun rejectedHeaderPatternPreservesDefaultAndOutboundFailureSignal() {
        val patterns = XrayLogPatterns { _, _ -> throw java.util.regex.PatternSyntaxException("ICU rejected", "test", 0) }
        assertEquals(EngineLogLevel.INFO, XrayLogParser.level("unrecognized raw log", EngineLogLevel.INFO, patterns))
        assertEquals(EngineLogLevel.WARN, XrayLogParser.level("failed to process outbound traffic", EngineLogLevel.INFO, patterns))
    }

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

    @Test
    fun outboundFailureInfoIsPromotedToWarnWithoutTouchingNormalInfoOrDebug() {
        val ts = "2026/12/27 00:00:01.123456 "
        val infoFailure = ts + "[Info] [123456] proxy/vless/outbound: failed to process outbound traffic > connection refused"
        assertEquals(EngineLogLevel.WARN, XrayLogParser.level(infoFailure, EngineLogLevel.INFO))

        // 大小写不敏感；时间/级别/连接 ID 前缀与前后多余内容不影响匹配。
        val upper = ts + "[INFO] [654321] app/proxyman/outbound: FAILED TO PROCESS OUTBOUND traffic > i/o timeout"
        assertEquals(EngineLogLevel.WARN, XrayLogParser.level(upper, EngineLogLevel.INFO))

        // 没有级别头的失败行（例如只有时间/连接 ID，或 access 默认 INFO）也提升。
        assertEquals(
            EngineLogLevel.WARN,
            XrayLogParser.level("2026/12/27 00:00:02 [777] failed to process outbound", EngineLogLevel.INFO),
        )
        // 原级别为 DEBUG 的失败行也提升，但普通 Debug / Info 行保持原级别。
        assertEquals(
            EngineLogLevel.WARN,
            XrayLogParser.level(ts + "[Debug] [1] failed to process outbound traffic", EngineLogLevel.INFO),
        )
        assertEquals(EngineLogLevel.DEBUG, XrayLogParser.level(ts + "[Debug] [1] debug only", EngineLogLevel.INFO))
        assertEquals(EngineLogLevel.INFO, XrayLogParser.level(ts + "[Info] [1] info only", EngineLogLevel.INFO))

        // 更严重的级别保持语义，不被降级。
        assertEquals(
            EngineLogLevel.ERROR,
            XrayLogParser.level(ts + "[Error] [1] failed to process outbound traffic", EngineLogLevel.INFO),
        )
        assertEquals(
            EngineLogLevel.FATAL,
            XrayLogParser.level(ts + "[Fatal] [1] failed to process outbound traffic", EngineLogLevel.INFO),
        )
        assertEquals(
            EngineLogLevel.PANIC,
            XrayLogParser.level(ts + "[Panic] [1] failed to process outbound traffic", EngineLogLevel.INFO),
        )
        assertEquals(
            EngineLogLevel.WARN,
            XrayLogParser.level(ts + "[Warning] [1] failed to process outbound traffic", EngineLogLevel.INFO),
        )
    }

    @Test
    fun ansiColoredOutboundFailureIsParsedAndPromoted() {
        val line = "\u001B[33m2026/12/27 00:00:03\u001B[0m \u001B[1m\u001B[31m[Info]\u001B[0m\u001B[39m [888] " +
            "failed to process outbound traffic > EOF"
        assertEquals(EngineLogLevel.WARN, XrayLogParser.level(line, EngineLogLevel.INFO))
    }
}
