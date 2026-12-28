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
    private fun request(enabled: Boolean, target: String?, generation: String?): String =
        RestoreHandoffPolicy.encodeRestoreRequest(enabled, target, generation)

    @Test
    fun watchdogRetriesOnlyWhenRequestEnabledGenerationAndTargetAllMatch() {
        val gate = GuardRestorePolicy.watchdogGate(
            restoreRequestText = request(true, "xray", "gen-1"),
            trampolineGeneration = "gen-1",
            activeEngineWire = "xray",
            userStopMarker = false,
        )
        assertEquals(WatchdogGate.ALLOW_RETRY, gate)
    }

    @Test
    fun watchdogSkipsOnUserStopDisabledStaleGenerationOrTargetMismatch() {
        assertEquals(
            WatchdogGate.SKIP_USER_STOP,
            GuardRestorePolicy.watchdogGate(request(true, "xray", "gen-1"), "gen-1", "xray", userStopMarker = true),
        )
        assertEquals(
            WatchdogGate.SKIP_DISABLED,
            GuardRestorePolicy.watchdogGate(request(false, "xray", "gen-1"), "gen-1", "xray", userStopMarker = false),
        )
        assertEquals(
            WatchdogGate.SKIP_NO_REQUEST,
            GuardRestorePolicy.watchdogGate(null, "gen-1", "xray", userStopMarker = false),
        )
        assertEquals(
            WatchdogGate.SKIP_GENERATION_MISMATCH,
            GuardRestorePolicy.watchdogGate(request(true, "xray", "gen-1"), "gen-2", "xray", userStopMarker = false),
        )
        assertEquals(
            WatchdogGate.SKIP_TARGET_MISMATCH,
            GuardRestorePolicy.watchdogGate(request(true, "mihomo", "gen-1"), "gen-1", "xray", userStopMarker = false),
        )
    }

    @Test
    fun watchdogAcceptsLegacyRequestWithoutGenerationField() {
        val legacy = RestoreHandoffPolicy.encodeRestoreRequest(true, "xray")
        assertEquals(
            WatchdogGate.ALLOW_RETRY,
            GuardRestorePolicy.watchdogGate(legacy, "gen-9", "xray", userStopMarker = false),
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
}
