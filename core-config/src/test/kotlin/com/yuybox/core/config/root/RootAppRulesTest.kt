package com.yuybox.core.config.root

import com.yuybox.core.model.*
import org.junit.Assert.*
import org.junit.Test

class RootAppRulesTest {
    private val settings = AppSettings(serviceMode = ServiceMode.ROOT_TUN, routeMode = RouteMode.RULE)
    private val scope = setOf(10123, 10124, 10125)
    private fun rule(value: String, invert: Boolean = false) =
        RouteRule("identity", RuleType.UID, value, outbound = OutboundRefs.BLOCK, invert = invert)
    private fun plan(allow: Boolean = true, uids: Set<Int> = scope) =
        RootUidPlan(10999, allow, uids, emptyList(), emptyMap())
    private fun specialize(rules: List<RouteRule>, p: RootUidPlan = plan(), s: AppSettings = settings) =
        RootAppRules.specialize(s, rules, p) { if (it == "example.app") 10123 else throw RootFailure(RootError.ROOT_PACKAGE_UNRESOLVED) }

    @Test fun allFiniteCaptureScopesAndInversionsPreserveTheOriginalPredicate() {
        for (mode in listOf(ServiceMode.ROOT_TUN, ServiceMode.ROOT_EBPF, ServiceMode.ROOT_TUN2SOCKS, ServiceMode.ROOT_BPF2SOCKS)) {
            for (captureMask in 1..7) for (matchMask in 0..7) for (invert in listOf(false, true)) {
                val managed = scope.filterIndexed { index, _ -> captureMask and (1 shl index) != 0 }.toSet()
                val matching = scope.filterIndexed { index, _ -> matchMask and (1 shl index) != 0 }.toSet()
                val predicate = rule((matching + 2000).joinToString(","), invert)
                val expected = managed.map { (it in matching) != invert }.toSet()
                try {
                    val specialized = specialize(listOf(predicate), plan(uids = managed), settings.copy(serviceMode = mode))
                    assertEquals(1, expected.size)
                    assertEquals(expected.single(), specialized.isNotEmpty())
                    if (specialized.isNotEmpty()) {
                        val result = specialized.single()
                        assertEquals(RuleType.INBOUND, result.type); assertEquals("tun-in", result.value)
                        assertFalse(result.invert); assertEquals(OutboundRefs.BLOCK, result.outbound)
                        assertEquals(predicate.id, result.id)
                    }
                    assertEquals(RuleType.UID, predicate.type)
                } catch (failure: RootFailure) {
                    assertEquals(setOf(false, true), expected)
                    assertEquals(RootError.ROOT_APP_RULE_UNSUPPORTED, failure.code)
                }
            }
        }
    }

    @Test fun deniedOrAlwaysBypassedIdentitiesNeverRequireUidRecovery() {
        val denied = plan(allow = false, uids = setOf(10123))
        assertTrue(specialize(listOf(rule("10123,2000,10999")), denied).isEmpty())
        val all = specialize(listOf(rule("10123,2000,10999", invert = true)), denied).single()
        assertEquals(RuleType.INBOUND, all.type); assertFalse(all.invert)
        assertTrue(specialize(listOf(rule("2000,10999")), plan(allow = false, uids = emptySet())).isEmpty())
    }

    @Test fun packagePredicatesUseCurrentPackageBindingsAndPreserveRuleOrder() {
        val before = RouteRule("domain-first", RuleType.DOMAIN, "blocked.example.com", sortOrder = -2)
        val application = RouteRule("package", RuleType.PACKAGE, "example.app", invert = false, sortOrder = -1)
        val after = RouteRule("domain-last", RuleType.DOMAIN, "allowed.example.com", sortOrder = 0)
        val result = specialize(listOf(before, application, after), plan(uids = setOf(10123)))
        assertEquals(listOf(before.id, application.id, after.id), result.map { it.id })
        assertEquals(-1, result[1].sortOrder)
        assertEquals(RuleType.INBOUND, result[1].type)
        assertTrue(specialize(listOf(application.copy(invert = true)), plan(uids = setOf(10123))).isEmpty())
    }

    @Test fun actualIdentityDependenceIncludesOnlySafeSourceLocationInDiagnostic() {
        val rules = listOf(RouteRule("disabled", RuleType.PACKAGE, "private.package", enabled = false), rule("10123"))
        try { specialize(rules); fail() } catch (failure: RootFailure) {
            assertEquals(RootError.ROOT_APP_RULE_UNSUPPORTED, failure.code)
            assertEquals(1, failure.ruleIndex); assertEquals(RuleType.UID, failure.ruleType)
            assertEquals("rule_index=1 type=UID reason=captured_uid_identity_unavailable", failure.appRuleDiagnostic)
            assertFalse(failure.message.orEmpty().contains("10123"))
            assertFalse(failure.appRuleDiagnostic.orEmpty().contains("private.package"))
        }
    }

    @Test fun inactiveRulesNeverResolvePackagesOrActivateChannels() {
        val disabled = RouteRule("disabled", RuleType.PACKAGE, "missing.package", enabled = false)
        assertEquals(listOf(disabled), specialize(listOf(disabled)))
        for (routeMode in listOf(RouteMode.GLOBAL, RouteMode.DIRECT)) {
            assertTrue(specialize(listOf(disabled.copy(enabled = true)), s = settings.copy(routeMode = routeMode)).isEmpty())
        }
    }

    @Test fun missingAndMalformedActiveRulesRemainExplicitFailures() {
        for (bad in listOf(rule(""), rule("not-a-uid"), RouteRule("missing", RuleType.PACKAGE, "missing.package"))) {
            try { specialize(listOf(bad)); fail() } catch (failure: RootFailure) {
                assertEquals(RootError.ROOT_PACKAGE_UNRESOLVED, failure.code)
            }
        }
    }
}
