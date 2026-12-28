package com.yuybox.app.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PersistentLogCoreTest {
    private fun tempDir(): File = Files.createTempDirectory("yuybox-log-test").toFile()

    @Test
    fun writesEachLineImmediatelyAndRotatesBySizeKeepingLatestFiles() {
        val dir = tempDir()
        val core = PersistentLogCore(dir, maxFiles = 3, maxBytes = 200, redact = { it })
        core.start(pid = 11, version = "1.0.5", device = "test", now = 1_700_000_000_000)
        repeat(30) { i ->
            core.append("INFO", "line-$i " + "x".repeat(40), 1_700_000_000_000 + i)
        }
        val files = core.logFilesForTest()
        assertTrue("应轮转但只保留最近 3 份，实际=${files.map { it.name }}", files.size in 1..3)
        assertTrue("每行必须实时 flush 到磁盘", files.any { it.readText().contains("line-29") })
        assertTrue("第一份文件应被轮转淘汰", files.none { it.readText().contains("line-0 ") })
        val exported = core.exportText()
        assertTrue(exported.contains("===== LOG FILE:"))
        assertTrue("只应导出保留的最近文件", !exported.contains("line-0 "))
        assertTrue(exported.contains("line-29"))
    }

    @Test
    fun survivesRestartAndExportIncludesPreviousProcessBoundary() {
        val dir = tempDir()
        val first = PersistentLogCore(dir, maxFiles = 3, maxBytes = 1_000_000)
        first.start(pid = 101, version = "1.0.5", device = "test", now = 1_700_000_000_000)
        first.append("INFO", "before-crash-last-line", 1_700_000_000_001)
        first.appendThrowable("UncaughtException", IllegalStateException("boom"), 1_700_000_000_002)
        first.flush()

        val second = PersistentLogCore(dir, maxFiles = 3, maxBytes = 1_000_000)
        second.start(pid = 202, version = "1.0.5", device = "test", now = 1_700_000_000_100)
        second.append("INFO", "new-process-line", 1_700_000_000_101)
        val exported = second.exportText()
        assertTrue("导出必须包含上一进程日志", exported.contains("before-crash-last-line"))
        assertTrue("导出必须包含崩溃堆栈", exported.contains("IllegalStateException") && exported.contains("[fatal]"))
        assertTrue("导出必须包含两个进程边界", exported.contains("PROCESS START pid=101") && exported.contains("PROCESS START pid=202"))
        assertTrue(exported.contains("new-process-line"))
    }

    @Test
    fun rotateByDayCreatesNewFile() {
        val dir = tempDir()
        val day1 = 1_700_000_000_000L
        val day2 = day1 + 26L * 3600 * 1000
        val core = PersistentLogCore(dir, maxFiles = 3, maxBytes = 1_000_000)
        core.start(1, "1.0.5", "test", day1)
        core.append("INFO", "day-one", day1 + 1)
        core.append("INFO", "day-two", day2)
        val files = core.logFilesForTest()
        assertTrue("跨天应创建新文件，实际=${files.map { it.name }}", files.size >= 2)
        val exported = core.exportText()
        assertTrue(exported.contains("day-one") && exported.contains("day-two"))
    }

    @Test
    fun redactsSensitiveValuesBeforeWriting() {
        val dir = tempDir()
        val core = PersistentLogCore(dir, maxBytes = 1_000_000, redact = { it.replace("secret-value", "***") })
        core.start(1, "1.0.5", "test", 1_700_000_000_000)
        core.append("INFO", "token=secret-value", 1_700_000_000_001)
        val text = core.exportText()
        assertTrue(text.contains("token=***"))
        assertFalse(text.contains("secret-value"))
    }

    @Test
    fun clearRemovesPersistedFiles() {
        val dir = tempDir()
        val core = PersistentLogCore(dir)
        core.start(1, "1.0.5", "test", 1_700_000_000_000)
        core.append("INFO", "to-be-cleared")
        core.clear()
        assertEquals(0, core.logFilesForTest().size)
        assertTrue(core.exportText().isEmpty())
    }

    @Test
    fun replayedConnectionLogIsPersistedOnceButDistinctConnectionsAndContentStay() {
        val dir = tempDir()
        val core = PersistentLogCore(dir, maxFiles = 3, maxBytes = 1_000_000, redact = { it })
        core.start(1, "1.0.11", "test", 1_700_000_000_000)
        val xray = "2026/12/27 00:00:01 [Warning] [123456] proxy/vless/outbound: connection refused"
        val xrayReplay = "2026/12/27 00:00:02 [Warning] [123456] proxy/vless/outbound: connection refused"
        val sameIdOtherContent = "2026/12/27 00:00:03 [Warning] [123456] proxy/vless/outbound: i/o timeout"
        val otherIdSameContent = "2026/12/27 00:00:04 [Warning] [654321] proxy/vless/outbound: connection refused"
        core.append("WARN", xray, 1_700_000_000_001)
        // 内核重连后缓冲重放：落盘只记一次（内存日志是否清空不影响磁盘导出）。
        core.append("WARN", xrayReplay, 1_700_000_000_002)
        core.append("WARN", sameIdOtherContent, 1_700_000_000_003)
        core.append("WARN", otherIdSameContent, 1_700_000_000_004)
        // 无连接 ID 的普通日志不做去重，避免误删重复的周期日志。
        core.append("INFO", "no-id periodic log", 1_700_000_000_005)
        core.append("INFO", "no-id periodic log", 1_700_000_000_006)

        val exported = core.exportText()
        assertEquals(2, exported.split("proxy/vless/outbound: connection refused").size - 1)
        assertEquals(1, exported.split("proxy/vless/outbound: i/o timeout").size - 1)
        assertEquals(2, exported.split("no-id periodic log").size - 1)
        // 123456：首次连接行 + 同连接不同内容（超时）各一条；重放行被去重。
        assertEquals(2, exported.split("[123456]").size - 1)
        assertEquals(1, exported.split("[654321]").size - 1)
    }

    @Test
    fun exportStripsAnsiFromNewAndLegacyPersistedLogs() {
        val dir = tempDir()
        val core = PersistentLogCore(dir, maxFiles = 3, maxBytes = 1_000_000, redact = { it })
        core.start(1, "1.0.13", "test", 1_700_000_000_000)
        core.append(
            "FATAL",
            "\u001B[31mFATAL\u001B[0m[0000] 中文日志\n第二行\u001B[1m\u001B[0m",
            1_700_000_000_001,
        )
        val exported = core.exportText()
        assertFalse("新写入的日志导出不应包含 ANSI", exported.contains("\u001B"))
        assertTrue("普通内容与中文必须保留", exported.contains("FATAL[0000] 中文日志"))
        assertTrue("多行日志必须保留后续行", exported.contains("第二行"))

        // 模拟升级前已落盘、仍带 ANSI 的旧日志：导出时必须同样剥离。
        File(dir, "yuybox-20260101-1700000000000-99.log")
            .writeText("\u001B[32mLEGACY-GREEN\u001B[0m\nplain line\n")
        val legacyExported = core.exportText()
        assertFalse("旧日志导出不应包含 ANSI", legacyExported.contains("\u001B"))
        assertTrue(legacyExported.contains("LEGACY-GREEN"))
        assertTrue(legacyExported.contains("plain line"))
    }
}
