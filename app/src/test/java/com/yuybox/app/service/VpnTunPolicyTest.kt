package com.yuybox.app.service

import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.core.model.PerAppVpnMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnTunPolicyTest {
    private val allow = PerAppPolicy(PerAppVpnMode.ALLOWLIST, listOf("com.example.app"))
    private val deny = PerAppPolicy(PerAppVpnMode.DENYLIST, listOf("com.example.app"))

    @Test
    fun singBoxIncludedInAllModes() {
        assertEquals(SelfVpnPolicy.INCLUDED, VpnTunPolicy.selfPolicy(allow, excludeSelf = false))
        assertEquals(SelfVpnPolicy.INCLUDED, VpnTunPolicy.selfPolicy(deny, excludeSelf = false))
        assertEquals(SelfVpnPolicy.INCLUDED, VpnTunPolicy.selfPolicy(null, excludeSelf = false))
    }

    @Test
    fun allowlistWithExcludeSelfDoesNotMixAllowedAndDisallowed() {
        assertEquals(SelfVpnPolicy.EXCLUDED_BY_ALLOWLIST, VpnTunPolicy.selfPolicy(allow, excludeSelf = true))
        var called = false
        VpnTunPolicy.applyExplicitDisallow(SelfVpnPolicy.EXCLUDED_BY_ALLOWLIST, "com.yuybox.app") { called = true }
        assertFalse("ALLOWLIST 下不能再调用 addDisallowedApplication(自身)", called)
    }

    @Test
    fun denylistOrNoPerAppWithExcludeSelfExplicitlyDisallowsSelf() {
        assertEquals(SelfVpnPolicy.DISALLOWED_EXPLICITLY, VpnTunPolicy.selfPolicy(deny, excludeSelf = true))
        assertEquals(SelfVpnPolicy.DISALLOWED_EXPLICITLY, VpnTunPolicy.selfPolicy(null, excludeSelf = true))
        val added = ArrayList<String>()
        VpnTunPolicy.applyExplicitDisallow(SelfVpnPolicy.DISALLOWED_EXPLICITLY, "com.yuybox.app") { added += it }
        assertEquals(listOf("com.yuybox.app"), added)
    }

    @Test
    fun disallowFailureAbortsWithIllegalState() {
        val thrown = runCatching {
            VpnTunPolicy.applyExplicitDisallow(SelfVpnPolicy.DISALLOWED_EXPLICITLY, "com.yuybox.app") {
                throw SecurityException("denied")
            }
        }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertTrue(thrown!!.message.orEmpty().contains("回环"))
    }
}
