package com.yuybox.app.service

import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.TunRequest
import com.yuybox.app.engine.withIpv6Capture
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.app.engine.normalizePerAppPackages
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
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
    fun disabledCapturesIpv6EvenIfNativeOptionsSupplyNoV6Address() {
        val request = TunRequest(
            dnsServers = listOf("172.19.0.2", "fdfe:dcba:9876::2"),
            ipv6ExcludeRoutes = listOf(Cidr("fc00::", 7)),
        ).withIpv6Capture(Ipv6Mode.DISABLED)
        assertEquals(listOf(Cidr("fdfe:dcba:9876::1", 126)), request.ipv6Addresses)
        assertEquals(listOf(Cidr("::", 0)), request.ipv6Routes)
        assertTrue(request.ipv6ExcludeRoutes.isEmpty())
        assertEquals(listOf("172.19.0.2"), request.dnsServers)
    }

    @Test
    fun excludeRouteMustNotBeSilentlyIgnoredOnOldAndroid() {
        VpnTunPolicy.requireExcludeSupport(32, TunRequest())
        for (request in listOf(
            TunRequest(ipv4ExcludeRoutes = listOf(Cidr("10.0.0.0", 8))),
            TunRequest(ipv6ExcludeRoutes = listOf(Cidr("fe80::", 10))),
        )) {
            val failure = runCatching { VpnTunPolicy.requireExcludeSupport(32, request) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("Android 13"))
            VpnTunPolicy.requireExcludeSupport(33, request)
            assertTrue(runCatching { VpnTunPolicy.requireExcludeSupport(33, request.copy(autoRoute = false)) }.isFailure)
        }
    }

    @Test
    fun xrayDirectNeverRevivesDisabledSelectionsInEitherMode() {
        for (mode in PerAppVpnMode.values()) {
            val stored = AppSettings(
                perAppVpnEnabled = false, perAppVpnMode = mode, perAppVpnPackages = listOf("com.old"),
            )
            val extra = listOf(" com.new ", "", "com.new")
            val result = VpnTunPolicy.mergeXrayDirect(stored, KernelEngine.XRAY, extra)
            assertTrue(result.perAppVpnEnabled)
            assertEquals(PerAppVpnMode.DENYLIST, result.perAppVpnMode)
            assertEquals(listOf("com.new"), result.perAppVpnPackages)
            assertEquals(stored, VpnTunPolicy.mergeXrayDirect(stored, KernelEngine.XRAY, listOf(" ")))
            assertEquals(stored, VpnTunPolicy.mergeXrayDirect(stored, KernelEngine.MIHOMO, extra))
            val active = stored.copy(perAppVpnEnabled = true)
            val merged = VpnTunPolicy.mergeXrayDirect(active, KernelEngine.XRAY, extra)
            if (mode == PerAppVpnMode.DENYLIST) {
                assertEquals(listOf("com.new", "com.old"), merged.perAppVpnPackages)
            } else {
                assertEquals(active, merged)
            }
        }
    }

    @Test
    fun openTunRejectsEmptyAllowlistEvenWhenPreflightWasSkipped() {
        val self = "com.yuybox.app"
        for (packages in listOf(emptyList(), listOf(" "), listOf(" $self "))) {
            val settings = AppSettings(
                perAppVpnEnabled = true, perAppVpnMode = PerAppVpnMode.ALLOWLIST, perAppVpnPackages = packages,
            )
            val policy = checkNotNull(PerAppPolicy.from(settings))
            val error = runCatching { VpnTunPolicy.checkedPackages(policy, self) }.exceptionOrNull()
            assertTrue(error is IllegalStateException && error.message.orEmpty().contains("白名单"))
            assertEquals(null, PerAppPolicy.from(settings.copy(perAppVpnEnabled = false)))
        }
        assertEquals(listOf("com.example.app"), VpnTunPolicy.checkedPackages(allow, self))
        assertTrue(VpnTunPolicy.checkedPackages(deny.copy(packages = emptyList()), self).isEmpty())
    }

    @Test
    fun denylistFailureWarnsAboutTrafficStillEnteringVpn() {
        val warning = checkNotNull(VpnTunPolicy.denylistWarning(listOf("com.missing")))
        assertTrue(warning.contains("未能排除") && warning.contains("仍走 VPN") && warning.contains("com.missing"))
        assertEquals(null, VpnTunPolicy.denylistWarning(emptyList()))
    }

    @Test
    fun dnsRequiresOneSuccessButAttemptsAllServersUnlessDisabled() {
        val servers = listOf("192.0.2.1", "2001:db8::1")
        VpnTunPolicy.applyDnsServers(false, servers) { error("disabled DNS must not call Builder") }
        for (candidates in listOf(emptyList(), servers)) {
            val failure = runCatching { VpnTunPolicy.applyDnsServers(true, candidates) { false } }.exceptionOrNull()
            assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("DNS"))
        }
        for (valid in servers) {
            val attempts = mutableListOf<String>()
            VpnTunPolicy.applyDnsServers(true, servers) { attempts += it; it == valid }
            assertEquals(servers, attempts)
        }
    }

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
