package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RouteMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Xray FakeIP 生成器结构回归测试（纯 JVM，不运行 xray 二进制）。
 *
 * 1.0.7 真机问题：Xray 已给应用分配 198.18/2001:2 假 IP，但 TUN 连接没有把域名还原出来，
 * 假 IP 被直接交给代理节点。Xray 源码中 TUN inbound 通过 AlwaysOnInboundHandler 的
 * sniffingRequest 还原 FakeDNS 域名（proxy/tun/handler.go、app/proxyman/inbound/always.go、
 * app/dispatcher/default.go），因此配置必须同时满足：
 * - sniffing.enabled = true；
 * - sniffing.destOverride 含 fakedns；
 * - sniffing.metadataOnly = false（不限制为仅元数据嗅探，保留 TLS/HTTP 内容嗅探）；
 * - fakeIP 假 IP 段（198.18.0.0/15、fc00::/18，IPv6 开启时另含 2001:2::/48）走 blackhole，
 *   不发给代理节点或直连。
 */
class A0XrayFakeIpTest {
    private val node = EngineFixtures.profile(
        id = "fakeip-node",
        type = Protocols.VLESS,
        server = "example.com",
        port = 443,
        fields = mapOf(
            FieldKeys.UUID to EngineFixtures.FAKE_UUID,
            FieldKeys.TLS to "true",
            FieldKeys.SNI to "edge.example.com",
        ),
        name = "FakeIP Node",
    )

    private fun settings(
        fakeIp: Boolean = true,
        sniffEnabled: Boolean = true,
        routeMode: RouteMode = RouteMode.RULE,
        ipv6Mode: Ipv6Mode = Ipv6Mode.ENABLED,
    ): AppSettings {
        val base = EngineFixtures.baseSettings(routeMode)
        return base.copy(
            sniffEnabled = sniffEnabled,
            ipv6Mode = ipv6Mode,
            dns = base.dns.copy(fakeIp = fakeIp),
        )
    }

    private fun generate(settings: AppSettings): EngineConfigResult.Success {
        val request = EngineFixtures.request(
            profiles = listOf(node),
            selected = node.id,
            settings = settings,
        )
        val result = EngineConfigs.generate(request, KernelEngine.XRAY)
        assertTrue("Xray 配置应生成成功：$result", result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    private fun parse(success: EngineConfigResult.Success): JsonObject =
        Json.parseToJsonElement(success.content).jsonObject

    private fun inbound(root: JsonObject, tag: String): JsonObject {
        val found = root["inbounds"]!!.jsonArray.map { it.jsonObject }.firstOrNull {
            it["tag"]?.jsonPrimitive?.content == tag
        }
        return found ?: error("缺少入站 $tag")
    }

    private fun routingRules(root: JsonObject): List<JsonObject> =
        root["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }

    private fun dnsServers(root: JsonObject): List<JsonObject> =
        root["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }

    private fun fakeDnsPools(root: JsonObject): List<JsonObject> =
        root["fakeDns"]?.jsonArray?.map { it.jsonObject }.orEmpty()

    private fun stringValues(obj: JsonObject, key: String): List<String> =
        obj[key]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    private fun ipValues(rule: JsonObject): List<String> =
        rule["ip"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    @Test
    fun fakeIpForcesSniffingWithFakeDnsOverrideOnTunAndMixed() {
        // sniffEnabled=false 也必须被 FakeIP 强制开启；destOverride 必须含 fakedns 才能还原域名。
        val success = generate(settings(sniffEnabled = false))
        val root = parse(success)

        for (tag in listOf("tun-in", "mixed-in")) {
            val sniffing = inbound(root, tag)["sniffing"]?.jsonObject
            assertNotNull("$tag 应生成 sniffing 配置", sniffing)
            val config = sniffing!!
            assertEquals("$tag sniffing 应启用", "true", config["enabled"]?.jsonPrimitive?.content)
            val destOverride = stringValues(config, "destOverride")
            assertTrue(
                "$tag destOverride 必须包含 fakedns：$destOverride",
                "fakedns" in destOverride,
            )
            val metadataOnly = config["metadataOnly"]?.jsonPrimitive?.content
            assertTrue(
                "$tag FakeIP 模式 metadataOnly 应为 false 或缺省（保留 TLS/HTTP 内容嗅探），实际 $metadataOnly",
                metadataOnly == null || metadataOnly == "false",
            )
            assertEquals(
                "$tag routeOnly 应为 false（还原后的域名同时用于路由与出站）",
                "false",
                config["routeOnly"]?.jsonPrimitive?.content,
            )
        }

        assertTrue(
            "DNS servers 必须包含 fakedns 上游",
            dnsServers(root).any { it["address"]?.jsonPrimitive?.content == "fakedns" },
        )
        val pools = fakeDnsPools(root).mapNotNull { it["ipPool"]?.jsonPrimitive?.content }
        assertTrue("fakeDns 应包含 IPv4 假池：$pools", "198.18.0.0/15" in pools)
        assertTrue("fakeDns 应包含 IPv6 假池：$pools", "2001:2::/48" in pools)
        assertTrue(
            "强制开启嗅探时应保留 FAKEIP_FORCES_SNIFF 提示",
            success.warnings.any { it.code == "FAKEIP_FORCES_SNIFF" },
        )
    }

    @Test
    fun directModeKeepsFakeIpForMappingAndBlackholeFallback() {
        val success = generate(settings(routeMode = RouteMode.DIRECT))
        val root = parse(success)

        // 1.0.10：direct 模式保留 FakeIP（映射/嗅探）避免切直连后旧假 IP 5 秒拨号超时；
        // 无映射假 IP 仍由 blackhole 规则快速拒绝。
        assertNotNull("direct 模式启用 FakeIP 应生成 fakeDns", root["fakeDns"])
        assertTrue(
            "direct 模式 DNS 应引用 fakedns",
            dnsServers(root).any { it["address"]?.jsonPrimitive?.content == "fakedns" },
        )
        for (tag in listOf("tun-in", "mixed-in")) {
            val sniffing = inbound(root, tag)["sniffing"]?.jsonObject
            assertNotNull("$tag direct+FakeIP 应启用 sniffing", sniffing)
            val destOverride = stringValues(sniffing!!, "destOverride")
            assertTrue("$tag direct+FakeIP destOverride 应含 fakedns/fakedns 已启: $destOverride", "fakedns" in destOverride)
        }
        val routeRules = root["routing"]!!.jsonObject["rules"]!!.jsonArray
        assertTrue(
            "direct 模式必须保留 FakeIP 段 blackhole 兜底（无映射假 IP 快速拒绝，不直连）",
            routeRules.any { r ->
                val ip = r.jsonObject["ip"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
                "198.18.0.0/15" in ip && r.jsonObject["outboundTag"]?.jsonPrimitive?.content == "block"
            },
        )
        assertTrue(
            "direct 模式启用 FakeIP 不应再提示禁用",
            success.warnings.none { it.code == "FAKEIP_DISABLED_DIRECT" },
        )
    }

    @Test
    fun ipv6DisabledDropsIpv6FakeDnsPoolAndRoute() {
        val success = generate(settings(ipv6Mode = Ipv6Mode.DISABLED))
        val root = parse(success)

        assertEquals(
            "IPv6 关闭时 DNS 查询策略应为 UseIPv4",
            "UseIPv4",
            root["dns"]!!.jsonObject["queryStrategy"]?.jsonPrimitive?.content,
        )
        val pools = fakeDnsPools(root).mapNotNull { it["ipPool"]?.jsonPrimitive?.content }
        assertTrue("IPv6 关闭仍应保留 IPv4 假池：$pools", "198.18.0.0/15" in pools)
        assertTrue("IPv6 关闭时不应生成 2001:2::/48 假池：$pools", "2001:2::/48" !in pools)

        val rules = routingRules(root)
        assertFalse(
            "IPv6 关闭时路由规则不应包含 2001:2::/48",
            rules.any { rule -> "2001:2::/48" in ipValues(rule) },
        )
        assertFalse("配置中不应出现 2001:2::/48", success.content.contains("2001:2::/48"))

        val v4Rule = rules.firstOrNull { rule -> "198.18.0.0/15" in ipValues(rule) }
        assertNotNull("IPv6 关闭时仍需要对 IPv4 假池的兜底规则", v4Rule)
        assertEquals("block", v4Rule!!["outboundTag"]?.jsonPrimitive?.content)
    }

    @Test
    fun fakeIpCidrsRouteToBlockRatherThanNode() {
        val success = generate(settings())
        val root = parse(success)
        val rules = routingRules(root)
        val finalTag = success.finalTag
        // fc00::/18 是 sing-box 的 FakeIP IPv6 池，Xray 兜底规则也覆盖它，防止跨内核切换残留映射发给节点。
        val fakeCidrs = listOf("198.18.0.0/15", "fc00::/18", "2001:2::/48")

        for (cidr in fakeCidrs) {
            val matched = rules.filter { cidr in ipValues(it) }
            assertTrue("应存在覆盖 $cidr 的路由规则", matched.isNotEmpty())
            val first = matched.first()
            assertEquals(
                "$cidr 第一条命中规则必须是 blackhole，不能发给节点",
                "block",
                first["outboundTag"]?.jsonPrimitive?.content,
            )
            assertNull("$cidr 兜底规则不应走 balancer", first["balancerTag"])
        }

        val fakeBlockIndex = rules.indexOfFirst {
            "198.18.0.0/15" in ipValues(it) && it["outboundTag"]?.jsonPrimitive?.content == "block"
        }
        // 1.0.16 追加审计（撤销 c2308ec）：不再用 `it["port"] == null` 跳过私有 IP:53 直连旁路，
        // 恢复真实顺序断言 —— FakeIP blackhole 必须先于任何「10.0.0.0/8 直连」规则（含私有 IP:53 旁路）。
        val privateDnsBypassIndex = rules.indexOfFirst {
            "10.0.0.0/8" in ipValues(it) &&
                it["port"]?.jsonPrimitive?.content == "53" &&
                it["outboundTag"]?.jsonPrimitive?.content == "direct"
        }
        assertTrue("必须存在私有 IP:53 → direct 的 DNS 直连旁路规则：$rules", privateDnsBypassIndex >= 0)
        val bypassLanDirectIndex = rules.indexOfFirst {
            "10.0.0.0/8" in ipValues(it) && it["outboundTag"]?.jsonPrimitive?.content == "direct"
        }
        assertTrue("必须存在 bypassLan 直连规则：$rules", bypassLanDirectIndex >= 0)
        assertTrue(
            "FakeIP 兜底规则必须先于私有 IP:53 直连旁路和 bypassLan 直连（fakeBlock=$fakeBlockIndex " +
                "privateDnsBypass=$privateDnsBypassIndex bypassLan=$bypassLanDirectIndex）",
            fakeBlockIndex >= 0 && fakeBlockIndex < privateDnsBypassIndex && fakeBlockIndex < bypassLanDirectIndex,
        )
        // 私有 IP:53 旁路不得吞 FakeIP 段：不得包含 198.18.0.0/15、fc00::/18、2001:2::/48，也不得用覆盖
        // fc00::/18 的 fc00::/7；同时仍必须保留私网段（10.0.0.0/8 + 挖掉 FakeIP 后的 ULA 补集）。
        val privateDnsIps = ipValues(rules[privateDnsBypassIndex])
        for (fakeCidr in fakeCidrs) {
            assertFalse("私有 IP:53 直连旁路不得包含 FakeIP 段 $fakeCidr：$privateDnsIps", fakeCidr in privateDnsIps)
        }
        assertFalse("私有 IP:53 直连旁路不得用 fc00::/7 覆盖 FakeIP fc00::/18：$privateDnsIps", "fc00::/7" in privateDnsIps)
        assertTrue("私有 IP:53 直连旁路仍应保留 IPv4 私网 10.0.0.0/8：$privateDnsIps", "10.0.0.0/8" in privateDnsIps)
        assertTrue(
            "私有 IP:53 直连旁路应保留 IPv6 ULA（排除 fc00::/18 后的补集前缀）：$privateDnsIps",
            "fc00:4000::/18" in privateDnsIps,
        )
        assertTrue(
            "1.0.16 #8：bypassLan 私网段（RFC1918+链路本地）不得含 FakeIP 段，不能有任何 DIRECT 规则覆盖 198.18.0.0/15",
            rules.none {
                "198.18.0.0/15" in ipValues(it) && it["outboundTag"]?.jsonPrimitive?.content == "direct"
            },
        )
        assertTrue(
            "任何把 FakeIP 段发往节点 $finalTag 的规则都不应存在",
            rules.none { rule ->
                rule["outboundTag"]?.jsonPrimitive?.content == finalTag &&
                    ipValues(rule).any { it in fakeCidrs }
            },
        )
        assertTrue(
            "不应存在把 FakeIP 段发往节点 balancer $finalTag 的规则",
            rules.none { rule ->
                rule["balancerTag"]?.jsonPrimitive?.content == finalTag &&
                    ipValues(rule).any { it in fakeCidrs }
            },
        )
    }
}
