package com.yuybox.app.data

import com.yuybox.core.config.ConfigGenerator
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.ConfigResult
import com.yuybox.core.link.SubscriptionParser
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.SubscriptionIds
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计残留修复第 2 项：链式订阅导入后，节点 id 改成确定性 id 时必须重映射 detourProfileId，
 * 生成的 sing-box 配置中 detour 必须指向重映射后的前置节点 outbound。
 */
class ChainSubscriptionConfigTest {
    @Test
    fun chainSubscriptionImportGeneratesCorrectDetourOutbound() {
        val yaml = """
            proxies:
              - name: Front
                type: socks5
                server: front.example.com
                port: 1080
              - name: Back
                type: ss
                server: back.example.com
                port: 8388
                cipher: aes-256-gcm
                password: test-password
                dialer-proxy: Front
        """.trimIndent()
        val parsed = SubscriptionParser.parseClashYaml(yaml)
        assertTrue(parsed.errors.isEmpty())
        val oldFront = parsed.profiles.first { it.name == "Front" }
        val oldBack = parsed.profiles.first { it.name == "Back" }
        assertEquals(oldFront.id, oldBack.detourProfileId)

        val remapped = SubscriptionIds.remapForSubscription("sub-chain", parsed.profiles)
        val front = remapped.first { it.name == "Front" }
        val back = remapped.first { it.name == "Back" }
        assertEquals(front.id, back.detourProfileId)

        val settings = AppSettings(routeMode = RouteMode.RULE, serviceMode = ServiceMode.VPN)
        val result = ConfigGenerator.generate(
            ConfigRequest(
                profiles = remapped,
                groups = emptyList(),
                rules = emptyList(),
                selectedProfileId = back.id,
                settings = settings,
            ),
        )
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        val root = AppJson.parseToJsonElement((result as ConfigResult.Success).json).jsonObject
        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        // ConfigGenerator 的 tag 只保留字母/数字/下划线（去掉 '-'）。
        fun tagOf(id: String) = "p_" + id.filter { it.isLetterOrDigit() || it == '_' }
        val backTag = tagOf(back.id)
        val frontTag = tagOf(front.id)
        val backOutbound = outbounds.first { it["tag"]?.jsonPrimitive?.content == backTag }
        val frontOutbound = outbounds.firstOrNull { it["tag"]?.jsonPrimitive?.content == frontTag }
        assertNotNull("front outbound missing", frontOutbound)
        assertEquals(frontTag, backOutbound["detour"]?.jsonPrimitive?.content)
        assertEquals(backTag, root["route"]!!.jsonObject["final"]?.jsonPrimitive?.content)
    }
}
