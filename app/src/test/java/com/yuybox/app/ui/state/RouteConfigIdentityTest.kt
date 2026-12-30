package com.yuybox.app.ui.state

import com.yuybox.app.engine.TunFingerprint
import com.yuybox.app.util.ConfigHash
import com.yuybox.core.config.ConfigPlatform
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.config.resolvedIpv6
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RouteConfigIdentityTest {
    private val node = ProxyProfile("sample", Protocols.VLESS, "Sample", "example.org", 443,
        fields = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555", FieldKeys.TLS to "true"))
    private val rule = RouteRule("sample", RuleType.DOMAIN, "media.example.org", outbound = OutboundRefs.BLOCK)
    private val request = ConfigRequest(listOf(node), emptyList(), listOf(rule), node.id,
        AppSettings(selectedProfileId = node.id, localMixedEnabled = true),
        platform = ConfigPlatform(ipv6Available = false, routeProbe = com.yuybox.core.config.RouteProbeListener(20001, "c".repeat(64))))

    @Test fun probeIdentityMatchesCommittedConfigurationAndRejectsStaleRulesOrData() {
        val resolved = request.settings.resolvedIpv6(request.platform.ipv6Available)
        for (engine in KernelEngine.entries) {
            val generated = EngineConfigs.generate(request.copy(settings = resolved), engine) as EngineConfigResult.Success
            val active = ConfigHash.of(engine, generated.format, generated.content, TunFingerprint.of(engine, resolved), "old")
            assertEquals(active, routeConfigHash(request, engine, "old"))
            assertNotEquals(active, routeConfigHash(request, engine, "new"))
            assertNotEquals(active, routeConfigHash(request.copy(rules = emptyList()), engine, "old"))
            assertNotEquals(active, routeConfigHash(request.copy(platform = request.platform.copy(routeProbe = null)), engine, "old"))
            assertNull(routeConfigHash(request.copy(rules = listOf(rule.copy(unreadable = true))), engine, "old"))
        }
    }
}
