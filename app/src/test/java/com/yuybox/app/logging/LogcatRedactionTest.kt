package com.yuybox.app.logging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 1.0.16 第五轮追加审计 (d)：logcat 异常原文出口必须统一走 LogRedactor——
 * 异常只记类名/脱敏消息（LogRedactor.redactThrowable），不把 Throwable 直接交给 Log.e 打印 message/stack。
 * 这里对 app 主源码的全部 Log.e/Log.w 调用做源码断言，防止新增日志绕过脱敏。
 */
class LogcatRedactionTest {
    private fun appMainDir(): File {
        val candidates = listOf(
            File("src/main/java"),
            File("app/src/main/java"),
            File("YUY-Box/app/src/main/java"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("app main source dir not found from ${File(".").absolutePath}")
    }

    private fun source(relative: String): String =
        File(appMainDir(), relative).readText()

    @Test
    fun workersLogcatErrorsUseRedactedThrowableInsteadOfRawStackTrace() {
        val src = source("com/yuybox/app/sub/Workers.kt")
        // 旧写法：Log.e(TAG, "subscription worker error", it) 会把原始 message/stack 打到 logcat。
        val rawThrowableCall = Regex("""Log\.e\([^\n]*,\s*(it|t|throwable)\s*\)""")
        assertFalse(
            "Workers 不得再把 Throwable 直接交给 Log.e（logcat 会打印原始 message/stack）",
            rawThrowableCall.containsMatchIn(src),
        )
        val errorLines = src.lines().filter { it.contains("Log.e(") }
        assertTrue("Workers 应保留三处 Log.e 出口", errorLines.size >= 3)
        errorLines.forEach { line ->
            assertTrue("Workers 的 Log.e 必须用 LogRedactor.redactThrowable 只记类名/脱敏消息: $line", line.contains("LogRedactor.redactThrowable"))
        }
    }

    @Test
    fun allLogEWCallsInMainSourcesGoThroughLogRedactor() {
        val offenders = mutableListOf<String>()
        appMainDir().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                file.readLines().forEachIndexed { index, line ->
                    val trimmed = line.trim()
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return@forEachIndexed
                    if (!Regex("""\bLog\.(e|w)\s*\(""").containsMatchIn(trimmed)) return@forEachIndexed
                    // 统一要求消息参数经 LogRedactor.redact / redactThrowable（含全限定写法）。
                    if (!trimmed.contains("LogRedactor.redact")) {
                        offenders += "${file.name}:${index + 1}: $trimmed"
                    }
                }
            }
        assertTrue("Log.e/Log.w 消息必须经 LogRedactor.redact（唯一脱敏实现）: $offenders", offenders.isEmpty())
    }
}
