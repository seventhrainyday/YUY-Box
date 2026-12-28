package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreHandoffPolicyTest {
    @Test
    fun onlyConnectedVpnSwitchStartsRestoreService() {
        assertTrue(RestoreHandoffPolicy.shouldStartRestoreService(wasConnected = true, vpnMode = true))
        assertFalse(RestoreHandoffPolicy.shouldStartRestoreService(wasConnected = false, vpnMode = true))
        assertFalse(RestoreHandoffPolicy.shouldStartRestoreService(wasConnected = true, vpnMode = false))
    }

    @Test
    fun targetEngineMustMatchActiveConfig() {
        assertTrue(RestoreHandoffPolicy.targetMatches(null, "mihomo"))
        assertTrue(RestoreHandoffPolicy.targetMatches("", "mihomo"))
        assertTrue(RestoreHandoffPolicy.targetMatches("xray", "xray"))
        assertFalse("目标内核不一致必须拒绝自动恢复", RestoreHandoffPolicy.targetMatches("mihomo", "xray"))
    }

    @Test
    fun waitUntilTerminalStatusThenLaunchUi() {
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_STARTED))
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.failedStatus("no-tun")))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_STARTING))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(null))
        assertTrue(RestoreHandoffPolicy.shouldWaitMore(RestoreHandoffPolicy.STATUS_STARTING, 0, 80))
        assertFalse("超时后也要拉起 UI，不能影响已恢复连接", RestoreHandoffPolicy.shouldWaitMore(RestoreHandoffPolicy.STATUS_STARTING, 80, 80))
        assertFalse(RestoreHandoffPolicy.shouldWaitMore(RestoreHandoffPolicy.STATUS_STARTED, 0, 80))
    }

    @Test
    fun trampolineLaunchesUiAsSoonAsServiceAcknowledgesStart() {
        val maxAttempts = (RestoreHandoffPolicy.SERVICE_ACK_TIMEOUT_MS / 50L).toInt() - 1
        assertEquals("500ms / 50ms 轮询 = 10 次回调（attempt 0..9）", 9, maxAttempts)
        assertTrue(RestoreHandoffPolicy.shouldWaitForServiceAck(null, 0, maxAttempts))
        assertTrue(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_REQUESTED, maxAttempts - 1, maxAttempts))
        assertFalse(
            "服务确认收到 ACTION_START（starting）后立即拉起 UI，不再等终态",
            RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_STARTING, 0, maxAttempts),
        )
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_STARTED, 0, maxAttempts))
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.failedStatus("no-tun"), 0, maxAttempts))
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(null, maxAttempts, maxAttempts))
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_REQUESTED, maxAttempts, maxAttempts))
    }

    @Test
    fun userStopOrStaleGenerationAbortsTrampolineAndBlocksResurrection() {
        assertTrue(RestoreHandoffPolicy.shouldAbortTrampoline(userStopMarker = true, generationCurrent = true))
        assertTrue(RestoreHandoffPolicy.shouldAbortTrampoline(userStopMarker = true, generationCurrent = false))
        assertTrue(RestoreHandoffPolicy.shouldAbortTrampoline(userStopMarker = false, generationCurrent = false))
        assertFalse(RestoreHandoffPolicy.shouldAbortTrampoline(userStopMarker = false, generationCurrent = true))
        assertTrue(RestoreHandoffPolicy.shouldRejectForUserStop(true))
        assertFalse(RestoreHandoffPolicy.shouldRejectForUserStop(false))
    }

    @Test
    fun terminalAndFailedStatusRecognition() {
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_STARTED))
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.failedStatus("no-tun")))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_STARTING))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_REQUESTED))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(null))
        assertTrue(RestoreHandoffPolicy.isFailedStatus(RestoreHandoffPolicy.failedStatus("target-mismatch")))
        assertFalse(RestoreHandoffPolicy.isFailedStatus(RestoreHandoffPolicy.STATUS_STARTED))
        assertFalse(RestoreHandoffPolicy.isFailedStatus(RestoreHandoffPolicy.STATUS_STARTING))
        assertFalse(RestoreHandoffPolicy.isFailedStatus(null))
    }

    @Test
    fun uiAutoConnectSkippedWhenServiceOwnsRestoreOrAfterExplicitFailure() {
        assertTrue(
            "自动恢复已失败时 UI 不能再自动重复 startEngine（保持守卫阻断与失败通知）",
            RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.failedStatus("target-mismatch")),
        )
        assertTrue(
            "服务已 started：UI 只同步真实状态，不重复 connect",
            RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.STATUS_STARTED),
        )
        assertTrue(
            "服务已 ack（starting）：UI 不能再并行 startEngine",
            RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.STATUS_STARTING),
        )
        assertFalse(RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.STATUS_REQUESTED))
        assertFalse("无 auto-restore 记录时仍允许 UI 兜底恢复", RestoreHandoffPolicy.shouldSkipUiAutoConnect(null))
    }

    @Test
    fun ackTimeoutBudgetIs500ms() {
        assertEquals(500L, RestoreHandoffPolicy.SERVICE_ACK_TIMEOUT_MS)
    }

    @Test
    fun reusedTrampolineWithStaleGenerationIsRejected() {
        assertTrue(
            "同一轮重启的跳板令牌一致才允许继续",
            RestoreHandoffPolicy.trampolineGenerationMatches("1000-42", "1000-42"),
        )
        assertFalse(
            "系统复用的旧跳板实例读到新令牌必须退出，不得再发 ACTION_START/拉 UI",
            RestoreHandoffPolicy.trampolineGenerationMatches("2000-42", "1000-42"),
        )
        assertTrue(
            "旧版 Intent 无令牌或磁盘写失败时按兼容放行",
            RestoreHandoffPolicy.trampolineGenerationMatches("1000-42", null),
        )
        assertTrue(
            "磁盘无记录时按兼容放行",
            RestoreHandoffPolicy.trampolineGenerationMatches(null, "1000-42"),
        )
        assertTrue(
            "空令牌/空文件按兼容放行",
            RestoreHandoffPolicy.trampolineGenerationMatches("", ""),
        )
    }

    @Test
    fun failedStatusIsBoundedAndRecognizable() {
        val status = RestoreHandoffPolicy.failedStatus("x".repeat(500))
        assertTrue(status.startsWith(RestoreHandoffPolicy.STATUS_FAILED))
        assertTrue(status.length < 180)
    }

    @Test
    fun restoreRequestRoundTripsAndKeepsTarget() {
        val decoded = RestoreHandoffPolicy.decodeRestoreRequest(
            RestoreHandoffPolicy.encodeRestoreRequest(enabled = true, targetEngine = "xray"),
        )
        assertNotNull(decoded)
        assertTrue(decoded!!.enabled)
        assertEquals("xray", decoded.targetEngine)

        val disabled = RestoreHandoffPolicy.decodeRestoreRequest(
            RestoreHandoffPolicy.encodeRestoreRequest(enabled = false, targetEngine = null),
        )
        assertNotNull(disabled)
        assertFalse(disabled!!.enabled)
        assertNull(disabled.targetEngine)
    }

    @Test
    fun restoreRequestParsingRejectsMalformedInput() {
        assertNull(RestoreHandoffPolicy.decodeRestoreRequest(null))
        assertNull(RestoreHandoffPolicy.decodeRestoreRequest(""))
        assertNull(RestoreHandoffPolicy.decodeRestoreRequest("garbage"))
        assertNull(RestoreHandoffPolicy.decodeRestoreRequest("maybe\nxray"))
        val onlyFlag = RestoreHandoffPolicy.decodeRestoreRequest("1")
        assertNotNull(onlyFlag)
        assertTrue(onlyFlag!!.enabled)
        assertNull(onlyFlag.targetEngine)
    }

    @Test
    fun requestFileIsAuthoritativeSoOldProcessAbortCancelsRestore() {
        // 旧进程 abort 写入 enabled=false 后，即使跳板 Intent extra 仍是 true 也必须取消自动恢复，
        // 不能在旧进程仍存活时把 ACTION_START 发给旧进程（会复用旧内核/触发重复重启）。
        val resolved = RestoreHandoffPolicy.resolveRestoreRequest(
            requestFileText = RestoreHandoffPolicy.encodeRestoreRequest(enabled = false, targetEngine = null),
            extraRestore = true,
            extraTargetEngine = "xray",
        )
        assertNotNull(resolved)
        assertFalse(resolved!!.enabled)
        assertNull(resolved.targetEngine)
    }

    @Test
    fun requestFileTargetWinsOverStaleTrampolineExtra() {
        val resolved = RestoreHandoffPolicy.resolveRestoreRequest(
            requestFileText = RestoreHandoffPolicy.encodeRestoreRequest(enabled = true, targetEngine = "xray"),
            extraRestore = true,
            extraTargetEngine = "mihomo",
        )
        assertNotNull(resolved)
        assertTrue(resolved!!.enabled)
        assertEquals("xray", resolved.targetEngine)
    }

    @Test
    fun missingRequestFileFallsBackToIntentExtras() {
        assertNull(RestoreHandoffPolicy.resolveRestoreRequest(null, extraRestore = false, extraTargetEngine = "xray"))
        val fromExtra = RestoreHandoffPolicy.resolveRestoreRequest(null, extraRestore = true, extraTargetEngine = " xray ")
        assertNotNull(fromExtra)
        assertTrue(fromExtra!!.enabled)
        assertEquals("xray", fromExtra.targetEngine)
    }
}
