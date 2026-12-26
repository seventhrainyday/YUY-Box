package com.yuybox.core.config

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12 审计闭环回归：生成器默认出站、Xray remote DNS 显式路由、Mihomo WG 多地址。 */
class EngineAuditRegressionTest {
    private val vless = EngineFixtures.profile(
        id = "node-vless",
        type = Protocols.VLESS,
        port = 443,
        fields = mapOf(
            FieldKeys.UUID to EngineFixtures.FAKE_UUID,
            FieldKeys.TLS to "true",
            FieldKeys.SNI to "edge.example.com",
        ),
        name = "VLESS audit",
    )

    @Test
    fun xrayRuleOutboundProxyUsesFinalTag() {
        val req = EngineFixtures.request(
            profiles = listOf(vless),
            rules = listOf(EngineFixtures.rule("r-default", RuleType.DOMAIN, "example.com", OutboundRefs.PROXY)),
            selected = vless.id,
        )
        val result = EngineConfigs.generate(req, KernelEngine.XRAY)
        assertTrue("expected success: $result", result is EngineConfigResult.Success)
        result as EngineConfigResult.Success
        val root = Json.parseToJsonElement(result.content).jsonObject
        val rules = root["routing"]!!.jsonObject["rules"]!!.jsonArray
        val finalTag = result.profileTags.getValue(vless.id)
        val matched = rules.map { it.jsonObject }.any { r ->
            r["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "full:example.com" } == true &&
                r["outboundTag"]?.jsonPrimitive?.content == finalTag
        }
        assertTrue("默认出站 proxy 应指向 finalTag=$finalTag，rules=$rules", matched)
    }

    @Test
    fun mihomoRuleOutboundProxyUsesFinalTag() {
        val req = EngineFixtures.request(
            profiles = listOf(vless),
            rules = listOf(EngineFixtures.rule("r-default", RuleType.DOMAIN, "example.com", OutboundRefs.PROXY)),
            selected = vless.id,
        )
        val result = EngineConfigs.generate(req, KernelEngine.MIHOMO)
        assertTrue("expected success: $result", result is EngineConfigResult.Success)
        result as EngineConfigResult.Success
        val finalTag = result.profileTags.getValue(vless.id)
        assertTrue("Mihomo 默认出站 proxy 应解析为 finalTag=$finalTag：\n${result.content}", Regex("(?m)^\\s*-\\s*\"?DOMAIN,example\\.com,${Regex.escape(finalTag)}\"?\\s*$").containsMatchIn(result.content))
    }

    @Test
    fun xrayRemoteDnsIsExplicitlyRoutedThroughFinalOutbound() {
        val req = EngineFixtures.request(profiles = listOf(vless), selected = vless.id)
        val result = EngineConfigs.generate(req, KernelEngine.XRAY)
        assertTrue("expected success: $result", result is EngineConfigResult.Success)
        result as EngineConfigResult.Success
        val root = Json.parseToJsonElement(result.content).jsonObject
        val rules = root["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val finalTag = result.profileTags.getValue(vless.id)
        val remote = rules.firstOrNull { rule ->
            rule["inboundTag"]?.jsonArray?.any { it.jsonPrimitive.content == "dns-remote" } == true
        }
        assertNotNull("Xray 必须存在 dns-remote 的显式路由规则", remote)
        assertEquals(
            "remote DNS(status=PROXY) 必须走最终代理出站，防止 DNS 直连泄漏",
            finalTag,
            remote!!["outboundTag"]?.jsonPrimitive?.content,
        )
        val direct = rules.firstOrNull { rule ->
            rule["inboundTag"]?.jsonArray?.any { it.jsonPrimitive.content == "dns-direct" } == true
        }
        assertEquals("dns-direct 必须显式直连", "direct", direct?.get("outboundTag")?.jsonPrimitive?.content)
    }

    @Test
    fun mihomoWireGuardWithMultipleAddressesFailsAtGenerationInsteadOfDangling() {
        val wg = EngineFixtures.profile(
            id = "wg-multi",
            type = Protocols.WIREGUARD,
            server = "198.51.100.50",
            port = 51820,
            fields = mapOf(
                FieldKeys.PRIVATE_KEY to "private-key-placeholder",
                FieldKeys.PEER_PUBLIC_KEY to "peer-public-key-placeholder",
                FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32, 10.0.0.3/32",
                FieldKeys.MTU to "1420",
            ),
        )
        val req = EngineFixtures.request(profiles = listOf(wg), selected = wg.id)
        val result = EngineConfigs.generate(req, KernelEngine.MIHOMO)
        assertTrue("应生成期失败而不是留下悬空引用", result is EngineConfigResult.Failure)
        result as EngineConfigResult.Failure
        assertTrue(
            "应指出 profiles[0].fields.localAddress，实际：${result.errors.joinToString { "${it.code}@${it.path}" }}",
            result.errors.any { it.code == "INVALID_FIELD" && it.path == "profiles[0].fields.localAddress" },
        )
        // 不能只跳过节点而仍返回 Success
        assertTrue(result.errors.any { it.message.contains("悬空引用") || it.message.contains("IPv4") })
    }

    @Test
    fun mihomoChainGroupHopFailsExplicitlyAndMatrixMatches() {
        val a = EngineFixtures.profile(
            id = "hop-a",
            type = Protocols.VLESS,
            port = 443,
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true"),
        )
        val b = EngineFixtures.profile(
            id = "hop-b",
            type = Protocols.TROJAN,
            port = 443,
            fields = mapOf(FieldKeys.PASSWORD to EngineFixtures.FAKE_PASSWORD, FieldKeys.TLS to "true"),
        )
        val sel = com.yuybox.core.model.ProxyGroup(id = "sel", name = "sel", type = com.yuybox.core.model.GroupType.SELECTOR)
        val chain = com.yuybox.core.model.ProxyGroup(
            id = "chain-group-hop",
            name = "chain",
            type = com.yuybox.core.model.GroupType.CHAIN,
            members = listOf("group:sel", "hop-b"),
        )
        val req = EngineFixtures.request(
            profiles = listOf(a.copy(groupId = "sel"), b),
            groups = listOf(sel, chain),
            selected = chain.id,
        )
        val result = EngineConfigs.generate(req, KernelEngine.MIHOMO)
        assertTrue("Mihomo 组跳应显式失败：$result", result is EngineConfigResult.Failure)
        result as EngineConfigResult.Failure
        assertTrue(result.errors.any { it.code == "CHAIN_HOP_UNSUPPORTED" })
        assertEquals(
            CapabilityStatus.UNSUPPORTED,
            EngineCapabilities.chainHopGroup(KernelEngine.MIHOMO).status,
        )
    }
}
