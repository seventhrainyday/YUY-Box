package com.yuybox.app.service

import com.yuybox.core.model.ServiceMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1.0.11 #5：恢复旧会话（旧引擎/旧配置）无 TUN 时绝不能报告已连接。 */
class RestoredSessionTunPolicyTest {
    @Test
    fun vpnRestoreWithoutTunMustNotReportConnected() {
        assertFalse(RestoredSessionTunPolicy.restoreEstablished(ServiceMode.VPN, hasTun = false))
        assertTrue(RestoredSessionTunPolicy.restoreEstablished(ServiceMode.VPN, hasTun = true))
    }

    @Test
    fun nonVpnRestoreDoesNotNeedTun() {
        assertTrue(RestoredSessionTunPolicy.restoreEstablished(ServiceMode.PROXY_ONLY, hasTun = false))
        assertTrue(RestoredSessionTunPolicy.restoreEstablished(ServiceMode.PROXY_ONLY, hasTun = true))
    }
}
