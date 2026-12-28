package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupTimelineTest {
    @Test
    fun recordsMarksStageDurationsProcessDelayAndTotal() {
        var now = 1_000L
        val timeline = StartupTimeline(clockMs = { now }, processStartMs = 880L)
        timeline.mark("app_create")
        now = 1_030L
        timeline.mark("log_init")
        now = 1_080L
        timeline.mark("database")
        now = 1_250L

        assertEquals(250L, timeline.totalMs())
        assertEquals(120L, timeline.processToFirstMarkMs())
        assertEquals(170L, timeline.elapsedMs("database"))
        val stages = timeline.stageDurations().toMap()
        assertEquals(30L, stages["log_init"])
        assertEquals(50L, stages["database"])
        val summary = timeline.summary("[startup] app")
        assertTrue(summary.startsWith("[startup] app "))
        assertTrue(summary.contains("processToFirstMark=120ms"))
        assertTrue(summary.contains("app_create=0ms"))
        assertTrue(summary.contains("database=+50ms"))
        assertTrue(summary.contains("total=250ms"))
    }

    @Test
    fun duplicateMarkKeepsFirstTimestamp() {
        var now = 10L
        val timeline = StartupTimeline(clockMs = { now })
        timeline.mark("app_create")
        now = 20L
        timeline.mark("app_create")
        now = 60L
        timeline.mark("database")

        val summary = timeline.summary("[startup]")
        assertTrue(summary.contains("database=+50ms"))
        assertEquals(1, Regex("app_create=").findAll(summary).count())
        assertNull(timeline.processToFirstMarkMs())
    }

    @Test
    fun emptyTimelineDoesNotInventTimings() {
        val timeline = StartupTimeline(clockMs = { 42L })
        assertNull(timeline.totalMs())
        assertNull(timeline.elapsedMs("database"))
        assertTrue(timeline.summary("[startup]").endsWith("no-marks"))
        // 空名称/空白名称被忽略，不产生阶段。
        timeline.mark("")
        timeline.mark("   ")
        assertTrue(timeline.summary("[startup]").endsWith("no-marks"))
    }

    @Test
    fun blankNameIsIgnoredAndElapsedNeverNegative() {
        var now = 100L
        val timeline = StartupTimeline(clockMs = { now })
        timeline.mark("ok")
        timeline.mark(" ")
        val summary = timeline.summary("[startup]")
        assertTrue(summary.contains("ok=0ms"))
        assertFalse(summary.contains(" ="))
        // 时钟回拨（不太可能发生）也不会输出负耗时。
        now = 90L
        assertEquals(0L, timeline.totalMs())
    }

    @Test
    fun logPolicyAlwaysLogsSummaryAndGatesDetailByDebugOrSlowThreshold() {
        assertTrue(StartupLogPolicy.shouldLogSummary())
        assertTrue(StartupLogPolicy.shouldLogDetail(isDebug = true, elapsedMs = 0L))
        assertFalse(StartupLogPolicy.shouldLogDetail(isDebug = false, elapsedMs = 100L))
        assertFalse(StartupLogPolicy.shouldLogDetail(isDebug = false, elapsedMs = null))
        assertTrue(StartupLogPolicy.shouldLogDetail(isDebug = false, elapsedMs = StartupLogPolicy.SLOW_START_THRESHOLD_MS))
        assertTrue(StartupLogPolicy.shouldLogDetail(isDebug = false, elapsedMs = StartupLogPolicy.SLOW_START_THRESHOLD_MS + 1))
    }
}
