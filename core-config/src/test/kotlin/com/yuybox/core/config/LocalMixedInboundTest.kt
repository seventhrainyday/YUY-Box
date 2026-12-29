package com.yuybox.core.config

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.ServiceMode
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMixedInboundTest {
    private fun request(settings: AppSettings) = ConfigRequest(
        profiles = emptyList(),
        groups = emptyList(),
        rules = emptyList(),
        settings = settings.copy(routeMode = RouteMode.DIRECT),
    )

    private fun generate(settings: AppSettings, engine: KernelEngine): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request(settings), engine)
        assertTrue("$engine: $result", result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    private fun mixedListener(result: EngineConfigResult.Success): String? = when (result.engine) {
        KernelEngine.MIHOMO -> if (result.content.lineSequence().any { it.startsWith("mixed-port:") }) {
            result.content.lineSequence().first { it.startsWith("bind-address:") }
                .substringAfter(':').trim().trim('"', '\'')
        } else null
        KernelEngine.SING_BOX, KernelEngine.XRAY -> AppJson.parseToJsonElement(result.content).jsonObject
            .getValue("inbounds").jsonArray.map { it.jsonObject }
            .firstOrNull { it["tag"]?.jsonPrimitive?.content == "mixed-in" }
            ?.get("listen")?.jsonPrimitive?.content
    }

    @Test
    fun defaultAndExplicitlyDisabledSettingsDoNotOpenMixedListener() {
        val defaults = AppSettings()
        val absent = AppJson.decodeFromString(AppSettings.serializer(), "{}")
        val off = AppJson.decodeFromString(AppSettings.serializer(), """{"localMixedEnabled":false}""")
        for (settings in listOf(defaults, absent, off)) {
            assertFalse(settings.localMixedEnabled)
            for (engine in KernelEngine.entries) {
                val config = generate(settings, engine)
                assertNull("$engine must not open a mixed listener by default", mixedListener(config))
                assertFalse(config.warnings.any { it.code == "LOCAL_MIXED_OPEN" })
            }
        }
    }

    @Test
    fun persistedOptInKeepsLoopbackAndEmitsSameRiskWarningOnAllThreeEngines() {
        val on = AppJson.decodeFromString(AppSettings.serializer(), """{"localMixedEnabled":true}""")
        assertTrue(on.localMixedEnabled)
        val warnings = KernelEngine.entries.map { engine ->
            val config = generate(on, engine)
            assertEquals("$engine", "127.0.0.1", mixedListener(config))
            config.warnings.single { it.code == "LOCAL_MIXED_OPEN" }
        }
        assertEquals(1, warnings.distinct().size)
        assertTrue(warnings.first().message.contains("未经身份验证"))
        assertTrue(warnings.first().message.contains("不受 VPN 分应用名单限制"))
    }

    @Test
    fun authenticatedLanListenerDoesNotClaimUnauthenticatedLoopback() {
        val settings = AppSettings(
            localMixedEnabled = true, lanShareEnabled = true, lanUsername = "fixture", lanPassword = "fixture-password",
        )
        for (engine in KernelEngine.entries) {
            val config = generate(settings, engine)
            assertNotNull("$engine LAN listener missing", mixedListener(config))
            assertFalse(config.warnings.any { it.code == "LOCAL_MIXED_OPEN" })
        }
    }

    @Test
    fun proxyOnlyWithoutMixedListenerFailsWithActionableMessage() {
        val settings = AppSettings(serviceMode = ServiceMode.PROXY_ONLY)
        val savedProxyOnly = AppJson.encodeToString(AppSettings.serializer(), settings.copy(localMixedEnabled = true))
        val restoredProxyOnly = AppJson.decodeFromString(AppSettings.serializer(), savedProxyOnly)
        for (engine in KernelEngine.entries) {
            val result = EngineConfigs.generate(request(settings), engine)
            assertTrue("$engine must refuse to start proxy-only mode without inbound", result is EngineConfigResult.Failure)
            val error = (result as EngineConfigResult.Failure).errors.single { it.code.removePrefix("ERROR_") == "NO_INBOUND" }
            assertTrue(error.hint.contains("开启本地入站或改用 VPN 模式"))
            assertEquals("127.0.0.1", mixedListener(generate(restoredProxyOnly, engine)))
        }
    }
}
