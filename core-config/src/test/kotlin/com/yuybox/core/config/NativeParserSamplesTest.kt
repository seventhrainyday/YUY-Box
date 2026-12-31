package com.yuybox.core.config

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RouteMode
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** CI hands these production-generated configurations to the exact pinned native parsers. */
class NativeParserSamplesTest {
    private fun sample(name: String, request: ConfigRequest, engine: KernelEngine) {
        val directory = when (engine) {
            KernelEngine.SING_BOX -> "singbox"
            KernelEngine.MIHOMO -> "mihomo"
            KernelEngine.XRAY -> "xray"
        }
        // Native Xray -test opens the generated access/error logs. Supply a real writable
        // working directory through the production request, retaining both log settings.
        val workingDir = Path.of("build/native-parser-work", directory, name).toAbsolutePath()
        Files.createDirectories(workingDir)
        val result = EngineConfigs.generate(request.copy(workingDir = workingDir.toString()), engine)
        assertTrue("$name / $engine: $result", result is EngineConfigResult.Success)
        result as EngineConfigResult.Success
        if (engine == KernelEngine.XRAY) {
            val log = Json.parseToJsonElement(result.content).jsonObject.getValue("log").jsonObject
            assertEquals(workingDir.resolve("xray-access.log").toString(), log.getValue("access").jsonPrimitive.content)
            assertEquals(workingDir.resolve("xray-error.log").toString(), log.getValue("error").jsonPrimitive.content)
            assertTrue(Files.isDirectory(workingDir))
        }
        if (System.getenv("YUYBOX_DUMP_KERNEL_CONFIGS") != "1") return
        val extension = if (engine == KernelEngine.MIHOMO) "yaml" else "json"
        val path = Path.of("build/native-parser-configs", directory, "$name.$extension")
        Files.createDirectories(path.parent)
        Files.writeString(path, result.content)
    }

    @Test fun lanDnsAndMixedInboundAcrossModes() {
        // Xray 26.12.22 treats TEST-NET-3 as non-private. Use a TLS-enabled fixture
        // on all engines, without weakening the transport policy or skipping any mode.
        val node = EngineFixtures.profile("node", Protocols.VLESS, server = "203.0.113.10",
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true", FieldKeys.SNI to "node.example.com"))
        for (engine in KernelEngine.values()) for (mode in RouteMode.values()) {
            for (fakeIp in listOf(false, true)) for (privateDns in listOf(false, true)) {
                val base = EngineFixtures.request(listOf(node), settings = EngineFixtures.baseSettings(mode))
                val request = base.copy(
                    settings = base.settings.copy(
                        dns = base.settings.dns.copy(fakeIp = fakeIp),
                        // Exercise an authenticated probe alone and alongside the public mixed listener.
                        localMixedEnabled = mode != RouteMode.RULE || !privateDns || fakeIp,
                    ),
                    platform = base.platform.copy(
                        lanDnsServers = if (privateDns) listOf("192.168.1.53") else emptyList(),
                        routeProbe = if (mode == RouteMode.RULE && privateDns) RouteProbeListener(2081, "a".repeat(64)) else null,
                    ),
                )
                sample("${mode.name.lowercase()}-fake$fakeIp-lan$privateDns", request, engine)
            }
        }
    }

    @Test fun explicitRealityAndCustomWireGuardRanges() {
        val reality = EngineFixtures.profile("reality", Protocols.VLESS, server = "203.0.113.10", fields = mapOf(
            FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true",
            FieldKeys.REALITY to "true", FieldKeys.PUBLIC_KEY to EngineFixtures.FAKE_REALITY_PUBLIC_KEY,
            FieldKeys.SNI to "edge.example.com", FieldKeys.SHORT_ID to "01234567",
        ))
        val wg = EngineFixtures.profile("wg", Protocols.WIREGUARD, server = "203.0.113.20", fields = mapOf(
            "privateKey" to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "peerPublicKey" to "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
            "localAddress" to "10.0.0.2/32", "allowedIPs" to "10.1.0.0/16",
        ))
        for (engine in KernelEngine.values()) {
            sample("explicit-reality", EngineFixtures.request(listOf(reality)), engine)
            sample("wireguard-custom-ranges", EngineFixtures.request(listOf(wg)), engine)
        }
    }

    @Test fun lanNodeBootstrapAndWireGuardEndpointResolver() {
        val node = EngineFixtures.profile("lan-node", Protocols.VLESS, server = "proxy.home.arpa",
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
        val wg = EngineFixtures.profile("lan-wg", Protocols.WIREGUARD, server = "wg.lan", fields = mapOf(
            FieldKeys.PRIVATE_KEY to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            FieldKeys.PEER_PUBLIC_KEY to "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
            FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32", "allowedIPs" to "10.1.0.0/16",
        ))
        for (engine in KernelEngine.entries) {
            val base = EngineFixtures.request(listOf(node))
            sample("lan-node-bootstrap", base.copy(
                platform = base.platform.copy(lanDnsServers = listOf("192.168.1.53")),
            ), engine)
            // Xray rejects domain-based WireGuard peers because its native endpoint
            // resolver cannot honor the configured DNS path. The other two support it.
            if (engine == KernelEngine.XRAY) continue
            val wgBase = EngineFixtures.request(listOf(wg))
            sample("lan-wireguard-endpoint-bootstrap", wgBase.copy(
                platform = wgBase.platform.copy(lanDnsServers = listOf("192.168.1.53")),
            ), engine)
        }
    }
}
