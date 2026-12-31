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
    fun sameVersionUpgradeKeepsEachProcessesOwnSourceIdentity() {
        val dir = tempDir()
        try {
            val oldIdentity = BuildIdentity.describe("a".repeat(40), false, "release")
            val newIdentity = BuildIdentity.describe("b".repeat(40), false, "release")
            val first = PersistentLogCore(dir)
            first.start(101, "1.0.18", "test", 1_700_000_000_000, oldIdentity)
            first.append("INFO", "before-upgrade", 1_700_000_000_001)
            first.flush()
            val second = PersistentLogCore(dir)
            second.start(202, "1.0.18", "test", 1_700_000_000_100, newIdentity)
            second.append("INFO", "after-upgrade", 1_700_000_000_101)
            val text = second.exportText()
            val oldBoundary = text.indexOf("PROCESS START pid=101 version=1.0.18 $oldIdentity")
            val newBoundary = text.indexOf("PROCESS START pid=202 version=1.0.18 $newIdentity")
            assertTrue(oldBoundary >= 0 && oldBoundary < text.indexOf("before-upgrade"))
            assertTrue(newBoundary > text.indexOf("before-upgrade") && newBoundary < text.indexOf("after-upgrade"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun rotatedFilesKeepSourceIdentityAfterProcessStartHasExpired() {
        val dir = tempDir()
        try {
            val identity = BuildIdentity.describe("c".repeat(40), false, "release")
            val core = PersistentLogCore(dir, maxFiles = 2, maxBytes = 1_000)
            core.start(303, "1.0.18", "test", 1_700_000_000_000, identity)
            repeat(20) { core.append("INFO", "payload-$it " + "x".repeat(500), 1_700_000_000_001 + it) }
            core.flush()
            val files = core.logFilesForTest()
            assertEquals(2, files.size)
            assertTrue(files.all { it.readText().contains("LOG CONTEXT pid=303 version=1.0.18 $identity") })
            assertTrue(files.none { it.readText().contains("PROCESS START") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun batchFlushRotatesBySizeKeepingLatestFiles() {
        val dir = tempDir()
        val core = PersistentLogCore(dir, maxFiles = 3, maxBytes = 200, redact = { it })
        core.start(pid = 11, version = "1.0.5", device = "test", now = 1_700_000_000_000)
        repeat(30) { i ->
            core.append("INFO", "line-$i " + "x".repeat(40), 1_700_000_000_000 + i)
        }
        // 1.0.14 #5 起正文先进内存缓冲（64KB 或 1s/停止/崩溃才落盘），单测显式 flush 后检查落盘结果。
        core.flush()
        val files = core.logFilesForTest()
        assertTrue("应轮转但只保留最近 3 份，实际=${files.map { it.name }}", files.size in 1..3)
        assertTrue("显式 flush 后最后一行必须落盘", files.any { it.readText().contains("line-29") })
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
        core.flush()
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

    @Test
    fun exportTextRedactsCredentialsAsSecondPassEvenForLegacyFiles() {
        // 1.0.16 #7：导出（exportText / 导出文件）做二次脱敏——即使旧日志文件是升级前未脱敏落盘的，
        // 导出文本也不能把 Bearer / Basic / 键值凭据带出去。
        val dir = tempDir()
        val core = PersistentLogCore(dir, maxFiles = 3, maxBytes = 1_000_000, redact = { it })
        core.start(1, "1.0.16", "test", 1_700_000_000_000)
        File(dir, "yuybox-20251231-1700000000000-7.log").writeText(
            "Authorization: Bearer legacy-token-abc123\n" +
                "Authorization: Basic dXNlcjpwYXNz\n" +
                "password=legacy-password-value\n" +
                "ordinary line stays\n",
        )
        val exported = core.exportText()
        assertFalse("导出的 Bearer token 不得泄漏", exported.contains("legacy-token-abc123"))
        assertFalse("导出的 Basic 凭据不得泄漏", exported.contains("dXNlcjpwYXNz"))
        assertFalse("导出的键值密码不得泄漏", exported.contains("legacy-password-value"))
        assertTrue("普通日志内容必须保留", exported.contains("ordinary line stays"))
    }

    @Test
    fun buffersLinesInMemoryUntilFlushOrBatchThreshold() {
        val dir = tempDir()
        val core = PersistentLogCore(dir, maxFiles = 3, maxBytes = 1_000_000, redact = { it })
        core.start(1, "1.0.14", "test", 1_700_000_000_000)
        core.append("INFO", "batched-line-1", 1_700_000_000_001)
        core.append("INFO", "batched-line-2", 1_700_000_000_002)
        assertTrue("未到 64KB 应先留在内存缓冲", core.hasPending())
        assertTrue("缓冲大小应大于 0", core.pendingBytesForTest() > 0)
        assertFalse(
            "未到批大小/1s/停止前不应写日志正文",
            core.logFilesForTest().any { it.readText().contains("batched-line-1") },
        )
        core.flush()
        assertFalse("flush 后缓冲应清空", core.hasPending())
        val filesText = core.logFilesForTest().joinToString("\n") { it.readText() }
        assertTrue(filesText.contains("batched-line-1"))
        assertTrue("flush 必须保持写入顺序", filesText.indexOf("batched-line-1") < filesText.indexOf("batched-line-2"))
    }

    @Test
    fun reachesBatchBytesThresholdAndAutoFlushesInOrder() {
        val dir = tempDir()
        val core = PersistentLogCore(
            dir,
            maxFiles = 3,
            maxBytes = 10_000_000,
            redact = { it },
            batchBytes = 1024,
        )
        core.start(1, "1.0.14", "test", 1_700_000_000_000)
        repeat(200) { i ->
            core.append("INFO", "bulk-$i " + "x".repeat(40), 1_700_000_000_000 + i)
        }
        assertTrue(
            "达到批大小应立即落盘，只留不足一批的尾部，实际=${core.pendingBytesForTest()}",
            core.pendingBytesForTest() < 1024,
        )
        val text = core.exportText()
        assertTrue("首批应已落盘", text.contains("bulk-0 "))
        assertTrue("最后一行在 flush 导出时必须落盘", text.contains("bulk-199 "))
        assertTrue("批写不得打乱日志顺序", text.indexOf("bulk-0 ") < text.indexOf("bulk-199 "))
    }

    @Test
    fun fatalAndThrowableLinesFlushImmediatelyLikeCrashPath() {
        val dir = tempDir()
        val core = PersistentLogCore(dir, maxFiles = 3, maxBytes = 1_000_000, redact = { it })
        core.start(1, "1.0.14", "test", 1_700_000_000_000)
        core.append("INFO", "buffered-normal-line", 1_700_000_000_001)
        core.appendThrowable("UncaughtException", IllegalStateException("boom"), 1_700_000_000_002)
        // 不调用 flush：FATAL/堆栈必须已经落盘（未捕获异常处理器还会额外 flush 兜底）。
        val text = core.logFilesForTest().joinToString("\n") { it.readText() }
        assertTrue("FATAL 应立即落盘", text.contains("IllegalStateException") && text.contains("[fatal]"))
        assertTrue("FATAL 之前的缓冲日志应随同批写出，不丢关键上下文", text.contains("buffered-normal-line"))
    }

    @Test
    fun oneSecondSchedulerFlushesBufferedLineWithoutExplicitFlush() {
        val dir = tempDir()
        PersistentLog.initForTest(dir)
        try {
            PersistentLog.append("INFO", "scheduled-flush-line", 1_700_000_000_000)
            val deadline = System.currentTimeMillis() + 3_000L
            var found = false
            while (System.currentTimeMillis() < deadline && !found) {
                found = dir.listFiles()?.any { file ->
                    file.isFile && runCatching { file.readText().contains("scheduled-flush-line") }.getOrDefault(false)
                } == true
                if (!found) Thread.sleep(50L)
            }
            assertTrue("外层 1s 调度应把缓冲日志落盘（不依赖显式 flush/导出）", found)
        } finally {
            PersistentLog.clear()
        }
    }

    @Test
    fun appendThrowableRedactsCredentials() {
        val dir = java.nio.file.Files.createTempDirectory("plog-throw").toFile()
        val core = PersistentLogCore(dir = dir, redact = { com.yuybox.core.config.LogRedactor.redact(it) })
        core.start(1L, "test", "jvm")
        core.appendThrowable(
            "UncaughtException",
            IllegalStateException("password=SuperSecret123 token=ghp_abcdefghijklmnopqrstuvwxyz012345"),
            1_700_000_000_000L,
        )
        core.flush()
        val text = dir.listFiles()!!.filter { it.name.endsWith(".log") }.joinToString("\n") { it.readText() }
        assertTrue("异常堆栈中的密码不应明文落盘", !text.contains("SuperSecret123"))
        assertTrue("异常堆栈中的 token 不应明文落盘", !text.contains("ghp_abcdefghijklmnopqrstuvwxyz012345"))
        assertTrue("堆栈本身仍应保留", text.contains("IllegalStateException"))
    }

    @Test
    fun appendRedactsAuthorizationBearerThroughSharedLogRedactor() {
        // 1.0.16 #34：PersistentLog 不维护第二套脱敏正则，落盘脱敏走 LogRedactor→ConfigRedactor 同一实现；
        // `authorization=Bearer <token>` 这种等号形式也不得把真 token 写进日志文件。
        val dir = tempDir()
        val token = "plog-bearer-token-abcdef-0123456789"
        val core = PersistentLogCore(dir = dir, redact = { com.yuybox.core.config.LogRedactor.redact(it) })
        core.start(1L, "1.0.16", "jvm", 1_700_000_000_000L)
        core.append("WARN", "health: retry authorization=Bearer $token", 1_700_000_000_001L)
        core.append("WARN", "Authorization: Bearer $token", 1_700_000_000_002L)
        core.flush()
        val text = core.exportText()
        assertFalse("Bearer token 不得明文落盘: $text", text.contains(token))
        assertTrue("其余日志正文仍应保留", text.contains("health: retry"))
    }

    @Test
    fun exportRedactsMihomoAuthenticationThroughSharedLogRedactor() {
        // 1.0.16 #4：Mihomo/Clash 入站 authentication（user:pass）列表在落盘与导出二次脱敏里都不得明文。
        val dir = tempDir()
        val lanPass = "plog-lan-auth-secret-0123456789"
        val core = PersistentLogCore(dir = dir, redact = { com.yuybox.core.config.LogRedactor.redact(it) })
        core.start(1L, "1.0.16", "jvm", 1_700_000_000_000L)
        core.append("WARN", "inbound mixed authentication=[\"tester:$lanPass\"]", 1_700_000_000_001L)
        core.append("INFO", "authentication:\n  - \"tester:$lanPass\"", 1_700_000_000_002L)
        core.flush()
        val text = core.exportText()
        assertFalse("authentication 凭据不得明文落盘/导出: $text", text.contains(lanPass))
        assertTrue("其余日志正文仍应保留", text.contains("inbound mixed"))
    }
}
