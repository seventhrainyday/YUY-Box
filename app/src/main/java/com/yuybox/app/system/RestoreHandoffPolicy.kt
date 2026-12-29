package com.yuybox.app.system

/**
 * 切内核自动恢复的纯逻辑策略（JVM 可测）：
 * - 跳板只有在本进程确认旧进程退出后、且重启前处于连接状态时，才直接启动 YuyVpnService ACTION_START；
 * - 目标内核必须与 active meta 一致，否则拒绝启动（fail-closed，不加载错误内核）；
 * - 跨进程恢复参数通过 files/restore-request 文件传递（每次从磁盘读取，不能用跨进程会缓存的
 *   SharedPreferences）；旧进程 abort 时把 enabled 写回 false，跳板必须据此取消自动恢复；
 * - 服务收到 ACTION_START 后立即把 UI 拉回前台；跳板只需短等 ack（总计 500ms，
 *   starting/started/failed 任一状态即停），超时未 ack 也由跳板拉起 UI 兜底。
 * - 跳板每次切核必须是新 Activity 实例；同一次重启的跳板之间用 generation 令牌区分，
 *   旧实例（系统复用/残留等待）读到新令牌后不得再发 ACTION_START 或拉起 UI。
 */
object RestoreHandoffPolicy {
    /** 旧进程已请求恢复、跳板尚未确认服务收到请求。 */
    const val STATUS_REQUESTED = "requested"
    const val STATUS_STARTING = "starting"
    const val STATUS_STARTED = "started"
    const val STATUS_FAILED = "failed"

    /** 跳板等待服务 ack 的总预算；超过后立即拉起 MainActivity 兜底（1.0.12 从 5s 缩到 500ms）。 */
    const val SERVICE_ACK_TIMEOUT_MS = 500L

    /** 跨进程恢复请求（由旧进程主进程写入，:restart 跳板每次从文件重新读取）。 */
    data class RestoreRequest(
        val enabled: Boolean,
        val targetEngine: String?,
        /** 26：本轮切核 generation 令牌（旧版文件没有该行时为 null）。 */
        val generation: String? = null,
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

    /**
     * 服务已经接管（starting/started）或自动恢复明确失败时，UI 都不能再自动 connect/startEngine：
     * - starting/started：服务已在恢复，UI 只同步真实状态；
     * - failed：保持守卫阻断与失败通知，不重复 startEngine；用户手动重试/停止仍可走正常流程。
     * 只有 requested（服务尚未 ack）或没有恢复记录时，才允许 UI 兜底自动连接。
     */
    fun shouldSkipUiAutoConnect(restoreStatus: String?): Boolean =
        isFailedStatus(restoreStatus) ||
            restoreStatus == STATUS_STARTING ||
            restoreStatus == STATUS_STARTED

    /**
     * 1.0.16 第十二轮：跳板 generation 校验必须真实匹配。
     * 本轮 Intent 与磁盘记录都必须带非空令牌且完全相等；旧版空令牌/磁盘写失败不再按兼容放行，
     * 否则「字段存在但不校验」会让旧跳板或伪造请求抢跑新一轮恢复。
     */
    fun trampolineGenerationMatches(recorded: String?, incoming: String?): Boolean {
        val incomingToken = incoming?.trim().orEmpty()
        val recordedToken = recorded?.trim().orEmpty()
        if (incomingToken.isEmpty() || recordedToken.isEmpty()) return false
        return incomingToken == recordedToken
    }

    /**
     * 1.0.16 第十二轮：服务入口对跳板/看门狗携带的 restartToken 做真实校验。
     * 令牌必须非空，且与磁盘 trampoline generation、restore-request generation 都相等；
     * 磁盘任一侧缺失/为空时视为无有效令牌，fail-closed 拒绝。
     */
    fun restoreRestartTokenMatches(
        recordedTrampolineGeneration: String?,
        requestGeneration: String?,
        incoming: String?,
    ): Boolean {
        val incomingToken = incoming?.trim().orEmpty()
        if (incomingToken.isEmpty()) return false
        val recorded = recordedTrampolineGeneration?.trim().orEmpty()
        val requested = requestGeneration?.trim().orEmpty()
        // 磁盘两侧令牌都必须存在且与携带的 restartToken 完全一致（fail-closed）。
        if (recorded.isEmpty() || requested.isEmpty()) return false
        return incomingToken == recorded && incomingToken == requested
    }

    /**
     * 1.0.16 追加审计：跳板在写 ready marker / 发 ACTION_START / 拉 UI 前的最终门控。
     * 用户主动停止（user-stop marker）或 generation 已失效时必须放弃自动恢复，断开后不得复活连接。
     */
    fun shouldAbortTrampoline(userStopMarker: Boolean, generationCurrent: Boolean): Boolean =
        userStopMarker || !generationCurrent

    /** 服务侧排队 START/RELOAD、后台订阅 reload 的防复活门控：user-stop marker 存在即拒绝启动。 */
    fun shouldRejectForUserStop(userStopMarker: Boolean): Boolean = userStopMarker

    fun encodeRestoreRequest(enabled: Boolean, targetEngine: String?, generation: String? = null): String =
        (if (enabled) "1" else "0") + "\n" + targetEngine.orEmpty().trim() + "\n" + generation.orEmpty().trim() + "\n"

    fun decodeRestoreRequest(text: String?): RestoreRequest? {
        if (text.isNullOrBlank()) return null
        val lines = text.split('\n')
        val enabled = when (lines.firstOrNull()?.trim()) {
            "1", "true" -> true
            "0", "false" -> false
            else -> return null
        }
        val target = lines.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        val generation = lines.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
        return RestoreRequest(enabled = enabled, targetEngine = target, generation = generation)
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
