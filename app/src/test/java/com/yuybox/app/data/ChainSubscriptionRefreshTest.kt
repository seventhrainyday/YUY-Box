package com.yuybox.app.data

import com.yuybox.core.config.ChainTags
import com.yuybox.core.config.ConfigGenerator
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.ConfigResult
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
import com.yuybox.core.model.SubscriptionIds
import com.yuybox.core.model.SubscriptionRemap
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 订阅刷新不断链：Parser 给出随机 UUID → SubscriptionIds 生成确定性 id 后，
 * CHAIN.members / 规则 profile:<old> / 选中节点必须同步重映射。
 *
 * 说明：JVM 单测环境没有 Robolectric/Room，无法拉起真实 SQLite；这里用 AppJson 对
 * GroupEntity/RuleEntity/Settings 的 payload 做编码→解码往返来模拟落库读回，
 * 再走 Repository.replaceSubscriptionProfiles 内部使用的同一组纯函数
 * （SubscriptionIds.remapForSubscription + SubscriptionRemap.*）并生成配置验证。
 * 真实 Room 事务仅是对这些函数的薄封装。
 */
class ChainSubscriptionRefreshTest {
    private fun node(id: String, name: String, server: String, password: String) = ProxyProfile(
        id = id,
        type = Protocols.SHADOWSOCKS,
        name = name,
        server = server,
        port = 8388,
        fields = mapOf(FieldKeys.METHOD to "aes-256-gcm", FieldKeys.PASSWORD to password),
    )

    private fun payloadRoundTripGroup(group: ProxyGroup): ProxyGroup =
        AppJson.decodeFromString(ProxyGroup.serializer(), AppJson.encodeToString(ProxyGroup.serializer(), group))

    private fun payloadRoundTripRule(rule: RouteRule): RouteRule =
        AppJson.decodeFromString(RouteRule.serializer(), AppJson.encodeToString(RouteRule.serializer(), rule))

    private fun payloadRoundTripProfile(profile: ProxyProfile): ProxyProfile =
        AppJson.decodeFromString(ProxyProfile.serializer(), AppJson.encodeToString(ProxyProfile.serializer(), profile))

    @Test
    fun subscriptionRefreshKeepsChainMembersRulesAndSelectedChain() {
        val subId = "sub-chain"
        // 1.0.16 第五轮恢复原场景：上游在同一订阅里轮换了密码（同名改密码），节点仍应按
        // 名称 + 非凭据连接指纹识别为同一节点，CHAIN.members / 规则 / 选中引用全部迁移，
        // 本地定制不得丢失，fallback 也不得误报「选中节点已删除」。
        // 旧订阅节点是轮换前的确定性 id（密码为旧值），连接端点与本次上游一致。
        val oldProfiles = SubscriptionIds.remapForSubscription(
            subId,
            listOf(
                node("seed-front", "Front", "front.example.com", "front-password"),
                node("seed-back", "Back", "back.example.com", "back-password"),
            ),
        )
        val oldFront = oldProfiles.first { it.name == "Front" }
        val oldBack = oldProfiles.first { it.name == "Back" }
        // 旧配置以加密 payload 形式落库；这里用 JSON 往返模拟 GroupEntity/RuleEntity 的解码读回。
        val persistedGroup = payloadRoundTripGroup(
            ProxyGroup(
                id = "chain-1",
                name = "主力链路",
                type = GroupType.CHAIN,
                members = listOf(oldFront.id, oldBack.id),
            ),
        )
        val persistedRule = payloadRoundTripRule(
            RouteRule(
                id = "r1",
                type = RuleType.DOMAIN_SUFFIX,
                value = "example.com",
                outbound = OutboundRefs.profile(oldFront.id),
            ),
        )
        val persistedSettings = AppSettings(routeMode = RouteMode.RULE, selectedProfileId = "chain-1")

        // 订阅刷新：上游轮换密码（连接凭据变化）→ 新确定性 id 变化。
        val parsed = listOf(
            node("random-new-front", "Front", "front.example.com", "front-password-rotated"),
            node("random-new-back", "Back", "back.example.com", "back-password-rotated"),
        )
        val remapped = SubscriptionIds.remapForSubscription(subId, parsed)
        val newFront = remapped.first { it.name == "Front" }
        val newBack = remapped.first { it.name == "Back" }
        assertNotEquals("轮换密码后旧 id 与新版确定性 id 不同", oldFront.id, newFront.id)
        assertNotEquals(oldBack.id, newBack.id)

        // Repository.replaceSubscriptionProfiles 内部逻辑：凭据轮换（password 变化）仍迁移旧 id → 新 id。
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, remapped)
        assertEquals("同名改密码仍必须迁移 Front", newFront.id, idMap[oldFront.id])
        assertEquals("同名改密码仍必须迁移 Back", newBack.id, idMap[oldBack.id])

        val remappedGroup = payloadRoundTripGroup(
            SubscriptionRemap.remapChainGroups(listOf(persistedGroup), idMap).first(),
        )
        val remappedRule = payloadRoundTripRule(
            SubscriptionRemap.remapRules(listOf(persistedRule), idMap).first(),
        )
        val selectedAfter = SubscriptionRemap.remapSelected(
            selectedProfileId = persistedSettings.selectedProfileId,
            idMap = idMap,
            replacedOldIds = oldProfiles.map { it.id }.toSet(),
            fallbackId = remapped.firstOrNull()?.id,
        )
        assertEquals("selectedProfileId 为链组 id 时必须保持不变", "chain-1", selectedAfter)
        assertEquals(listOf(newFront.id, newBack.id), remappedGroup.members)
        assertEquals(OutboundRefs.profile(newFront.id), remappedRule.outbound)

        // 用刷新后的新节点 + 读回的 CHAIN 组生成配置，链仍指向新节点。
        val result = ConfigGenerator.generate(
            ConfigRequest(
                profiles = remapped,
                groups = listOf(remappedGroup),
                rules = listOf(remappedRule),
                selectedProfileId = selectedAfter,
                settings = persistedSettings.copy(selectedProfileId = selectedAfter),
            ),
        )
        assertTrue("config generation failed: $result", result is ConfigResult.Success)
        result as ConfigResult.Success
        val hop0 = ChainTags.hopTag("chain-1", 0)
        val hop1 = ChainTags.hopTag("chain-1", 1)
        assertEquals(listOf(hop0, hop1), result.chainHopTags["chain-1"])
        assertEquals(hop1, result.finalTag)
        assertEquals(hop1, result.groupTags["chain-1"])
        assertEquals("p_" + newFront.id.filter { it.isLetterOrDigit() || it == '_' }, result.profileTags[newFront.id])
        val root = AppJson.parseToJsonElement(result.json).jsonObject
        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
            .associateBy { it["tag"]!!.jsonPrimitive.content }
        assertEquals(hop0, outbounds[hop1]!!["detour"]!!.jsonPrimitive.content)
        val ruleOutbound = root["route"]!!.jsonObject["rules"]!!.jsonArray
            .mapNotNull { it.jsonObject["outbound"]?.jsonPrimitive?.content }
        assertTrue("规则应指向刷新后的 Front 节点出站", ruleOutbound.contains("p_" + newFront.id.filter { it.isLetterOrDigit() || it == '_' }))
    }

    @Test
    fun selectedNodeOldIdIsRemappedAndDetourReferencesFollow() {
        val subId = "sub-chain"
        // 升级前旧 id + 连接未变（fields 一致）→ 名称+连接指纹迁移到新版确定性 id。
        val oldProfiles = listOf(
            node("legacy-front", "Front", "front.example.com", "front-password"),
            node("legacy-back", "Back", "back.example.com", "back-password"),
        )
        val parsed = listOf(
            node("random-front", "Front", "front.example.com", "front-password"),
            node("random-back", "Back", "back.example.com", "back-password"),
        )
        val remapped = SubscriptionIds.remapForSubscription(subId, parsed)
        val oldFront = oldProfiles.first { it.name == "Front" }
        val newFront = remapped.first { it.name == "Front" }
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, remapped)

        // 选中节点是旧 Front id → 重映射为新确定性 id（不是回退到第一个节点）。
        val selected = SubscriptionRemap.remapSelected(oldFront.id, idMap, oldProfiles.map { it.id }.toSet(), remapped.first().id)
        assertEquals(newFront.id, selected)
        // 选中节点已消失（无映射且不在替换集合）→ 保持不变。
        assertEquals("chain-1", SubscriptionRemap.remapSelected("chain-1", idMap, oldProfiles.map { it.id }.toSet(), remapped.first().id))
        // 手动节点 detour 指向旧订阅节点 → 同步映射。
        val manual = node("manual-1", "Manual", "manual.example.com", "pw").copy(detourProfileId = oldFront.id)
        val remappedManual = SubscriptionRemap.remapProfileDetours(listOf(manual), idMap).first()
        assertEquals(newFront.id, remappedManual.detourProfileId)
    }

    @Test
    fun remapPreservesProfileAndGroupPrefixes() {
        val idMap = mapOf("old-a" to "new-a")
        assertEquals("profile:new-a", SubscriptionRemap.remapChainMember("profile:old-a", idMap))
        assertEquals("new-a", SubscriptionRemap.remapChainMember("old-a", idMap))
        assertEquals("group:old-a", SubscriptionRemap.remapChainMember("group:old-a", idMap))
        assertEquals("other", SubscriptionRemap.remapChainMember("other", idMap))
    }

    @Test
    fun selectedChainIdUnchangedEvenIfGroupMemberWasReplaced() {
        // 旧 id 与新版 id 不同但连接内容一致（升级前 id）：映射成立，选中项是链组 id 时仍不变。
        val oldProfiles = listOf(payloadRoundTripProfile(node("old-a", "A", "a.example.com", "pw1")))
        val remapped = listOf(payloadRoundTripProfile(node("new-a", "A", "a.example.com", "pw1")))
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, remapped)
        assertEquals("new-a", idMap["old-a"])
        val selected = SubscriptionRemap.remapSelected(
            selectedProfileId = "chain-1",
            idMap = idMap,
            replacedOldIds = setOf("old-a"),
            fallbackId = "new-a",
        )
        assertEquals("chain-1", selected)
    }
}
