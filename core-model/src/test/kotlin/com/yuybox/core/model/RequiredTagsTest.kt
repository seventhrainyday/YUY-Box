package com.yuybox.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class RequiredTagsTest {
    @Test fun gfwUsesOneSrsAndOneDatTagForRouteAndDnsReferences() {
        val rule = RouteRule("r", RuleType.GEOSITE, "GFW, gfw")
        val dns = DnsRule("dns", DnsRuleType.GEOSITE, "apple, GfW")
        val settings = AppSettings(bypassCn = false, dns = DnsSettings(rules = listOf(dns)))
        assertEquals(setOf("geosite-apple", "geosite-gfw"), RuleSets.requiredTags(settings, listOf(rule)))
        assertEquals(true, RuleSets.requiresGfw(settings, emptyList()))
        val disabledDns = settings.copy(dns = DnsSettings(rules = listOf(dns.copy(enabled = false))))
        assertEquals(true, RuleSets.requiresGfw(disabledDns, listOf(rule)))
        assertEquals(false, RuleSets.requiresGfw(disabledDns, listOf(rule.copy(enabled = false),
            rule.copy(value = "geolocation-!cn"), rule.copy(type = RuleType.GEOIP))))
    }

    @Test fun onlyEnabledGfwAttributeReferencesRequestTheDatSupplement() {
        val settings = AppSettings()
        val rule = RouteRule("r", RuleType.GEOSITE, "GfW@cn")
        assertEquals(true, RuleSets.requiresGfw(settings, listOf(rule)))
        assertEquals(setOf("geosite-GfW@cn"), RuleSets.requiredTags(settings, listOf(rule)))
        assertEquals(false, RuleSets.requiresGfw(settings, listOf(rule.copy(enabled = false),
            rule.copy(value = "gfw-other@cn"), rule.copy(type = RuleType.GEOIP))))
    }

    @Test fun prefetchesEveryEnabledGeositeAndGeoipValueOnceIncludingDns() {
        val settings = AppSettings(bypassCn = true, dns = DnsSettings(rules = listOf(
            DnsRule("a", DnsRuleType.GEOSITE, "apple, github"),
            DnsRule("b", DnsRuleType.GEOSITE, "youtube", enabled = false),
            DnsRule("c", DnsRuleType.DOMAIN, "example.org"),
        )))
        val rules = listOf(
            RouteRule("1", RuleType.GEOSITE, "cn, category-ai-cn\ncategory-ai-!cn, ../bad, apple"),
            RouteRule("2", RuleType.GEOIP, "us\rjp, cn"),
            RouteRule("3", RuleType.GEOSITE, "netflix", enabled = false),
            RouteRule("4", RuleType.PACKAGE, "com.example.test"),
        )
        assertEquals(setOf("geosite-cn", "geoip-cn", "geosite-category-ai-cn", "geosite-category-ai-!cn",
            "geosite-apple", "geoip-us", "geoip-jp", "geosite-github"), RuleSets.requiredTags(settings, rules))
    }
}
