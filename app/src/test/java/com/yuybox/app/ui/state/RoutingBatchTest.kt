package com.yuybox.app.ui.state

import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.config.TemplatePlacement
import com.yuybox.core.config.planRoutingRules
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.Subscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingBatchTest {
    private val primary = ProxyProfile("primary", Protocols.VLESS, "Primary", "example.com", 443, subscriptionId = "sub")
    private val peer = primary.copy(id = "peer")
    private val ui = UiState(settings = AppSettings(selectedProfileId = primary.id), profiles = listOf(primary, peer))
    private val auto = ProxyGroup("auto", "Automatic", type = GroupType.URL_TEST)

    private fun preview(
        source: UiState, template: RoutingTemplate, proxy: String = OutboundRefs.PROXY,
        placement: TemplatePlacement = TemplatePlacement.APPEND,
    ): RoutingBatch = RoutingBatch.preview(source, planRoutingRules(source.rules, template, proxy = proxy, placement = placement))

    @Test fun failoverNeedsHealthChecksAndUsableSameEngineCandidates() {
        fun problem(source: UiState) = preview(source, RoutingTemplate.FAILOVER).policyError()
        assertNull(problem(ui))
        assertNotNull(problem(ui.copy(settings = ui.settings.copy(nodeHealthCheckEnabled = false))))
        assertNotNull(problem(ui.copy(profiles = listOf(primary))))
        assertNotNull(problem(ui.copy(profiles = listOf(primary, peer.copy(engineOverride = KernelEngine.XRAY)))))
        assertNotNull(problem(ui.copy(profiles = listOf(primary, peer.copy(subscriptionId = "other")))))
        assertNotNull(problem(ui.copy(profiles = listOf(primary, peer.copy(enabled = false)))))
        assertNotNull(problem(ui.copy(groups = listOf(auto), profiles = listOf(primary.copy(groupId = auto.id), peer))))
        val xray = ui.settings.copy(defaultEngine = KernelEngine.XRAY)
        assertNull(problem(ui.copy(settings = xray.copy(localMixedEnabled = false))))
        val blocked = RouteRule("blocked", RuleType.DOMAIN, "www.gstatic.com", outbound = OutboundRefs.BLOCK)
        assertNull(problem(ui.copy(settings = xray, rules = listOf(blocked))))
        for (bad in listOf("http://example.org/", "https://example.org:8443/", "https://name@example.org/")) {
            assertNotNull(problem(ui.copy(settings = xray.copy(testUrl = bad))))
        }
        assertNull(problem(ui.copy(settings = xray.copy(localMixedEnabled = true))))
    }

    @Test fun autoModeUsesTheActualGroupAndManualModePinsTheSelectedProfileIncludingUnmatchedTraffic() {
        val grouped = ui.copy(groups = listOf(auto), profiles = listOf(primary, peer.copy(groupId = auto.id)))
        assertNotNull(preview(grouped, RoutingTemplate.MULTI).policyError())
        for (target in listOf(OutboundRefs.group(auto.id), OutboundRefs.profile(peer.id))) {
            val change = preview(grouped, RoutingTemplate.MULTI, proxy = target)
            assertNull(change.policyError())
            assertEquals(RuleType.PORT, change.after.last().type)
            assertEquals(target, change.after.last().outbound)
            assertTrue(change.after.filter { it.outbound != OutboundRefs.DIRECT }.all { it.outbound == target })
        }
    }

    @Test fun noProbeTemplateCannotClaimSuccessWithHealthChecksOrReferencedAutoTests() {
        assertNotNull(preview(ui, RoutingTemplate.NO_TEST).policyError())
        assertNull(preview(ui, RoutingTemplate.NO_AUTO).policyError())
        val off = ui.copy(settings = ui.settings.copy(nodeHealthCheckEnabled = false), groups = listOf(auto))
        assertNull(preview(off, RoutingTemplate.NO_TEST).policyError())
        val existing = RouteRule("other", RuleType.DOMAIN, "example.org", outbound = OutboundRefs.group(auto.id))
        assertNotNull(preview(off.copy(rules = listOf(existing)), RoutingTemplate.NO_TEST).policyError())
        assertNotNull(preview(off.copy(profiles = listOf(primary.copy(groupId = auto.id))), RoutingTemplate.NO_AUTO).policyError())
    }

    @Test fun singBoxNoProbeTemplatesDetectAutomaticChainHopsWithoutMisreadingNodeReferences() {
        fun chain(hop: String) = ui.copy(
            settings = ui.settings.copy(nodeHealthCheckEnabled = false),
            groups = listOf(auto, ProxyGroup("chain", "Chain", GroupType.CHAIN, members = listOf(hop, primary.id))),
            profiles = listOf(primary, peer.copy(groupId = auto.id)),
        )
        for (template in listOf(RoutingTemplate.NO_AUTO, RoutingTemplate.NO_TEST)) {
            assertNotNull(preview(chain(auto.id), template).policyError())
            assertNotNull(preview(chain(OutboundRefs.group(auto.id)), template).policyError())
            assertNull(preview(chain(OutboundRefs.profile(peer.id)), template).policyError())
            val collision = chain(auto.id).copy(profiles = listOf(primary, peer.copy(id = auto.id)))
            assertNull(preview(collision, template).policyError())
        }
    }

    @Test fun previewIncludesRetainedRoutingDnsAndBypassDependenciesInTheActiveFormatOnly() {
        val retained = RouteRule("kept", RuleType.GEOSITE, "google@cn, apple")
        val removed = RouteRule("off", RuleType.GEOIP, "jp", enabled = false)
        val dns = ui.settings.dns.copy(rules = listOf(DnsRule("dns", DnsRuleType.GEOSITE, "github")))
        for (engine in KernelEngine.entries) {
            val source = ui.copy(
                settings = ui.settings.copy(defaultEngine = engine, bypassCn = true, dns = dns),
                rules = listOf(retained, removed),
            )
            val batch = preview(source, RoutingTemplate.GFW)
            val added = setOf("geosite-gfw")
            val common = added + setOf("geosite-cn", "geoip-cn", "geosite-github", "geosite-apple")
            if (engine == KernelEngine.SING_BOX) {
                assertEquals(common + "geosite-google@cn", batch.requiredSrs)
                assertEquals(added, batch.requiredGeo)
            } else {
                assertEquals(common + "geosite-google", batch.requiredGeo)
                assertEquals(added, batch.requiredSrs)
            }
            val replace = preview(source, RoutingTemplate.GFW, placement = TemplatePlacement.REPLACE_NON_APP)
            assertEquals(common - "geosite-apple", replace.requiredSrs + replace.requiredGeo)
            val undo = RoutingBatch.undo(source, listOf(retained))
            assertTrue(undo.requiredGeo.isEmpty() && undo.requiredSrs.isEmpty())
        }
    }

    @Test fun retainedPortCoverageCannotHideJustTheTrailingTemplateDestination() {
        val low = RouteRule("low", RuleType.PORT, "1, 2 - 100")
        val high = RouteRule("high", RuleType.PORT, "101:65535")
        val covered = ui.copy(rules = listOf(low, high))
        val afterApps = TemplatePlacement.AFTER_APPS
        assertNotNull(preview(covered, RoutingTemplate.STANDARD).policyError())
        assertNull(preview(covered, RoutingTemplate.STANDARD, placement = afterApps).policyError())
        for (template in listOf(RoutingTemplate.HOME, RoutingTemplate.GFW, RoutingTemplate.MULTI)) {
            fun issue(source: UiState) = preview(source, template, OutboundRefs.profile(peer.id), afterApps).policyError()
            assertNotNull(issue(covered))
            assertNotNull(issue(ui.copy(rules = listOf(low, low.copy(id = "inverse", invert = true)))))
            assertNull(issue(ui.copy(rules = listOf(low, high.copy(enabled = false)))))
            assertNull(issue(ui.copy(rules = listOf(low.copy(value = "1-99"), high))))
        }
    }

    @Test fun blockUnavailableActiveProfilesAndStaleOrShadowedPreviews() {
        val disabled = Subscription("sub", "old", "https://example.com/sub", enabled = false)
        assertNotNull(preview(ui.copy(subscriptions = listOf(disabled)), RoutingTemplate.STANDARD).policyError())
        val all = RouteRule("catchall", RuleType.PORT, "1-65535")
        val updated = ui.copy(rules = listOf(all))
        val plan = planRoutingRules(ui.rules, RoutingTemplate.STANDARD)
        assertThrows(IllegalStateException::class.java) { RoutingBatch.preview(updated, plan) }
        assertNotNull(preview(updated, RoutingTemplate.STANDARD).policyError())
        assertNull(preview(updated, RoutingTemplate.STANDARD, placement = TemplatePlacement.AFTER_APPS).policyError())
        val overlap = RouteRule("other", RuleType.GEOSITE, "cn, google")
        val source = ui.copy(rules = listOf(overlap))
        val blocked = preview(source, RoutingTemplate.STANDARD)
        assertEquals(setOf("geosite-cn", "geosite-google"), blocked.overlaps)
        val hidden = blocked.after.first { it.value == "google" }
        assertTrue(blocked.policyError().orEmpty().contains("第 ${hidden.sortOrder + 1} 条「${hidden.name}」"))
        assertNull(preview(source, RoutingTemplate.STANDARD, placement = TemplatePlacement.AFTER_APPS).policyError())
        assertNull(RoutingBatch.undo(source, blocked.after).policyError())
    }

    @Test fun partialCategoryOverlapWarnsButDoesNotBlockPreview() {
        val partial = RouteRule("ai", RuleType.GEOSITE, "category-ai-cn")
        val batch = preview(ui.copy(rules = listOf(partial)), RoutingTemplate.STANDARD)
        assertEquals(setOf("geosite-category-ai-cn"), batch.overlaps)
        assertNull(batch.policyError())
    }

    @Test fun undoShowsExactPreviousRulesIncludingEmptyAndNeverOverwritesUnreadableRows() {
        val undo = RoutingBatch.undo(ui, emptyList())
        assertTrue(undo.restore)
        assertTrue(undo.after.isEmpty())
        assertNull(undo.policyError())
        val unreadable = RouteRule("broken", RuleType.DOMAIN, "", enabled = false, unreadable = true)
        assertNotNull(RoutingBatch.undo(ui.copy(rules = listOf(unreadable)), emptyList()).policyError())
        assertFalse(preview(ui, RoutingTemplate.STANDARD).restore)
    }
}
