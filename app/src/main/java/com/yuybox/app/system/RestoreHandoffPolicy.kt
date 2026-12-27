package com.yuybox.app.system

/**
 * 切内核自动恢复的纯逻辑策略（JVM 可测）：
 * - 跳板只有在本进程确认旧进程退出后、且重启前处于连接状态时，才直接启动 YuyVpnService ACTION_START；
 * - 目标内核必须与 active meta 一致，否则拒绝启动（fail-closed，不加载错误内核）；
 * - 跨进程恢复参数通过 files/restore-request 文件传递（每次从磁盘读取，不能用跨进程会缓存的
 *   SharedPreferences）；旧进程 abort 时把 enabled 写回 false，跳板必须据此取消自动恢复；
 * - 跳板只需等服务确认收到 ACTION_START（starting/started/failed 任一状态）即可拉起 UI，
 *   不再等 8 秒终态；服务超时未确认才由跳板超时兜底拉起 UI。
 */
object RestoreHandoffPolicy {
    /** 旧进程已请求恢复、跳板尚未确认服务收到请求。 */
    const val STATUS_REQUESTED = "requested"
    const val STATUS_STARTING = "starting"
    const val STATUS_STARTED = "started"
    const val STATUS_FAILED = "failed"

    /** 跨进程恢复请求（由旧进程主进程写入，:restart 跳板每次从文件重新读取）。 */
    data class RestoreRequest(
        val enabled: Boolean,
        val targetEngine: String?,
    )

    fun shouldStartRestoreService(wasConnected: Boolean, vpnMode: Boolean): Boolean = wasConnected && vpnMode

    fun targetMatches(requested: String?, active: String): Boolean =
        requested.isNullOrBlank() || requested == active

    fun isTerminalStatus(status: String?): Boolean =
        status == STATUS_STARTED || isFailedStatus(status)

    fun isFailedStatus(status: String?): Boolean = status?.startsWith(STATUS_FAILED) == true

    fun failedStatus(reason: String): String = STATUS_FAILED + ":" + reason.take(120)

    /**
     * 没有终态时继续等待；超时也拉起 UI（不能因为弹窗失败影响已恢复或仍在恢复的连接）。
     */
    fun shouldWaitMore(status: String?, attempt: Int, maxAttempts: Int): Boolean =
        !isTerminalStatus(status) && attempt < maxAttempts

    /**
     * 跳板拉起 UI 的实际等待条件：服务尚未确认收到 ACTION_START（无状态或只有 requested）时才继续等；
     * 一旦服务写出 starting/started/failed 就立刻拉起 UI；超时也拉起 UI（兜底）。
     */
    fun shouldWaitForServiceAck(status: String?, attempt: Int, maxAttempts: Int): Boolean =
        (status == null || status == STATUS_REQUESTED) && attempt < maxAttempts

    /** 自动恢复已经明确失败时必须保持守卫阻断，UI 不能再自动重复 startEngine。 */
    fun shouldSkipUiAutoConnect(restoreStatus: String?): Boolean = isFailedStatus(restoreStatus)

    fun encodeRestoreRequest(enabled: Boolean, targetEngine: String?): String =
        (if (enabled) "1" else "0") + "\n" + targetEngine.orEmpty().trim() + "\n"

    fun decodeRestoreRequest(text: String?): RestoreRequest? {
        if (text.isNullOrBlank()) return null
        val lines = text.split('\n')
        val enabled = when (lines.firstOrNull()?.trim()) {
            "1", "true" -> true
            "0", "false" -> false
            else -> return null
        }
        val target = lines.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        return RestoreRequest(enabled = enabled, targetEngine = target)
    }

    /**
     * 恢复请求以磁盘文件为准（能观察到旧进程 abort 的 enabled=false 与最新 target）；
     * 文件缺失/损坏时才回退到跳板 Intent extras。
     */
    fun resolveRestoreRequest(
        requestFileText: String?,
        extraRestore: Boolean,
        extraTargetEngine: String?,
    ): RestoreRequest? {
        decodeRestoreRequest(requestFileText)?.let { return it }
        if (!extraRestore) return null
        return RestoreRequest(
            enabled = true,
            targetEngine = extraTargetEngine?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}
