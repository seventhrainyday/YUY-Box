package com.yuybox.core.config

import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingTemplatesTest {
    private val app = RouteRule("app", RuleType.PACKAGE, "com.example.app", outbound = OutboundRefs.BLOCK, sortOrder = 7)
    private val uid = RouteRule("uid", RuleType.UID, "10124", enabled = false, sortOrder = 2)
    private val custom = RouteRule("other", RuleType.DOMAIN_SUFFIX, "example.org", sortOrder = -5)

    @Test fun everyCatalogEntryIsMappedAndOnlyExplicitSelectionsIncludeSensitiveCategories() {
        assertEquals(24, RoutingCategory.entries.size)
        assertEquals(16, RoutingTemplate.entries.size)
        assertEquals(RoutingCategory.entries.filterNot { it.sensitive }.toSet(), RoutingTemplate.ALL.categories)
        assertTrue(RoutingTemplate.entries.none { it.categories.any { category -> category.sensitive } })
        val selected = planRoutingRules(emptyList(), null, setOf(RoutingCategory.E_HENTAI, RoutingCategory.YOUTUBE))
        assertEquals(setOf("geosite-ehentai", "geosite-youtube"), selected.requiredTags)
        for (category in RoutingCategory.entries) {
            assertTrue(category.tags.isNotEmpty())
            assertEquals(category.tags, planRoutingRules(emptyList(), null, setOf(category)).requiredTags)
        }
        val signatures = RoutingTemplate.entries.map { template ->
            val plan = planRoutingRules(emptyList(), template)
            assertEquals(template.tags, plan.requiredTags)
            template.policy to plan.added.map { Triple(it.type, it.value, it.outbound) }
        }
        assertEquals(16, signatures.distinct().size)
    }

    @Test fun allEnginesReceiveEveryTagAndPutAppRulesBeforeTheTemplate() {
        val requests = RoutingTemplate.entries.map { planRoutingRules(listOf(app), it) } +
            planRoutingRules(listOf(app), null, RoutingCategory.entries.toSet())
        for (plan in requests) {
            val req = EngineFixtures.bypassCnScenario(bypassCn = false).copy(rules = plan.after, availableRuleSets = plan.requiredTags)
            for (engine in KernelEngine.entries) {
                val result = EngineConfigs.generate(req, engine)
                assertTrue("$engine ${plan.template} $result", result is EngineConfigResult.Success)
                val config = (result as EngineConfigResult.Success).content
                val firstApp = config.indexOf(when (engine) {
                    KernelEngine.SING_BOX -> "com.example.app"
                    KernelEngine.MIHOMO -> "UID,10123,REJECT"
                    KernelEngine.XRAY -> "yuy-uid-10123"
                })
                assertTrue("$engine missing app route", firstApp >= 0)
                for (tag in plan.requiredTags) {
                    val kind = tag.substringBefore('-')
                    val value = tag.substringAfter('-')
                    val token = when (engine) {
                        KernelEngine.SING_BOX -> "\"$tag\""
                        KernelEngine.MIHOMO -> "${kind.uppercase()},$value,"
                        KernelEngine.XRAY -> "\"$kind:$value\""
                    }
                    assertTrue("$engine missing or reordered $tag", config.indexOf(token, firstApp) > firstApp)
                }
            }
        }
    }

    @Test fun placementsPreserveAppRulesAndRequireExplicitReplacementOfOtherRules() {
        val original = listOf(app, uid, custom)
        val kept = planRoutingRules(original, RoutingTemplate.LIGHT)
        assertEquals(listOf(custom, uid, app), kept.before)
        assertEquals(listOf("other", "uid", "app"), kept.after.take(3).map { it.id })
        assertEquals(0, kept.removedCount)
        val prioritized = planRoutingRules(original, RoutingTemplate.HOME, placement = TemplatePlacement.AFTER_APPS)
        assertEquals(listOf("uid", "app"), prioritized.after.take(2).map { it.id })
        assertFalse(prioritized.after.first().enabled)
        assertEquals("other", prioritized.after.dropLast(1).last().id)
        assertEquals(OutboundRefs.PROXY, prioritized.added.first { it.type == RuleType.GEOIP }.outbound)
        assertEquals(OutboundRefs.DIRECT, prioritized.after.last().outbound)
        assertEquals("1-65535", prioritized.after.last().value)
        val replaced = planRoutingRules(original, RoutingTemplate.TYPICAL_ADS, placement = TemplatePlacement.REPLACE_NON_APP)
        assertEquals(1, replaced.removedCount)
        assertTrue(replaced.after.none { it.id == "other" })
        assertEquals(OutboundRefs.BLOCK, replaced.added.first().outbound)
        assertEquals(replaced.after.indices.toList(), replaced.after.map { it.sortOrder })
    }

    @Test fun preciseListsPrecedeUmbrellaListsAndManualOverridesAffectAllPartsOfOneCategory() {
        val plan = planRoutingRules(emptyList(), RoutingTemplate.ALL, overrides = mapOf(RoutingCategory.CHINA to OutboundRefs.BLOCK))
        val values = plan.after.map { it.value }
        assertTrue(values.indexOf("youtube") < values.indexOf("google"))
        assertTrue(values.indexOf("github") < values.indexOf("microsoft"))
        assertTrue(values.indexOf("spotify") < values.indexOf("category-media"))
        assertEquals("geolocation-!cn", values.last())
        assertEquals(listOf("block", "block"), plan.added.filter { it.value == "cn" }.map { it.outbound })
        val privateRanges = plan.added.single { it.type == RuleType.IP_CIDR }
        assertTrue(RuleValues.split(privateRanges.type, privateRanges.value).none { FakeIpRangeGuard.overlapsFakeIpRange(it) })
        assertFalse("geosite-apple" in RoutingTemplate.NO_TEST_APPLE_MICROSOFT.tags)
        assertFalse("geosite-microsoft" in RoutingTemplate.NO_TEST_APPLE_MICROSOFT.tags)
    }

    @Test fun gfwUsesAnActualSrsSourceAndMissingTagsCannotBeSilentlyIgnored() {
        assertEquals("https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geosite/gfw.srs",
            RuleSets.definition(RuleSetKind.GEOSITE, "gfw")!!.url)
        assertTrue(RuleSets.definition(RuleSetKind.GEOSITE, "cn")!!.url.contains("/SagerNet/"))
        val plan = planRoutingRules(emptyList(), RoutingTemplate.GFW)
        val req = EngineFixtures.bypassCnScenario(bypassCn = false).copy(rules = plan.after)
        assertTrue(EngineConfigs.generate(req, KernelEngine.SING_BOX) is EngineConfigResult.Failure)
        assertEquals("gfw", plan.added.first().value)
        assertEquals(OutboundRefs.DIRECT, plan.after.last().outbound)
    }

    @Test fun emptyPartialUnreadableAndDuplicateBatchesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { planRoutingRules(emptyList(), null) }
        assertThrows(IllegalArgumentException::class.java) { planRoutingRules(emptyList(), RoutingTemplate.ALL, setOf(RoutingCategory.AI)) }
        assertThrows(IllegalArgumentException::class.java) { planRoutingRules(listOf(app.copy(unreadable = true)), RoutingTemplate.LIGHT) }
        assertThrows(IllegalArgumentException::class.java) { planRoutingRules(listOf(app), RoutingTemplate.LIGHT, newId = { "app" }) }
    }
}
