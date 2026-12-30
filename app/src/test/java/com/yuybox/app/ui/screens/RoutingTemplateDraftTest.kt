package com.yuybox.app.ui.screens

import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.config.TemplatePlacement
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingTemplateDraftTest {
    private val allTags = RoutingCategory.entries.flatMap { it.tags }.toSet()
    private val custom = TemplateDraft(template = null)
    private val sensitive = RoutingCategory.E_HENTAI

    @Test fun selectAllKeepsManualChoicesAndOnlyAddsAvailableNonSensitiveCategories() {
        val available = allTags - "geoip-cn" - "geosite-category-ai-cn"
        val bulk = custom.selectAvailable(available)
        assertFalse(sensitive in bulk.categories)
        assertFalse(RoutingCategory.CHINA in bulk.categories)
        assertFalse(RoutingCategory.AI in bulk.categories)
        assertTrue(RoutingCategory.YOUTUBE in bulk.categories)
        assertEquals(RoutingTemplate.ALL.categories, custom.selectAvailable(allTags).categories)
        val explicit = custom.toggle(sensitive).toggle(RoutingCategory.AI).withTarget(sensitive, OutboundRefs.BLOCK)
        assertEquals(explicit, explicit.selectAvailable(emptySet()))
        val both = explicit.selectAvailable(available)
        assertTrue(sensitive in both.categories && RoutingCategory.AI in both.categories)
        assertEquals(OutboundRefs.BLOCK, both.overrides[sensitive])
        assertTrue(both.toggle(sensitive).overrides.isEmpty())
        assertEquals(custom, both.clear())
        assertNull(custom.plan(emptyList(), false))
    }

    @Test fun summaryCountsActualGeneratedRulesIncludingIpAndCatchAll() {
        fun count(draft: TemplateDraft) = draft.plan(emptyList(), false)?.added?.size
        assertEquals(10, count(TemplateDraft()))
        assertEquals(2, count(TemplateDraft(RoutingTemplate.GFW)))
        assertEquals(6, count(TemplateDraft(RoutingTemplate.HOME)))
        assertEquals(4, count(custom.toggle(RoutingCategory.CHINA).toggle(RoutingCategory.PRIVATE)))
        val multi = TemplateDraft(RoutingTemplate.MULTI)
        assertNull(count(multi))
        assertEquals(9, count(multi.withTarget(null, OutboundRefs.profile("east"))))
        assertEquals(9, count(multi.withTarget(null, OutboundRefs.group("auto"))))
    }

    @Test fun placementAndResetKeepApplicationPriorityAndExactOutboundChoices() {
        val existing = listOf(RouteRule("domain", RuleType.DOMAIN, "example.org"), RouteRule("app", RuleType.UID, "10001"))
        val category = RoutingCategory.GITHUB
        val target = OutboundRefs.profile("west")
        val draft = custom.toggle(category).withTarget(null, target).withTarget(category, OutboundRefs.DIRECT)
        assertEquals(OutboundRefs.DIRECT, draft.plan(existing, true)!!.added.single().outbound)
        val reset = draft.withTarget(category, "").copy(placement = TemplatePlacement.REPLACE_NON_APP)
        val plan = reset.plan(existing, true)!!
        assertEquals(1, plan.removedCount)
        assertEquals("app", plan.after.first().id)
        assertEquals(target, plan.after.last().outbound)
        assertTrue(TemplateDraft(RoutingTemplate.NO_AUTO).manualOnly)
        assertTrue(TemplateDraft(RoutingTemplate.NO_TEST).manualOnly)
        assertFalse(TemplateDraft(RoutingTemplate.FAILOVER).supportsOverrides)
    }

    @Test fun eachTemplateHasItsOwnBilingualDescriptionAndEveryChipHasAnIcon() {
        for (english in listOf(false, true)) {
            val descriptions = RoutingTemplate.entries.map { it.description(english) }
            assertTrue(descriptions.none { it.isBlank() })
            assertEquals(RoutingTemplate.entries.size, descriptions.distinct().size)
        }
        assertTrue(RoutingCategory.entries.all { it.symbol.isNotBlank() })
    }
}
