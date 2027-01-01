package com.yuybox.core.config.root

import com.yuybox.core.model.*
import org.junit.Assert.*
import org.junit.Test

class RootUidPlanTest {
    private val settings = AppSettings(serviceMode = ServiceMode.ROOT_TPROXY, routeMode = RouteMode.RULE)
    private fun plan(s: AppSettings = settings, rules: List<RouteRule> = emptyList(), shared: Boolean = false) = RootUidPlan.resolve(
        s, rules, 10999, { if (it == "example.app") 10123 else null },
        { if (it == 10123) if (shared) listOf("example.app", "example.shared") else listOf("example.app") else emptyList() },
    )
    private fun rule(type: RuleType, value: String, invert: Boolean = false) = RouteRule("r", type, value, invert = invert)
    @Test fun packageWithoutProcessAndMultiUserUid() {
        val p = plan(rules = listOf(rule(RuleType.PACKAGE, "example.app"), rule(RuleType.UID, "110123")))
        assertEquals(listOf(10123, 110123), p.channelUids)
        assertEquals(10123, p.packageUids["example.app"])
        assertEquals(listOf(12380, 12381, 12382), p.ports)
        assertFalse(p.captures(0)); assertFalse(p.captures(10999)); assertFalse(p.captures(2000))
        assertTrue(p.captures(110123))
    }
    @Test fun allowDenyScopeAndInvertedRule() {
        val allow = settings.copy(perAppVpnEnabled = true, perAppVpnMode = PerAppVpnMode.ALLOWLIST, perAppVpnPackages = listOf("example.app"))
        assertTrue(plan(allow).captures(10123)); assertFalse(plan(allow).captures(10124))
        val deny = allow.copy(perAppVpnMode = PerAppVpnMode.DENYLIST)
        assertFalse(plan(deny).captures(10123)); assertTrue(plan(deny).captures(10124))
        assertCode(RootError.ROOT_UID_EXCLUDED) { plan(deny, listOf(rule(RuleType.PACKAGE, "example.app"))) }
        assertEquals(listOf(10123), plan(deny, listOf(rule(RuleType.PACKAGE, "example.app", true))).channelUids)
    }
    @Test fun ambiguousUninstalledExcludedAndEmptyFailExplicitly() {
        assertCode(RootError.ROOT_PACKAGE_AMBIGUOUS) { plan(rules = listOf(rule(RuleType.PACKAGE, "example.app")), shared = true) }
        assertCode(RootError.ROOT_PACKAGE_UNRESOLVED) { plan(rules = listOf(rule(RuleType.PACKAGE, "missing.app"))) }
        assertCode(RootError.ROOT_UID_EXCLUDED) { plan(rules = listOf(rule(RuleType.UID, "2000"))) }
        assertCode(RootError.ROOT_EMPTY_ALLOWLIST) { plan(settings.copy(perAppVpnEnabled = true, perAppVpnMode = PerAppVpnMode.ALLOWLIST)) }
        // UID is explicit intent even when the UID has multiple package owners.
        assertEquals(listOf(10123), plan(rules = listOf(rule(RuleType.UID, "10123")), shared = true).channelUids)
    }
    @Test fun maximumUidChannelsCannotOverlapTheIndependentDnsListener() {
        val values = (10000 until 10000 + RootPolicy.MAX_UIDS).joinToString(",")
        val maximum = plan(rules = listOf(rule(RuleType.UID, values)))
        assertEquals(RootPolicy.MAX_UIDS + 1, maximum.ports.size)
        assertTrue(maximum.ports.last() < RootPolicy.DNS_PORT)
        assertCode(RootError.ROOT_TOO_MANY_UIDS) {
            plan(rules = listOf(rule(RuleType.UID, "$values,110000")))
        }
    }
    @Test fun tunAndBridgeModesSpecializeConstantIdentityRulesAndKeepCaptureScope() {
        for (mode in listOf(ServiceMode.ROOT_TUN, ServiceMode.ROOT_EBPF, ServiceMode.ROOT_TUN2SOCKS, ServiceMode.ROOT_BPF2SOCKS)) {
            val s = settings.copy(serviceMode = mode, perAppVpnEnabled = true,
                perAppVpnMode = PerAppVpnMode.ALLOWLIST, perAppVpnPackages = listOf("example.app"))
            assertTrue(plan(s).captures(10123))
            assertFalse(plan(s).captures(10124))
            for (type in listOf(RuleType.PACKAGE, RuleType.UID)) {
                val identity = rule(type, if (type == RuleType.PACKAGE) "example.app" else "10123")
                // Every captured connection has this identity, so no lookup is needed.
                assertTrue(plan(s, listOf(identity)).channelUids.isEmpty())
                assertCode(RootError.ROOT_APP_RULE_UNSUPPORTED) {
                    plan(s.copy(perAppVpnEnabled = false), listOf(identity))
                }
            }
            val inactive = listOf(rule(RuleType.PACKAGE, "missing.app"))
            assertTrue(plan(s.copy(routeMode = RouteMode.GLOBAL), inactive).channelUids.isEmpty())
            assertTrue(plan(s.copy(routeMode = RouteMode.DIRECT), inactive).channelUids.isEmpty())
            val disabled = listOf(rule(RuleType.PACKAGE, "missing.app").copy(enabled = false),
                rule(RuleType.UID, "invalid").copy(enabled = false))
            val disabledPlan = plan(s, disabled)
            assertTrue(disabledPlan.channelUids.isEmpty())
            assertEquals(setOf(10123), disabledPlan.scopeUids)
        }
    }
    private fun assertCode(code: RootError, block: () -> Unit) {
        try { block(); fail() } catch (e: RootFailure) { assertEquals(code, e.code) }
    }
}
