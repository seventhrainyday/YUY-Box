package com.yuybox.core.config.root

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.ServiceMode
import org.junit.Assert.*
import org.junit.Test

class RootPolicyTest {
    private val settings = AppSettings(serviceMode = ServiceMode.ROOT_TPROXY, ipv6Mode = Ipv6Mode.DISABLED)
        .let { it.copy(dns = it.dns.copy(fakeIp = false)) }
    @Test fun explicitUnsupportedCombinations() {
        for (mode in ServiceMode.entries.filter { it.isRoot }) for (engine in KernelEngine.entries) {
            if (mode == ServiceMode.ROOT_EBPF && engine == KernelEngine.XRAY) {
                assertCode(RootError.ROOT_ENGINE_UNSUPPORTED) { RootPolicy.validate(settings.copy(serviceMode = mode), engine) }
            } else RootPolicy.validate(settings.copy(serviceMode = mode), engine)
        }
        for (ipv6 in Ipv6Mode.entries.filter { it != Ipv6Mode.DISABLED }) {
            assertCode(RootError.ROOT_IPV6_UNSUPPORTED) { RootPolicy.validate(settings.copy(ipv6Mode = ipv6), KernelEngine.SING_BOX) }
        }
        assertCode(RootError.ROOT_FAKEIP_UNSUPPORTED) { RootPolicy.validate(settings.copy(dns = settings.dns.copy(fakeIp = true)), KernelEngine.SING_BOX) }
        assertCode(RootError.ROOT_COMBINATION_UNSUPPORTED) { RootPolicy.validate(settings.copy(localMixedEnabled = true), KernelEngine.SING_BOX) }
        RootPolicy.validate(settings, KernelEngine.SING_BOX)
        assertCode(RootError.ROOT_MODE_UNSUPPORTED) { RootPolicy.validate(settings.copy(serviceMode = ServiceMode.VPN), KernelEngine.SING_BOX) }
        assertEquals(ServiceMode.VPN, AppSettings().serviceMode)
    }
    @Test fun rootSessionUsesAnIsolatedCopyOfUserPreferences() {
        val preferences = AppSettings(serviceMode = ServiceMode.ROOT_TUN, ipv6Mode = Ipv6Mode.PROXY_ONLY,
            localMixedEnabled = true, lanShareEnabled = true).let {
            it.copy(dns = it.dns.copy(fakeIp = true, strategy = IpStrategy.IPV6_ONLY))
        }
        val session = RootPolicy.sessionSettings(preferences)
        assertEquals(ServiceMode.ROOT_TUN, session.serviceMode)
        assertEquals(Ipv6Mode.DISABLED, session.ipv6Mode)
        assertEquals(IpStrategy.IPV4_ONLY, session.dns.strategy)
        assertFalse(session.dns.fakeIp); assertFalse(session.localMixedEnabled); assertFalse(session.lanShareEnabled)
        assertEquals(Ipv6Mode.PROXY_ONLY, preferences.ipv6Mode)
        assertEquals(IpStrategy.IPV6_ONLY, preferences.dns.strategy)
        assertTrue(preferences.dns.fakeIp); assertTrue(preferences.localMixedEnabled); assertTrue(preferences.lanShareEnabled)
        assertEquals(ServiceMode.ROOT_TPROXY, RootPolicy.sessionSettings(preferences.copy(serviceMode = ServiceMode.PROXY_ONLY)).serviceMode)
    }
    @Test fun bridgeAndNativeTunSelectionIsExplicit() {
        for (engine in KernelEngine.entries) {
            assertTrue(RootPolicy.usesBridge(ServiceMode.ROOT_TUN2SOCKS, engine))
            assertTrue(RootPolicy.usesBridge(ServiceMode.ROOT_BPF2SOCKS, engine))
            assertEquals(engine == KernelEngine.XRAY, RootPolicy.usesBridge(ServiceMode.ROOT_TUN, engine))
            assertEquals(engine != KernelEngine.XRAY, RootPolicy.usesNativeTun(ServiceMode.ROOT_TUN, engine))
            assertFalse(RootPolicy.usesBridge(ServiceMode.ROOT_TPROXY, engine))
            assertTrue(RootPolicy.preservesUid(ServiceMode.ROOT_TPROXY, engine))
            assertTrue(RootPolicy.preservesUid(ServiceMode.ROOT_REDIRECT, engine))
            assertFalse(RootPolicy.preservesUid(ServiceMode.ROOT_TUN, engine))
            assertEquals(if (engine == KernelEngine.MIHOMO) "yaml" else "json", RootPolicy.extension(engine))
        }
    }
    @Test fun shellArgumentsRemainLiteral() {
        assertEquals("'a'\"'\"'b'", RootQuote.word("a'b"))
        assertEquals("'\$(id); touch example'", RootQuote.word("\$(id); touch example"))
        for (value in listOf("a\nb", "a\rb", "a\u0000b")) {
            try { RootQuote.word(value); fail() } catch (_: IllegalArgumentException) { }
        }
    }
    private fun assertCode(code: RootError, block: () -> Unit) {
        try { block(); fail("expected " + code) } catch (failure: RootFailure) { assertEquals(code, failure.code) }
    }
}
