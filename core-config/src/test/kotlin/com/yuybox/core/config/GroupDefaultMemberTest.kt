package com.yuybox.core.config

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F 线 28/30：selector/urltest 三内核默认成员、直接选中组、DIRECT 无探活、参数校验与 Xray balancer 精确匹配。
 */
class GroupDefaultMemberTest {
    private fun vless(id: String, sortOrder: Int = 0, groupId: String? = null) = EngineFixtures.profile(
        id = id,
        type = Protocols.VLESS,
        server = "198.51.100.60",
        port = 443,
        fields = mapOf(
            FieldKeys.UUID to EngineFixtures.FAKE_UUID,
            FieldKeys.TLS to "false",
        ),
        name = "node-$id",
        groupId = groupId,
        sortOrder = sortOrder,
    )

    private fun selectionRequest(
        group: ProxyGroup,
        selected: String,
        routeMode: RouteMode = RouteMode.RULE,
    ): ConfigRequest {
        val a = vless("a1", sortOrder = 1, groupId = group.id)
        val b = vless("b1", sortOrder = 2, groupId = group.id)
        return EngineFixtures.request(
            profiles = listOf(a, b),
            groups = listOf(group),
            rules = emptyList(),
            selected = selected,
            settings = EngineFixtures.baseSettings(routeMode),
        )
    }

    @Test
    fun singBoxSelectorDefaultComesFromGroupDefaultMember() {
        val group = ProxyGroup(id = "sel", name = "选择组", type = GroupType.SELECTOR, defaultMemberId = "b1")
        // 当前选中节点是 a1（同组成员），组上默认成员 b1 优先。
        val request = selectionRequest(group, selected = "a1")
        val result = ConfigGenerator.generate(request)
        assertTrue(result is ConfigResult.Success)
        val outs = AppJson.parseToJsonElement((result as ConfigResult.Success).json).jsonObject["outbounds"]!!.jsonArray
        val selector = outs.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "g_sel" }
        assertEquals("p_b1", selector["default"]?.jsonPrimitive?.content)
    }

    @Test
    fun mihomoSelectorPutsDefaultMemberFirstInProxies() {
        val group = ProxyGroup(id = "sel", name = "选择组", type = GroupType.SELECTOR, defaultMemberId = "b1")
        val request = selectionRequest(group, selected = "a1")
        val result = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        assertTrue("Mihomo 生成失败：$result", result is EngineConfigResult.Success)
        val content = (result as EngineConfigResult.Success).content
        val section = content.substringAfter("proxy-groups:")
        val idxDefault = section.indexOf("p_b1")
        val idxOther = section.indexOf("p_a1")
        assertTrue("默认成员应排在 proxies 首位，实际 section=$section", idxDefault in 0 until idxOther)
    }

    @Test
    fun xraySelectorUsesDefaultMember() {
        val group = ProxyGroup(id = "sel", name = "选择组", type = GroupType.SELECTOR, defaultMemberId = "b1")
        val request = selectionRequest(group, selected = "a1")
        val result = EngineConfigs.generate(request, KernelEngine.XRAY)
        assertTrue("Xray 生成失败：$result", result is EngineConfigResult.Success)
        // selected 是 a1（组内成员），但 Xray 无运行时 selector：固定使用 defaultMemberId=b1 的 tag。
        assertEquals("p_b1", (result as EngineConfigResult.Success).finalTag)
    }

    @Test
    fun singBoxSupportsDirectlySelectedUrlTestGroup() {
        val group = ProxyGroup(
            id = "ut",
            name = "自动测速",
            type = GroupType.URL_TEST,
            testUrl = "https://example.com/generate_204",
            testIntervalSeconds = 60,
            toleranceMs = 25,
        )
        val request = selectionRequest(group, selected = "ut")
        val result = ConfigGenerator.generate(request)
        assertTrue("sing-box 直接选中 URL_TEST 组应成功：$result", result is ConfigResult.Success)
        val success = result as ConfigResult.Success
        assertEquals("g_ut", success.finalTag)
        val outs = AppJson.parseToJsonElement(success.json).jsonObject["outbounds"]!!.jsonArray
        val ut = outs.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "g_ut" }
        assertEquals("urltest", ut["type"]?.jsonPrimitive?.content)
        assertEquals("https://example.com/generate_204", ut["url"]?.jsonPrimitive?.content)
        assertEquals(60, ut["interval"]?.jsonPrimitive?.content?.let { Regex("(\\d+)s").find(it)?.groupValues?.get(1)?.toInt() })
        assertEquals(25, ut["tolerance"]?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun directModeDoesNotEmitUrlTestProbe() {
        val group = ProxyGroup(id = "ut", name = "自动测速", type = GroupType.URL_TEST, testIntervalSeconds = 60, toleranceMs = 10)
        val request = selectionRequest(group, selected = "a1", routeMode = RouteMode.DIRECT)

        val mihomo = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        assertTrue("Mihomo 直连生成失败：$mihomo", mihomo is EngineConfigResult.Success)
        mihomo as EngineConfigResult.Success
        assertTrue(mihomo.profileTags.isEmpty())
        assertTrue(mihomo.groupTags.isEmpty())
        assertTrue(!mihomo.content.contains("type: \"select\""))
        assertTrue(!mihomo.content.contains("type: \"url-test\""))

        val xray = EngineConfigs.generate(request, KernelEngine.XRAY)
        assertTrue("Xray 直连生成失败：$xray", xray is EngineConfigResult.Success)
        val xrayContent = (xray as EngineConfigResult.Success).content
        assertTrue(!xrayContent.contains("\"balancers\""))
        assertTrue(!xrayContent.contains("\"observatory\""))
    }

    @Test
    fun unreferencedUrlTestGroupParamErrorDoesNotBlockGeneration() {
        val bad = ProxyGroup(
            id = "ut",
            name = "坏参数组",
            type = GroupType.URL_TEST,
            testUrl = "ftp://bad.example.com",
            testIntervalSeconds = 1,
            toleranceMs = -5,
        )
        val request = EngineFixtures.request(
            profiles = listOf(vless("a1")),
            groups = listOf(bad),
            rules = emptyList(),
            selected = "a1",
            settings = EngineFixtures.baseSettings(),
        )
        val singBox = ConfigGenerator.generate(request)
        assertTrue("未引用坏参数组不应阻断 sing-box 生成：$singBox", singBox is ConfigResult.Success)
        assertTrue((singBox as ConfigResult.Success).warnings.any { it.code == "GROUP_PARAM_INVALID" })

        val mihomo = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        assertTrue("未引用坏参数组不应阻断 Mihomo 生成：$mihomo", mihomo is EngineConfigResult.Success)
        assertTrue((mihomo as EngineConfigResult.Success).warnings.any { it.code == "GROUP_PARAM_INVALID" })
    }

    @Test
    fun referencedUrlTestGroupParamErrorStillFails() {
        val bad = ProxyGroup(
            id = "ut",
            name = "坏参数组",
            type = GroupType.URL_TEST,
            testUrl = "ftp://bad.example.com",
            testIntervalSeconds = 1,
        )
        val request = EngineFixtures.request(
            profiles = listOf(vless("a1")),
            groups = listOf(bad),
            rules = listOf(EngineFixtures.rule("r-ut", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.group("ut"))),
            selected = "a1",
            settings = EngineFixtures.baseSettings(),
        )
        val singBox = ConfigGenerator.generate(request)
        assertTrue(singBox is ConfigResult.Failure)
        assertTrue((singBox as ConfigResult.Failure).errors.any { it.code == "INVALID_FIELD" })
    }

    @Test
    fun xrayBalancerSelectorIsExactMatchWithDollarTerminator() {
        val group = ProxyGroup(
            id = "ut",
            name = "自动测速",
            type = GroupType.URL_TEST,
            testUrl = "https://example.com/generate_204",
            testIntervalSeconds = 60,
        )
        val request = selectionRequest(group, selected = "ut")
        val result = EngineConfigs.generate(request, KernelEngine.XRAY)
        assertTrue("Xray URL_TEST 生成失败：$result", result is EngineConfigResult.Success)
        val content = (result as EngineConfigResult.Success).content
        assertTrue("selector 必须带 $ 终止符防止前缀匹配组外节点：$content", content.contains("\"p_a1$\"") && content.contains("\"p_b1$\""))
        assertTrue(content.contains("\"fallbackTag\""))
    }

    @Test
    fun singBoxSelectorDefaultFallsBackToSelectedMember() {
        val group = ProxyGroup(id = "sel", name = "选择组", type = GroupType.SELECTOR)
        val request = selectionRequest(group, selected = "a1")
        val result = ConfigGenerator.generate(request)
        assertTrue(result is ConfigResult.Success)
        val outs = AppJson.parseToJsonElement((result as ConfigResult.Success).json).jsonObject["outbounds"]!!.jsonArray
        val selector = outs.map { it.jsonObject }.first { it["tag"]?.jsonPrimitive?.content == "g_sel" }
        assertEquals("p_a1", selector["default"]?.jsonPrimitive?.content)
    }

    private fun assertSuccess(result: EngineConfigResult): EngineConfigResult.Success {
        assertNotNull(result)
        assertTrue(result is EngineConfigResult.Success)
        return result as EngineConfigResult.Success
    }

    @Suppress("unused")
    private fun jsonObjectOf(text: String): JsonObject = AppJson.parseToJsonElement(text).jsonObject
}
