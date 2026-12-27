package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun failedStatusIsBoundedAndRecognizable() {
        val status = RestoreHandoffPolicy.failedStatus("x".repeat(500))
        assertTrue(status.startsWith(RestoreHandoffPolicy.STATUS_FAILED))
        assertTrue(status.length < 180)
    }
}
