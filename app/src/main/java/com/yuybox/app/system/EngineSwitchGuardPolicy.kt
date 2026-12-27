package com.yuybox.app.system

/**
 * 切内核/重启失败路径的确定性状态机（纯逻辑，可单测）：
 * - 守卫未就绪时旧 VPN 仍在，安全结局是取消切内核并保留旧连接；
 * - 新引擎启动失败时，若已有 TUN 必须落到「守卫黑洞」或「保留现有 TUN 黑洞」，绝不允许无 VPN 直连。
 */
object EngineSwitchGuardPolicy {
    enum class GuardWaitOutcome { PROCEED, ABORT_KEEP_OLD }
    enum class FailureOutcome { NORMAL_FAILURE, BLOCKED_BY_GUARD, BLOCKED_BY_EXISTING_TUN }
    enum class BlockedUiExit { NONE, CLEAR_BUSY_AND_SHOW_ERROR }

    fun evaluateGuardWait(ready: Boolean): GuardWaitOutcome =
        if (ready) GuardWaitOutcome.PROCEED else GuardWaitOutcome.ABORT_KEEP_OLD

    fun evaluateEngineFailure(vpnMode: Boolean, tunActive: Boolean, guardReady: Boolean): FailureOutcome = when {
        !vpnMode || !tunActive -> FailureOutcome.NORMAL_FAILURE
        guardReady -> FailureOutcome.BLOCKED_BY_GUARD
        else -> FailureOutcome.BLOCKED_BY_EXISTING_TUN
    }

    fun blockedUiExit(aborted: Boolean): BlockedUiExit = if (aborted) BlockedUiExit.CLEAR_BUSY_AND_SHOW_ERROR else BlockedUiExit.NONE
}
