package com.yuybox.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class RequiredTagsTest {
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
