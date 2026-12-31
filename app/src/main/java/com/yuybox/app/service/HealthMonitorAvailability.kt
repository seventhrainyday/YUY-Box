package com.yuybox.app.service

/** Missing session metadata suspends monitoring; it is never evidence that a node failed. */
internal enum class HealthMonitorGap {
    CURRENT_MEMBER_UNAVAILABLE,
    SESSION_UNAVAILABLE,
    PROBE_TAG_UNAVAILABLE;

    fun notice(isChinese: Boolean): String {
        val reason = if (isChinese) when (this) {
            CURRENT_MEMBER_UNAVAILABLE -> "无法确认当前实际使用的组成员"
            SESSION_UNAVAILABLE -> "当前连接的测速会话尚未就绪"
            PROBE_TAG_UNAVAILABLE -> "当前节点未绑定到运行中的探测出站"
        } else when (this) {
            CURRENT_MEMBER_UNAVAILABLE -> "the active group member cannot be identified"
            SESSION_UNAVAILABLE -> "the active test session is unavailable"
            PROBE_TAG_UNAVAILABLE -> "the current node is not bound to an active probe outbound"
        }
        return if (isChinese) {
            "健康检查已暂停：$reason。本轮未探测、不计节点失败，也不会自动切换。请检查分组成员并重连；绑定恢复后会自动继续检查。"
        } else {
            "Health checks are paused: $reason. No probe, node failure or automatic switch was recorded. Check the group members and reconnect; monitoring resumes when the binding is restored."
        }
    }

    companion object {
        fun identify(currentAvailable: Boolean, sessionAvailable: Boolean, probeTagAvailable: Boolean): HealthMonitorGap? = when {
            !currentAvailable -> CURRENT_MEMBER_UNAVAILABLE
            !sessionAvailable -> SESSION_UNAVAILABLE
            !probeTagAvailable -> PROBE_TAG_UNAVAILABLE
            else -> null
        }

        fun recoveredNotice(isChinese: Boolean): String = if (isChinese) {
            "已重新识别当前节点和探测出站，健康检查恢复。节点是否可用仍以实际探测结果为准。"
        } else {
            "The current node and probe outbound are identified again. Health monitoring has resumed; node availability still requires a successful probe."
        }
    }
}

/**
 * Session startup and short binding changes are expected while the engine publishes its metadata.
 * Only sustained outages/recoveries alert, and changing the reason or selection cannot bypass the
 * shared notification budget. All times come from the service's monotonic clock.
 */
internal class HealthMonitorAlertGate(private val nowMs: () -> Long) {
    private var generation: Long? = null
    private var sessionSince: Long? = null
    private var missingSince: Long? = null
    private var availableSince: Long? = null
    private var outageNotified = false
    private var lastOutageAt: Long? = null
    private var lastNotificationAt: Long? = null

    fun beginSession(sessionGeneration: Long) {
        if (generation == sessionGeneration) return
        reset()
        generation = sessionGeneration
        sessionSince = nowMs()
    }

    @Suppress("UNUSED_PARAMETER") // Reason/selection changes share one budget while bindings are missing.
    fun shouldNotify(reason: HealthMonitorGap, selection: String?): Boolean {
        val now = nowMs()
        if (missingSince == null) missingSince = now
        availableSince = null
        if (sessionSince?.let { elapsed(now, it) < SESSION_GRACE_MS } == true ||
            elapsed(now, checkNotNull(missingSince)) < BINDING_DEBOUNCE_MS ||
            !notificationAvailable(now) ||
            (outageNotified && lastOutageAt?.let { elapsed(now, it) < REPEAT_INTERVAL_MS } == true)
        ) return false
        outageNotified = true
        lastOutageAt = now
        lastNotificationAt = now
        return true
    }

    fun recovered(): Boolean {
        missingSince = null
        if (!outageNotified) {
            availableSince = null
            return false
        }
        val now = nowMs()
        if (availableSince == null) availableSince = now
        if (elapsed(now, checkNotNull(availableSince)) < BINDING_DEBOUNCE_MS || !notificationAvailable(now)) return false
        availableSince = null
        outageNotified = false
        lastOutageAt = null
        lastNotificationAt = now
        return true
    }

    fun reset() {
        generation = null
        sessionSince = null
        missingSince = null
        availableSince = null
        outageNotified = false
        lastOutageAt = null
        // Retain the shared budget across STARTING, disconnection and setting changes.
    }

    private fun notificationAvailable(now: Long): Boolean =
        lastNotificationAt?.let { elapsed(now, it) >= MIN_NOTIFICATION_INTERVAL_MS } ?: true

    private fun elapsed(now: Long, since: Long): Long = (now - since).coerceAtLeast(0L)

    companion object {
        const val SESSION_GRACE_MS = 30_000L
        const val BINDING_DEBOUNCE_MS = 10_000L
        const val MIN_NOTIFICATION_INTERVAL_MS = 30_000L
        const val REPEAT_INTERVAL_MS = 600_000L
    }
}
