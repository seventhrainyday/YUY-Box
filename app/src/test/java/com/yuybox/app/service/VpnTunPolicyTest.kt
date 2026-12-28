package com.yuybox.app.service

import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.normalizePerAppPackages
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.ServiceMode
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

    @Test
    fun allowlistEmptyIsRejectedButDenylistEmptyIsAllowed() {
        val base = AppSettings(serviceMode = ServiceMode.VPN, perAppVpnEnabled = true)
        val emptyAllow = base.copy(perAppVpnMode = PerAppVpnMode.ALLOWLIST, perAppVpnPackages = listOf("  ", ""))
        assertTrue(
            "ALLOWLIST 空列表 ≠ 全部应用，必须明确阻止连接",
            VpnTunPolicy.validationError(emptyAllow)?.contains("空列表") == true,
        )
        val filledAllow = emptyAllow.copy(perAppVpnPackages = listOf(" com.example.app "))
        assertEquals(null, VpnTunPolicy.validationError(filledAllow))
        val emptyDeny = base.copy(perAppVpnMode = PerAppVpnMode.DENYLIST, perAppVpnPackages = emptyList())
        assertEquals(null, VpnTunPolicy.validationError(emptyDeny))
        // 非 VPN 模式/关闭分应用不校验
        assertEquals(null, VpnTunPolicy.validationError(emptyAllow.copy(serviceMode = ServiceMode.PROXY_ONLY)))
        assertEquals(null, VpnTunPolicy.validationError(emptyAllow.copy(perAppVpnEnabled = false)))
    }

    @Test
    fun perAppPackagesNormalizedTrimDistinctSorted() {
        assertEquals(
            listOf("com.a", "com.b"),
            normalizePerAppPackages(listOf(" com.b ", "com.a", "", "com.a", "  ")),
        )
    }
}
