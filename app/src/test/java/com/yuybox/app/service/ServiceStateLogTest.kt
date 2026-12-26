package com.yuybox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审计第 16 项：日志行必须有自增 id（LazyColumn 稳定 key）且有界。 */
class ServiceStateLogTest {
    @Test
    fun appendedLogLinesGetUniqueIncreasingIdsAndBoundedBuffer() {
        ServiceState.clearLogs()
        ServiceState.configureLogs(maxLines = 100, level = ServiceState.LEVEL_TRACE)
        val now = 1700000000000L
        repeat(105) { index ->
            ServiceState.appendLogs(
                listOf(LogLine(time = now, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "line-$index")),
            )
        }
        val lines = ServiceState.logs.value
        // 缓冲上限最小为 100 行（configureLogs 的 coerceIn(100, 10000)）。
        assertEquals(100, lines.size)
        assertEquals("line-5", lines.first().message)
        assertEquals("line-104", lines.last().message)
        assertTrue(lines.all { it.id > 0L })
        assertTrue(lines[0].id < lines[1].id)
    }

    @Test
    fun forcedLifecycleLogsSurviveLevelThreshold() {
        ServiceState.clearLogs()
        // 只保留 warn 及以上级别（sing-box: 3=warn），info(4) 普通日志会被过滤。
        ServiceState.configureLogs(maxLines = 100, level = ServiceState.LEVEL_WARN)
        ServiceState.appendLogs(listOf(LogLine(time = 1L, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "kernel-info")))
        ServiceState.appendLogs(
            listOf(LogLine(time = 2L, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "reload requested: source=ACTION_RELOAD")),
            force = true,
        )
        val lines = ServiceState.logs.value
        assertEquals(1, lines.size)
        assertTrue(lines[0].message.contains("reload requested"))
    }

    @Test
    fun pinnedLifecycleLinesSurviveBufferEviction() {
        ServiceState.clearLogs()
        ServiceState.configureLogs(maxLines = 100, level = ServiceState.LEVEL_TRACE)
        ServiceState.appendLogs(
            listOf(LogLine(time = 1L, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "sing-box started: source=ACTION_START")),
            force = true,
        )
        repeat(500) { index ->
            ServiceState.appendLogs(listOf(LogLine(time = 2L, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "kernel-$index")))
        }
        val lines = ServiceState.logs.value
        assertEquals(100, lines.size)
        assertTrue(lines.any { it.message.contains("sing-box started") && it.pinned })
        assertTrue(lines.none { it.message == "kernel-0" })
    }

    @Test
    fun kernelClearLogsKeepsPinnedLifecycleLinesButUserClearRemovesAll() {
        ServiceState.clearLogs()
        ServiceState.configureLogs(maxLines = 100, level = ServiceState.LEVEL_TRACE)
        ServiceState.appendLogs(
            listOf(LogLine(time = 1L, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "reload requested: source=ACTION_RELOAD")),
            force = true,
        )
        ServiceState.appendLogs(listOf(LogLine(time = 2L, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "kernel-line")))
        // 内核启动/reload 回调：只清内核日志，保留生命周期行
        ServiceState.clearLogs(keepPinned = true)
        assertEquals(1, ServiceState.logs.value.size)
        assertTrue(ServiceState.logs.value[0].message.contains("reload requested"))
        // 用户手动清空：全部清除
        ServiceState.clearLogs()
        assertTrue(ServiceState.logs.value.isEmpty())
    }
}
