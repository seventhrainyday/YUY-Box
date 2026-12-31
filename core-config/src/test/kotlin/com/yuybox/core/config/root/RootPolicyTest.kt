package com.yuybox.core.config.root

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import org.junit.Assert.*
import org.junit.Test

class RootPolicyTest {
    private val settings = AppSettings(ipv6Mode = Ipv6Mode.DISABLED).let { it.copy(dns = it.dns.copy(fakeIp = false)) }
    @Test fun explicitUnsupportedCombinations() {
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            assertCode(RootError.ROOT_ENGINE_UNSUPPORTED) { RootPolicy.validate(settings, engine) }
        }
        for (ipv6 in Ipv6Mode.entries.filter { it != Ipv6Mode.DISABLED }) {
            assertCode(RootError.ROOT_IPV6_UNSUPPORTED) { RootPolicy.validate(settings.copy(ipv6Mode = ipv6), KernelEngine.SING_BOX) }
        }
        assertCode(RootError.ROOT_FAKEIP_UNSUPPORTED) { RootPolicy.validate(settings.copy(dns = settings.dns.copy(fakeIp = true)), KernelEngine.SING_BOX) }
        assertCode(RootError.ROOT_COMBINATION_UNSUPPORTED) { RootPolicy.validate(settings.copy(localMixedEnabled = true), KernelEngine.SING_BOX) }
        RootPolicy.validate(settings, KernelEngine.SING_BOX)
        assertEquals(com.yuybox.core.model.ServiceMode.VPN, AppSettings().serviceMode)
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
