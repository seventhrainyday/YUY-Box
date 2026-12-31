package com.yuybox.core.config.root

import com.yuybox.core.config.*
import com.yuybox.core.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RootConfigCompilerTest {
    private val settings = AppSettings(ipv6Mode = Ipv6Mode.DISABLED, bypassLan = false, bypassCn = false)
        .let { it.copy(dns = it.dns.copy(fakeIp = false)) }
    @Test fun identityIsCompiledToTrustedInboundWithoutTunOrProcessLookup() {
        val rules = listOf(RouteRule("a", RuleType.PACKAGE, "example.app", outbound = OutboundRefs.DIRECT, invert = true),
            RouteRule("b", RuleType.UID, "10124", outbound = OutboundRefs.BLOCK))
        val request = ConfigRequest(profiles = listOf(ProxyProfile("p", "socks", server = "example.com", port = 1080)),
            groups = emptyList(), rules = rules, selectedProfileId = "p", settings = settings)
        val plan = RootUidPlan.resolve(settings, rules, 10999, { 10123 }, { listOf("example.app") })
        val result = RootConfigCompiler.generate(request, plan) as ConfigResult.Success
        if (System.getenv("YUYBOX_DUMP_KERNEL_CONFIGS") == "1") {
            val dir = java.io.File("build/root-tproxy-configs").apply { mkdirs() }
            java.io.File(dir, "uid-rules.json").writeText(result.json)
        }
        val json = AppJson.parseToJsonElement(result.json).jsonObject
        val inbounds = json.getValue("inbounds").jsonArray
        assertEquals(3, inbounds.size)
        assertTrue(inbounds.all { it.jsonObject.getValue("type").jsonPrimitive.content == "tproxy" })
        assertTrue(inbounds.all { it.jsonObject.getValue("listen").jsonPrimitive.content == "127.0.0.1" })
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
            val result = RootConfigCompiler.generate(request, plan) as ConfigResult.Success
            val route = AppJson.parseToJsonElement(result.json).jsonObject.getValue("route").jsonObject
            assertEquals(if (mode == RouteMode.DIRECT) "direct" else result.finalTag, route.getValue("final").jsonPrimitive.content)
            assertEquals(listOf("root-default"), plan.tags)
            if (System.getenv("YUYBOX_DUMP_KERNEL_CONFIGS") == "1") {
                val dir = java.io.File("build/root-tproxy-configs").apply { mkdirs() }
                java.io.File(dir, mode.name.lowercase() + ".json").writeText(result.json)
            }
        }
    }

}
