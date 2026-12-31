package com.yuybox.core.config

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class RouteProbeSourceTest {
    private val probe = RouteProbeListener(2081, "0123456789abcdef".repeat(4))
    private val node = EngineFixtures.profile("node", Protocols.VLESS, fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID))
    private val base = EngineFixtures.request(listOf(node), rules = listOf(
        EngineFixtures.rule("deny", RuleType.DOMAIN, "unit.example", OutboundRefs.BLOCK),
        EngineFixtures.rule("mixed", RuleType.INBOUND, "mixed-in", OutboundRefs.DIRECT),
    ))

    @Test fun sourceIdentifiesConnectionsOnlyAndPrivateListenerValidatesItsOwnCredentials() {
        for (invalid in listOf("127.0.0.1", "127.0.1.5", "::1", "0.0.0.0/0", "192.0.2.1", "127.1.2.256", "127.01.2.3", "127.1.2.3,any")) {
            assertFalse(RouteProbeSource.valid(invalid))
        }
        repeat(20) { assertTrue(RouteProbeSource.valid(RouteProbeSource.newAddress())) }
        for (invalid in listOf("", "a".repeat(63), "a".repeat(65), "A".repeat(64), "z".repeat(64), "a".repeat(63) + "\n")) {
            assertThrows(IllegalArgumentException::class.java) { RouteProbeListener(probe.port, invalid) }
        }
        for (invalid in listOf(0, 65536)) {
            assertThrows(IllegalArgumentException::class.java) { RouteProbeListener(invalid, probe.password) }
        }
        assertFalse(probe.password in ConfigPlatform(routeProbe = probe).toString())
    }

    @Test fun rejectsConflictingMixedAndProbePortsWithoutExposingThePassword() {
        val conflict = RouteProbeListener(base.settings.localSocksPort, probe.password)
        val request = base.copy(platform = base.platform.copy(routeProbe = conflict))
        for (engine in KernelEngine.entries) {
            val result = EngineConfigs.generate(request, engine) as EngineConfigResult.Failure
            assertTrue(result.errors.any { it.path == "platform.routeProbe.port" })
            assertFalse(probe.password in result.toString())
        }
    }

    @Test fun authenticatedProbeListenerGuardsAgainstPlainHttpEvenOnTcp443() {
        for (engine in KernelEngine.entries) for (mode in RouteMode.entries) for (shared in listOf(null, false, true)) {
            val request = base.copy(
                platform = base.platform.copy(routeProbe = probe),
                settings = base.settings.copy(
                    localMixedEnabled = shared != null, routeMode = mode, lanShareEnabled = shared == true,
                    lanUsername = "lan-user", lanPassword = EngineFixtures.FAKE_PASSWORD,
                ),
            )
            val result = EngineConfigs.generate(request, engine) as EngineConfigResult.Success
            val baseline = EngineConfigs.generate(request.copy(platform = base.platform), engine) as EngineConfigResult.Success
            assertFalse(RouteProbeListener.TAG in baseline.content)
            if (mode != RouteMode.RULE && !(engine == KernelEngine.XRAY && mode == RouteMode.GLOBAL)) {
                assertEquals(baseline.content, result.content)
                continue
            }
            val text = result.content
            val mixed = shared != null
            assertEquals(shared == true, EngineFixtures.FAKE_PASSWORD in text)
            assertTrue(probe.password in text)
            assertFalse(probe.password in ConfigRedactor.redactJson(text))
            if (engine == KernelEngine.MIHOMO) {
                assertFalse("SRC-IP-CIDR" in text)
                val guard = "AND,((IN-NAME,route-probe),(NOT,((AND,((IN-TYPE,HTTPS),(NETWORK,tcp),(DST-PORT,443)))))),REJECT"
                val force = "AND,((IN-TYPE,HTTP/HTTPS/SOCKS),(NOT,((IN-NAME,route-probe))))," + result.finalTag
                val rules = text.substringAfter("\nrules:\n").lineSequence().takeWhile { it.startsWith("  - ") }
                    .map { it.removePrefix("  - ").removeSurrounding("\"") }.toList()
                // Only IP safety rejects may precede the private listener and mixed-port guards.
                val guards = if (mixed) listOf(guard, force) else listOf(guard)
                assertEquals(guards, rules.dropWhile { it.endsWith(",REJECT,no-resolve") }.take(guards.size))
                assertTrue(rules.indexOf(guards.last()) < rules.indexOf("DOMAIN,unit.example,REJECT"))
                assertEquals(mixed, "mixed-port:" in text)
                assertEquals(mixed, force in rules)
                assertFalse("IN-TYPE,HTTP/HTTPS/SOCKS," + result.finalTag in rules)
                assertTrue("IN-TYPE,HTTP/HTTPS/SOCKS,DIRECT" in text)
                assertTrue("""
                    listeners:
                      - name: "route-probe"
                        type: "http"
                        listen: "127.0.0.1"
                        port: 2081
                        users:
                          - username: "yuy-probe"
                            password: "${probe.password}"
                """.trimIndent() in text)
                continue
            }
            val json = Json.parseToJsonElement(text).jsonObject
            val inbounds = json.getValue("inbounds").jsonArray
            assertEquals(mixed, inbounds.any { it.jsonObject.text("tag") == "mixed-in" })
            assertEquals(Json.parseToJsonElement(baseline.content).jsonObject["inbounds"], inbounds.dropLast(1))
            val listener = inbounds.last().jsonObject
            assertEquals("route-probe", listener.text("tag"))
            assertEquals("127.0.0.1", listener.text("listen"))
            val sing = engine == KernelEngine.SING_BOX
            assertEquals("http", listener.text(if (sing) "type" else "protocol"))
            assertEquals(probe.port.toString(), listener.text(if (sing) "listen_port" else "port"))
            val auth = if (sing) listener.getValue("users") else listener.getValue("settings").jsonObject.getValue("accounts")
            assertEquals(if (sing) 1 else 2, auth.jsonArray.size)
            val user = auth.jsonArray.first().jsonObject
            if (!sing) {
                val health = auth.jsonArray.last().jsonObject
                assertEquals(RouteProbeListener.HEALTH_USER, health.text("user"))
                assertEquals(probe.healthPassword, health.text("pass"))
                assertNotEquals(probe.password, probe.healthPassword)
                assertFalse(probe.healthPassword in ConfigRedactor.redactJson(text))
            }
            assertEquals(probe.username, user.text(if (sing) "username" else "user"))
            assertEquals(probe.password, user.text(if (sing) "password" else "pass"))
            val inbound = if (sing) "inbound" else "inboundTag"
            val routes = json.getValue(if (sing) "route" else "routing").jsonObject.getValue("rules").jsonArray.map { it.jsonObject }
            val guards = routes.takeWhile { "unit.example" !in it.toString() }
            val forced = routes.filter { it[inbound] == Json.parseToJsonElement("""["mixed-in"]""") }
            if (mixed) {
                val force = forced.single()
                assertTrue(force in guards)
                assertEquals(result.finalTag, force.text(if (sing) "outbound" else "outboundTag"))
                assertEquals(if (sing) setOf("inbound", "action", "outbound") else setOf("type", "inboundTag", "outboundTag"), force.keys)
            } else assertTrue(forced.isEmpty())
            if (mode == RouteMode.RULE) {
                val userRule = routes.single { it[inbound] == Json.parseToJsonElement("""["mixed-in","route-probe"]""") }
                assertEquals("direct", userRule.text(if (sing) "outbound" else "outboundTag"))
            }
            if (sing) {
                assertEquals(Json.parseToJsonElement(
                    """{"inbound":"route-probe","network":"tcp","port":443,"action":"sniff","sniffer":"tls","timeout":"2s"}""",
                ), guards.first())
                val guard = guards[1]
                assertEquals("reject", guard.text("action"))
                assertEquals("and", guard.text("mode"))
                assertEquals(Json.parseToJsonElement(
                    """[{"inbound":"route-probe"},{"network":"tcp","port":443,"protocol":"tls","invert":true}]""",
                ), guard["rules"])
                assertEquals("sniff", guards[2].text("action"))
                assertEquals("hijack-dns", guards[3].text("action"))
            } else {
                val restrictions = guards.filter { it[inbound] == Json.parseToJsonElement("""["route-probe"]""") }
                assertEquals(4, restrictions.size)
                assertTrue(restrictions.take(3).all { it.text("outboundTag") == "block" })
                assertEquals(Json.parseToJsonElement("""["yuy-health"]"""), restrictions.last()["user"])
                assertEquals(result.finalTag, restrictions.last().text("outboundTag"))
                assertEquals("udp", restrictions[0].text("network"))
                assertEquals("1-442,444-65535", restrictions[1].text("port"))
                assertEquals("http", restrictions[2].text("protocol"))
            }
        }
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
}
