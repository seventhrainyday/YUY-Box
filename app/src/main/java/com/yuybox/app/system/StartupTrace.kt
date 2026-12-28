package com.yuybox.app.system

import android.os.Process
import android.os.SystemClock
import com.yuybox.app.logging.PersistentLog

/**
 * Application/Activity 启动耗时打点（Android 薄封装）。
 * 数值均为毫秒耗时，不写设备型号、系统、节点、URL 等敏感信息。
 * 不驱动静默或后台任务；只在启动关键路径上记时间戳与一行摘要。
 */
object StartupTrace {
    private val appTimeline: StartupTimeline by lazy {
        val processStart = runCatching { Process.getStartUptimeMillis() }.getOrNull()
        StartupTimeline(
            clockMs = { SystemClock.uptimeMillis() },
            processStartMs = processStart,
        )
    }
    private val activityTimeline: StartupTimeline by lazy {
        StartupTimeline(clockMs = { SystemClock.uptimeMillis() })
    }

    /** Application 启动阶段时间（同名只记第一次）。 */
    fun mark(name: String) {
        runCatching { appTimeline.mark(name) }
    }

    /** Activity 启动阶段时间（独立计时，避免进程存活很久后误报慢启动）。 */
    fun markActivity(name: String) {
        runCatching { activityTimeline.mark(name) }
    }

    /** Application.onCreate 完成时记录一行摘要。 */
    fun logApplication() {
        if (!StartupLogPolicy.shouldLogSummary()) return
        runCatching { PersistentLog.append("INFO", appTimeline.summary("[startup] app")) }
    }

    /** Activity 首帧内容设置完成时：debug 或慢启动时输出明细摘要。 */
    fun logActivity(isDebug: Boolean) {
        val elapsed = runCatching { activityTimeline.totalMs() }.getOrNull()
        if (!StartupLogPolicy.shouldLogDetail(isDebug, elapsed)) return
        runCatching { PersistentLog.append("INFO", activityTimeline.summary("[startup] activity")) }
    }
}
