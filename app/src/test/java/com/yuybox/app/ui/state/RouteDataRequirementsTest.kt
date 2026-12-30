package com.yuybox.app.ui.state

import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteDataRequirementsTest {
    private val node = ProxyProfile("node", Protocols.VLESS, "Node", "example.org", 443,
        fields = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555", FieldKeys.TLS to "true"))
    private val base = ConfigRequest(
        profiles = listOf(node), groups = emptyList(), selectedProfileId = node.id,
        rules = listOf(
            RouteRule("site", RuleType.GEOSITE, "google, GFW"),
            RouteRule("ip", RuleType.GEOIP, "jp"),
            RouteRule("off", RuleType.GEOSITE, "twitter", enabled = false),
        ),
        settings = AppSettings(selectedProfileId = node.id, bypassCn = true, dns = DnsSettings(rules = listOf(
            DnsRule("direct", DnsRuleType.GEOSITE, "apple"),
            DnsRule("remote", DnsRuleType.GEOSITE, "github", DnsTarget.REMOTE),
            DnsRule("off", DnsRuleType.GEOSITE, "spotify", enabled = false),
        ))),
    )
    private val dns = setOf("geosite-apple", "geosite-github")
    private val all = dns + setOf("geosite-google", "geosite-gfw", "geoip-jp", "geosite-cn", "geoip-cn")

    @Test fun onlyTheSelectedFormatIsNeededEvenWhenTheNodeOrChainOverridesTheDefault() {
        for (engine in KernelEngine.entries) {
            val last = node.copy(id = "last", engineOverride = engine)
            val chain = ProxyGroup("chain", "Chain", GroupType.CHAIN, members = listOf(node.id, "profile:last"))
            val request = base.copy(profiles = listOf(node, last), groups = listOf(chain), settings = base.settings.copy(
                defaultEngine = if (engine == KernelEngine.SING_BOX) KernelEngine.XRAY else KernelEngine.SING_BOX))
            for (selection in listOf(last.id, chain.id)) {
                val needed = RouteDataRequirements(request.copy(selectedProfileId = selection), selfCheck = true)
                assertEquals(engine, needed.engine)
                assertEquals(if (engine == KernelEngine.SING_BOX) all else emptySet(), needed.srs)
                assertEquals(if (engine == KernelEngine.SING_BOX) emptySet() else all, needed.dat)
            }
        }
    }

    @Test fun activeGeoTagsFollowEachGeneratorsRouteAndDnsMode() {
        for (mode in RouteMode.entries) for (engine in KernelEngine.entries) {
            val request = base.copy(settings = base.settings.copy(defaultEngine = engine, routeMode = mode))
            val needed = RouteDataRequirements(request, selfCheck = true)
            val expected = when (mode) {
                RouteMode.RULE -> all
                RouteMode.GLOBAL -> dns
                RouteMode.DIRECT -> when (engine) {
                    KernelEngine.SING_BOX -> emptySet()
                    KernelEngine.MIHOMO -> dns
                    KernelEngine.XRAY -> setOf("geosite-apple")
                }
            }
            assertEquals("$mode $engine", expected, needed.srs + needed.dat)
            val config = EngineConfigs.generate(request.copy(availableRuleSets = needed.srs, geoDataAvailable = needed.dat.isNotEmpty()))
            assertTrue("$mode $engine", config is EngineConfigResult.Success)
            config as EngineConfigResult.Success
            assertEquals(needed.srs, config.ruleSetFiles.map { it.tag }.toSet())
            if (engine != KernelEngine.SING_BOX) {
                val actual = Regex("(?i)(geoip|geosite)[:,]([a-z-]+)").findAll(config.content)
                    .map { (it.groupValues[1] + "-" + it.groupValues[2]).lowercase() }.toSet()
                assertEquals("$mode $engine", needed.dat, actual)
            }
        }
    }

    @Test fun noActiveReferencesRequireNoFilesAndManualSimulationStillReadsBothFormats() {
        for (engine in KernelEngine.entries) {
            val request = base.copy(settings = base.settings.copy(defaultEngine = engine))
            val manual = RouteDataRequirements(request, selfCheck = false)
            assertEquals(all, manual.srs)
            assertEquals(all, manual.dat)
            val inactive = request.copy(rules = base.rules.filterNot { it.enabled }, settings = request.settings.copy(
                bypassCn = false, dns = DnsSettings(rules = base.settings.dns.rules.filterNot { it.enabled })))
            val needed = RouteDataRequirements(inactive, selfCheck = true)
            assertTrue(needed.srs.isEmpty() && needed.dat.isEmpty())
        }
    }
}
