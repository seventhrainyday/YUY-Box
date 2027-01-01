package com.yuybox.core.config.root

import com.yuybox.core.config.*
import com.yuybox.core.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RootConfigCompilerTest {
    private val settings = AppSettings(serviceMode = ServiceMode.ROOT_TPROXY, ipv6Mode = Ipv6Mode.DISABLED, bypassLan = false, bypassCn = false)
        .let { it.copy(dns = it.dns.copy(fakeIp = false)) }
    private fun success(result: ConfigResult): ConfigResult.Success {
        assertTrue((result as? ConfigResult.Failure)?.errors?.joinToString { it.code + " at " + it.path },
            result is ConfigResult.Success)
        return result as ConfigResult.Success
    }
    @Test fun identityIsCompiledToTrustedInboundWithoutTunOrProcessLookup() {
        val rules = listOf(RouteRule("a", RuleType.PACKAGE, "example.app", outbound = OutboundRefs.DIRECT, invert = true),
            RouteRule("b", RuleType.UID, "10124", outbound = OutboundRefs.BLOCK))
        val request = ConfigRequest(profiles = listOf(ProxyProfile("p", "socks", server = "example.com", port = 1080)),
            groups = emptyList(), rules = rules, selectedProfileId = "p", settings = settings)
        val plan = RootUidPlan.resolve(settings, rules, 10999, { 10123 }, { listOf("example.app") })
        val result = success(RootConfigCompiler.generate(request, plan))
        if (System.getenv("YUYBOX_DUMP_KERNEL_CONFIGS") == "1") {
            val dir = java.io.File("build/root-tproxy-configs").apply { mkdirs() }
            java.io.File(dir, "uid-rules.json").writeText(result.json)
        }
        val json = AppJson.parseToJsonElement(result.json).jsonObject
        val inbounds = json.getValue("inbounds").jsonArray
        assertEquals(4, inbounds.size)
        assertTrue(inbounds.filter { it.jsonObject.getValue("tag").jsonPrimitive.content != RootPolicy.DNS_TAG }
            .all { it.jsonObject.getValue("type").jsonPrimitive.content == "tproxy" })
        assertTrue(inbounds.all { it.jsonObject.getValue("listen").jsonPrimitive.content == "127.0.0.1" })
        val dns = inbounds.single { it.jsonObject.getValue("tag").jsonPrimitive.content == RootPolicy.DNS_TAG }.jsonObject
        assertEquals("direct", dns.getValue("type").jsonPrimitive.content)
        assertEquals(RootPolicy.DNS_PORT, dns.getValue("listen_port").jsonPrimitive.int)
        val route = json.getValue("route").jsonObject
        assertFalse(route.containsKey("find_process"))
        val compiled = route.getValue("rules").jsonArray.map { it.jsonObject }
        val first = compiled.single { it["inbound"]?.toString()?.contains("root-uid-10123") == true }
        assertEquals(true, first.getValue("invert").jsonPrimitive.boolean)
        assertFalse(result.json.contains("package_name")); assertFalse(result.json.contains("user_id"))
    }
    @Test fun globalAndDirectDoNotResolveInactivePackageRules() {
        for (mode in listOf(RouteMode.GLOBAL, RouteMode.DIRECT)) {
            val configured = settings.copy(routeMode = mode)
            val request = ConfigRequest(profiles = listOf(ProxyProfile("p", "socks", server = "example.com", port = 1080)),
                groups = emptyList(), rules = listOf(RouteRule("inactive", RuleType.PACKAGE, "uninstalled.app")),
                selectedProfileId = "p", settings = configured)
            val plan = RootUidPlan.resolve(configured, request.rules, 10999, { null }, { emptyList() })
            val result = success(RootConfigCompiler.generate(request, plan))
            val route = AppJson.parseToJsonElement(result.json).jsonObject.getValue("route").jsonObject
            assertEquals(if (mode == RouteMode.DIRECT) "direct" else result.finalTag, route.getValue("final").jsonPrimitive.content)
            assertEquals(listOf("root-default"), plan.tags)
            if (System.getenv("YUYBOX_DUMP_KERNEL_CONFIGS") == "1") {
                val dir = java.io.File("build/root-tproxy-configs").apply { mkdirs() }
                java.io.File(dir, mode.name.lowercase() + ".json").writeText(result.json)
            }
        }
    }
    @Test fun rootSuppliesItsOwnInboundWithoutWeakeningProxyOnlyValidation() {
        val request = ConfigRequest(listOf(ProxyProfile("p", "socks", server = "example.com", port = 1080)),
            emptyList(), emptyList(), "p", settings.copy(serviceMode = ServiceMode.PROXY_ONLY))
        val ordinary = ConfigGenerator.generate(request) as ConfigResult.Failure
        assertTrue(ordinary.errors.any { it.code == "NO_INBOUND" })
        val plan = RootUidPlan.resolve(request.settings, request.rules, 10999, { null }, { emptyList() })
        val root = success(RootConfigCompiler.generate(request, plan))
        assertFalse(root.json.contains("mixed-in"))
        assertFalse(root.json.contains("tun-in"))
    }

    @Test fun tunAliasCoversAllTrustedRootChannels() {
        val rules = listOf(RouteRule("uid", RuleType.UID, "10123", outbound = OutboundRefs.BLOCK),
            RouteRule("inbound", RuleType.INBOUND, "tun-in", outbound = OutboundRefs.DIRECT))
        val request = ConfigRequest(listOf(ProxyProfile("p", "socks", server = "example.com", port = 1080)),
            emptyList(), rules, "p", settings)
        val plan = RootUidPlan.resolve(settings, rules, 10999, { null }, { emptyList() })
        val root = AppJson.parseToJsonElement(success(RootConfigCompiler.generate(request, plan)).json).jsonObject
        val compiled = root.getValue("route").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
        assertTrue(compiled.any { it["inbound"]?.jsonArray?.map { tag -> tag.jsonPrimitive.content } == plan.tags })
    }

    @Test fun unknownRootTagIsRejectedAndOrdinaryRulesCannotUseTrustedTags() {
        val profile = ProxyProfile("p", "socks", server = "example.com", port = 1080)
        val request = ConfigRequest(listOf(profile), emptyList(), listOf(
            RouteRule("uid", RuleType.UID, "10123", outbound = OutboundRefs.BLOCK),
            RouteRule("inbound", RuleType.INBOUND, "root-uid-10124", outbound = OutboundRefs.DIRECT)), "p", settings)
        val plan = RootUidPlan.resolve(settings, request.rules, 10999, { null }, { emptyList() })
        val invalid = RootConfigCompiler.generate(request, plan) as ConfigResult.Failure
        assertTrue(invalid.errors.any { it.code == "ERROR_INVALID_RULE" })
        val ordinary = ConfigGenerator.generate(request.copy(rules = listOf(
            RouteRule("inbound", RuleType.INBOUND, "root-uid-10123", outbound = OutboundRefs.DIRECT)))) as ConfigResult.Failure
        assertTrue(ordinary.errors.any { it.code == "ERROR_INVALID_RULE" })
    }
}
