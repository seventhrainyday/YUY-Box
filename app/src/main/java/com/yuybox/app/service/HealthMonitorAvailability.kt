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

/** A changed reason/selection alerts immediately; an unchanged gap is repeated at most every ten minutes. */
internal class HealthMonitorAlertGate(private val nowMs: () -> Long) {
    private var gap: HealthMonitorGap? = null
    private var selectedId: String? = null
    private var notifiedAt: Long? = null

    fun shouldNotify(reason: HealthMonitorGap, selection: String?): Boolean {
        val previous = notifiedAt
        if (reason == gap && selection == selectedId && previous != null &&
            (nowMs() - previous).coerceAtLeast(0) < REPEAT_INTERVAL_MS) return false
        gap = reason
        selectedId = selection
        notifiedAt = nowMs()
        return true
    }

    fun recovered(): Boolean {
        val wasUnavailable = gap != null
        reset()
        return wasUnavailable
    }

    fun reset() {
        gap = null
        selectedId = null
        notifiedAt = null
    }

    companion object {
        const val REPEAT_INTERVAL_MS = 600_000L
    }
}
