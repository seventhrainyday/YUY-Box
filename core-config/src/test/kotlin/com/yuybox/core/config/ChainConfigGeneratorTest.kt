package com.yuybox.core.config

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 链式代理组（CHAIN）的 sing-box 展开回归：
 * - 每跳独立合成出站，首跳无 detour，后续跳指向前一跳；链组对外 tag = 末跳 tag；
 * - 组跳（SELECTOR / URL_TEST / 嵌套 CHAIN）只能作为首跳并作为后一跳的 detour 目标；
 * - 失效/环/重复/缺失/禁用/节点 detour 冲突在生成期报错，不 fail-open、不降级直连；
 * - 未被引用的坏链只 warning 并跳过；被选中/规则引用的链整链失败。
 */
class ChainConfigGeneratorTest {
    private val fakePassword = "test-password"

    private fun node(
        id: String,
        name: String = "node-$id",
        groupId: String? = null,
        detour: String? = null,
        enabled: Boolean = true,
        unsupportedReason: String? = null,
    ) = ProxyProfile(
        id = id,
        type = Protocols.SHADOWSOCKS,
        name = name,
        server = "example.com",
        port = 8388,
        fields = mapOf(
            FieldKeys.METHOD to "aes-256-gcm",
            FieldKeys.PASSWORD to fakePassword,
        ),
        groupId = groupId,
        detourProfileId = detour,
        enabled = enabled,
        unsupportedReason = unsupportedReason,
    )

    private fun chain(id: String, members: List<String>, name: String = "chain-$id") =
        ProxyGroup(id = id, name = name, type = GroupType.CHAIN, members = members)

    private fun request(
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup> = emptyList(),
        rules: List<RouteRule> = emptyList(),
        selected: String? = profiles.firstOrNull()?.id,
        routeMode: RouteMode = RouteMode.RULE,
    ) = ConfigRequest(
        profiles = profiles,
        groups = groups,
        rules = rules,
        selectedProfileId = selected,
        settings = AppSettings(routeMode = routeMode),
    )

    private fun outbounds(result: ConfigResult.Success): Map<String, JsonObject> {
        val root = AppJson.parseToJsonElement(result.json).jsonObject
        return root["outbounds"]!!.jsonArray.map { it.jsonObject }
            .associateBy { it["tag"]!!.jsonPrimitive.content }
    }

    private fun routeOutbounds(result: ConfigResult.Success): List<String> {
        val root = AppJson.parseToJsonElement(result.json).jsonObject
        return root["route"]!!.jsonObject["rules"]!!.jsonArray
            .mapNotNull { it.jsonObject["outbound"]?.jsonPrimitive?.content }
    }

    private fun detourOf(outbound: JsonObject?): String? =
        outbound?.get("detour")?.jsonPrimitive?.content

    private fun failureCodes(result: ConfigResult): List<String> {
        assertTrue("expected failure but was success", result is ConfigResult.Failure)
        return (result as ConfigResult.Failure).errors.map { it.code }
    }

    private fun errorPaths(result: ConfigResult): List<String> {
        assertTrue("expected failure but was success", result is ConfigResult.Failure)
        return (result as ConfigResult.Failure).errors.map { it.path }
    }

    @Test
    fun twoHopChainBuildsExplicitSyntheticOutbounds() {
        val a = node("a")
        val b = node("b")
        val c = chain("c1", listOf("a", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(c), selected = "c1"))
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        val tag0 = ChainTags.hopTag("c1", 0)
        val tag1 = ChainTags.hopTag("c1", 1)
        assertEquals(listOf(tag0, tag1), result.chainHopTags["c1"])
        assertEquals(tag1, result.groupTags["c1"])
        assertEquals(tag1, result.finalTag)
        val outs = outbounds(result)
        assertTrue(outs.containsKey(tag0))
        assertTrue(outs.containsKey(tag1))
        assertNull("first hop has no detour", detourOf(outs[tag0]))
        assertEquals("second hop detours through first hop", tag0, detourOf(outs[tag1]))
        // 原节点出站不被链式展开污染（不写入 detour）。
        assertNull(detourOf(outs["p_a"]))
        assertNull(detourOf(outs["p_b"]))
        val root = AppJson.parseToJsonElement(result.json).jsonObject
        assertEquals(tag1, root["route"]!!.jsonObject["final"]!!.jsonPrimitive.content)
        // 默认远程 DNS 经由末跳出站，证明 finalTag 已作用到默认出站。
        val dnsRemote = root["dns"]!!.jsonObject["servers"]!!.jsonArray
            .map { it.jsonObject }
            .first { it["tag"]!!.jsonPrimitive.content == "dns-remote" }
        assertEquals(tag1, dnsRemote["detour"]!!.jsonPrimitive.content)
    }

    @Test
    fun threeHopChainPointsEachHopToPrevious() {
        val a = node("a")
        val b = node("b")
        val c = node("c")
        val chain = chain("c3", listOf("a", "b", "c"))
        val result = ConfigGenerator.generate(request(listOf(a, b, c), listOf(chain), selected = "c3"))
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        val tag0 = ChainTags.hopTag("c3", 0)
        val tag1 = ChainTags.hopTag("c3", 1)
        val tag2 = ChainTags.hopTag("c3", 2)
        assertEquals(listOf(tag0, tag1, tag2), result.chainHopTags["c3"])
        assertEquals(tag2, result.finalTag)
        val outs = outbounds(result)
        assertNull(detourOf(outs[tag0]))
        assertEquals(tag0, detourOf(outs[tag1]))
        assertEquals(tag1, detourOf(outs[tag2]))
    }

    @Test
    fun prefixedMembersAreAccepted() {
        val a = node("a")
        val b = node("b")
        val c = chain("c1", listOf("profile:a", "profile:b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(c), selected = "c1"))
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        assertEquals(listOf(ChainTags.hopTag("c1", 0), ChainTags.hopTag("c1", 1)), result.chainHopTags["c1"])
        assertEquals(ChainTags.hopTag("c1", 1), result.finalTag)
    }

    @Test
    fun selectorGroupAsFirstHopIsDetourTarget() {
        val x = node("x", groupId = "sel")
        val b = node("b")
        val sel = ProxyGroup(id = "sel", name = "选择组", type = GroupType.SELECTOR)
        val c = chain("c1", listOf("group:sel", "b"))
        val result = ConfigGenerator.generate(request(listOf(x, b), listOf(sel, c), selected = "c1"))
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        val groupTag = "g_sel"
        val hopTag = ChainTags.hopTag("c1", 1)
        assertEquals(listOf(groupTag, hopTag), result.chainHopTags["c1"])
        assertEquals(hopTag, result.groupTags["c1"])
        // 分组自身对外 tag 仍是 g_sel；链组对外 tag 才是末跳合成 tag。
        assertEquals(groupTag, result.groupTags["sel"])
        val outs = outbounds(result)
        assertEquals("selector", outs[groupTag]!!["type"]!!.jsonPrimitive.content)
        assertNull(detourOf(outs[groupTag]))
        assertFalse("group hop does not synthesize its own tag", outs.containsKey(ChainTags.hopTag("c1", 0)))
        assertEquals(groupTag, detourOf(outs[hopTag]))
        assertEquals(hopTag, result.finalTag)
    }

    @Test
    fun urlTestGroupAsFirstHopIsDetourTarget() {
        val x = node("x", groupId = "ut")
        val b = node("b")
        val ut = ProxyGroup(id = "ut", name = "自动测速", type = GroupType.URL_TEST)
        val c = chain("c1", listOf("ut", "b"))
        val result = ConfigGenerator.generate(request(listOf(x, b), listOf(ut, c), selected = "c1"))
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        val groupTag = "g_ut"
        val hopTag = ChainTags.hopTag("c1", 1)
        assertEquals(listOf(groupTag, hopTag), result.chainHopTags["c1"])
        val outs = outbounds(result)
        assertEquals("urltest", outs[groupTag]!!["type"]!!.jsonPrimitive.content)
        assertEquals(groupTag, detourOf(outs[hopTag]))
        assertEquals(hopTag, result.finalTag)
    }

    @Test
    fun nestedChainRetainsReferencedUrlTestButDoesNotStartUnrelatedProbeGroup() {
        val x = node("x", groupId = "ut")
        val idle = node("idle", groupId = "unused")
        val b = node("b")
        val d = node("d")
        val ut = ProxyGroup(id = "ut", name = "chain-first-hop", type = GroupType.URL_TEST)
        val unused = ProxyGroup(id = "unused", name = "unreferenced", type = GroupType.URL_TEST)
        val inner = chain("inner", listOf("group:ut", "b"))
        val outer = chain("outer", listOf("group:inner", "d"))
        val generated = ConfigGenerator.generate(request(listOf(x, idle, b, d), listOf(ut, unused, inner, outer), selected = "outer"))
        assertTrue("config generation failed: $generated", generated is ConfigResult.Success)
        generated as ConfigResult.Success
        val outs = outbounds(generated)
        assertEquals("urltest", outs.getValue("g_ut")["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("p_x"), outs.getValue("g_ut")["outbounds"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("g_ut", detourOf(outs[ChainTags.hopTag("inner", 1)]))
        assertEquals(ChainTags.hopTag("inner", 1), detourOf(outs[ChainTags.hopTag("outer", 1)]))
        assertEquals(ChainTags.hopTag("outer", 1), generated.finalTag)
        assertFalse(outs.containsKey("g_unused"))
        assertFalse(generated.groupTags.containsKey("unused"))
    }

    @Test
    fun nestedChainCanBeFirstHopGroupAndItsDetourChainStaysIntact() {
        val a = node("a")
        val b = node("b")
        val d = node("d")
        val inner = chain("inner", listOf("a", "b"))
        val outer = chain("outer", listOf("group:inner", "d"))
        val result = ConfigGenerator.generate(
            request(listOf(a, b, d), listOf(inner, outer), selected = "outer"),
        )
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        val inner0 = ChainTags.hopTag("inner", 0)
        val inner1 = ChainTags.hopTag("inner", 1)
        val outerHop = ChainTags.hopTag("outer", 1)
        assertEquals(listOf(inner0, inner1), result.chainHopTags["inner"])
        assertEquals(listOf(inner1, outerHop), result.chainHopTags["outer"])
        assertEquals(outerHop, result.finalTag)
        assertEquals(inner1, result.groupTags["inner"])
        val outs = outbounds(result)
        assertNull(detourOf(outs[inner0]))
        assertEquals(inner0, detourOf(outs[inner1]))
        assertEquals("outer hop detours through nested chain exit", inner1, detourOf(outs[outerHop]))
    }

    @Test
    fun nestedChainCycleFailsWithChainCycle() {
        val a = node("a")
        val b = node("b")
        val ga = chain("ga", listOf("group:gb", "a"))
        val gb = chain("gb", listOf("group:ga", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(ga, gb), selected = "ga"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_CYCLE in $codes", codes.contains("CHAIN_CYCLE"))
    }

    @Test
    fun selfReferencingChainFails() {
        val a = node("a")
        val b = node("b")
        val g = chain("g", listOf("group:g", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_SELF_REFERENCE in $codes", codes.contains("CHAIN_SELF_REFERENCE"))
        assertTrue(errorPaths(result).any { it == "groups[0].members[0]" })
    }

    @Test
    fun duplicateHopFails() {
        val a = node("a")
        val b = node("b")
        val g = chain("g", listOf("a", "a", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_DUPLICATE_HOP in $codes", codes.contains("CHAIN_DUPLICATE_HOP"))
        assertTrue(errorPaths(result).any { it == "groups[0].members[1]" })
        assertFalse(result is ConfigResult.Success)
    }

    @Test
    fun missingHopFails() {
        val a = node("a")
        val g = chain("g", listOf("a", "ghost"))
        val result = ConfigGenerator.generate(request(listOf(a), listOf(g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_HOP_MISSING in $codes", codes.contains("CHAIN_HOP_MISSING"))
        assertTrue(errorPaths(result).any { it == "groups[0].members[1]" })
    }

    @Test
    fun disabledHopFails() {
        val a = node("a")
        val b = node("b", enabled = false)
        val g = chain("g", listOf("a", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_HOP_DISABLED in $codes", codes.contains("CHAIN_HOP_DISABLED"))
        assertTrue(errorPaths(result).any { it == "groups[0].members[1]" })
    }

    @Test
    fun emptyChainFailsWhenSelected() {
        val a = node("a")
        val g = chain("g", emptyList())
        val result = ConfigGenerator.generate(request(listOf(a), listOf(g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_EMPTY in $codes", codes.contains("CHAIN_EMPTY"))
    }

    @Test
    fun singleHopChainFailsTooShort() {
        val a = node("a")
        val g = chain("g", listOf("a"))
        val result = ConfigGenerator.generate(request(listOf(a), listOf(g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_TOO_SHORT in $codes", codes.contains("CHAIN_TOO_SHORT"))
    }

    @Test
    fun folderHopIsUnsupported() {
        val a = node("a")
        val b = node("b")
        val folder = ProxyGroup(id = "folder", name = "文件夹", type = GroupType.FOLDER)
        val g = chain("g", listOf("group:folder", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(folder, g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_HOP_UNSUPPORTED in $codes", codes.contains("CHAIN_HOP_UNSUPPORTED"))
    }

    @Test
    fun groupHopNotFirstIsUnsupportedNotSilentlyDropped() {
        val a = node("a")
        val x = node("x", groupId = "sel")
        val sel = ProxyGroup(id = "sel", name = "选择组", type = GroupType.SELECTOR)
        val g = chain("g", listOf("a", "group:sel"))
        val result = ConfigGenerator.generate(request(listOf(a, x), listOf(sel, g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_HOP_UNSUPPORTED in $codes", codes.contains("CHAIN_HOP_UNSUPPORTED"))
        assertTrue(errorPaths(result).any { it == "groups[1].members[1]" })
    }

    @Test
    fun hopWithOwnDetourIsDetourConflict() {
        val a = node("a")
        val b = node("b", detour = "a")
        val g = chain("g", listOf("a", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_HOP_DETOUR_CONFLICT in $codes", codes.contains("CHAIN_HOP_DETOUR_CONFLICT"))
        assertTrue(errorPaths(result).any { it == "groups[0].members[1]" })
    }

    @Test
    fun hopWithOwnDetourFormingCycleAlsoReportsChainCycle() {
        val a = node("a")
        val b = node("b", detour = "b")
        val g = chain("g", listOf("a", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(g), selected = "g"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_HOP_DETOUR_CONFLICT in $codes", codes.contains("CHAIN_HOP_DETOUR_CONFLICT"))
        assertTrue("expected CHAIN_CYCLE in $codes", codes.contains("CHAIN_CYCLE"))
    }

    @Test
    fun ruleReferencingChainResolvesToLastHopTag() {
        val a = node("a")
        val b = node("b")
        val d = node("d")
        val g = chain("c1", listOf("a", "b"))
        val rule = RouteRule(
            id = "r1",
            type = RuleType.DOMAIN_SUFFIX,
            value = "example.com",
            outbound = OutboundRefs.group("c1"),
        )
        val result = ConfigGenerator.generate(
            request(listOf(a, b, d), listOf(g), rules = listOf(rule), selected = "d"),
        )
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        val lastTag = ChainTags.hopTag("c1", 1)
        assertEquals(lastTag, result.groupTags["c1"])
        assertTrue("rule must route to chain exit $lastTag", routeOutbounds(result).contains(lastTag))
        assertEquals("p_d", result.finalTag)
    }

    @Test
    fun ruleReferencingUnbuildableChainReportsChainNotReady() {
        val a = node("a")
        val d = node("d")
        val g = chain("bad", listOf("a", "ghost"))
        val rule = RouteRule(
            id = "r1",
            type = RuleType.DOMAIN_SUFFIX,
            value = "example.com",
            outbound = OutboundRefs.group("bad"),
        )
        val result = ConfigGenerator.generate(
            request(listOf(a, d), listOf(g), rules = listOf(rule), selected = "d"),
        )
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_HOP_MISSING in $codes", codes.contains("CHAIN_HOP_MISSING"))
        assertTrue("expected ERROR_CHAIN_NOT_READY in $codes", codes.contains("ERROR_CHAIN_NOT_READY"))
        assertTrue(errorPaths(result).any { it == "rules[0].outbound" })
    }

    @Test
    fun unreferencedBadChainWarnsAndIsSkipped() {
        val a = node("a")
        val d = node("d")
        val bad = chain("bad", listOf("a", "ghost"))
        val result = ConfigGenerator.generate(request(listOf(a, d), listOf(bad), selected = "d"))
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        val warningCodes = result.warnings.map { it.code }
        assertTrue("expected CHAIN_HOP_MISSING warning in $warningCodes", warningCodes.contains("CHAIN_HOP_MISSING"))
        assertTrue("expected CHAIN_SKIPPED warning in $warningCodes", warningCodes.contains("CHAIN_SKIPPED"))
        assertFalse(result.chainHopTags.containsKey("bad"))
        assertTrue(result.warnings.any { it.path == "groups[0].members[1]" })
        assertFalse("skipped chain must not leave synthetic outbounds", outbounds(result).keys.any { it.startsWith("c_") })
    }

    @Test
    fun unreferencedValidChainIsStillGenerated() {
        val a = node("a")
        val b = node("b")
        val d = node("d")
        val g = chain("c1", listOf("a", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b, d), listOf(g), selected = "d"))
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        assertEquals(listOf(ChainTags.hopTag("c1", 0), ChainTags.hopTag("c1", 1)), result.chainHopTags["c1"])
        assertEquals(ChainTags.hopTag("c1", 1), result.groupTags["c1"])
        assertEquals("p_d", result.finalTag)
    }

    @Test
    fun selectedChainFailsWholeWhenAnyHopInvalidNoDirectFallback() {
        val a = node("a")
        val b = node("b", unsupportedReason = "XHTTP not supported")
        val d = node("d")
        val g = chain("c1", listOf("a", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b, d), listOf(g), selected = "c1"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_HOP_UNSUPPORTED in $codes", codes.contains("CHAIN_HOP_UNSUPPORTED"))
        assertTrue(result is ConfigResult.Failure)
    }

    @Test
    fun selectedProfileWhoseGroupIdPointsToChainGroupFailsClearly() {
        // 节点通过 groupId 归属 CHAIN 组不是有效选链方式，绝不能生成悬空的 g_<chainId> 出站。
        val a = node("a", groupId = "chain-1")
        val b = node("b")
        val c = chain("chain-1", listOf("a", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(c), selected = "a"))
        val codes = failureCodes(result)
        assertTrue("expected CHAIN_SELECTED_BY_MEMBER in $codes", codes.contains("CHAIN_SELECTED_BY_MEMBER"))
        assertTrue(
            "path must point at selected profile.groupId but was ${errorPaths(result)}",
            errorPaths(result).contains("profiles[0].groupId"),
        )
    }

    @Test
    fun selectedChainIdStillSucceedsWithFinalTagAtLastHop() {
        val a = node("a")
        val b = node("b")
        val c = chain("chain-1", listOf("a", "b"))
        val result = ConfigGenerator.generate(request(listOf(a, b), listOf(c), selected = "chain-1"))
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        val lastHop = ChainTags.hopTag("chain-1", 1)
        assertEquals(lastHop, result.finalTag)
        assertTrue(result.finalTag.isNotBlank())
        assertEquals(lastHop, result.groupTags["chain-1"])
        assertTrue(outbounds(result).containsKey(result.finalTag))
    }
}
