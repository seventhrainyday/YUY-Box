package com.yuybox.app.service

import android.content.Intent
import android.net.VpnService
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuardVpnBindingTest {
    @Test fun onlyTheSystemVpnActionExposesTheFrameworkRevokeCallback() {
        val guard = GuardVpnService()
        assertNotNull(guard.onBind(Intent(VpnService.SERVICE_INTERFACE)))
        assertNull(guard.onBind(Intent(GuardVpnService.ACTION_START)))
        assertNull(guard.onBind(Intent(GuardVpnService.ACTION_STOP)))
    }
}
