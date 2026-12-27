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
        assertTrue(RestoreHandoffPolicy.shouldWaitForServiceAck(null, 0, 50))
        assertTrue(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_REQUESTED, 49, 50))
        assertFalse(
            "服务确认收到 ACTION_START（starting）后立即拉起 UI，不再等终态",
            RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_STARTING, 0, 50),
        )
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_STARTED, 0, 50))
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.failedStatus("no-tun"), 0, 50))
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(null, 50, 50))
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_REQUESTED, 50, 50))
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
    fun uiAutoConnectSkippedOnlyAfterExplicitRestoreFailure() {
        assertTrue(
            "自动恢复已失败时 UI 不能再自动重复 startEngine（保持守卫阻断与失败通知）",
            RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.failedStatus("target-mismatch")),
        )
        assertFalse(RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.STATUS_STARTED))
        assertFalse(RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.STATUS_STARTING))
        assertFalse(RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.STATUS_REQUESTED))
        assertFalse("无 auto-restore 记录时仍允许 UI 兜底恢复", RestoreHandoffPolicy.shouldSkipUiAutoConnect(null))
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
