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
}
