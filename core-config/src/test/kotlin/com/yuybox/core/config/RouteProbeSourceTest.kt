package com.yuybox.core.config

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class RouteProbeSourceTest {
    private val source = "127.1.2.3"

    @Test fun platformRejectsWildcardsDefaultLoopbackAndMalformedLiterals() {
        for (invalid in listOf("127.0.0.1", "127.0.1.5", "::1", "0.0.0.0/0", "192.0.2.1", "127.1.2.256", "127.01.2.3", "127.1.2.3,any")) {
            assertThrows(IllegalArgumentException::class.java) { ConfigPlatform(routeProbeSource = invalid) }
        }
        repeat(20) { assertTrue(RouteProbeSource.valid(RouteProbeSource.newAddress())) }
    }

    @Test fun onlyDiagnosticHttpsCanReachUserRulesFromTheExistingMixedListener() {
        val node = EngineFixtures.profile("node", Protocols.VLESS, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
        val rule = EngineFixtures.rule("deny", RuleType.DOMAIN, "unit.example", OutboundRefs.BLOCK)
        val base = EngineFixtures.request(listOf(node), rules = listOf(rule))
        for (engine in KernelEngine.entries) for (mode in RouteMode.entries) for (enabled in listOf(false, true)) {
            val request = base.copy(
                platform = base.platform.copy(routeProbeSource = source),
                settings = base.settings.copy(localMixedEnabled = enabled, routeMode = mode),
            )
            val result = EngineConfigs.generate(request, engine) as EngineConfigResult.Success
            val baseline = EngineConfigs.generate(request.copy(platform = base.platform), engine) as EngineConfigResult.Success
            if (mode != RouteMode.RULE || !enabled) {
                assertEquals(baseline.content, result.content)
                continue
            }
            val text = result.content
            assertTrue(text.indexOf("$source/32") in 0 until text.lastIndexOf("unit.example"))
            if (engine == KernelEngine.MIHOMO) {
                val expected = "AND,((IN-TYPE,HTTP/HTTPS/SOCKS),(NOT,((AND,((SRC-IP-CIDR,$source/32),(NETWORK,tcp),(DST-PORT,443))))))," + result.finalTag
                assertTrue(text.contains(expected))
                assertEquals(baseline.content, text.replace(expected, "IN-TYPE,HTTP/HTTPS/SOCKS," + result.finalTag))
                continue
            }
            val json = Json.parseToJsonElement(text).jsonObject
            assertEquals(Json.parseToJsonElement(baseline.content).jsonObject["inbounds"], json["inbounds"])
            if (engine == KernelEngine.SING_BOX) {
                val guard = json.getValue("route").jsonObject.getValue("rules").jsonArray.first { "$source/32" in it.toString() }.jsonObject
                assertEquals(result.finalTag, guard.getValue("outbound").jsonPrimitive.content)
                assertEquals("and", guard.getValue("mode").jsonPrimitive.content)
                val conditions = guard.getValue("rules").jsonArray
                assertEquals("mixed-in", conditions[0].jsonObject.getValue("inbound").jsonPrimitive.content)
                assertEquals(Json.parseToJsonElement("""{"source_ip_cidr":"$source/32","network":"tcp","port":443,"invert":true}"""), conditions[1])
            } else {
                val guards = json.getValue("routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }.filter {
                    it["inboundTag"]?.jsonArray?.singleOrNull()?.jsonPrimitive?.content == "mixed-in"
                }
                assertEquals(3, guards.size)
                assertTrue(guards.all { it.getValue("outboundTag").jsonPrimitive.content == result.finalTag })
                assertEquals("!$source/32", guards[0].getValue("sourceIP").jsonArray.single().jsonPrimitive.content)
                assertEquals("udp", guards[1].getValue("network").jsonPrimitive.content)
                assertEquals("1-442,444-65535", guards[2].getValue("port").jsonPrimitive.content)
            }
        }
    }
}
