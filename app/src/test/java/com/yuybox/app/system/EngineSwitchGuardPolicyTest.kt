package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineSwitchGuardPolicyTest {
    @Test
    fun proxyRestartRequiresConfirmedGuardReleaseAndFailsClosedOnProbeOrStopErrors() {
        var stops = 0
        assertTrue(EngineSwitchGuardPolicy.prepareProxyRestart({ false }, { stops++; false }))
        assertEquals(0, stops)
        assertFalse(EngineSwitchGuardPolicy.prepareProxyRestart({ true }, { stops++; false }))
        assertEquals(1, stops)
        assertTrue(EngineSwitchGuardPolicy.prepareProxyRestart({ true }, { stops++; true }))
        assertEquals(2, stops)
        assertFalse(EngineSwitchGuardPolicy.prepareProxyRestart({ error("probe unavailable") }, { stops++; true }))
        assertEquals(2, stops)
        assertFalse(EngineSwitchGuardPolicy.prepareProxyRestart({ true }, { error("guard stop failed") }))
    }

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
    fun trampolineReadyMarkerOnlyWrittenAfterResume() {
        assertFalse(
            "onCreate/未 RESUMED 时绝不能写 ready marker，否则旧进程会自杀但没有 ACTION_START",
            EngineSwitchGuardPolicy.shouldWriteTrampolineReadyMarker(resumed = false),
        )
        assertTrue(
            "只有真正 RESUMED 后才允许写 ready marker",
            EngineSwitchGuardPolicy.shouldWriteTrampolineReadyMarker(resumed = true),
        )
    }

    @Test
    fun watchdogRetriesActionStartBoundedAndNeverReleasesTunnel() {
        assertEquals(
            EngineSwitchGuardPolicy.GuardWatchdogAction.RETRY_KEEP_BLOCKING,
            EngineSwitchGuardPolicy.guardWatchdogAction(blocking = true, retriesDone = 0),
        )
        assertEquals(
            EngineSwitchGuardPolicy.GuardWatchdogAction.RETRY_KEEP_BLOCKING,
            EngineSwitchGuardPolicy.guardWatchdogAction(
                blocking = true,
                retriesDone = EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS - 1,
            ),
        )
        assertEquals(
            "重试次数用完后仍保持阻断并通知用户，绝不自动放行直连",
            EngineSwitchGuardPolicy.GuardWatchdogAction.GIVE_UP_NOTIFY_KEEP_BLOCKING,
            EngineSwitchGuardPolicy.guardWatchdogAction(
                blocking = true,
                retriesDone = EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS,
            ),
        )
        assertEquals(
            "守卫已不持有 TUN 时才停止看门狗",
            EngineSwitchGuardPolicy.GuardWatchdogAction.NOTHING,
            EngineSwitchGuardPolicy.guardWatchdogAction(blocking = false, retriesDone = 0),
        )
        assertTrue(EngineSwitchGuardPolicy.GUARD_RETRY_INTERVAL_MS > 0)
        assertTrue(EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS in 1..10)
    }

    @Test
    fun watchdogNeverStopsGuardWhileItStillOwnsTunnel() {
        for (done in 0..EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS + 3) {
            assertNotEquals(
                "守卫持 TUN 期间任何看门狗分支都不能落到 NOTHING/停止守卫",
                EngineSwitchGuardPolicy.GuardWatchdogAction.NOTHING,
                EngineSwitchGuardPolicy.guardWatchdogAction(blocking = true, retriesDone = done),
            )
        }
    }

    @Test
    fun watchdogRetrySequenceIsFixedIntervalAndStopsAfterBudget() {
        val actions = (0..EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS).map { done ->
            EngineSwitchGuardPolicy.guardWatchdogAction(blocking = true, retriesDone = done)
        }
        assertEquals(
            List(EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS) {
                EngineSwitchGuardPolicy.GuardWatchdogAction.RETRY_KEEP_BLOCKING
            } + EngineSwitchGuardPolicy.GuardWatchdogAction.GIVE_UP_NOTIFY_KEEP_BLOCKING,
            actions,
        )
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
