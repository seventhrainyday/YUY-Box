package com.yuybox.core.config

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ProxyPathAndWireGuardRegressionTest {
    private fun wg() = EngineFixtures.profile("wg", Protocols.WIREGUARD, server = "198.51.100.50", port = 51820, fields = mapOf(
        FieldKeys.PRIVATE_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY + "=",
        FieldKeys.PEER_PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY + "=",
        FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32",
    ))

    private fun success(request: ConfigRequest, engine: KernelEngine): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, engine)
        assertTrue("$engine: $result", result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    @Test
    fun wireGuardMissingRangesUseDefaultsButExplicitEmptyNeverWidensThem() {
        val node = wg()
        for (engine in KernelEngine.entries) {
            success(EngineFixtures.request(listOf(node)), engine)
            for (key in listOf("allowedIPs", "allowedIps")) {
                for (empty in listOf("", " , ")) {
                    val request = EngineFixtures.request(listOf(node.copy(fields = node.fields + (key to empty))))
                    val result = EngineConfigs.generate(request, engine)
                    assertTrue("$engine $key empty must fail: $result", result is EngineConfigResult.Failure)
                    assertTrue((result as EngineConfigResult.Failure).errors.any { it.path.endsWith("fields.allowedIPs") })
                }
            }
        }
    }

    @Test
    fun wireGuardPrimaryEmptyCannotBeOverriddenByLegacyAlias() {
        val node = wg().let { it.copy(fields = it.fields + mapOf("allowedIPs" to "", "allowedIps" to "0.0.0.0/0")) }
        for (engine in KernelEngine.entries) {
            assertTrue(EngineConfigs.generate(EngineFixtures.request(listOf(node)), engine) is EngineConfigResult.Failure)
        }
    }

    @Test
    fun wireGuardIpv6OnlyRangesFailWhenIpv6IsDisabled() {
        val node = wg().let { it.copy(fields = it.fields + ("allowedIPs" to "fd00::/8")) }
        val request = EngineFixtures.request(listOf(node), settings = EngineFixtures.baseSettings().copy(ipv6Mode = Ipv6Mode.DISABLED))
        for (engine in KernelEngine.entries) {
            assertTrue("$engine must not emit empty peer routes", EngineConfigs.generate(request, engine) is EngineConfigResult.Failure)
        }
    }

    @Test
    fun mihomoCustomWireGuardRangesUsePeerFormConsumedByPinnedKernel() {
        val node = wg().let { it.copy(fields = it.fields + ("allowedIPs" to "10.20.0.0/16,fd00::/8")) }
        val request = EngineFixtures.request(listOf(node))
        val yaml = success(request, KernelEngine.MIHOMO).content
        assertTrue(yaml, yaml.contains("peers:"))
        assertTrue(yaml, yaml.contains("allowed-ips:"))
        assertTrue(yaml, yaml.contains("10.20.0.0/16"))
        assertTrue(yaml, yaml.contains("fd00::/8"))
        assertFalse(yaml, yaml.contains("0.0.0.0/0"))
        val off = success(request.copy(settings = request.settings.copy(ipv6Mode = Ipv6Mode.DISABLED)), KernelEngine.MIHOMO).content
        assertTrue(off, off.contains("10.20.0.0/16"))
        assertFalse(off, off.contains("fd00::/8"))
    }

    @Test
    fun mihomoRejectsAllEnabledTuicMuxFormsAndUnknownProtocols() {
        for (mux in listOf("true", "on", "1", "smux", "h2mux", "yamux", "hysteria")) {
            val node = EngineFixtures.profile("tuic", Protocols.TUIC, fields = mapOf(
                FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.PASSWORD to EngineFixtures.FAKE_PASSWORD, FieldKeys.MUX to mux,
            ))
            val result = EngineConfigs.generate(EngineFixtures.request(listOf(node)), KernelEngine.MIHOMO)
            assertTrue("$mux must fail: $result", result is EngineConfigResult.Failure)
            assertTrue((result as EngineConfigResult.Failure).errors.any { it.path.endsWith("fields.mux") })
        }
    }

    @Test
    fun mihomoVmessMuxIsEmittedRatherThanSilentlyIgnored() {
        for ((value, expected) in listOf("true" to "smux", "on" to "smux", "1" to "smux", "smux" to "smux", "h2mux" to "h2mux", "yamux" to "yamux")) {
            val node = EngineFixtures.profile("vmess", Protocols.VMESS, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.MUX to value))
            val yaml = success(EngineFixtures.request(listOf(node)), KernelEngine.MIHOMO).content
            assertTrue(yaml, yaml.contains("smux:"))
            assertTrue(yaml, yaml.contains("protocol: \"$expected\""))
        }
    }

    @Test
    fun mixedProxyPathPrecedesUserDirectRulesOnEveryEngine() {
        val node = EngineFixtures.profile("node", Protocols.VLESS, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
        for (mode in listOf(RouteMode.RULE, RouteMode.GLOBAL)) {
            val request = EngineFixtures.request(listOf(node), rules = listOf(EngineFixtures.rule("direct", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.DIRECT)),
                settings = EngineFixtures.baseSettings(mode))
            for (engine in KernelEngine.entries) {
                val result = success(request, engine)
                if (engine == KernelEngine.MIHOMO) {
                    val forced = result.content.indexOf("IN-TYPE,HTTP/HTTPS/SOCKS,${result.finalTag}")
                    assertTrue(result.content, forced >= 0)
                    if (mode == RouteMode.RULE) assertTrue(forced < result.content.indexOf("DOMAIN-SUFFIX,example.com,DIRECT"))
                } else {
                    val root = Json.parseToJsonElement(result.content).jsonObject
                    val routeKey = if (engine == KernelEngine.SING_BOX) "route" else "routing"
                    val inboundKey = if (engine == KernelEngine.SING_BOX) "inbound" else "inboundTag"
                    val outKey = if (engine == KernelEngine.SING_BOX) "outbound" else "outboundTag"
                    val rules = root.getValue(routeKey).jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
                    val forced = rules.indexOfFirst { it[inboundKey]?.jsonArray?.any { tag -> tag.jsonPrimitive.content == "mixed-in" } == true }
                    assertTrue(result.content, forced >= 0)
                    assertEquals(result.finalTag, rules[forced][outKey]?.jsonPrimitive?.content)
                    val direct = rules.indexOfFirst { it["domain_suffix"] != null && it["domain_suffix"]!!.jsonArray.any { suffix -> suffix.jsonPrimitive.content == "example.com" } ||
                        it["domain"] != null && it["domain"]!!.jsonArray.any { suffix -> suffix.jsonPrimitive.content == "domain:example.com" } }
                    if (mode == RouteMode.RULE) assertTrue("forced=$forced direct=$direct", direct > forced)
                }
            }
        }
    }

    @Test
    fun xrayMixedProxyPathReferencesSelectedBalancerWithoutInventingAnOutbound() {
        val group = ProxyGroup("auto", "automatic", GroupType.URL_TEST)
        val node = EngineFixtures.profile("node", Protocols.VLESS, groupId = group.id, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
        val result = success(EngineFixtures.request(listOf(node), groups = listOf(group)), KernelEngine.XRAY)
        val root = Json.parseToJsonElement(result.content).jsonObject
        val forced = root.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }.first {
            it["inboundTag"]?.jsonArray?.any { tag -> tag.jsonPrimitive.content == "mixed-in" } == true
        }
        assertEquals(result.finalTag, forced["balancerTag"]?.jsonPrimitive?.content)
        assertNull(forced["outboundTag"])
    }

    @Test
    fun mixedDisabledDoesNotInstallAnUnreachableForcedRule() {
        val node = EngineFixtures.profile("node", Protocols.VLESS, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
        val request = EngineFixtures.request(listOf(node), settings = EngineFixtures.baseSettings().copy(localMixedEnabled = false))
        for (engine in KernelEngine.entries) {
            val result = success(request, engine)
            assertFalse(result.content, result.content.contains("IN-TYPE,HTTP/HTTPS/SOCKS,"))
            if (engine != KernelEngine.MIHOMO) {
                val root = Json.parseToJsonElement(result.content).jsonObject
                val routeKey = if (engine == KernelEngine.SING_BOX) "route" else "routing"
                val inboundKey = if (engine == KernelEngine.SING_BOX) "inbound" else "inboundTag"
                assertFalse(root.getValue(routeKey).jsonObject.getValue("rules").jsonArray.any {
                    it.jsonObject[inboundKey]?.jsonArray?.any { tag -> tag.jsonPrimitive.content == "mixed-in" } == true
                })
            }
        }
    }

    @Test
    fun directModeOmitsProfilesAndChainProbeGroupsOnEveryEngine() {
        val automatic = ProxyGroup("auto", "automatic", GroupType.URL_TEST)
        val node = EngineFixtures.profile("node", Protocols.VLESS, groupId = automatic.id, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
        val hop = node.copy(id = "hop", groupId = null)
        val chain = ProxyGroup("chain", "chain", GroupType.CHAIN, members = listOf("group:auto", "profile:hop"))
        val request = EngineFixtures.request(listOf(node, hop), groups = listOf(automatic, chain), settings = EngineFixtures.baseSettings(RouteMode.DIRECT))
        for (engine in KernelEngine.entries) {
            val result = success(request, engine)
            assertTrue("$engine must not retain nodes", result.profileTags.isEmpty())
            assertTrue("$engine must not retain group probes/chains", result.groupTags.isEmpty())
            assertTrue(result.chainHopTags.isEmpty())
            if (engine == KernelEngine.MIHOMO) {
                assertFalse(result.content.contains("url-test"))
                assertFalse(result.content.contains("name: \"p_node\""))
            } else {
                val root = Json.parseToJsonElement(result.content).jsonObject
                val allowed = if (engine == KernelEngine.SING_BOX) setOf("direct", "direct-lan", "block") else setOf("direct", "direct-lan", "block", "dns")
                assertEquals(allowed, root.getValue("outbounds").jsonArray.map { it.jsonObject.getValue("tag").jsonPrimitive.content }.toSet())
                assertTrue(root["endpoints"]?.jsonArray?.isEmpty() != false)
            }
        }
    }
}
