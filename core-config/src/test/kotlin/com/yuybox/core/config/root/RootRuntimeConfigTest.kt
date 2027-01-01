package com.yuybox.core.config.root

import com.yuybox.core.config.*
import com.yuybox.core.model.*
import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Synthetic fixtures only. Native CI validates these exact 17 outputs with the pinned CLIs. */
class RootRuntimeConfigTest {
    private val modes = linkedMapOf(
        ServiceMode.ROOT_TPROXY to "tproxy", ServiceMode.ROOT_TUN to "tun",
        ServiceMode.ROOT_EBPF to "ebpf", ServiceMode.ROOT_TUN2SOCKS to "tun2socks",
        ServiceMode.ROOT_BPF2SOCKS to "bpf2socks", ServiceMode.ROOT_REDIRECT to "redirect",
    )
    private val node = EngineFixtures.profile(
        "root-fixture", Protocols.VLESS, server = "203.0.113.10", fields = mapOf(
            FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true", FieldKeys.SNI to "root.example.com",
        ),
    )

    private fun request(engine: KernelEngine, mode: ServiceMode, identities: Boolean = false): ConfigRequest {
        val base = EngineFixtures.baseSettings().copy(
            serviceMode = mode, defaultEngine = engine, ipv6Mode = Ipv6Mode.PROXY_ONLY,
            bypassLan = false, bypassCn = false, localMixedEnabled = true, lanShareEnabled = true,
            localSocksPort = RootPolicy.FIRST_PORT,
        )
        val rules = buildList {
            add(RouteRule("domain-first", RuleType.DOMAIN, "blocked.example.com", outbound = OutboundRefs.BLOCK, sortOrder = 0))
            if (identities) {
                add(RouteRule("package", RuleType.PACKAGE, "com.example.app", outbound = OutboundRefs.DIRECT, sortOrder = 1))
                add(RouteRule("uid", RuleType.UID, "10124", outbound = OutboundRefs.BLOCK, sortOrder = 2))
            }
            add(RouteRule("inbound", RuleType.INBOUND, "tun-in", outbound = OutboundRefs.PROXY, sortOrder = 3))
        }
        return EngineFixtures.request(listOf(node), rules = rules, settings = base.copy(
            dns = base.dns.copy(fakeIp = true, strategy = IpStrategy.IPV6_ONLY),
        )).let { it.copy(
            workingDir = "",
            platform = it.platform.copy(routeProbe = RouteProbeListener(RootPolicy.DNS_PORT, "a".repeat(64))),
        ) }
    }

    private fun plan(request: ConfigRequest): RootUidPlan = RootUidPlan.resolve(
        request.settings, request.rules, 10999, { if (it == "com.example.app") 10123 else null },
        { if (it == 10123) listOf("com.example.app") else emptyList() },
    )

    private fun success(result: ConfigResult): ConfigResult.Success {
        val codes = (result as? ConfigResult.Failure)?.errors?.joinToString { it.code + " at " + it.path }
        assertTrue(codes, result is ConfigResult.Success)
        return result as ConfigResult.Success
    }

    @Test fun allSeventeenRuntimeCombinationsCompileTheirActualListenersAndDns() {
        var combinations = 0
        for (engine in KernelEngine.entries) for ((mode, name) in modes) {
            if (engine == KernelEngine.XRAY && mode == ServiceMode.ROOT_EBPF) continue
            val request = request(engine, mode, identities = RootPolicy.preservesUid(mode))
            val plan = plan(request)
            val result = success(RootConfigCompiler.generate(request, plan))
            assertFalse(result.warnings.any { it.code == "PROXY_ONLY_SYSTEM_DNS" })
            assertFalse(result.json.contains(RouteProbeListener.TAG))
            assertFalse(result.json.contains("com.example.app"))
            assertEquals(engine == KernelEngine.XRAY && mode == ServiceMode.ROOT_TUN,
                result.warnings.any { it.code == "ROOT_TUN_USES_SOCKS_BRIDGE" })
            assertEquals(mode == ServiceMode.ROOT_REDIRECT, result.warnings.any { it.code == "ROOT_REDIRECT_UDP_BLOCKED" })
            when (engine) {
                KernelEngine.SING_BOX -> assertSingBox(result, plan, mode)
                KernelEngine.MIHOMO -> assertMihomo(result, plan, mode)
                KernelEngine.XRAY -> assertXray(result, plan, mode)
            }
            // Starting root must not make a future VPN session inherit root-only restrictions.
            assertEquals(Ipv6Mode.PROXY_ONLY, request.settings.ipv6Mode)
            assertTrue(request.settings.dns.fakeIp)
            assertEquals(IpStrategy.IPV6_ONLY, request.settings.dns.strategy)
            assertTrue(request.settings.localMixedEnabled); assertTrue(request.settings.lanShareEnabled)
            export(engine, name, result.json)
            combinations++
        }
        assertEquals(17, combinations)
    }

    private fun assertSingBox(result: ConfigResult.Success, plan: RootUidPlan, mode: ServiceMode) {
        val root = AppJson.parseToJsonElement(result.json).jsonObject
        assertTrue(root.getValue("log").jsonObject.getValue("disabled").jsonPrimitive.boolean)
        assertFalse(root.containsKey("experimental"))
        val inbounds = root.getValue("inbounds").jsonArray.map { it.jsonObject }
        val dns = inbounds.single { it.getValue("tag").jsonPrimitive.content == RootPolicy.DNS_TAG }
        assertEquals("direct", dns.getValue("type").jsonPrimitive.content)
        assertEquals("127.0.0.1", dns.getValue("listen").jsonPrimitive.content)
        assertEquals(RootPolicy.DNS_PORT, dns.getValue("listen_port").jsonPrimitive.int)
        assertFalse(dns.containsKey("network")) // Both TCP and UDP, rather than a UDP-only DNS listener.
        val traffic = inbounds.filter { it != dns }
        assertEquals(plan.tags, traffic.map { it.getValue("tag").jsonPrimitive.content })
        if (RootPolicy.usesNativeTun(mode, KernelEngine.SING_BOX)) {
            val tun = traffic.single()
            assertEquals("tun", tun.getValue("type").jsonPrimitive.content)
            assertEquals(RootPolicy.TUN_NAME, tun.getValue("interface_name").jsonPrimitive.content)
            assertEquals(listOf(RootPolicy.TUN_ADDRESS), tun.getValue("address").jsonArray.map { it.jsonPrimitive.content })
            assertFalse(tun.getValue("auto_route").jsonPrimitive.boolean)
            assertFalse(tun.getValue("auto_redirect").jsonPrimitive.boolean)
        } else {
            val expected = when {
                RootPolicy.usesBridge(mode, KernelEngine.SING_BOX) -> "socks"
                mode == ServiceMode.ROOT_REDIRECT -> "redirect"
                else -> "tproxy"
            }
            assertTrue(traffic.all { it.getValue("type").jsonPrimitive.content == expected })
            assertEquals(plan.ports, traffic.map { it.getValue("listen_port").jsonPrimitive.int })
            assertTrue(traffic.all { it.getValue("listen").jsonPrimitive.content == "127.0.0.1" })
        }
        val route = root.getValue("route").jsonObject
        assertFalse(route.containsKey("find_process"))
        val rules = route.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals(listOf(RootPolicy.DNS_TAG), rules.first().getValue("inbound").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("hijack-dns", rules.first().getValue("action").jsonPrimitive.content)
        assertTrue(rules.any { it["inbound"]?.jsonArray?.map { tag -> tag.jsonPrimitive.content } == plan.tags })
        if (plan.channelUids.isNotEmpty()) {
            assertTrue(rules.any { it["inbound"]?.jsonArray?.map { tag -> tag.jsonPrimitive.content } == listOf(RootPolicy.tag(10123)) &&
                it["outbound"]?.jsonPrimitive?.content == "direct" })
        }
        assertFalse(result.json.contains("package_name")); assertFalse(result.json.contains("user_id"))
        assertFalse(result.json.contains("fakeip"))
    }

    private fun assertMihomo(result: ConfigResult.Success, plan: RootUidPlan, mode: ServiceMode) {
        val yaml = result.json
        assertTrue(yaml.lineSequence().any { it == "ipv6: false" })
        assertTrue(yaml.contains("log-level: \"silent\""))
        assertTrue(yaml.contains("find-process-mode: \"off\""))
        assertFalse(yaml.contains("mixed-port:")); assertFalse(yaml.contains("file-descriptor:"))
        assertFalse(yaml.contains("enhanced-mode: \"fake-ip\""))
        val dns = yamlBlock(yaml, "dns")
        assertTrue(dns.contains("listen: \"127.0.0.1:${RootPolicy.DNS_PORT}\""))
        assertTrue(dns.contains("ipv6: false"))
        val listeners = yamlBlock(yaml, "listeners")
        assertEquals(plan.tags, listeners.lineSequence().filter { it.startsWith("  - name: ") }
            .map { it.substringAfter(": ").trim('\"') }.toList())
        if (RootPolicy.usesNativeTun(mode, KernelEngine.MIHOMO)) {
            assertTrue(listeners.contains("type: \"tun\""))
            assertTrue(listeners.contains("device: \"${RootPolicy.TUN_NAME}\""))
            assertTrue(listeners.contains("- \"${RootPolicy.TUN_ADDRESS}\""))
            assertTrue(listeners.contains("auto-route: false")); assertTrue(listeners.contains("auto-redirect: false"))
        } else {
            val expected = when {
                RootPolicy.usesBridge(mode, KernelEngine.MIHOMO) -> "socks"
                mode == ServiceMode.ROOT_REDIRECT -> "redir"
                else -> "tproxy"
            }
            assertEquals(plan.tags.size, listeners.lineSequence().count { it.trim() == "type: \"$expected\"" })
            assertEquals(plan.ports, listeners.lineSequence().filter { it.trim().startsWith("port: ") }
                .map { it.substringAfter(": ").toInt() }.toList())
            assertEquals(plan.tags.size, listeners.lineSequence().count { it.trim() == "listen: \"127.0.0.1\"" })
            if (expected != "redir") assertEquals(plan.tags.size, listeners.lineSequence().count { it.trim() == "udp: true" })
        }
        val rules = yamlRules(yaml)
        assertFalse(rules.any { it.startsWith("PROCESS-") || it.startsWith("UID,") })
        plan.tags.forEach { assertTrue(rules.any { rule -> rule.startsWith("IN-NAME,$it,") }) }
        if (plan.channelUids.isNotEmpty()) assertTrue(rules.contains("IN-NAME,${RootPolicy.tag(10123)},DIRECT"))
    }

    private fun assertXray(result: ConfigResult.Success, plan: RootUidPlan, mode: ServiceMode) {
        val root = AppJson.parseToJsonElement(result.json).jsonObject
        val inbounds = root.getValue("inbounds").jsonArray.map { it.jsonObject }
        val dns = inbounds.single { it.getValue("tag").jsonPrimitive.content == RootPolicy.DNS_TAG }
        assertEquals("dokodemo-door", dns.getValue("protocol").jsonPrimitive.content)
        assertEquals("127.0.0.1", dns.getValue("listen").jsonPrimitive.content)
        assertEquals(RootPolicy.DNS_PORT, dns.getValue("port").jsonPrimitive.int)
        assertEquals("tcp,udp", dns.getValue("settings").jsonObject.getValue("network").jsonPrimitive.content)
        assertFalse(dns.containsKey("sniffing"))
        val traffic = inbounds.filter { it != dns }
        assertEquals(plan.tags, traffic.map { it.getValue("tag").jsonPrimitive.content })
        assertEquals(plan.ports, traffic.map { it.getValue("port").jsonPrimitive.int })
        assertTrue(traffic.all { it.getValue("listen").jsonPrimitive.content == "127.0.0.1" })
        for (inbound in traffic) {
            assertEquals(false, inbound.getValue("sniffing").jsonObject.getValue("routeOnly").jsonPrimitive.boolean)
            val settings = inbound.getValue("settings").jsonObject
            if (RootPolicy.usesBridge(mode, KernelEngine.XRAY)) {
                assertEquals("socks", inbound.getValue("protocol").jsonPrimitive.content)
                assertTrue(settings.getValue("udp").jsonPrimitive.boolean)
                assertFalse(inbound.containsKey("streamSettings"))
            } else {
                assertEquals("dokodemo-door", inbound.getValue("protocol").jsonPrimitive.content)
                assertTrue(settings.getValue("followRedirect").jsonPrimitive.boolean)
                assertEquals(if (mode == ServiceMode.ROOT_REDIRECT) "tcp" else "tcp,udp", settings.getValue("network").jsonPrimitive.content)
                assertEquals(if (mode == ServiceMode.ROOT_REDIRECT) "redirect" else "tproxy",
                    inbound.getValue("streamSettings").jsonObject.getValue("sockopt").jsonObject.getValue("tproxy").jsonPrimitive.content)
            }
        }
        val rules = root.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertEquals(listOf(RootPolicy.DNS_TAG), rules.first().getValue("inboundTag").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("dns", rules.first().getValue("outboundTag").jsonPrimitive.content)
        assertTrue(rules.any { it["inboundTag"]?.jsonArray?.map { tag -> tag.jsonPrimitive.content } == plan.tags })
        val dnsOutbound = root.getValue("outbounds").jsonArray.single { it.jsonObject["tag"]?.jsonPrimitive?.content == "dns" }.jsonObject
        val aaaa = dnsOutbound.getValue("settings").jsonObject.getValue("rules").jsonArray.first().jsonObject
        assertEquals("28", aaaa.getValue("qType").jsonPrimitive.content)
        assertEquals("return", aaaa.getValue("action").jsonPrimitive.content)
        assertEquals(0, aaaa.getValue("rCode").jsonPrimitive.int)
        assertEquals("UseIPv4", root.getValue("dns").jsonObject.getValue("queryStrategy").jsonPrimitive.content)
        assertEquals("none", root.getValue("log").jsonObject.getValue("access").jsonPrimitive.content)
        assertFalse(root.containsKey("fakeDns")); assertFalse(result.json.contains("yuy-app-uid"))
    }

    @Test fun unsupportedXrayEbpfCannotBecomeAnEmptyOrDifferentRuntime() {
        val request = request(KernelEngine.XRAY, ServiceMode.ROOT_EBPF)
        assertCode(RootError.ROOT_ENGINE_UNSUPPORTED) { RootConfigCompiler.generate(request, plan(request)) }
    }

    @Test fun ordinaryGeneratorsRejectRootModesEvenWhenAMixedListenerIsEnabled() {
        for (engine in KernelEngine.entries) for (mode in modes.keys) for (mixed in listOf(false, true)) {
            val request = request(engine, mode).let { it.copy(
                settings = it.settings.copy(localMixedEnabled = mixed, lanShareEnabled = false),
                rules = emptyList(),
            ) }
            val result = EngineConfigs.generate(request, engine)
            assertTrue("$engine $mode mixed=$mixed must use RootConfigCompiler", result is EngineConfigResult.Failure)
            assertTrue((result as EngineConfigResult.Failure).errors.any {
                it.code.removePrefix(EngineCapabilities.ERROR_CODE_PREFIX) == "ROOT_COMPILER_REQUIRED" &&
                    it.path == "settings.serviceMode"
            })
            assertTrue(EngineCapabilities.validate(request, engine).any {
                it.code == EngineCapabilities.errorCode("ROOT_COMPILER_REQUIRED")
            })
        }
    }

    @Test fun compilerRejectsIdentityRulesOnModesWithoutUidEvenWithAPreconstructedPlan() {
        for (engine in KernelEngine.entries) for (mode in modes.keys.filterNot(RootPolicy::preservesUid)) {
            if (engine == KernelEngine.XRAY && mode == ServiceMode.ROOT_EBPF) continue
            val request = request(engine, mode, identities = true)
            val plan = RootUidPlan(10999, false, emptySet(), listOf(10123, 10124), mapOf("com.example.app" to 10123))
            assertCode(RootError.ROOT_APP_RULE_UNSUPPORTED) { RootConfigCompiler.generate(request, plan) }
        }
    }

    @Test fun everyTunAndBridgeCombinationCompilesEquivalentCaptureScopeApplicationRules() {
        for (engine in KernelEngine.entries) for (mode in modes.keys.filterNot(RootPolicy::preservesUid)) {
            if (engine == KernelEngine.XRAY && mode == ServiceMode.ROOT_EBPF) continue
            val request = request(engine, mode, identities = true).let { it.copy(settings = it.settings.copy(
                perAppVpnEnabled = true, perAppVpnMode = PerAppVpnMode.ALLOWLIST,
                perAppVpnPackages = listOf("com.example.app"),
            )) }
            val originalRules = request.rules.toList()
            val plan = plan(request)
            assertTrue(plan.channelUids.isEmpty()); assertEquals(setOf(10123), plan.scopeUids)
            val result = success(RootConfigCompiler.generate(request, plan))
            assertTrue(result.warnings.any { it.code == "ROOT_APP_RULE_SCOPE_SPECIALIZED" })
            assertFalse(result.json.contains("root-uid-")); assertFalse(result.json.contains("com.example.app"))
            assertEquals(originalRules, request.rules)
            when (engine) {
                KernelEngine.SING_BOX -> {
                    assertSingBox(result, plan, mode)
                    val rules = AppJson.parseToJsonElement(result.json).jsonObject.getValue("route").jsonObject.getValue("rules").jsonArray
                    assertTrue(rules.any { it.jsonObject["inbound"]?.jsonArray?.map { tag -> tag.jsonPrimitive.content } == plan.tags &&
                        it.jsonObject["outbound"]?.jsonPrimitive?.content == "direct" })
                }
                KernelEngine.MIHOMO -> {
                    assertMihomo(result, plan, mode)
                    assertTrue(yamlRules(result.json).contains("IN-NAME,root-default,DIRECT"))
                }
                KernelEngine.XRAY -> {
                    assertXray(result, plan, mode)
                    val rules = AppJson.parseToJsonElement(result.json).jsonObject.getValue("routing").jsonObject.getValue("rules").jsonArray
                    assertTrue(rules.any { it.jsonObject["inboundTag"]?.jsonArray?.map { tag -> tag.jsonPrimitive.content } == plan.tags &&
                        it.jsonObject["outboundTag"]?.jsonPrimitive?.content == "direct" })
                }
            }
        }
    }

    @Test fun compilerRechecksActualIdentityDependenceWithAnEmptyHandcraftedPlan() {
        for (engine in KernelEngine.entries) for (mode in modes.keys.filterNot(RootPolicy::preservesUid)) {
            if (engine == KernelEngine.XRAY && mode == ServiceMode.ROOT_EBPF) continue
            val request = request(engine, mode, identities = true)
            val plan = RootUidPlan(10999, false, emptySet(), emptyList(), mapOf("com.example.app" to 10123))
            try { RootConfigCompiler.generate(request, plan); fail() } catch (failure: RootFailure) {
                assertEquals(RootError.ROOT_APP_RULE_UNSUPPORTED, failure.code)
                assertEquals(1, failure.ruleIndex); assertEquals(RuleType.PACKAGE, failure.ruleType)
            }
        }
    }

    @Test fun globalAndDirectNeverResolveOrActivateIdentityRulesAcrossAllModes() {
        for (engine in KernelEngine.entries) for (mode in modes.keys) for (routeMode in listOf(RouteMode.GLOBAL, RouteMode.DIRECT)) {
            if (engine == KernelEngine.XRAY && mode == ServiceMode.ROOT_EBPF) continue
            val request = request(engine, mode).let { it.copy(
                settings = it.settings.copy(routeMode = routeMode),
                rules = listOf(RouteRule("inactive", RuleType.PACKAGE, "uninstalled.example")),
            ) }
            val plan = plan(request)
            assertEquals(listOf(RootPolicy.DEFAULT_TAG), plan.tags)
            val result = success(RootConfigCompiler.generate(request, plan))
            assertFalse(result.json.contains("uninstalled.example"))
            assertFalse(result.json.contains("root-uid-"))
            when (engine) {
                KernelEngine.SING_BOX -> assertEquals(if (routeMode == RouteMode.DIRECT) "direct" else result.finalTag,
                    AppJson.parseToJsonElement(result.json).jsonObject.getValue("route").jsonObject.getValue("final").jsonPrimitive.content)
                KernelEngine.MIHOMO -> assertEquals(if (routeMode == RouteMode.DIRECT) "MATCH,DIRECT" else "MATCH,GLOBAL", yamlRules(result.json).last())
                KernelEngine.XRAY -> assertEquals(if (routeMode == RouteMode.DIRECT) "direct" else result.finalTag,
                    AppJson.parseToJsonElement(result.json).jsonObject.getValue("routing").jsonObject.getValue("rules").jsonArray.last().jsonObject.getValue("outboundTag").jsonPrimitive.content)
            }
        }
    }

    @Test fun trustedInboundNamesDoNotWeakenOrdinaryValidationOrAcceptUninstalledListeners() {
        for (engine in KernelEngine.entries) {
            val request = request(engine, ServiceMode.ROOT_TPROXY).let { it.copy(
                settings = RootPolicy.sessionSettings(it.settings).copy(serviceMode = ServiceMode.VPN),
                rules = listOf(RouteRule("forged", RuleType.INBOUND, RootPolicy.DEFAULT_TAG)),
            ) }
            assertTrue(EngineConfigs.generate(request, engine) is EngineConfigResult.Failure)
            val root = request.copy(settings = request.settings.copy(serviceMode = ServiceMode.ROOT_TPROXY),
                rules = listOf(RouteRule("forged", RuleType.INBOUND, "root-uid-10124")))
            val invalid = RootConfigCompiler.generate(root, plan(root))
            assertTrue(invalid is ConfigResult.Failure)
        }
    }

    @Test fun activeEngineOverrideIsHonoredAndDormantOverridesDoNotBlockAnotherCore() {
        for (engine in KernelEngine.entries) {
            val request = request(KernelEngine.SING_BOX, ServiceMode.ROOT_TPROXY).let { it.copy(profiles = listOf(
                node.copy(engineOverride = engine),
                EngineFixtures.profile("dormant", Protocols.WIREGUARD, server = "198.51.100.10", engineOverride = KernelEngine.MIHOMO),
            )) }
            val result = success(RootConfigCompiler.generate(request, plan(request)))
            when (engine) {
                KernelEngine.SING_BOX -> assertTrue(result.json.contains("\"type\": \"tproxy\""))
                KernelEngine.MIHOMO -> assertTrue(result.json.contains("type: \"tproxy\""))
                KernelEngine.XRAY -> assertTrue(result.json.contains("\"protocol\": \"dokodemo-door\""))
            }
        }
    }

    private fun yamlBlock(yaml: String, key: String): String = yaml.lineSequence()
        .dropWhile { !it.startsWith("$key:") }.drop(1)
        .takeWhile { it.startsWith(" ") || it.isBlank() }.joinToString("\n")

    private fun yamlRules(yaml: String): List<String> = yamlBlock(yaml, "rules").lineSequence()
        .filter { it.trim().startsWith("- ") }.map {
            AppJson.parseToJsonElement(it.trim().removePrefix("- ")).jsonPrimitive.content
        }.toList()

    private fun export(engine: KernelEngine, name: String, content: String) {
        if (System.getenv("YUYBOX_DUMP_KERNEL_CONFIGS") != "1") return
        val prefix = when (engine) {
            KernelEngine.SING_BOX -> "singbox"
            KernelEngine.MIHOMO -> "mihomo"
            KernelEngine.XRAY -> "xray"
        }
        val dir = File("build/root-runtime-configs").apply { mkdirs() }
        File(dir, "$prefix-$name.${RootPolicy.extension(engine)}").writeText(content)
    }

    private fun assertCode(code: RootError, block: () -> Unit) {
        try { block(); fail("expected " + code) } catch (failure: RootFailure) { assertEquals(code, failure.code) }
    }
}
