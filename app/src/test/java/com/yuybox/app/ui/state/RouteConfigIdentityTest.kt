package com.yuybox.app.ui.state

import com.yuybox.app.engine.TunFingerprint
import com.yuybox.app.util.ConfigFingerprint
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
            assertEquals(active, RouteConfigIdentity.generate(request, engine, "old").hash)
            assertNotEquals(active, RouteConfigIdentity.generate(request, engine, "new").hash)
            assertNotEquals(active, RouteConfigIdentity.generate(request.copy(rules = emptyList()), engine, "old").hash)
            assertNotEquals(active, RouteConfigIdentity.generate(request.copy(platform = request.platform.copy(routeProbe = null)), engine, "old").hash)
            assertNull(RouteConfigIdentity.generate(request.copy(rules = listOf(rule.copy(unreadable = true))), engine, "old").hash)
        }
    }

    @Test fun fingerprintsExplainMissingAndDifferentInputsWithoutLoggingUserData() {
        val engine = KernelEngine.XRAY
        val dns = "192.168.42.1"
        val input = request.copy(platform = request.platform.copy(lanDnsServers = listOf(dns)))
        val generated = EngineConfigs.generate(input, engine) as EngineConfigResult.Success
        val tun = TunFingerprint.of(engine, input.settings.resolvedIpv6(false))
        val data = "private-data-marker"
        val live = ConfigFingerprint(engine, generated.format, generated.content, tun, data)
        val identity = RouteConfigIdentity.generate(input, engine, data)
        val generation = ConfigFingerprint.generated(engine, generated.format, input)
        val applied = live.applied(7)
        val check = identity.log(input, engine, live.hash, 7)
        assertTrue("result=MATCH" in check && "generation=7" in check && "dnsCount=1" in check)
        assertTrue("generation=7" in applied && generated.format.wire in applied)
        assertTrue("result=MISMATCH" in identity.log(input, engine, "other", 7))
        assertTrue("result=NO_APPLIED" in identity.log(input, engine, "", 0))
        for (cause in FingerprintBlock.entries) {
            val skipped = RouteConfigIdentity.generate(input, engine, data, cause)
            assertNull(skipped.hash)
            val line = skipped.log(input, engine, live.hash, 7)
            assertTrue("result=$cause" in line)
            assertFalse("expected=" in line || "applied=" in line)
        }
        for (privateValue in listOf(node.id, node.name, node.server, node.fields.getValue(FieldKeys.UUID), rule.value,
            dns, tun, data, live.hash, checkNotNull(input.platform.routeProbe).password)) {
            assertFalse(privateValue in check || privateValue in applied || privateValue in generation)
        }
    }

    @Test fun logComparisonDoesNotDependOnFieldIdsAcrossKernelRestarts() {
        for (engine in KernelEngine.entries) {
            val original = request.copy(platform = request.platform.copy(lanDnsServers = listOf("192.0.2.1")))
            val changed = original.copy(selectedProfileId = "replacement",
                platform = original.platform.copy(lanDnsServers = listOf("192.0.2.2")))
            val format = (EngineConfigs.generate(original, engine) as EngineConfigResult.Success).format
            assertEquals(ConfigFingerprint.generated(engine, format, original), ConfigFingerprint.generated(engine, format, changed))
            val first = ConfigFingerprint(engine, format, "config1", "tun1", "data1")
            val second = ConfigFingerprint(engine, format, "config2", "tun2", "data2")
            assertNotEquals(first.hash, second.hash)
            assertEquals(first.applied(1), second.applied(1))

            val before = RouteConfigIdentity.generate(original, engine, "data1")
            val after = RouteConfigIdentity.generate(original, engine, "data2")
            val committed = checkNotNull(before.hash)
            val match = before.log(original, engine, committed, 1)
            assertTrue("result=MATCH" in match)
            assertEquals(match, after.log(original, engine, checkNotNull(after.hash), 1))
            assertEquals(match.replace("result=MATCH", "result=MISMATCH"), after.log(original, engine, committed, 1))
        }
    }
}
