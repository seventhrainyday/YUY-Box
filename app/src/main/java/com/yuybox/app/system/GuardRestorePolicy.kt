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
        /** 1.0.16 第十三轮：restore-status 已是终局（started/failed），不得再重发 ACTION_START。 */
        SKIP_TERMINAL,
        /** 1.0.16 第十三轮：token 已过期或随机部分不合法，不得再重发。 */
        SKIP_EXPIRED_TOKEN,
        SKIP_TARGET_MISMATCH,
    }

    /** 看门狗 gate 不通过时的有限重排动作：重排有上限，耗尽后保持阻断但不再无限唤醒。 */
    enum class WatchdogGateAction { RETRY_LATER, GIVE_UP_KEEP_BLOCKING }

    const val WATCHDOG_GATE_MAX_RESCHEDULES = 5

    fun blockedReasonForGate(gate: WatchdogGate): String =
        "watchdog-gate:" + gate.name.lowercase()

    /**
     * 1.0.16 第十四轮：看门狗 SKIP_TERMINAL 的公告去重。
     * 首次（false）必须写 blockedReason + 发用户可见通知；之后（true）不重复写/不重复通知，
     * 避免终局后守卫仍阻断却成为无声黑洞，也避免看门狗重复刷屏。
     */
    fun shouldAnnounceTerminalBlocked(alreadyAnnounced: Boolean): Boolean = !alreadyAnnounced

    /**
     * gate 不通过时的重排策略：
     * - 用户主动停止：立即停止自动重排（绝不复活连接），保持阻断并通知用户；
     * - 其它不匹配（禁用/代次/目标）：最多重排 [WATCHDOG_GATE_MAX_RESCHEDULES] 次，之后放弃自动重排，
     *   保持阻断并持续通知，避免无限黑洞/无限唤醒。
     */
    fun watchdogGateAction(gate: WatchdogGate, gateFailures: Int): WatchdogGateAction = when {
        gate == WatchdogGate.ALLOW_RETRY -> WatchdogGateAction.RETRY_LATER
        gate == WatchdogGate.SKIP_USER_STOP ||
            gate == WatchdogGate.SKIP_TERMINAL ||
            gate == WatchdogGate.SKIP_EXPIRED_TOKEN -> WatchdogGateAction.GIVE_UP_KEEP_BLOCKING
        gateFailures >= WATCHDOG_GATE_MAX_RESCHEDULES -> WatchdogGateAction.GIVE_UP_KEEP_BLOCKING
        else -> WatchdogGateAction.RETRY_LATER
    }

    fun watchdogGate(
        restoreRequestText: String?,
        trampolineGeneration: String?,
        activeEngineWire: String?,
        userStopMarker: Boolean,
        restoreStatus: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): WatchdogGate {
        if (userStopMarker) return WatchdogGate.SKIP_USER_STOP
        // 1.0.16 第十三轮：重发 ACTION_START 前先查 restore-status 是否已有终局（started/failed）。
        // 已终局说明本轮恢复已经结束，再重发会覆盖真终局/重复启动引擎。
        if (RestoreHandoffPolicy.isTerminalStatus(restoreStatus)) return WatchdogGate.SKIP_TERMINAL
        val request = RestoreHandoffPolicy.decodeRestoreRequest(restoreRequestText)
            ?: return WatchdogGate.SKIP_NO_REQUEST
        if (!request.enabled) return WatchdogGate.SKIP_DISABLED
        if (!requestGenerationMatches(request.generation, trampolineGeneration)) {
            return WatchdogGate.SKIP_GENERATION_MISMATCH
        }
        // 1.0.16 第十三轮：token 必须带合法随机部分且未过期。
        if (!RestoreHandoffPolicy.isRestoreTokenValid(request.generation, nowMs)) {
            return WatchdogGate.SKIP_EXPIRED_TOKEN
        }
        if (!RestoreHandoffPolicy.targetMatches(request.targetEngine, activeEngineWire.orEmpty())) {
            return WatchdogGate.SKIP_TARGET_MISMATCH
        }
        return WatchdogGate.ALLOW_RETRY
    }

    /**
     * 1.0.16 第十二轮：请求里的 generation 与磁盘当前令牌必须非空且相等。
     * 旧文件/空令牌不再按兼容放行，否则看门狗会带着未校验的 generation 自动恢复。
     */
    private fun requestGenerationMatches(requestGeneration: String?, currentGeneration: String?): Boolean {
        val a = requestGeneration?.trim().orEmpty()
        val b = currentGeneration?.trim().orEmpty()
        if (a.isEmpty() || b.isEmpty()) return false
        return a == b
    }

    /** abort 后只阻断不自动恢复：restore-request 必须写回 enabled=false（旧请求立即失效）。 */
    fun abortWritesRestoreRequest(targetEngine: String?, generation: String? = null): String =
        RestoreHandoffPolicy.encodeRestoreRequest(enabled = false, targetEngine = targetEngine, generation = generation)

    /** 26：abort 使旧 generation 失效（停止/失败后旧请求不得再自动恢复）。 */
    fun abortedGeneration(current: String?): String = "${current.orEmpty()}-aborted-${System.nanoTime()}"

    enum class GuardStopReason {
        NEW_TUN_ESTABLISHED,
        /** 仅代理模式没有系统 TUN：会话已健康启动后必须停掉残留守卫，否则会形成永久黑洞。 */
        PROXY_SESSION_STARTED,
        /** 代理模式切核前：没有系统 TUN 会替换守卫，必须先释放守卫，否则新代理内核无法联网（黑洞残留）。 */
        PROXY_MODE_SWITCH,
        USER_STOP,
        CLEANUP,
    }

    enum class GuardStopDecision { ALLOW, DENY }

    fun decideStop(reason: GuardStopReason, generationValid: Boolean, newTunEstablished: Boolean): GuardStopDecision =
        when (reason) {
            GuardStopReason.USER_STOP -> GuardStopDecision.ALLOW
            GuardStopReason.NEW_TUN_ESTABLISHED ->
                if (generationValid && newTunEstablished) GuardStopDecision.ALLOW else GuardStopDecision.DENY
            GuardStopReason.PROXY_SESSION_STARTED ->
                if (generationValid) GuardStopDecision.ALLOW else GuardStopDecision.DENY
            GuardStopReason.PROXY_MODE_SWITCH -> GuardStopDecision.ALLOW
            GuardStopReason.CLEANUP -> GuardStopDecision.DENY
        }

    /**
     * 1.0.16 追加审计：会话成功建立后停守卫的判定。
     * - VPN 模式：必须 generation 有效且本服务新 TUN 已确认建立；
     * - 代理模式：没有系统 TUN，只要 generation 有效即可停止残留守卫（不得留黑洞）。
     */
    fun decideStopAfterSessionEstablished(
        vpnMode: Boolean,
        generationValid: Boolean,
        newTunEstablished: Boolean,
    ): GuardStopDecision =
        if (vpnMode) {
            decideStop(GuardStopReason.NEW_TUN_ESTABLISHED, generationValid, newTunEstablished)
        } else {
            decideStop(GuardStopReason.PROXY_SESSION_STARTED, generationValid, newTunEstablished = false)
        }

    /**
     * 守护停用时的 generation 有效性判定：0/负数无效；有持久化代次时必须不早于持久化值
     * （停止已递增后的旧 token 拒绝，防止用过期代次停掉守卫）。
     */
    fun sessionGenerationValidForGuardStop(generation: Long, persistedGeneration: Long?): Boolean =
        generation > 0L && (persistedGeneration == null || persistedGeneration <= 0L || generation >= persistedGeneration)

    fun guardStopDeniedReason(
        reason: GuardStopReason,
        generationValid: Boolean,
        newTunEstablished: Boolean,
    ): String = "guard-stop-denied:${reason.name.lowercase()}:generationValid=$generationValid,newTunEstablished=$newTunEstablished"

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

    // ===== 1.0.16 第二轮追加审计：守卫停止确认 + user-stop 入口顺序 =====

    /**
     * 1.0.16 第二轮追加审计：守卫停止后的确认结果。
     * 调用方（YuyVpnService）只有在 [guardStopAllowsStarted] == true 时才允许把 UI 报成 STARTED。
     */
    enum class GuardStopOutcome {
        /** stopService 返回 true，且实测 isBlocking()==false 且守卫进程存活锁已释放。 */
        CONFIRMED,
        /** stopService 返回 false（服务未在运行），但实测守卫已不再阻断/进程已退出。 */
        CONFIRMED_AFTER_FALSE_RETURN,
        /** 策略拒绝停守卫，但实测守卫已不再阻断/进程已退出（例如系统已替换守卫 VPN）。 */
        DENIED_BUT_GONE,
        /** 守卫仍在阻断或守卫进程仍存活：绝不能报 STARTED。 */
        STILL_BLOCKING,
    }

    fun guardStopOutcome(
        policyAllowed: Boolean,
        stopServiceReturned: Boolean,
        guardBlocking: Boolean,
        guardProcessAlive: Boolean,
        markersDeleted: Boolean = true,
    ): GuardStopOutcome = when {
        guardBlocking || guardProcessAlive -> GuardStopOutcome.STILL_BLOCKING
        // 1.0.16 第三轮追加审计：marker 删除与进程退出分别判定，不能只凭 marker 删除/进程消失就放行。
        !markersDeleted -> GuardStopOutcome.STILL_BLOCKING
        !policyAllowed -> GuardStopOutcome.DENIED_BUT_GONE
        !stopServiceReturned -> GuardStopOutcome.CONFIRMED_AFTER_FALSE_RETURN
        else -> GuardStopOutcome.CONFIRMED
    }

    /** 只有确认守卫 TUN/进程真的消失，才允许 UI 报 STARTED；其它结果（含策略拒绝但已消失）都记日志后放行。 */
    fun guardStopAllowsStarted(outcome: GuardStopOutcome): Boolean = outcome != GuardStopOutcome.STILL_BLOCKING

    /**
     * 1.0.16 第三轮追加审计：守卫停止确认的详细分项证据。
     * - marker 是否已删、TUN 是否仍阻断、守卫进程是否仍存活分别判定；
     * - 仅「marker 已删」绝不算确认（进程仍存活时 TUN 可能仍被持有）；
     * - 只有三者都干净（marker 已删 + 不再阻断 + 进程已退出）才 CONFIRMED。
     */
    enum class GuardStopConfirmation {
        CONFIRMED,
        MARKER_DELETED_BUT_STILL_BLOCKING,
        MARKER_DELETED_BUT_PROCESS_ALIVE,
        STILL_BLOCKING,
        PROCESS_STILL_ALIVE,
        MARKERS_STILL_PRESENT,
    }

    fun guardStopConfirmation(
        markersDeleted: Boolean,
        guardBlocking: Boolean,
        guardProcessAlive: Boolean,
    ): GuardStopConfirmation = when {
        guardBlocking && markersDeleted -> GuardStopConfirmation.MARKER_DELETED_BUT_STILL_BLOCKING
        guardBlocking -> GuardStopConfirmation.STILL_BLOCKING
        guardProcessAlive && markersDeleted -> GuardStopConfirmation.MARKER_DELETED_BUT_PROCESS_ALIVE
        guardProcessAlive -> GuardStopConfirmation.PROCESS_STILL_ALIVE
        !markersDeleted -> GuardStopConfirmation.MARKERS_STILL_PRESENT
        else -> GuardStopConfirmation.CONFIRMED
    }

    fun guardStopConfirmationAllowsStarted(confirmation: GuardStopConfirmation): Boolean =
        confirmation == GuardStopConfirmation.CONFIRMED

    // ===== 1.0.16 第三轮追加审计：用户停止（含已是 STOPPED 再点停止）必须以守卫实测消失为准 =====

    enum class UserStopUiOutcome { STOPPED_CONFIRMED, GUARD_STILL_PRESENT }

    fun userStopUiOutcome(guardBlocking: Boolean, guardProcessAlive: Boolean): UserStopUiOutcome =
        if (guardBlocking || guardProcessAlive) UserStopUiOutcome.GUARD_STILL_PRESENT
        else UserStopUiOutcome.STOPPED_CONFIRMED

    fun userStopStillBlockingMessage(guardBlocking: Boolean, guardProcessAlive: Boolean): String =
        "已请求停止代理，但守卫 VPN 停止未确认（blocking=$guardBlocking, alive=$guardProcessAlive）；" +
            "网络仍可能被阻断，请再次点击断开或重试连接"

    /** 1.0.16 第二轮追加审计：ACTION_START / 重启入口对 user-stop marker 的处理顺序。 */
    enum class StartRequestGateDecision {
        /** 无 user-stop marker：正常处理。 */
        PROCEED,
        /** 显式用户发起（EXTRA_USER_INITIATED）：先清 user-stop 标记再处理 START。 */
        CLEAR_USER_STOP_AND_PROCEED,
        /** 非用户发起（跳板/看门狗/排队/开机自连/后台 reload）：user-stop 后一律拒绝，不复活连接。 */
        REJECT_USER_STOP,
    }

    fun decideStartRequest(userStopMarker: Boolean, userInitiated: Boolean): StartRequestGateDecision = when {
        !userStopMarker -> StartRequestGateDecision.PROCEED
        userInitiated -> StartRequestGateDecision.CLEAR_USER_STOP_AND_PROCEED
        else -> StartRequestGateDecision.REJECT_USER_STOP
    }

    /** 跨进程守卫入口（onCreate/onStartCommand/establishGuard/startAndWait）是否必须拒绝再建守卫黑洞。 */
    fun guardStartBlockedByUserStop(userStopMarker: Boolean): Boolean = userStopMarker

    /** 看门狗重排/重试前复查 user-stop：true 表示必须放弃重排并让守卫退出，不得复活连接或留黑洞。 */
    fun watchdogAbortedByUserStop(userStopMarker: Boolean): Boolean = userStopMarker
}
