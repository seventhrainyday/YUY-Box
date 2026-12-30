package com.yuybox.app.service

import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionRuleSetsTest {
    private val node = ProxyProfile("sample", Protocols.VLESS, "Sample", "example.org", 443,
        fields = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555", FieldKeys.TLS to "true"))
    private val request = ConfigRequest(
        profiles = listOf(node), groups = emptyList(), selectedProfileId = node.id,
        rules = listOf(RouteRule("route", RuleType.GEOSITE, "google, GFW")),
        settings = AppSettings(selectedProfileId = node.id, bypassCn = true,
            dns = DnsSettings(rules = listOf(DnsRule("dns", DnsRuleType.GEOSITE, "apple")))),
    )

    @Test fun datEnginesNeverReadOrDownloadSrsEvenWithNodeOrChainOverrides() = runBlocking {
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            val last = node.copy(id = "last", engineOverride = engine)
            val chain = ProxyGroup("chain", "Chain", GroupType.CHAIN, members = listOf(node.id, "profile:last"))
            val viaProfile = request.copy(profiles = listOf(node, last), selectedProfileId = last.id)
            for (candidate in listOf(
                request.copy(settings = request.settings.copy(defaultEngine = engine)),
                viaProfile,
                viaProfile.copy(groups = listOf(chain), selectedProfileId = chain.id),
            )) {
                val selected = EngineSelection.resolve(candidate)
                assertEquals(engine, selected)
                val available = candidate.connectionRuleSets(selected, true,
                    ensure = { error("DAT connection attempted a download") },
                    cached = { error("DAT connection scanned SRS") })
                assertTrue(available.isEmpty())
            }
        }
    }

    @Test fun singBoxPrefetchMatchesTheGeneratedFilesInEveryMode() = runBlocking {
        for (mode in RouteMode.entries) {
            val candidate = request.copy(
                settings = request.settings.copy(routeMode = mode, defaultEngine = KernelEngine.XRAY),
                profiles = listOf(node.copy(engineOverride = KernelEngine.SING_BOX)),
            )
            val selected = EngineSelection.resolve(candidate)
            val expected = when (mode) {
                RouteMode.RULE -> setOf("geosite-apple", "geosite-google", "geosite-gfw", "geosite-cn", "geoip-cn")
                RouteMode.GLOBAL -> setOf("geosite-apple")
                RouteMode.DIRECT -> emptySet()
            }
            val downloaded = mutableSetOf<String>()
            val available = candidate.connectionRuleSets(selected, true,
                ensure = {
                    check(it.isNotEmpty())
                    downloaded += it
                },
                cached = { downloaded.toSet() },
            )
            assertEquals(expected, downloaded)
            val config = EngineConfigs.generate(candidate.copy(availableRuleSets = available), selected)
            assertTrue(config is EngineConfigResult.Success)
            assertEquals(expected, (config as EngineConfigResult.Success).ruleSetFiles.map { it.tag }.toSet())
        }
    }

    @Test fun offlineOrFailedDownloadNeverAdvertisesAnUnverifiedRuleSet() = runBlocking {
        for (allow in listOf(false, true)) {
            var calls = 0
            val selected = EngineSelection.resolve(request)
            val cached = setOf("geosite-apple")
            val available = request.connectionRuleSets(selected, allow, ensure = { calls++ }, cached = { cached })
            assertEquals(if (allow) 1 else 0, calls)
            assertEquals(cached, available)
            val config = EngineConfigs.generate(request.copy(availableRuleSets = available), selected)
            assertTrue(config is EngineConfigResult.Failure && config.errors.any { it.code.endsWith("RULESET_MISSING") })
        }
    }
}
