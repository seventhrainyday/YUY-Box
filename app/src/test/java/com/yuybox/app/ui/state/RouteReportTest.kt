package com.yuybox.app.ui.state

import com.yuybox.app.test.RouteProbeIssue
import com.yuybox.app.test.RouteProbeLevel
import com.yuybox.app.test.RouteProbeSample
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingMatch
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteReportTest {
    private val app = RouteRule("app", RuleType.PACKAGE, "com.example.fixture", sortOrder = 2)
    private val installed = mapOf(app.value to 10567)

    @Test fun missingChangedAndUnconfirmedPackagesCannotAppearAsVerified() {
        val rules = listOf(app, app.copy(id = "disabled", enabled = false, sortOrder = 1))
        fun check(current: Map<String, Int>, previous: Map<String, Int>) =
            checkPackageBindings(rules, current, previous).single().also {
                assertEquals(2, it.number)
                assertEquals(RouteFix.APP, it.fix)
                assertFalse(it.reason.contains(app.value))
            }
        assertEquals(RouteProbeLevel.FAILED, check(emptyMap(), installed).level)
        val changed = check(mapOf(app.value to 10568), installed)
        assertEquals(RouteProbeLevel.FAILED, changed.level)
        assertTrue(changed.reason.contains("UID"))
        assertEquals(RouteProbeLevel.WARNING, check(installed, emptyMap()).level)
        assertEquals(RouteProbeLevel.PASS, check(installed, installed).level)
        assertEquals(RouteProbeLevel.FAILED, checkPackageBindings(listOf(app.copy(value = "")), installed, installed).single().level)
    }

    @Test fun unknownAndFutureDatesAreNotFresh() {
        val today = LocalDate.of(2026, 12, 30)
        assertEquals(true, staleGeo("2026-12-22", today))
        assertEquals(false, staleGeo("2026-12-23", today))
        assertNull(staleGeo("2026-12-31", today))
        assertNull(staleGeo("unknown", today))
        assertNull(staleGeo(null, today))
    }

    @Test fun geoSiteAttributesNeedActualRecordsAndGeoIpCodesAreLiteral() {
        val required = setOf("geosite-media@cn", "geosite-media@!cn", "geoip-cn", "geoip-cn@other")
        val available = setOf("geosite-media", "geoip-cn")
        val matches = setOf("geosite-media@cn", "geoip-cn")
        assertEquals(setOf("geosite-media@!cn", "geoip-cn@other"),
            missingDatTags(required, available, matches, hasDomains = true, hasIps = true))
        assertEquals(setOf("geoip-cn@other"), missingDatTags(required, available, emptySet(), false, false))
        assertEquals(required, missingDatTags(required, emptySet(), matches, true, true))
    }

    @Test fun bothFormatsReportMissingAndUncertainDataIndependently() {
        for (format in listOf(RouteFix.SRS, RouteFix.GEO)) {
            val tag = "geosite-youtube"
            fun check(missing: Boolean, stale: Boolean?, match: Boolean?) = checkRouteData(
                format, 1, if (missing) setOf(tag) else emptySet(), stale, mapOf(tag to mapOf("example.com" to match)),
            ).also { assertEquals(format, it.fix) }.level
            assertEquals(RouteProbeLevel.FAILED, check(true, true, null))
            assertEquals(RouteProbeLevel.WARNING, check(false, null, false))
            assertEquals(RouteProbeLevel.WARNING, check(false, true, true))
            assertEquals(RouteProbeLevel.WARNING, check(false, false, null))
            assertEquals(RouteProbeLevel.PASS, check(false, false, false))
        }
    }

    @Test fun reportAllowsOnlyFixedLabelsWithoutHostNamesRulesNodeIdentifiersIpsOrRawFailures() {
        val outbound = OutboundRefs.profile("private-node")
        val matches = KernelEngine.entries.map {
            RoutingMatch(it, 2, app.copy(name = "private-name"), RoutingCategory.E_HENTAI,
                outbound, "private-reason", "private-tag")
        }
        val exported = RouteReport(KernelEngine.XRAY, simulations = listOf(RouteSimulation("private.example", matches)),
            checks = listOf(RouteCheck(CheckKind.PROBE, RouteProbeLevel.FAILED, "private-reason 10567", RouteFix.LOGS,
                2, RouteProbeSample.EXIT, "192.0.2.10", matches.first(), actualOutbound = "private-observed-node"))).export()
        for (hidden in listOf("private", app.value, "10567", "192.0.2.10", RouteProbeSample.EXIT.host, RoutingCategory.E_HENTAI.label)) {
            assertFalse(hidden, hidden in exported)
        }
        assertTrue("一致" in exported && "xray · 2 · PACKAGE · 代理" in exported)
        assertTrue("FAILED" in exported && "查看日志" in exported)
    }

    @Test fun observedNamesComeOnlyFromTheMeasuredTagAndNeverGuessGroupMembers() {
        val profiles = mapOf("p_expected" to "Expected fixture", "p_actual" to "Observed fixture")
        val groups = mapOf("g_pool" to "Fixture pool", "p_actual" to "Collapsed selector")
        assertEquals("节点 · Observed fixture", probeOutboundLabel(setOf("p_actual"), profiles, groups))
        assertEquals("分组 · Fixture pool（成员未确认）", probeOutboundLabel(setOf("g_pool"), profiles, groups))
        for (tags in listOf(emptySet(), setOf("p_unknown"), setOf("***"), setOf(""),
            setOf("p_actual", "p_expected"))) {
            assertEquals("未确认", probeOutboundLabel(tags, profiles, groups))
        }
        for (tag in listOf("direct", "DIRECT", "direct-lan")) {
            assertEquals("直连", probeOutboundLabel(setOf(tag), profiles, groups))
        }
        for (tag in listOf("block", "REJECT", "REJECT-DROP")) {
            assertEquals("拦截", probeOutboundLabel(setOf(tag), profiles, groups))
        }
    }

    @Test fun reportsDescribeTheProbeBoundaryAndOnlyFixedErrorLabels() {
        val report = RouteReport(KernelEngine.MIHOMO)
        assertFalse(report.hasProbes)
        assertFalse(PROBE_SCOPE in report.export())
        val verified = report.copy(checks = RouteProbeIssue.entries.map {
            RouteCheck(CheckKind.PROBE, RouteProbeLevel.WARNING, "private-challenge", RouteFix.CONNECT, probeIssue = it)
        })
        assertTrue(verified.hasProbes)
        val text = verified.export()
        assertEquals(1, text.lines().count { it == PROBE_SCOPE })
        for (term in listOf("mixed-in", "TUN", "INBOUND", "PACKAGE", "UID")) assertTrue(term in PROBE_SCOPE)
        for (issue in RouteProbeIssue.entries) assertTrue(issue.label in text)
        assertFalse("private-challenge" in text)
    }
}
