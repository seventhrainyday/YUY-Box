package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RoutingShadowTest {
    private val settings = AppSettings()

    private fun shadow(
        vararg rules: RouteRule,
        category: RoutingCategory = RoutingCategory.GOOGLE,
        placement: TemplatePlacement = TemplatePlacement.APPEND,
        engine: KernelEngine = KernelEngine.SING_BOX,
        options: AppSettings = settings,
    ): RouteRule? = planRoutingRules(rules.toList(), null, setOf(category), placement)
        .firstShadowedAddition(options, engine)

    @Test fun onlyEarlierEnabledRulesCanHideAnEntireGeoRule() {
        val first = RouteRule("a", RuleType.GEOSITE, " Category-AI-CN, google@cn ")
        val second = RouteRule("b", RuleType.GEOSITE, "other\ncategory-ai-!cn", outbound = OutboundRefs.BLOCK)
        for (engine in KernelEngine.entries) {
            fun ai(vararg rows: RouteRule, placement: TemplatePlacement = TemplatePlacement.APPEND) =
                shadow(*rows, category = RoutingCategory.AI, placement = placement, engine = engine)
            assertEquals(RoutingCategory.AI.label, ai(first, second)?.name)
            assertNull(ai(first))
            assertNull(ai(first, second.copy(enabled = false)))
            assertNull(ai(first, second.copy(invert = true)))
            assertNull(ai(first, second, placement = TemplatePlacement.AFTER_APPS))
            assertNull(ai(first, second, placement = TemplatePlacement.REPLACE_NON_APP))
            assertNull(shadow(first, engine = engine)) // attribute list need not include all Google domains
            val cn = RouteRule("cn", RuleType.GEOIP, "cn")
            assertEquals(RuleType.GEOIP, shadow(cn, category = RoutingCategory.CHINA, engine = engine)?.type)
            assertEquals(RuleType.GEOSITE, shadow(cn.copy(type = RuleType.GEOSITE), category = RoutingCategory.CHINA, engine = engine)?.type)
        }
    }

    @Test fun invertedMultiValueRuleLeavesTheWholeUnionAvailableUntilAllExceptionsAreCovered() {
        val inverse = RouteRule("a", RuleType.GEOSITE, "youtube, github", invert = true)
        val youtube = RouteRule("b", RuleType.GEOSITE, "youtube, apple")
        val github = RouteRule("c", RuleType.GEOSITE, "github")
        assertNull(shadow(inverse, youtube))
        assertNull(shadow(inverse, youtube, github.copy(invert = true)))
        assertEquals("google", shadow(inverse, youtube, github)?.value)
        assertNull(shadow(inverse, youtube, github, engine = KernelEngine.XRAY)) // generator will reject invert
    }

    @Test fun checkTrailingDestinationAfterCombiningAddedAndRetainedRules() {
        val inverse = RouteRule("except", RuleType.GEOSITE, "gfw", invert = true)
        for (placement in listOf(TemplatePlacement.APPEND, TemplatePlacement.AFTER_APPS)) {
            val plan = planRoutingRules(listOf(inverse), RoutingTemplate.GFW, placement = placement)
            assertEquals(plan.after.last(), plan.firstShadowedAddition(settings, KernelEngine.MIHOMO))
            val partial = planRoutingRules(listOf(inverse.copy(value = "gfw, other")), RoutingTemplate.GFW, placement = placement)
            assertNull(partial.firstShadowedAddition(settings, KernelEngine.SING_BOX))
        }
    }

    @Test fun applicationRulesCanStillCoverEverythingAfterExplicitNonAppReplacement() {
        for ((type, values) in listOf(RuleType.PACKAGE to "com.example.app", RuleType.UID to "10501")) {
            val app = RouteRule("app", type, values)
            val inverse = app.copy(id = "inverse", invert = true)
            assertNull(shadow(app))
            assertNull(shadow(inverse))
            assertEquals("google", shadow(app, inverse, placement = TemplatePlacement.REPLACE_NON_APP)?.value)
        }
    }

    @Test fun singleValuedInverseExceptionsAreIntersectedButGeoListsCanOverlap() {
        val first = RouteRule("a", RuleType.UID, "10100, 10101", invert = true)
        val second = first.copy(id = "b", value = "10101, 10102")
        val last = RouteRule("c", RuleType.UID, "10101")
        assertNull(shadow(first, second))
        assertEquals("google", shadow(first, second, last)?.value)
        assertEquals("google", shadow(first, second.copy(value = "10102"))?.value)
        assertNull(shadow(first.copy(type = RuleType.GEOSITE, value = "apple"), second.copy(type = RuleType.GEOSITE, value = "cn")))
    }

    @Test fun mixedIsAlreadyRoutedBeforeTunUserRulesOnAllEngines() {
        val tun = RouteRule("a", RuleType.INBOUND, "tun-in")
        val mixed = tun.copy(value = "mixed-in")
        for (engine in KernelEngine.entries) {
            for (enabled in listOf(true, false)) {
                val options = settings.copy(localMixedEnabled = enabled)
                assertEquals("google", shadow(tun, engine = engine, options = options)?.value)
                assertNull(shadow(mixed, engine = engine, options = options))
            }
        }
        assertEquals("google", shadow(mixed.copy(invert = true))?.value)
        assertNull(shadow(tun.copy(invert = true)))
    }

    @Test fun privateCoverageRequiresEveryRangeAndBothAddressFamiliesUnlessIpv6IsDisabled() {
        val low = RouteRule("a", RuleType.IP_CIDR, "10.0.0.0/9, 172.16.0.0/12, 192.168.0.0/16, 169.254.0.0/16")
        val high = RouteRule("b", RuleType.IP_CIDR, "10.128.0.0/9")
        val v6 = RouteRule("c", RuleType.IP_CIDR, "fe80::/10, fc00::/7")
        fun lan(vararg rows: RouteRule, ipv6: Ipv6Mode = Ipv6Mode.ENABLED) =
            shadow(*rows, category = RoutingCategory.PRIVATE, options = settings.copy(ipv6Mode = ipv6))
        assertEquals(RuleType.IP_CIDR, lan(low, high, v6)?.type)
        assertEquals(RuleType.IP_CIDR, lan(low.copy(id = "z"), high, v6)?.type)
        assertEquals(RuleType.IP_CIDR, lan(low, high, ipv6 = Ipv6Mode.DISABLED)?.type)
        assertNull(lan(low, high))
        assertNull(lan(low, high, ipv6 = Ipv6Mode.AUTO))
        assertNull(lan(low, high.copy(value = "10.128.0.0/10"), v6))
        assertNull(lan(low, high, v6.copy(value = "fc00::/7")))
        assertNull(lan(low, high.copy(value = "not-a-prefix"), v6))
        assertEquals("google", shadow(low, high, high.copy(id = "inverse", value = "10.0.0.0/8", invert = true))?.value)
    }

    @Test fun fullAddressSpaceDoesNotImplyCoverageOfUnresolvedDomains() {
        val all = RouteRule("all", RuleType.IP_CIDR, "0.0.0.0/0, ::/0")
        assertEquals(RuleType.GEOIP, shadow(all, category = RoutingCategory.CHINA)?.type)
        assertNull(shadow(all))
        assertEquals("google", shadow(RouteRule("domain", RuleType.DOMAIN_REGEX, "^.*$"))?.value)
        assertNull(shadow(RouteRule("domain", RuleType.DOMAIN_REGEX, "^example[.]org$")))
    }

    @Test fun precedingSafetyRulesCanCloseTheLastPortGapOnlyWhereEmitted() {
        val exceptDns = RouteRule("port", RuleType.PORT, "1-52, 54:65535")
        assertEquals("google", shadow(exceptDns, engine = KernelEngine.XRAY)?.value)
        assertNull(shadow(exceptDns, engine = KernelEngine.SING_BOX))
        val exceptDot = exceptDns.copy(value = "853", invert = true)
        assertEquals("google", shadow(exceptDot, options = settings.copy(dns = settings.dns.copy(fakeIp = true)))?.value)
        assertNull(shadow(exceptDot))
        assertNull(shadow(exceptDot.copy(value = "1-65536")))
    }
}
