package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineSwitchGuardPolicyTest {
    @Test
    fun guardTimeoutAbortsAndKeepsOldConnection() {
        assertEquals(EngineSwitchGuardPolicy.GuardWaitOutcome.ABORT_KEEP_OLD, EngineSwitchGuardPolicy.evaluateGuardWait(ready = false))
        assertEquals(EngineSwitchGuardPolicy.GuardWaitOutcome.PROCEED, EngineSwitchGuardPolicy.evaluateGuardWait(ready = true))
    }

    @Test
    fun newEngineFailureStaysBlockedNeverFallsBackToDirect() {
        assertEquals(
            EngineSwitchGuardPolicy.FailureOutcome.BLOCKED_BY_GUARD,
            EngineSwitchGuardPolicy.evaluateEngineFailure(vpnMode = true, tunActive = true, guardReady = true),
        )
        assertEquals(
            EngineSwitchGuardPolicy.FailureOutcome.BLOCKED_BY_EXISTING_TUN,
            EngineSwitchGuardPolicy.evaluateEngineFailure(vpnMode = true, tunActive = true, guardReady = false),
        )
        // 没有建立过 TUN（启动前失败）没有直连泄漏面，按普通失败清理。
        assertEquals(
            EngineSwitchGuardPolicy.FailureOutcome.NORMAL_FAILURE,
            EngineSwitchGuardPolicy.evaluateEngineFailure(vpnMode = true, tunActive = false, guardReady = false),
        )
        assertEquals(
            EngineSwitchGuardPolicy.FailureOutcome.NORMAL_FAILURE,
            EngineSwitchGuardPolicy.evaluateEngineFailure(vpnMode = false, tunActive = true, guardReady = true),
        )
    }

    @Test
    fun trampolineMustBeVerifiedBeforeKillingOldProcess() {
        assertEquals(false, EngineSwitchGuardPolicy.shouldKillOldProcess(trampolineReady = false))
        assertEquals(true, EngineSwitchGuardPolicy.shouldKillOldProcess(trampolineReady = true))
    }

    @Test
    fun revokeDuringGuardNeverShowsConnected() {
        assertEquals(EngineSwitchGuardPolicy.RevokeOutcome.KEEP_BLOCKED, EngineSwitchGuardPolicy.onRevokeDuringGuard(true, true))
        assertEquals(EngineSwitchGuardPolicy.RevokeOutcome.FAILED_NOT_CONNECTED, EngineSwitchGuardPolicy.onRevokeDuringGuard(false, true))
        assertEquals(EngineSwitchGuardPolicy.RevokeOutcome.NORMAL_REVOKE, EngineSwitchGuardPolicy.onRevokeDuringGuard(false, false))
    }

    @Test
    fun abortMustClearUiBusyState() {
        assertEquals(EngineSwitchGuardPolicy.BlockedUiExit.CLEAR_BUSY_AND_SHOW_ERROR, EngineSwitchGuardPolicy.blockedUiExit(aborted = true))
        assertEquals(EngineSwitchGuardPolicy.BlockedUiExit.NONE, EngineSwitchGuardPolicy.blockedUiExit(aborted = false))
    }
}
