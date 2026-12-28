package com.yuybox.app.system

/**
 * 26：守卫看门狗 / 守卫停止 / marker 写失败 blocked 状态 的确定性策略（纯 JVM 可测）。
 *
 * - 看门狗重试自动恢复前必须校验 restore-request（enabled）、generation、目标内核与用户停止标记；
 *   任一不满足只保持阻断并通知，绝不自动恢复；
 * - abort 后只阻断不自动恢复（restore-request 写 enabled=false，并使旧 generation 失效）；
 * - 停止守卫必须带原因与 generation：只有「新 TUN 已建立且 generation 有效」或「用户主动停止」才允许；
 *   普通状态清理（CLEANUP）绝不允许停止守卫，避免形成直连窗口；
 * - ready marker 写失败时进入明确 blocked 状态（含重试/停止入口），且 isBlocking 仍应与实际 TUN 一致。
 */
object GuardRestorePolicy {
    enum class WatchdogGate {
        ALLOW_RETRY,
        SKIP_NO_REQUEST,
        SKIP_DISABLED,
        SKIP_USER_STOP,
        SKIP_GENERATION_MISMATCH,
        SKIP_TARGET_MISMATCH,
    }

    fun watchdogGate(
        restoreRequestText: String?,
        trampolineGeneration: String?,
        activeEngineWire: String?,
        userStopMarker: Boolean,
    ): WatchdogGate {
        if (userStopMarker) return WatchdogGate.SKIP_USER_STOP
        val request = RestoreHandoffPolicy.decodeRestoreRequest(restoreRequestText)
            ?: return WatchdogGate.SKIP_NO_REQUEST
        if (!request.enabled) return WatchdogGate.SKIP_DISABLED
        if (!requestGenerationMatches(request.generation, trampolineGeneration)) {
            return WatchdogGate.SKIP_GENERATION_MISMATCH
        }
        if (!RestoreHandoffPolicy.targetMatches(request.targetEngine, activeEngineWire.orEmpty())) {
            return WatchdogGate.SKIP_TARGET_MISMATCH
        }
        return WatchdogGate.ALLOW_RETRY
    }

    /**
     * 请求里的 generation 与磁盘当前令牌必须相等；任一侧为空（旧文件/旧请求）按兼容放行，
     * 与跳板 generation 校验语义一致。
     */
    private fun requestGenerationMatches(requestGeneration: String?, currentGeneration: String?): Boolean {
        val a = requestGeneration?.trim().orEmpty()
        val b = currentGeneration?.trim().orEmpty()
        if (a.isEmpty() || b.isEmpty()) return true
        return a == b
    }

    /** abort 后只阻断不自动恢复：restore-request 必须写回 enabled=false（旧请求立即失效）。 */
    fun abortWritesRestoreRequest(targetEngine: String?): String =
        RestoreHandoffPolicy.encodeRestoreRequest(enabled = false, targetEngine = targetEngine)

    /** 26：abort 使旧 generation 失效（停止/失败后旧请求不得再自动恢复）。 */
    fun abortedGeneration(current: String?): String = "${current.orEmpty()}-aborted-${System.nanoTime()}"

    enum class GuardStopReason {
        NEW_TUN_ESTABLISHED,
        USER_STOP,
        CLEANUP,
    }

    enum class GuardStopDecision { ALLOW, DENY }

    fun decideStop(reason: GuardStopReason, generationValid: Boolean, newTunEstablished: Boolean): GuardStopDecision =
        when (reason) {
            GuardStopReason.USER_STOP -> GuardStopDecision.ALLOW
            GuardStopReason.NEW_TUN_ESTABLISHED ->
                if (generationValid && newTunEstablished) GuardStopDecision.ALLOW else GuardStopDecision.DENY
            GuardStopReason.CLEANUP -> GuardStopDecision.DENY
        }

    /** 守卫 marker 写失败的明确 blocked 状态（给重试/停止入口，不静默当作正常）. */
    data class BlockedState(
        val reason: String,
        val retryAvailable: Boolean = true,
        val stopAvailable: Boolean = true,
        /** TUN 仍在阻断：即使 ready marker 写失败，isBlocking 也必须与实际 TUN 一致。 */
        val blocking: Boolean = true,
    )

    const val BLOCKED_MARKER_WRITE_FAILED = "marker-write-failed"

    fun blockedState(markerWriteOk: Boolean, tunEstablished: Boolean): BlockedState? =
        if (!markerWriteOk && tunEstablished) BlockedState(reason = BLOCKED_MARKER_WRITE_FAILED) else null
}
