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
    enum class GuardTimeoutAction { NOTHING, NOTIFY_KEEP_BLOCKING }
    enum class GuardWatchdogAction { NOTHING, RETRY_KEEP_BLOCKING, GIVE_UP_NOTIFY_KEEP_BLOCKING }

    /** 代理模式不会建立替代 TUN；守卫探测/释放失败时禁止继续重启。 */
    fun prepareProxyRestart(guardPresent: () -> Boolean, stopGuard: () -> Boolean): Boolean =
        runCatching { !guardPresent() || stopGuard() }.getOrDefault(false)

    fun evaluateGuardWait(ready: Boolean): GuardWaitOutcome =
        if (ready) GuardWaitOutcome.PROCEED else GuardWaitOutcome.ABORT_KEEP_OLD

    fun evaluateEngineFailure(vpnMode: Boolean, tunActive: Boolean, guardReady: Boolean): FailureOutcome = when {
        // 守卫已经接管时即使本地 tunPfd 已关闭/尚未建立，也属于守卫黑洞态（fail-closed）。
        vpnMode && guardReady -> FailureOutcome.BLOCKED_BY_GUARD
        !vpnMode || !tunActive -> FailureOutcome.NORMAL_FAILURE
        else -> FailureOutcome.BLOCKED_BY_EXISTING_TUN
    }

    fun blockedUiExit(aborted: Boolean): BlockedUiExit = if (aborted) BlockedUiExit.CLEAR_BUSY_AND_SHOW_ERROR else BlockedUiExit.NONE

    /** 取消切内核时只有确认守卫尚未接管 TUN 才允许停止它；已接管必须保留，否则会直接放行。 */
    fun shouldStopGuardOnAbort(guardBlocking: Boolean): Boolean = !guardBlocking

    /** 守卫超时只通知用户并继续阻断，绝不自动关闭 TUN / 恢复直连。 */
    fun guardTimeoutAction(blocking: Boolean): GuardTimeoutAction =
        if (blocking) GuardTimeoutAction.NOTIFY_KEEP_BLOCKING else GuardTimeoutAction.NOTHING

    /** 守卫超时后自动重发 ACTION_START 的节奏：固定间隔、有次数上限，期间 TUN 始终阻断。 */
    const val GUARD_TIMEOUT_NOTIFY_MS = 8_000L
    const val GUARD_RETRY_INTERVAL_MS = 8_000L
    const val GUARD_RETRY_MAX_ATTEMPTS = 5

    /**
     * 守卫看门狗的超时决策：
     * - 守卫已不再持 TUN（新引擎已接管/正在退出）→ NOTHING；
     * - 仍持 TUN 且还有重试预算 → RETRY_KEEP_BLOCKING（自动重发 ACTION_START，TUN 不放行）；
     * - 重试耗尽 → GIVE_UP_NOTIFY_KEEP_BLOCKING（保持阻断并持续通知，等待用户手动重试/停止）。
     * 任何分支都没有「停止守卫/放行直连」的动作。
     */
    fun guardWatchdogAction(blocking: Boolean, retriesDone: Int): GuardWatchdogAction = when {
        !blocking -> GuardWatchdogAction.NOTHING
        retriesDone < GUARD_RETRY_MAX_ATTEMPTS -> GuardWatchdogAction.RETRY_KEEP_BLOCKING
        else -> GuardWatchdogAction.GIVE_UP_NOTIFY_KEEP_BLOCKING
    }

    /** VPN 模式下引擎 start 失败前必须延迟 closeTun，交给 onEngineFailure 做守卫/现有 TUN 决策。 */
    fun deferTunCloseForEngineStart(vpnMode: Boolean): Boolean = vpnMode

    /** 同引擎 reload 失败前也必须延迟 closeTun（旧 TUN 是当前唯一的防直连面）。 */
    fun deferTunCloseForReload(vpnMode: Boolean): Boolean = vpnMode

    /** reload 失败且旧配置尚未确认恢复时保留 defer；恢复成功（含 oldConfigRestored）后必须复位。 */
    fun deferredTunCloseAfterReload(vpnMode: Boolean, restored: Boolean): Boolean = vpnMode && !restored

    /** 失败决策后是否继续保持 defer：只有「保留现有 TUN 阻断」需要保持到用户停止或重试成功。 */
    fun failureKeepsDeferredTunClose(outcome: FailureOutcome): Boolean =
        outcome == FailureOutcome.BLOCKED_BY_EXISTING_TUN

    /** 跳板 Activity 必须写出 ready marker 才能确认已拉起；未确认时绝不杀旧进程。 */
    fun shouldKillOldProcess(trampolineReady: Boolean): Boolean = trampolineReady

    /**
     * 跳板 ready marker 只能在 Activity 真正 RESUMED 后写：onCreate 时写会让旧进程在跳板
     * 从未进入前台（未发 ACTION_START）时自杀，留下守卫黑洞。
     */
    fun shouldWriteTrampolineReadyMarker(resumed: Boolean): Boolean = resumed

    /** onRevoke 发生在守卫接管/守卫存活期间时，UI 必须显示阻断/失败，绝不显示已连接。 */
    fun onRevokeDuringGuard(guardBlocking: Boolean, guardAlive: Boolean): RevokeOutcome = when {
        guardBlocking -> RevokeOutcome.KEEP_BLOCKED
        guardAlive -> RevokeOutcome.FAILED_NOT_CONNECTED
        else -> RevokeOutcome.NORMAL_REVOKE
    }

    enum class RevokeOutcome { KEEP_BLOCKED, FAILED_NOT_CONNECTED, NORMAL_REVOKE }
}
