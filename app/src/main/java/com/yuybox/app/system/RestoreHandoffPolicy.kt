package com.yuybox.app.system

/**
 * 切内核自动恢复的纯逻辑策略（JVM 可测）：
 * - 跳板只有在本进程确认旧进程退出后、且重启前处于连接状态时，才直接启动 YuyVpnService ACTION_START；
 * - 目标内核必须与 active meta 一致，否则拒绝启动（fail-closed，不加载错误内核）；
 * - 跳板等待服务写出终态（started/failed）后再拉起 UI，避免 UI 先读到假状态。
 */
object RestoreHandoffPolicy {
    const val STATUS_STARTING = "starting"
    const val STATUS_STARTED = "started"
    const val STATUS_FAILED = "failed"

    fun shouldStartRestoreService(wasConnected: Boolean, vpnMode: Boolean): Boolean = wasConnected && vpnMode

    fun targetMatches(requested: String?, active: String): Boolean =
        requested.isNullOrBlank() || requested == active

    fun isTerminalStatus(status: String?): Boolean =
        status == STATUS_STARTED || status?.startsWith(STATUS_FAILED) == true

    fun failedStatus(reason: String): String = STATUS_FAILED + ":" + reason.take(120)

    /** 没有终态时继续等待；超时也拉起 UI（不能因为弹窗失败影响已恢复或仍在恢复的连接）。 */
    fun shouldWaitMore(status: String?, attempt: Int, maxAttempts: Int): Boolean =
        !isTerminalStatus(status) && attempt < maxAttempts
}
