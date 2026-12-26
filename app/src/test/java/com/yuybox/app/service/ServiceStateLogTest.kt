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
}
