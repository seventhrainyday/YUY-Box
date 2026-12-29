package com.yuybox.app.system

import com.yuybox.app.system.GuardRestorePolicy.GuardStopDecision
import com.yuybox.app.system.GuardRestorePolicy.GuardStopReason
import com.yuybox.app.system.GuardRestorePolicy.WatchdogGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 26：守卫看门狗校验 restore-request/generation/target/用户停止标记；abort 只阻断不自动恢复；
 * 停守卫必须带原因/generation 并校验新 TUN 或用户主动停止；marker 写失败进入明确 blocked 状态。
 */
class GuardRestorePolicyTest {
    private val now = 1_000_000L

    private fun token(nonce: String = "a1b2c3d4", issuedAt: Long = now): String =
        RestoreHandoffPolicy.newRestoreTokenWithNonce(issuedAt, nonce)

    private fun request(enabled: Boolean, target: String?, generation: String?): String =
        RestoreHandoffPolicy.encodeRestoreRequest(enabled, target, generation)

    @Test
    fun watchdogRetriesOnlyWhenRequestEnabledGenerationAndTargetAllMatch() {
        val gate = GuardRestorePolicy.watchdogGate(
            restoreRequestText = request(true, "xray", token()),
            trampolineGeneration = token(),
            activeEngineWire = "xray",
            userStopMarker = false,
            nowMs = now,
        )
        assertEquals(WatchdogGate.ALLOW_RETRY, gate)
    }

    @Test
    fun watchdogSkipsOnUserStopDisabledStaleGenerationOrTargetMismatch() {
        assertEquals(
            WatchdogGate.SKIP_USER_STOP,
            GuardRestorePolicy.watchdogGate(
                request(true, "xray", token()),
                token(),
                "xray",
                userStopMarker = true,
                nowMs = now,
            ),
        )
        assertEquals(
            WatchdogGate.SKIP_DISABLED,
            GuardRestorePolicy.watchdogGate(
                request(false, "xray", token()),
                token(),
                "xray",
                userStopMarker = false,
                nowMs = now,
            ),
        )
        assertEquals(
            WatchdogGate.SKIP_NO_REQUEST,
            GuardRestorePolicy.watchdogGate(null, token(), "xray", userStopMarker = false, nowMs = now),
        )
        assertEquals(
            WatchdogGate.SKIP_GENERATION_MISMATCH,
            GuardRestorePolicy.watchdogGate(
                request(true, "xray", token()),
                token("f9e8d7c6"),
                "xray",
                userStopMarker = false,
                nowMs = now,
            ),
        )
        assertEquals(
            WatchdogGate.SKIP_TARGET_MISMATCH,
            GuardRestorePolicy.watchdogGate(
                request(true, "mihomo", token()),
                token(),
                "xray",
                userStopMarker = false,
                nowMs = now,
            ),
        )
    }

    @Test
    fun watchdogRejectsLegacyRequestWithoutGenerationField() {
        val legacy = RestoreHandoffPolicy.encodeRestoreRequest(true, "xray")
        assertEquals(
            "第十二轮：看门狗 generation 必须真实匹配，空令牌不再放行",
            WatchdogGate.SKIP_GENERATION_MISMATCH,
            GuardRestorePolicy.watchdogGate(legacy, token("f9e8d7c6"), "xray", userStopMarker = false, nowMs = now),
        )
    }

    // ===== 1.0.16 第十三轮：终局不重发 / 过期令牌不重发 =====

    @Test
    fun watchdogRefusesResendWhenRestoreStatusAlreadyTerminal() {
        val current = token()
        assertEquals(
            "restore-status 已 started：不得再重发 ACTION_START",
            WatchdogGate.SKIP_TERMINAL,
            GuardRestorePolicy.watchdogGate(
                request(true, "xray", current),
                current,
                "xray",
                userStopMarker = false,
                restoreStatus = RestoreHandoffPolicy.STATUS_STARTED,
                nowMs = now,
            ),
        )
        assertEquals(
            "restore-status 已 failed：不得再重发 ACTION_START",
            WatchdogGate.SKIP_TERMINAL,
            GuardRestorePolicy.watchdogGate(
                request(true, "xray", current),
                current,
                "xray",
                userStopMarker = false,
                restoreStatus = RestoreHandoffPolicy.failedStatus("timeout"),
                nowMs = now,
            ),
        )
        assertEquals(
            "非终局（starting）仍允许看门狗重试",
            WatchdogGate.ALLOW_RETRY,
            GuardRestorePolicy.watchdogGate(
                request(true, "xray", current),
                current,
                "xray",
                userStopMarker = false,
                restoreStatus = RestoreHandoffPolicy.STATUS_STARTING,
                nowMs = now,
            ),
        )
        assertEquals(
            "终局 gate 不再重排，保持阻断",
            GuardRestorePolicy.WatchdogGateAction.GIVE_UP_KEEP_BLOCKING,
            GuardRestorePolicy.watchdogGateAction(WatchdogGate.SKIP_TERMINAL, 1),
        )
    }

    @Test
    fun watchdogRejectsExpiredOrForgedToken() {
        val current = token()
        assertEquals(
            "过期 token 不得再重发",
            WatchdogGate.SKIP_EXPIRED_TOKEN,
            GuardRestorePolicy.watchdogGate(
                request(true, "xray", current),
                current,
                "xray",
                userStopMarker = false,
                nowMs = now + RestoreHandoffPolicy.RESTORE_TOKEN_TTL_MS + 1L,
            ),
        )
        assertEquals(
            "旧版无随机/时效令牌不得重发",
            WatchdogGate.SKIP_EXPIRED_TOKEN,
            GuardRestorePolicy.watchdogGate(
                request(true, "xray", "gen-1"),
                "gen-1",
                "xray",
                userStopMarker = false,
                nowMs = now,
            ),
        )
        assertEquals(
            GuardRestorePolicy.WatchdogGateAction.GIVE_UP_KEEP_BLOCKING,
            GuardRestorePolicy.watchdogGateAction(WatchdogGate.SKIP_EXPIRED_TOKEN, 1),
        )
    }

    @Test
    fun abortWritesDisabledRequestAndInvalidatesOldGeneration() {
        val abortText = GuardRestorePolicy.abortWritesRestoreRequest("xray")
        val decoded = RestoreHandoffPolicy.decodeRestoreRequest(abortText)
        assertNotNull(decoded)
        assertFalse("abort 后 restore-request 必须是 enabled=false（不得自动恢复）", decoded!!.enabled)

        assertTrue(
            GuardRestorePolicy.abortedGeneration("gen-1").startsWith("gen-1-aborted-"),
        )
        assertTrue(
            GuardRestorePolicy.abortedGeneration("gen-1") != "gen-1",
        )
    }

    @Test
    fun stoppingGuardRequiresReasonAndGenerationOrUserStop() {
        // 新 TUN 已建立 + generation 有效 → 允许停止守卫（系统替换后清理）
        assertEquals(
            GuardStopDecision.ALLOW,
            GuardRestorePolicy.decideStop(GuardStopReason.NEW_TUN_ESTABLISHED, generationValid = true, newTunEstablished = true),
        )
        // generation 过期或新 TUN 未确认建立 → 拒绝（避免关掉唯一阻断面）
        assertEquals(
            GuardStopDecision.DENY,
            GuardRestorePolicy.decideStop(GuardStopReason.NEW_TUN_ESTABLISHED, generationValid = false, newTunEstablished = true),
        )
        assertEquals(
            GuardStopDecision.DENY,
            GuardRestorePolicy.decideStop(GuardStopReason.NEW_TUN_ESTABLISHED, generationValid = true, newTunEstablished = false),
        )
        // 用户主动停止是唯一允许直接放行的路径
        assertEquals(
            GuardStopDecision.ALLOW,
            GuardRestorePolicy.decideStop(GuardStopReason.USER_STOP, generationValid = false, newTunEstablished = false),
        )
        // 普通状态清理绝不允许停守卫形成直连窗口
        assertEquals(
            GuardStopDecision.DENY,
            GuardRestorePolicy.decideStop(GuardStopReason.CLEANUP, generationValid = true, newTunEstablished = true),
        )
        // 代理模式切核前没有系统 TUN 会替换守卫：必须允许释放，避免黑洞残留阻断新代理内核
        assertEquals(
            GuardStopDecision.ALLOW,
            GuardRestorePolicy.decideStop(GuardStopReason.PROXY_MODE_SWITCH, generationValid = false, newTunEstablished = false),
        )
    }

    @Test
    fun markerWriteFailureProducesExplicitBlockedStateStillBlocking() {
        val blocked = GuardRestorePolicy.blockedState(markerWriteOk = false, tunEstablished = true)
        assertNotNull(blocked)
        assertEquals(GuardRestorePolicy.BLOCKED_MARKER_WRITE_FAILED, blocked!!.reason)
        assertTrue(blocked.blocking)
        assertTrue(blocked.retryAvailable)
        assertTrue(blocked.stopAvailable)

        // marker 写成功或 TUN 未建立：不是 marker-write-failed blocked 状态
        assertNull(GuardRestorePolicy.blockedState(markerWriteOk = true, tunEstablished = true))
        assertNull(GuardRestorePolicy.blockedState(markerWriteOk = false, tunEstablished = false))
    }

    @Test
    fun guardStopAfterSessionEstablishedRequiresValidGenerationAndProxyModeReleasesBlackhole() {
        // 新进程 generation 有效（>0）且新 TUN 已建立：允许停守卫
        assertEquals(
            GuardStopDecision.ALLOW,
            GuardRestorePolicy.decideStopAfterSessionEstablished(
                vpnMode = true,
                generationValid = true,
                newTunEstablished = true,
            ),
        )
        // VPN 模式新 TUN 未建立/generation 无效：拒绝停守卫（避免直连窗口）
        assertEquals(
            GuardStopDecision.DENY,
            GuardRestorePolicy.decideStopAfterSessionEstablished(
                vpnMode = true,
                generationValid = true,
                newTunEstablished = false,
            ),
        )
        assertEquals(
            GuardStopDecision.DENY,
            GuardRestorePolicy.decideStopAfterSessionEstablished(
                vpnMode = true,
                generationValid = false,
                newTunEstablished = true,
            ),
        )
        // 代理模式没有系统 TUN：只要 generation 有效也必须停掉残留守卫，不得留黑洞
        assertEquals(
            GuardStopDecision.ALLOW,
            GuardRestorePolicy.decideStopAfterSessionEstablished(
                vpnMode = false,
                generationValid = true,
                newTunEstablished = false,
            ),
        )
        assertEquals(
            GuardStopDecision.DENY,
            GuardRestorePolicy.decideStopAfterSessionEstablished(
                vpnMode = false,
                generationValid = false,
                newTunEstablished = false,
            ),
        )
    }

    @Test
    fun guardStopGenerationValidationRejectsZeroAndStaleTokens() {
        assertFalse("generation=0 是旧缺陷恒拒绝来源", GuardRestorePolicy.sessionGenerationValidForGuardStop(0L, 0L))
        assertFalse(GuardRestorePolicy.sessionGenerationValidForGuardStop(-1L, null))
        assertTrue("新进程无持久化记录时有效起始值 1 可用", GuardRestorePolicy.sessionGenerationValidForGuardStop(1L, 0L))
        assertTrue(GuardRestorePolicy.sessionGenerationValidForGuardStop(5L, 5L))
        assertTrue(GuardRestorePolicy.sessionGenerationValidForGuardStop(6L, 5L))
        assertFalse("停止已递增到 6 后旧 token=5 不得停守卫", GuardRestorePolicy.sessionGenerationValidForGuardStop(5L, 6L))
    }

    @Test
    fun watchdogGateFailureReschedulesWithCapAndExposesBlockedReason() {
        val reason = GuardRestorePolicy.blockedReasonForGate(GuardRestorePolicy.WatchdogGate.SKIP_USER_STOP)
        assertTrue(reason.contains("skip_user_stop"))
        assertTrue(GuardRestorePolicy.blockedReasonForGate(GuardRestorePolicy.WatchdogGate.SKIP_DISABLED).contains("skip_disabled"))

        // 用户停止：不重排（绝不复活连接）
        assertEquals(
            GuardRestorePolicy.WatchdogGateAction.GIVE_UP_KEEP_BLOCKING,
            GuardRestorePolicy.watchdogGateAction(GuardRestorePolicy.WatchdogGate.SKIP_USER_STOP, 1),
        )
        // 其它 gate 不匹配：有限重排，达到上限后放弃自动重排（保持阻断并让 UI 显示 blockedReason）
        val gate = GuardRestorePolicy.WatchdogGate.SKIP_DISABLED
        for (failures in 1 until GuardRestorePolicy.WATCHDOG_GATE_MAX_RESCHEDULES) {
            assertEquals(
                "failures=$failures 仍可重排",
                GuardRestorePolicy.WatchdogGateAction.RETRY_LATER,
                GuardRestorePolicy.watchdogGateAction(gate, failures),
            )
        }
        assertEquals(
            GuardRestorePolicy.WatchdogGateAction.GIVE_UP_KEEP_BLOCKING,
            GuardRestorePolicy.watchdogGateAction(gate, GuardRestorePolicy.WATCHDOG_GATE_MAX_RESCHEDULES),
        )
        assertEquals(
            GuardRestorePolicy.WatchdogGateAction.GIVE_UP_KEEP_BLOCKING,
            GuardRestorePolicy.watchdogGateAction(gate, GuardRestorePolicy.WATCHDOG_GATE_MAX_RESCHEDULES + 1),
        )
    }

    @Test
    fun abortWritesDisabledRestoreRequestAndCanCarryInvalidatedGeneration() {
        val text = GuardRestorePolicy.abortWritesRestoreRequest("xray", "gen-1-aborted-1")
        val decoded = RestoreHandoffPolicy.decodeRestoreRequest(text)
        assertNotNull(decoded)
        assertFalse(decoded!!.enabled)
        assertEquals("gen-1-aborted-1", decoded.generation)
    }

    // ===== 1.0.16 第二轮追加审计：守卫停止确认 + user-stop 入口顺序 =====

    @Test
    fun guardStopOutcomeRequiresStopServiceResultAndRealGuardGoneBeforeStarted() {
        // stopService 返回 true 且实测 isBlocking=false、守卫进程已退出 → 确认通过，才允许报 STARTED
        assertEquals(
            GuardRestorePolicy.GuardStopOutcome.CONFIRMED,
            GuardRestorePolicy.guardStopOutcome(
                policyAllowed = true,
                stopServiceReturned = true,
                guardBlocking = false,
                guardProcessAlive = false,
            ),
        )
        // stopService 返回 false（服务不在运行）但实测守卫已消失：按已验证确认（调用方记 WARN）
        assertEquals(
            GuardRestorePolicy.GuardStopOutcome.CONFIRMED_AFTER_FALSE_RETURN,
            GuardRestorePolicy.guardStopOutcome(true, false, guardBlocking = false, guardProcessAlive = false),
        )
        // 策略拒绝停守卫但实测守卫已不再阻断：允许 STARTED（记 WARN，不误标 FAILED）
        assertEquals(
            GuardRestorePolicy.GuardStopOutcome.DENIED_BUT_GONE,
            GuardRestorePolicy.guardStopOutcome(false, false, guardBlocking = false, guardProcessAlive = false),
        )
        // 守卫仍在阻断 / 守卫进程仍存活：即使 stopService 返回 true 也绝不能报 STARTED
        val blocking = GuardRestorePolicy.guardStopOutcome(true, true, guardBlocking = true, guardProcessAlive = false)
        val alive = GuardRestorePolicy.guardStopOutcome(true, true, guardBlocking = false, guardProcessAlive = true)
        assertEquals(GuardRestorePolicy.GuardStopOutcome.STILL_BLOCKING, blocking)
        assertEquals(GuardRestorePolicy.GuardStopOutcome.STILL_BLOCKING, alive)
        assertFalse(GuardRestorePolicy.guardStopAllowsStarted(blocking))
        assertFalse(GuardRestorePolicy.guardStopAllowsStarted(alive))
        assertTrue(GuardRestorePolicy.guardStopAllowsStarted(GuardRestorePolicy.GuardStopOutcome.CONFIRMED))
        assertTrue(GuardRestorePolicy.guardStopAllowsStarted(GuardRestorePolicy.GuardStopOutcome.CONFIRMED_AFTER_FALSE_RETURN))
        assertTrue(GuardRestorePolicy.guardStopAllowsStarted(GuardRestorePolicy.GuardStopOutcome.DENIED_BUT_GONE))
    }

    @Test
    fun startRequestUserStopGateClearsOnlyForUserInitiatedAndRejectsLateAutoStart() {
        assertEquals(
            GuardRestorePolicy.StartRequestGateDecision.PROCEED,
            GuardRestorePolicy.decideStartRequest(userStopMarker = false, userInitiated = false),
        )
        assertEquals(
            GuardRestorePolicy.StartRequestGateDecision.PROCEED,
            GuardRestorePolicy.decideStartRequest(userStopMarker = false, userInitiated = true),
        )
        // 显式用户发起：先清 user-stop 再处理 START
        assertEquals(
            GuardRestorePolicy.StartRequestGateDecision.CLEAR_USER_STOP_AND_PROCEED,
            GuardRestorePolicy.decideStartRequest(userStopMarker = true, userInitiated = true),
        )
        // 跳板 / 看门狗 / 排队 START / 开机自连（非 userInitiated）：user-stop 后一律拒绝，不复活连接
        assertEquals(
            GuardRestorePolicy.StartRequestGateDecision.REJECT_USER_STOP,
            GuardRestorePolicy.decideStartRequest(userStopMarker = true, userInitiated = false),
        )
        // 入口顺序模拟：先清 user-stop（仅显式用户请求）后，后续用户 START 正常通过；非用户 START 不会清标记
        var marker = true
        val userDecision = GuardRestorePolicy.decideStartRequest(marker, userInitiated = true)
        if (userDecision == GuardRestorePolicy.StartRequestGateDecision.CLEAR_USER_STOP_AND_PROCEED) marker = false
        assertEquals(
            GuardRestorePolicy.StartRequestGateDecision.PROCEED,
            GuardRestorePolicy.decideStartRequest(marker, userInitiated = false),
        )
        var lateMarker = true
        val lateDecision = GuardRestorePolicy.decideStartRequest(lateMarker, userInitiated = false)
        assertEquals(GuardRestorePolicy.StartRequestGateDecision.REJECT_USER_STOP, lateDecision)
        assertTrue("非用户迟到 START 不得清 user-stop 标记", lateMarker)
    }

    @Test
    fun guardCrossProcessEntriesRefuseToRebuildBlackholeAfterUserStop() {
        // GuardVpnService.onCreate/onStartCommand/establishGuard/startAndWait 入口
        assertTrue(GuardRestorePolicy.guardStartBlockedByUserStop(userStopMarker = true))
        assertFalse(GuardRestorePolicy.guardStartBlockedByUserStop(userStopMarker = false))
        // 看门狗重排/重试前复查
        assertTrue(GuardRestorePolicy.watchdogAbortedByUserStop(userStopMarker = true))
        assertFalse(GuardRestorePolicy.watchdogAbortedByUserStop(userStopMarker = false))
    }

    // ===== 1.0.16 第三轮追加审计：守卫停止确认 = 进程/TUN 真退出，不能只凭 marker 删除 =====

    @Test
    fun guardStopConfirmationRequiresProcessExitAndMarkersSeparately() {
        // 三者都干净才确认
        assertEquals(
            GuardRestorePolicy.GuardStopConfirmation.CONFIRMED,
            GuardRestorePolicy.guardStopConfirmation(
                markersDeleted = true,
                guardBlocking = false,
                guardProcessAlive = false,
            ),
        )
        assertTrue(
            GuardRestorePolicy.guardStopConfirmationAllowsStarted(
                GuardRestorePolicy.guardStopConfirmation(true, guardBlocking = false, guardProcessAlive = false),
            ),
        )

        // 只删了 marker 但 TUN 仍阻断：不是确认
        val markerDeletedStillBlocking = GuardRestorePolicy.guardStopConfirmation(
            markersDeleted = true,
            guardBlocking = true,
            guardProcessAlive = false,
        )
        assertEquals(
            GuardRestorePolicy.GuardStopConfirmation.MARKER_DELETED_BUT_STILL_BLOCKING,
            markerDeletedStillBlocking,
        )
        assertFalse(GuardRestorePolicy.guardStopConfirmationAllowsStarted(markerDeletedStillBlocking))

        // 只删了 marker 但守卫进程仍存活（TUN 可能仍被持有）：不是确认
        val markerDeletedProcessAlive = GuardRestorePolicy.guardStopConfirmation(
            markersDeleted = true,
            guardBlocking = false,
            guardProcessAlive = true,
        )
        assertEquals(
            GuardRestorePolicy.GuardStopConfirmation.MARKER_DELETED_BUT_PROCESS_ALIVE,
            markerDeletedProcessAlive,
        )
        assertFalse(GuardRestorePolicy.guardStopConfirmationAllowsStarted(markerDeletedProcessAlive))

        // marker 仍在（即使进程已退）：也不是确认（需清理后再确认）
        assertFalse(
            GuardRestorePolicy.guardStopConfirmationAllowsStarted(
                GuardRestorePolicy.guardStopConfirmation(markersDeleted = false, guardBlocking = false, guardProcessAlive = false),
            ),
        )
    }

    @Test
    fun guardStopOutcomeDoesNotAcceptMarkerDeletionAlone() {
        // 1.0.16 第三轮：markersDeleted=true 但进程/阻断仍在 → STILL_BLOCKING
        for (markersDeleted in listOf(true, false)) {
            assertEquals(
                "markersDeleted=$markersDeleted 但 TUN 仍阻断不得确认",
                GuardRestorePolicy.GuardStopOutcome.STILL_BLOCKING,
                GuardRestorePolicy.guardStopOutcome(
                    policyAllowed = true,
                    stopServiceReturned = true,
                    guardBlocking = true,
                    guardProcessAlive = false,
                    markersDeleted = markersDeleted,
                ),
            )
            assertEquals(
                "markersDeleted=$markersDeleted 但守卫进程仍存活不得确认",
                GuardRestorePolicy.GuardStopOutcome.STILL_BLOCKING,
                GuardRestorePolicy.guardStopOutcome(
                    policyAllowed = true,
                    stopServiceReturned = true,
                    guardBlocking = false,
                    guardProcessAlive = true,
                    markersDeleted = markersDeleted,
                ),
            )
        }
        // marker 未删（即使进程已退/不阻断）也不确认，避免「marker 已删就当已停」的误判
        assertEquals(
            GuardRestorePolicy.GuardStopOutcome.STILL_BLOCKING,
            GuardRestorePolicy.guardStopOutcome(
                policyAllowed = true,
                stopServiceReturned = true,
                guardBlocking = false,
                guardProcessAlive = false,
                markersDeleted = false,
            ),
        )
        // 全部证据干净仍按原逻辑确认
        assertEquals(
            GuardRestorePolicy.GuardStopOutcome.CONFIRMED,
            GuardRestorePolicy.guardStopOutcome(true, true, false, false, markersDeleted = true),
        )
    }

    @Test
    fun userStopFromStoppedStateStillRequiresGuardGone() {
        // 1.0.16 第三轮：状态已是 STOPPED 时点停止也必须以实测守卫消失为准
        assertEquals(
            GuardRestorePolicy.UserStopUiOutcome.GUARD_STILL_PRESENT,
            GuardRestorePolicy.userStopUiOutcome(guardBlocking = true, guardProcessAlive = false),
        )
        assertEquals(
            GuardRestorePolicy.UserStopUiOutcome.GUARD_STILL_PRESENT,
            GuardRestorePolicy.userStopUiOutcome(guardBlocking = false, guardProcessAlive = true),
        )
        assertEquals(
            GuardRestorePolicy.UserStopUiOutcome.STOPPED_CONFIRMED,
            GuardRestorePolicy.userStopUiOutcome(guardBlocking = false, guardProcessAlive = false),
        )
        val msg = GuardRestorePolicy.userStopStillBlockingMessage(guardBlocking = true, guardProcessAlive = true)
        assertTrue(msg.contains("blocking=true"))
        assertTrue(msg.contains("alive=true"))
        assertTrue(msg.contains("重试") || msg.contains("再次点击"))
    }

    // ===== 1.0.16 第十四轮：SKIP_TERMINAL 写 blockedReason + 用户可见通知，不重复刷屏 =====

    @Test
    fun skipTerminalBlockedIsAnnouncedOnceWithBlockedReason() {
        val reason = GuardRestorePolicy.blockedReasonForGate(WatchdogGate.SKIP_TERMINAL)
        assertEquals("watchdog-gate:skip_terminal", reason)
        assertTrue(
            "终局后守卫仍阻断：首次必须写 blockedReason 并发用户可见通知（不是无声黑洞）",
            GuardRestorePolicy.shouldAnnounceTerminalBlocked(alreadyAnnounced = false),
        )
        assertFalse(
            "已公告过：不重复写 blockedReason / 不重复通知刷屏",
            GuardRestorePolicy.shouldAnnounceTerminalBlocked(alreadyAnnounced = true),
        )
        assertEquals(
            "SKIP_TERMINAL 不重排（已终局不重发 ACTION_START）",
            GuardRestorePolicy.WatchdogGateAction.GIVE_UP_KEEP_BLOCKING,
            GuardRestorePolicy.watchdogGateAction(WatchdogGate.SKIP_TERMINAL, 0),
        )
        // 终局判定优先于其它 gate：即使 restore-request 已 disabled/代次不匹配，仍按 SKIP_TERMINAL 公告阻断。
        assertEquals(
            WatchdogGate.SKIP_TERMINAL,
            GuardRestorePolicy.watchdogGate(
                restoreRequestText = request(false, "xray", token()),
                trampolineGeneration = token("f9e8d7c6"),
                activeEngineWire = "xray",
                userStopMarker = false,
                restoreStatus = RestoreHandoffPolicy.STATUS_STARTED,
                nowMs = now,
            ),
        )
    }
}
