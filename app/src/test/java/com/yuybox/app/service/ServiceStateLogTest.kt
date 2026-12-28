package com.yuybox.app.service

import com.yuybox.core.model.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Test
    fun timestampsAreStrictlyIncreasingWithinAndAcrossBatches() {
        ServiceState.clearLogs()
        ServiceState.configureLogs(maxLines = 100, level = ServiceState.LEVEL_TRACE)
        val same = 1700000000000L
        ServiceState.appendLogs(
            listOf(
                LogLine(time = same, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "a"),
                LogLine(time = same, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "b"),
                LogLine(time = same, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "c"),
            ),
        )
        ServiceState.appendLogs(listOf(LogLine(time = same - 100, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "d")))
        val times = ServiceState.logs.value.map { it.time }
        assertEquals(listOf("a", "b", "c", "d"), ServiceState.logs.value.map { it.message })
        assertTrue(times.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun pinnedLinesHaveUpperBound() {
        ServiceState.clearLogs()
        ServiceState.configureLogs(maxLines = 2000, level = ServiceState.LEVEL_TRACE)
        repeat(ServiceState.MAX_PINNED_LINES + 50) { index ->
            ServiceState.appendLogs(
                listOf(LogLine(time = 1L, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "lifecycle-$index")),
                force = true,
            )
        }
        val pinned = ServiceState.logs.value.filter { it.pinned }
        assertEquals(ServiceState.MAX_PINNED_LINES, pinned.size)
        assertEquals("lifecycle-50", pinned.first().message)
        assertEquals("lifecycle-249", pinned.last().message)
    }

    @Test
    fun applyLogLevelTakesEffectImmediately() {
        ServiceState.clearLogs()
        ServiceState.applyLogLevel(LogLevel.WARN, 100)
        ServiceState.appendLogs(listOf(LogLine(time = 1L, level = ServiceState.LEVEL_INFO, levelName = "INFO", message = "info-hidden")))
        assertTrue(ServiceState.logs.value.isEmpty())
        ServiceState.applyLogLevel(LogLevel.DEBUG, 100)
        ServiceState.appendLogs(listOf(LogLine(time = 2L, level = ServiceState.LEVEL_DEBUG, levelName = "DEBUG", message = "debug-visible")))
        assertEquals(1, ServiceState.logs.value.size)
        assertEquals("debug-visible", ServiceState.logs.value.single().message)
    }

    @Test
    fun ansiEscapesAreStrippedFromStoredLogsWithoutTouchingText() {
        ServiceState.clearLogs()
        ServiceState.configureLogs(maxLines = 100, level = ServiceState.LEVEL_TRACE)
        ServiceState.appendLogs(
            listOf(
                LogLine(
                    time = 1L,
                    level = ServiceState.LEVEL_FATAL,
                    levelName = "FATAL",
                    message = "\u001B[1m\u001B[31mFATAL\u001B[0m[0000] 中文日志 [10]\n第二行",
                ),
            ),
        )
        val message = ServiceState.logs.value.single().message
        assertEquals("FATAL[0000] 中文日志 [10]\n第二行", message)
        assertTrue(!message.contains("\u001B"))
    }

    @Test
    fun kernelErrorLogsAreRedactedBeforeUiDisplay() {
        // 1.0.16 第三轮：内核/引擎错误原文进 UI 日志前统一走 LogRedactor（凭据/链接/UUID 不得原样显示）。
        ServiceState.clearLogs()
        ServiceState.configureLogs(maxLines = 100, level = ServiceState.LEVEL_TRACE)
        ServiceState.appendLogs(
            listOf(
                LogLine(
                    time = 1L,
                    level = ServiceState.LEVEL_ERROR,
                    levelName = "ERROR",
                    message = "kernel error: password=super-secret token=abc123456789 uuid=11111111-2222-3333-4444-555555555555",
                ),
            ),
        )
        val message = ServiceState.logs.value.single().message
        assertTrue("密码不得原样显示: $message", !message.contains("super-secret"))
        assertTrue("token 不得原样显示: $message", !message.contains("abc123456789"))
        assertTrue("UUID 不得原样显示: $message", !message.contains("11111111-2222-3333-4444-555555555555"))
        assertTrue(message.contains("kernel error"))
    }

    @Test
    fun lanShareWildcardBannerIsClearedOnSessionReset() {
        // 1.0.16 第三轮：lanShare 通配监听未校验横幅由服务写入，会话重置/停止后必须清空（不残留旧提示）。
        ServiceState.lanShareWildcardBanner.value =
            "lanShare 通配监听未校验（/proc 不可读，回退回环连接）"
        ServiceState.resetSession()
        assertNull(ServiceState.lanShareWildcardBanner.value)
    }
}
