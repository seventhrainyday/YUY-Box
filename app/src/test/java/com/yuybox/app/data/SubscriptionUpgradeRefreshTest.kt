package com.yuybox.app.data

import com.yuybox.core.model.DetourSource
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.SubscriptionIds
import com.yuybox.core.model.SubscriptionReferenceCleanup
import com.yuybox.core.model.SubscriptionRefreshPolicy
import com.yuybox.core.model.SubscriptionRemap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * 1.0.16 审计第 6 项：节点 id 哈希纳入名称后，旧版（不含名称的 id）节点在新版首次订阅刷新
 * 会得到新 id；必须按连接指纹（协议 + 服务器 + 端口 + fields，忽略名称）把旧 id → 新 id 迁移，
 * 保住 enabled/groupId/tags/改名/engineOverride/detour 等本地定制，并同步组 defaultMemberId。
 *
 * 与 ChainSubscriptionRefreshTest 相同：JVM 单测没有 Room，这里走 Repository.replaceSubscriptionProfiles
 * 内部使用的同一组纯函数（SubscriptionIds.remapForSubscription + SubscriptionRemap +
 * SubscriptionRefreshPolicy.mergeLocalCustomization）。
 */
class SubscriptionUpgradeRefreshTest {
    /** 1.0.15 及以前的 id 公式：字段顺序与新版一致，但不含 name。 */
    private fun legacyProfileId(subscriptionId: String, profile: ProxyProfile): String {
        val fields = profile.fields.entries
            .sortedBy { it.key }
            .joinToString("\u0002") { "${it.key}\u0003${it.value}" }
        val detour = profile.detourProfileId?.trim().orEmpty()
        val raw = "sub\u0001$subscriptionId\u0001${profile.type.lowercase()}" +
            "\u0001${profile.server.lowercase()}\u0001${profile.port}\u0001$fields\u0001detour\u0003$detour"
        return "s-" + UUID.nameUUIDFromBytes(raw.toByteArray(Charsets.UTF_8)).toString()
    }

    private fun node(
        id: String,
        name: String,
        server: String,
        port: Int,
        fields: Map<String, String>,
        type: String = Protocols.VLESS,
    ) = ProxyProfile(id = id, type = type, name = name, server = server, port = port, fields = fields)

    @Test
    fun upgradeFirstRefreshKeepsLocalCustomizationAndMigratesDefaultMember() {
        val subId = "sub-upgrade"
        val frontFields = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555")
        val backFields = mapOf(FieldKeys.PASSWORD to "front-pass")

        // 升级前落库的旧节点：id 是旧版（不含名称）确定性 id；
        // 用户本地改过名、禁用、分组、标签、内核覆盖、改了链式 detour。
        val oldBackStub = node("tmp", "入口", "front.example.com", 1080, backFields, Protocols.SOCKS)
        val oldBackId = legacyProfileId(subId, oldBackStub)
        val oldBack = oldBackStub.copy(
            id = oldBackId,
            subscriptionId = subId,
            source = ProfileSource.SUBSCRIPTION,
            sortOrder = 1,
        )
        val oldFrontStub = node("tmp", "我的美国", "us.example.com", 443, frontFields)
        val oldFront = oldFrontStub.copy(
            id = legacyProfileId(subId, oldFrontStub.copy(detourProfileId = oldBackId)),
            subscriptionId = subId,
            source = ProfileSource.SUBSCRIPTION,
            enabled = false,
            groupId = "g-main",
            tags = listOf("常用"),
            engineOverride = KernelEngine.MIHOMO,
            sortOrder = 0,
            createdAt = 1000L,
            detourProfileId = oldBackId,
        )

        // 新版首次刷新：上游名称与本地改名不同（用户改过名），连接内容未变；
        // 另有一条新增节点（无旧节点匹配）。
        val parsed = listOf(
            node("random-front", "美国 01", "us.example.com", 443, frontFields),
            node("random-back", "入口", "front.example.com", 1080, backFields, Protocols.SOCKS),
            node(
                "random-new",
                "新增节点",
                "new.example.com",
                443,
                mapOf(FieldKeys.UUID to "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
            ),
        )
        val remapped = SubscriptionIds.remapForSubscription(subId, parsed)
        val newFront = remapped.first { it.name == "美国 01" }
        val newBack = remapped.first { it.name == "入口" }
        val newAdded = remapped.first { it.name == "新增节点" }
        assertNotEquals("名称纳入哈希后旧 id 必然变化", oldFront.id, newFront.id)
        assertNotEquals(oldBack.id, newBack.id)

        val oldProfiles = listOf(oldFront, oldBack)
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, remapped)
        assertEquals(newFront.id, idMap[oldFront.id])
        assertEquals(newBack.id, idMap[oldBack.id])

        // Repository 合并本地定制：按 idMap 找回旧节点。
        val oldById = oldProfiles.associateBy { it.id }
        val oldIdByNewId = HashMap<String, String>()
        for ((oldId, newId) in idMap) oldIdByNewId.putIfAbsent(newId, oldId)
        val newIds = remapped.mapTo(HashSet()) { it.id }
        val merged = remapped.map { remote ->
            val old = oldIdByNewId[remote.id]?.let { oldById[it] }
            SubscriptionRefreshPolicy.mergeLocalCustomization(remote, old, idMap, newIds)
        }
        val mergedFront = merged.first { it.name == "我的美国" }
        val mergedBack = merged.first { it.name == "入口" }
        val mergedAdded = merged.first { it.name == "新增节点" }

        // 本地定制全部保留。
        assertEquals("我的美国", mergedFront.name)
        assertFalse(mergedFront.enabled)
        assertEquals("g-main", mergedFront.groupId)
        assertEquals(listOf("常用"), mergedFront.tags)
        assertEquals(KernelEngine.MIHOMO, mergedFront.engineOverride)
        assertEquals(0, mergedFront.sortOrder)
        assertEquals(1000L, mergedFront.createdAt)
        assertEquals("detour 目标随 idMap 迁移", newBack.id, mergedFront.detourProfileId)
        assertEquals(newBack.id, mergedBack.id)
        // 无匹配的新节点不受影响，保持远端默认值。
        assertEquals(newAdded.id, mergedAdded.id)
        assertTrue(mergedAdded.enabled)
        assertNull(mergedAdded.groupId)
        assertTrue(mergedAdded.tags.isEmpty())

        // 组 defaultMemberId 随 remap 更新，不留悬空旧 id。
        val groups = listOf(
            ProxyGroup(id = "g-main", name = "主力", type = GroupType.SELECTOR, defaultMemberId = oldFront.id),
            ProxyGroup(id = "g-other", name = "其他", type = GroupType.URL_TEST, defaultMemberId = "manual-keep"),
        )
        val remappedGroups = SubscriptionRemap.remapChainGroups(groups, idMap)
        assertEquals(newFront.id, remappedGroups[0].defaultMemberId)
        assertNotEquals(oldFront.id, remappedGroups[0].defaultMemberId)
        assertEquals("manual-keep", remappedGroups[1].defaultMemberId)
    }

    @Test
    fun refreshKeepsDetourToManualNodeButClearsDetourToRemovedSubscriptionNode() {
        // 1.0.16 #5a：订阅刷新清理引用时，detour 指向手动节点（非本订阅）不得被清/改。
        val subId = "sub-detour"
        val fields = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555")
        val manualId = "manual-front"
        val parsed = listOf(
            node("r1", "美国 01", "us.example.com", 443, fields).copy(detourProfileId = manualId),
        )
        val remapped = SubscriptionIds.remapForSubscription(subId, parsed)
        val newIds = remapped.mapTo(HashSet()) { it.id }
        assertEquals("非本订阅 detour 目标在 remap 后保持不变", manualId, remapped.single().detourProfileId)

        val idMap = SubscriptionRemap.buildProfileIdMap(remapped, remapped)
        val removedOldIds = remapped.map { it.id }.toSet() - idMap.keys
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remapped.single(),
            old = remapped.single(),
            idMap = idMap,
            newIds = newIds,
            removedIds = removedOldIds,
        )
        assertEquals("指向手动节点的 detour 刷新后必须保留", manualId, merged.detourProfileId)

        // 引用清理（removedOldIds 为空）不得触碰它。
        val cleaned = SubscriptionReferenceCleanup.clean(
            removedProfileIds = removedOldIds,
            groups = emptyList(),
            rules = emptyList(),
            profiles = listOf(merged),
            selectedProfileId = merged.id,
        )
        assertEquals(manualId, cleaned.profiles.single().detourProfileId)

        // 目标确实是本订阅被删的旧节点时，必须清除（不得留下悬空 detour）。
        val back = node("r2", "入口", "front.example.com", 1080, mapOf(FieldKeys.PASSWORD to "pw"), Protocols.SOCKS)
        val oldFront = node("r3", "链节点", "chain.example.com", 443, fields)
        val oldProfiles = SubscriptionIds.remapForSubscription(
            subId,
            listOf(
                oldFront,
                back,
            ),
        )
        val oldFrontPersisted = oldProfiles.first { it.name == "链节点" }
        val oldBackPersisted = oldProfiles.first { it.name == "入口" }
        val linkedOld = oldFrontPersisted.copy(detourProfileId = oldBackPersisted.id)
        val newParsed = listOf(node("r4", "链节点", "chain.example.com", 443, fields))
        val newRemapped = SubscriptionIds.remapForSubscription(subId, newParsed)
        val map = SubscriptionRemap.buildProfileIdMap(listOf(linkedOld, oldBackPersisted), newRemapped)
        val removed = setOf(linkedOld.id, oldBackPersisted.id) - map.keys
        val mergedDeleted = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = newRemapped.single(),
            old = linkedOld,
            idMap = map,
            newIds = newRemapped.mapTo(HashSet()) { it.id },
            removedIds = removed,
        )
        assertNull("目标订阅节点已删除时必须清空 detour", mergedDeleted.detourProfileId)
    }

    @Test
    fun upgradeFirstRefreshLeavesUnmatchedLegacyNodeAlone() {
        val subId = "sub-upgrade"
        val old = node(
            "legacy-gone",
            "已下线",
            "gone.example.com",
            443,
            mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555"),
        )
        val parsed = listOf(
            node(
                "random-front",
                "美国 01",
                "us.example.com",
                443,
                mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555"),
            ),
        )
        val remapped = SubscriptionIds.remapForSubscription(subId, parsed)
        val idMap = SubscriptionRemap.buildProfileIdMap(listOf(old), remapped)
        assertTrue("连接指纹不匹配时不做任何映射", idMap.isEmpty())

        // 组默认成员指向消失的旧 id：不被误映射到其他节点，交给清理函数清空。
        val group = ProxyGroup(id = "g", name = "组", type = GroupType.SELECTOR, defaultMemberId = old.id)
        assertEquals(group, SubscriptionRemap.remapGroupDefaults(listOf(group), idMap).single())
        val cleaned = SubscriptionReferenceCleanup.clean(
            removedProfileIds = setOf(old.id),
            groups = listOf(group),
            rules = emptyList(),
            profiles = remapped,
            selectedProfileId = old.id,
        )
        assertNull(cleaned.groups.single().defaultMemberId)
    }

    @Test
    fun detourSourcePolicySurvivesRefreshFlow() {
        // 1.0.16 第四轮：订阅下发 detour 跟随上游更新；本地手动 detour 保留；用户清空不复活。
        val subId = "sub-detour-src"
        val frontFields = mapOf(FieldKeys.PASSWORD to "front-pw")
        val backFields = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555")
        fun parsed(detourTargetId: String): List<ProxyProfile> = listOf(
            node("f1", "入口 A", "front-a.example.com", 1080, frontFields, Protocols.SOCKS),
            node("f2", "入口 B", "front-b.example.com", 1080, frontFields, Protocols.SOCKS),
            node("b1", "出口", "back.example.com", 443, backFields).copy(detourProfileId = detourTargetId),
        )
        val first = SubscriptionIds.remapForSubscription(subId, parsed("f1"))
        val mergedFirst = first.map { SubscriptionRefreshPolicy.mergeLocalCustomization(it, old = null) }
        val backFirst = mergedFirst.first { it.name == "出口" }
        val frontA = mergedFirst.first { it.name == "入口 A" }
        val frontB = mergedFirst.first { it.name == "入口 B" }
        assertEquals("首次同步：订阅 detour 生效并标记 UPSTREAM", frontA.id, backFirst.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, backFirst.detourSource)

        // 上游把 detour 改指入口 B：id 变化但按名称+连接指纹映射回同一节点，合并后采用新远端 detour。
        val second = SubscriptionIds.remapForSubscription(subId, parsed("f2"))
        val idMap = SubscriptionRemap.buildProfileIdMap(mergedFirst, second)
        val oldById = mergedFirst.associateBy { it.id }
        val oldIdByNewId = HashMap<String, String>()
        for ((oldId, newId) in idMap) oldIdByNewId.putIfAbsent(newId, oldId)
        val newIds = second.mapTo(HashSet()) { it.id }
        val mergedSecond = second.map { remote ->
            val old = oldIdByNewId[remote.id]?.let(oldById::get)
            SubscriptionRefreshPolicy.mergeLocalCustomization(remote, old, idMap, newIds)
        }
        val backSecond = mergedSecond.first { it.name == "出口" }
        assertNotEquals("detour 变化会改节点 id", backFirst.id, backSecond.id)
        assertEquals("上游 detour 更新应生效", frontB.id, backSecond.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, backSecond.detourSource)

        // 用户手动设置本地 detour（指向订阅外手动节点）→ 刷新保留，不被新远端 detour 覆盖。
        val manualFront = node("manual-front", "手动入口", "manual.example.com", 1080, frontFields, Protocols.SOCKS)
        val localOld = backSecond.copy(detourProfileId = manualFront.id, detourSource = DetourSource.LOCAL)
        val mergedLocal = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = second.first { it.name == "出口" },
            old = localOld,
            idMap = idMap,
            newIds = newIds,
        )
        assertEquals("本地手动 detour 刷新保留", manualFront.id, mergedLocal.detourProfileId)
        assertEquals(DetourSource.LOCAL, mergedLocal.detourSource)

        // 用户清空 detour → 刷新不复活（即使上游给了 detour）。
        val clearedOld = backSecond.copy(detourProfileId = null, detourSource = DetourSource.CLEARED)
        val mergedCleared = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = second.first { it.name == "出口" },
            old = clearedOld,
            idMap = idMap,
            newIds = newIds,
        )
        assertNull("用户清空 detour 后刷新不复活", mergedCleared.detourProfileId)
        assertEquals(DetourSource.CLEARED, mergedCleared.detourSource)
    }

    @Test
    fun credentialRotationMigratesLocalCustomizationAndSelectedId() {
        // 1.0.16 第五轮：上游轮换 UUID/密码后节点仍应识别为同一节点，本地改名/禁用/分组/标签/
        // 内核覆盖/detour 全部保留，selectedProfileId、CHAIN 成员、defaultMemberId 同步迁移。
        val subId = "sub-rotate"
        val oldFront = node(
            "legacy-front",
            "我的改名",
            "us.example.com",
            443,
            mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555"),
        ).copy(
            subscriptionId = subId,
            source = ProfileSource.SUBSCRIPTION,
            enabled = false,
            groupId = "g-main",
            tags = listOf("常用"),
            engineOverride = KernelEngine.MIHOMO,
            detourProfileId = "legacy-back",
        )
        val oldBack = node(
            "legacy-back",
            "入口",
            "front.example.com",
            1080,
            mapOf(FieldKeys.PASSWORD to "old-password"),
            Protocols.SOCKS,
        ).copy(subscriptionId = subId, source = ProfileSource.SUBSCRIPTION)
        val parsed = listOf(
            node(
                "random-front",
                "美国 01",
                "us.example.com",
                443,
                mapOf(FieldKeys.UUID to "99999999-8888-7777-6666-555555555555"),
            ),
            node(
                "random-back",
                "入口",
                "front.example.com",
                1080,
                mapOf(FieldKeys.PASSWORD to "new-password"),
                Protocols.SOCKS,
            ),
        )
        val remapped = SubscriptionIds.remapForSubscription(subId, parsed)
        val newFront = remapped.first { it.name == "美国 01" }
        val newBack = remapped.first { it.name == "入口" }
        val oldProfiles = listOf(oldFront, oldBack)
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, remapped)
        assertEquals("轮换 UUID 仍迁移 Front", newFront.id, idMap[oldFront.id])
        assertEquals("轮换密码仍迁移 Back", newBack.id, idMap[oldBack.id])

        val oldById = oldProfiles.associateBy { it.id }
        val oldIdByNewId = idMap.entries.associate { (oldId, newId) -> newId to oldId }
        val newIds = remapped.mapTo(HashSet()) { it.id }
        val merged = remapped.map { remote ->
            SubscriptionRefreshPolicy.mergeLocalCustomization(
                remote,
                oldIdByNewId[remote.id]?.let(oldById::get),
                idMap,
                newIds,
            )
        }
        val mergedFront = merged.first { it.id == newFront.id }
        assertEquals("我的改名", mergedFront.name)
        assertFalse(mergedFront.enabled)
        assertEquals("g-main", mergedFront.groupId)
        assertEquals(listOf("常用"), mergedFront.tags)
        assertEquals(KernelEngine.MIHOMO, mergedFront.engineOverride)
        assertEquals("detour 目标随 idMap 迁移", newBack.id, mergedFront.detourProfileId)

        // selectedProfileId 用 idMap 迁移，不当作「已删除」回退到首个节点。
        val selected = SubscriptionRemap.remapSelected(
            selectedProfileId = oldFront.id,
            idMap = idMap,
            replacedOldIds = oldProfiles.map { it.id }.toSet(),
            fallbackId = newBack.id,
        )
        assertEquals(newFront.id, selected)
        // CHAIN 成员 / defaultMemberId 同步迁移。
        val groups = listOf(
            ProxyGroup(id = "chain", name = "链路", type = GroupType.CHAIN, members = listOf(oldFront.id, oldBack.id)),
            ProxyGroup(id = "sel", name = "选择", type = GroupType.SELECTOR, defaultMemberId = oldFront.id),
        )
        val remappedGroups = SubscriptionRemap.remapChainGroups(groups, idMap)
        assertEquals(listOf(newFront.id, newBack.id), remappedGroups[0].members)
        assertEquals(newFront.id, remappedGroups[1].defaultMemberId)
        // 其他节点（手动节点）指向旧订阅节点的 detour 也随 idMap 迁移。
        val manual = node(
            "manual-1",
            "手动入口",
            "manual.example.com",
            1080,
            mapOf(FieldKeys.PASSWORD to "manual-pw"),
            Protocols.SOCKS,
        ).copy(detourProfileId = oldFront.id)
        assertEquals(
            newFront.id,
            SubscriptionRemap.remapProfileDetours(listOf(manual), idMap).single().detourProfileId,
        )

        // 轮换凭据已映射到新 id → 不算被删：引用清理不得报「选中节点已删除」。
        val removedOldIds = oldProfiles.map { it.id }.toSet() - idMap.keys
        assertTrue("凭据轮换不应产生被删旧节点", removedOldIds.isEmpty())
        val cleaned = SubscriptionReferenceCleanup.clean(
            removedProfileIds = removedOldIds,
            groups = remappedGroups,
            rules = emptyList(),
            profiles = merged,
            selectedProfileId = oldFront.id,
        )
        assertFalse("凭据轮换不得误报选中节点已删除", cleaned.selectedChanged)
        assertTrue("凭据轮换不应产生任何清理/删除报告: ${cleaned.reports}", cleaned.reports.isEmpty())
    }

    @Test
    fun sameEndpointCredentialOnlyRenameSwapDoesNotCrossAssignCustomization() {
        // 1.0.16 第六轮：同端点两节点仅凭据（UUID）区分；上游轮换凭据并把名称互换时，
        // 「名称 + 非凭据指纹」无法判断谁是谁——绝不能把旧 A 的本地定制（禁用/分组/标签）挂到新 B 上。
        val subId = "sub-same-endpoint"
        val server = "same.example.com"
        fun mk(name: String, uuid: String) = node(
            "random-$name-$uuid",
            name,
            server,
            443,
            mapOf(FieldKeys.UUID to uuid),
        )
        val oldProfiles = SubscriptionIds.remapForSubscription(
            subId,
            listOf(
                mk("节点 A", "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
                mk("节点 B", "11111111-2222-3333-4444-555555555555"),
            ),
        ).map { p ->
            val customized = p.copy(subscriptionId = subId, source = ProfileSource.SUBSCRIPTION)
            if (p.name == "节点 A") {
                customized.copy(enabled = false, groupId = "g-a", tags = listOf("常用"))
            } else {
                customized
            }
        }
        // 上游：两个节点的凭据都换了，并且把两个节点的名称互换。
        val parsed = listOf(
            mk("节点 A", "77777777-8888-9999-aaaa-bbbbbbbbbbbb"),
            mk("节点 B", "22222222-3333-4444-5555-666666666666"),
        )
        val remapped = SubscriptionIds.remapForSubscription(subId, parsed)
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, remapped)
        assertTrue("同端点仅凭据区分双节点改名互换时不得映射（宁可不迁移）: $idMap", idMap.isEmpty())
        // 无映射 → 新节点全部按新节点处理，不继承任何旧本地定制（不得串配）。
        val newIds = remapped.mapTo(HashSet()) { it.id }
        val merged = remapped.map { remote ->
            SubscriptionRefreshPolicy.mergeLocalCustomization(remote, old = null, idMap = idMap, newIds = newIds)
        }
        merged.forEach { m ->
            assertTrue("不得把旧 A 的禁用状态串配到新节点「${m.name}」", m.enabled)
            assertNull("不得把旧 A 的分组串配到新节点「${m.name}」", m.groupId)
            assertTrue("不得把旧 A 的标签串配到新节点「${m.name}」", m.tags.isEmpty())
        }
    }

    @Test
    fun serverIdentityChangeIsNotSilentlyInheritedAndProducesReport() {
        // 1.0.16 第六轮：publicKey/hostKey 是服务端身份（不是客户端凭据）。上游换了服务端公钥/主机密钥后，
        // 节点不按凭据轮换迁移本地定制，并产出 warning（repository 写 referenceReports → UI 提示/日志）。
        val subId = "sub-server-identity"
        val uuid = "11111111-2222-3333-4444-555555555555"
        val old = node(
            "legacy-reality",
            "Reality 01",
            "reality.example.com",
            443,
            mapOf(FieldKeys.UUID to uuid, FieldKeys.PUBLIC_KEY to "OLD-SERVER-PUBLIC-KEY"),
        ).copy(subscriptionId = subId, source = ProfileSource.SUBSCRIPTION, enabled = false, groupId = "g-old")
        val parsed = listOf(
            node(
                "random-reality",
                "Reality 01",
                "reality.example.com",
                443,
                mapOf(FieldKeys.UUID to uuid, FieldKeys.PUBLIC_KEY to "NEW-SERVER-PUBLIC-KEY"),
            ),
        )
        val remapped = SubscriptionIds.remapForSubscription(subId, parsed)
        val idMap = SubscriptionRemap.buildProfileIdMap(listOf(old), remapped)
        assertTrue("服务端身份变化不得静默迁移本地定制: $idMap", idMap.isEmpty())
        val hints = SubscriptionRemap.serverIdentityChangeHints(listOf(old), remapped, idMap)
        assertEquals("服务端身份变化必须产出 warning 提示", 1, hints.size)
        assertTrue("提示应说明变化的字段: ${hints.single()}", hints.single().contains("publicKey"))
        assertTrue("提示应带节点名: ${hints.single()}", hints.single().contains("Reality 01"))
        // 未映射的新节点不继承旧本地定制（enabled/groupId 都回到远端值）。
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(remapped.single(), old = null, idMap = idMap)
        assertTrue(merged.enabled)
        assertNull(merged.groupId)
    }
}
