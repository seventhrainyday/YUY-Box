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
}
