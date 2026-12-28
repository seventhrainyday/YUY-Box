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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F 线 28/30 收尾一致性：
 * - 直接选中 selector / url-test 组：三内核生成器与生成前校验器同一口径（不再是校验器拒绝、sing-box 支持）；
 * - URL_TEST 参数校验统一走 [GroupParamRules]（上限 + testUrl 格式 + 未引用只 warning 且同一文案）；
 * - 未被引用且参数无效的组在 sing-box 生成时真的跳过（不再写出坏参数出站）。
 */
class GroupSelectionConsistencyTest {
    private fun vless(id: String, groupId: String?, sortOrder: Int) = EngineFixtures.profile(
        id = id,
        type = Protocols.VLESS,
        server = "198.51.100.61",
        port = 443,
        fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "false"),
        name = "node-$id",
        groupId = groupId,
        sortOrder = sortOrder,
    )

    private fun requestFor(group: ProxyGroup, selected: String): ConfigRequest =
        EngineFixtures.request(
            profiles = listOf(vless("a1", group.id, 1), vless("b1", group.id, 2)),
            groups = listOf(group),
            rules = emptyList(),
            selected = selected,
            settings = EngineFixtures.baseSettings(RouteMode.RULE),
        )

    @Test
    fun directlySelectedSelectorGroupIsSupportedByAllThreeEngines() {
        val group = ProxyGroup(id = "sel", name = "选择组", type = GroupType.SELECTOR, defaultMemberId = "b1")
        val request = requestFor(group, selected = "sel")

        for (engine in KernelEngine.values()) {
            val errors = EngineCapabilities.errorsOf(EngineCapabilities.validate(request, engine))
            assertTrue("${engine.wire} 校验不应拒绝直接选中 selector 组：$errors", errors.isEmpty())
        }

        val sb = EngineConfigs.generate(request, KernelEngine.SING_BOX)
        assertTrue("sing-box：$sb", sb is EngineConfigResult.Success)
        assertEquals("g_sel", (sb as EngineConfigResult.Success).finalTag)

        val mh = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        assertTrue("Mihomo：$mh", mh is EngineConfigResult.Success)
        assertEquals("g_sel", (mh as EngineConfigResult.Success).finalTag)

        val xr = EngineConfigs.generate(request, KernelEngine.XRAY)
        assertTrue("Xray：$xr", xr is EngineConfigResult.Success)
        // Xray 无运行时 selector：固定按组默认成员 b1 的 tag 作为最终出站。
        assertEquals("p_b1", (xr as EngineConfigResult.Success).finalTag)
    }

    @Test
    fun directlySelectedUrlTestGroupIsSupportedByMihomoAndXray() {
        val group = ProxyGroup(
            id = "ut",
            name = "自动测速",
            type = GroupType.URL_TEST,
            testUrl = "https://example.com/generate_204",
            testIntervalSeconds = 60,
            toleranceMs = 25,
        )
        val request = requestFor(group, selected = "ut")

        for (engine in KernelEngine.values()) {
            val errors = EngineCapabilities.errorsOf(EngineCapabilities.validate(request, engine))
            assertTrue("${engine.wire} 校验不应拒绝直接选中 urltest 组：$errors", errors.isEmpty())
        }

        val mh = EngineConfigs.generate(request, KernelEngine.MIHOMO)
        assertTrue("Mihomo：$mh", mh is EngineConfigResult.Success)
        val mhSuccess = mh as EngineConfigResult.Success
        assertEquals("g_ut", mhSuccess.finalTag)
        assertTrue("Mihomo url-test 组应生成：${mhSuccess.content}", mhSuccess.content.contains("url-test"))

        val xr = EngineConfigs.generate(request, KernelEngine.XRAY)
        assertTrue("Xray：$xr", xr is EngineConfigResult.Success)
        val xrSuccess = xr as EngineConfigResult.Success
        assertEquals("g_ut", xrSuccess.finalTag)
        assertTrue("Xray 应生成 balancer：${xrSuccess.content}", xrSuccess.content.contains("\"balancers\""))
    }

    @Test
    fun urlTestParamUpperBoundsAndTestUrlFormatAreValidated() {
        val bad = ProxyGroup(
            id = "ut",
            name = "坏参数组",
            type = GroupType.URL_TEST,
            testUrl = "ftp://bad.example.com",
            testIntervalSeconds = 999_999,
            toleranceMs = 99_999,
        )
        // 被规则引用：上限与 testUrl 格式都是 error（与此前只查下限/负数不同）。
        val referenced = EngineFixtures.request(
            profiles = listOf(vless("a1", "ut", 1)),
            groups = listOf(bad),
            rules = listOf(
                EngineFixtures.rule("r-ut", RuleType.DOMAIN_SUFFIX, "example.com", OutboundRefs.group("ut")),
            ),
            selected = "a1",
            settings = EngineFixtures.baseSettings(),
        )
        val refErrors = EngineCapabilities.errorsOf(EngineCapabilities.validate(referenced, KernelEngine.SING_BOX))
        assertTrue("应报间隔上限：$refErrors", refErrors.any { it.path == "groups[0].testIntervalSeconds" })
        assertTrue("应报容差上限：$refErrors", refErrors.any { it.path == "groups[0].toleranceMs" })
        assertTrue("应报 testUrl 格式：$refErrors", refErrors.any { it.path == "groups[0].testUrl" })

        // 未被引用：同样的问题只给 warning（不阻断生成），文案带统一后缀。
        val unreferenced = EngineFixtures.request(
            profiles = listOf(vless("a1", null, 1)),
            groups = listOf(bad),
            rules = emptyList(),
            selected = "a1",
            settings = EngineFixtures.baseSettings(),
        )
        val issues = EngineCapabilities.validate(unreferenced, KernelEngine.SING_BOX)
        assertTrue("未引用坏参数组不应报错：${EngineCapabilities.errorsOf(issues)}", EngineCapabilities.errorsOf(issues).isEmpty())
        val paramWarnings = EngineCapabilities.warningsOf(issues).filter { it.code == "GROUP_PARAM_INVALID" }
        assertEquals(3, paramWarnings.size)
        assertTrue(
            "未引用组 warning 文案应统一：${paramWarnings.map { it.message }}",
            paramWarnings.all { it.message.endsWith(GroupParamRules.UNREFERENCED_NOTE) },
        )
    }

    @Test
    fun singBoxActuallySkipsUnreferencedUrlTestGroupWithBadParams() {
        val bad = ProxyGroup(
            id = "ut",
            name = "坏参数组",
            type = GroupType.URL_TEST,
            testUrl = "ftp://bad.example.com",
            testIntervalSeconds = 1,
            toleranceMs = -5,
        )
        // 组有成员但既没有规则引用、也没有选中该组 → 未引用组（参数问题只 warning）。
        val request = EngineFixtures.request(
            profiles = listOf(vless("a1", "ut", 1), vless("b1", "ut", 2), vless("c1", null, 3)),
            groups = listOf(bad),
            rules = emptyList(),
            selected = "c1",
            settings = EngineFixtures.baseSettings(),
        )
        for (engine in listOf(KernelEngine.SING_BOX, KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            val result = EngineConfigs.generate(request, engine)
            assertTrue("${engine.wire} 未引用坏参数组不应阻断生成：$result", result is EngineConfigResult.Success)
            val warnings = (result as EngineConfigResult.Success).warnings.filter { it.code == "GROUP_PARAM_INVALID" }
            assertTrue("${engine.wire} 应有 GROUP_PARAM_INVALID：$warnings", warnings.isNotEmpty())
            assertTrue(
                "${engine.wire} warning 文案应一致：${warnings.map { it.message }}",
                warnings.all { it.message.endsWith(GroupParamRules.UNREFERENCED_NOTE) },
            )
        }

        val sb = ConfigGenerator.generate(request) as ConfigResult.Success
        val outbounds = AppJson.parseToJsonElement(sb.json).jsonObject["outbounds"]!!.jsonArray
        assertFalse(
            "未引用且参数无效的组应被跳过，不写出坏参数出站",
            outbounds.any { it.jsonObject["tag"]?.jsonPrimitive?.content == "g_ut" },
        )
    }
}
