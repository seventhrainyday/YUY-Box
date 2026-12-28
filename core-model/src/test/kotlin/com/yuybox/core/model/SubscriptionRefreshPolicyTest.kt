package com.yuybox.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F 线 31：订阅刷新策略纯逻辑（并发/大小/降级/骤降/本地定制合并/引用清理）。 */
class SubscriptionRefreshPolicyTest {
    private fun profile(
        id: String,
        name: String = "node-$id",
        server: String = "example.com",
        port: Int = 443,
        type: String = Protocols.VLESS,
        fields: Map<String, String> = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555"),
    ) = ProxyProfile(id = id, type = type, name = name, server = server, port = port, fields = fields)

    @Test
    fun responseSizeLimitRejectsDeclaredAndReadOverflow() {
        assertNull(SubscriptionRefreshPolicy.declaredSizeError(-1))
        assertNull(SubscriptionRefreshPolicy.declaredSizeError(1024))
        assertTrue(SubscriptionRefreshPolicy.declaredSizeError(SubscriptionRefreshPolicy.MAX_RESPONSE_BYTES + 1) != null)
        assertNull(SubscriptionRefreshPolicy.readSizeError(SubscriptionRefreshPolicy.MAX_RESPONSE_BYTES))
        assertTrue(SubscriptionRefreshPolicy.readSizeError(SubscriptionRefreshPolicy.MAX_RESPONSE_BYTES + 1) != null)
    }

    @Test
    fun redirectDowngradeBlocksHttpsToHttpOnly() {
        assertTrue(SubscriptionRefreshPolicy.isRedirectDowngrade("https://sub.example.com/a", "http://sub.example.com/a"))
        assertFalse(SubscriptionRefreshPolicy.isRedirectDowngrade("https://sub.example.com/a", "https://cdn.example.com/a"))
        assertFalse(SubscriptionRefreshPolicy.isRedirectDowngrade("http://sub.example.com/a", "http://sub.example.com/a"))
        assertFalse(SubscriptionRefreshPolicy.isRedirectDowngrade("http://sub.example.com/a", "https://cdn.example.com/a"))
    }

    @Test
    fun countDropThresholdRejectsSingleNodeReplacementOfLargeSubscription() {
        assertTrue(SubscriptionRefreshPolicy.shouldRejectCountDrop(20, 1))
        assertTrue(SubscriptionRefreshPolicy.shouldRejectCountDrop(4, 1))
        assertFalse(SubscriptionRefreshPolicy.shouldRejectCountDrop(20, 10))
        assertFalse(SubscriptionRefreshPolicy.shouldRejectCountDrop(3, 1))
        assertFalse(SubscriptionRefreshPolicy.shouldRejectCountDrop(10, 0))
        assertTrue(SubscriptionRefreshPolicy.countDropMessage(20, 1).contains("旧 20 → 新 1"))
    }

    @Test
    fun mergeKeepsLocalCustomizationAndUsesRemoteFields() {
        val old = profile("old", name = "我的改名").copy(
            enabled = false,
            groupId = "g-local",
            tags = listOf("常用"),
            engineOverride = KernelEngine.MIHOMO,
            sortOrder = 7,
            createdAt = 123L,
            subscriptionId = "sub-1",
            source = ProfileSource.SUBSCRIPTION,
            detourProfileId = "old-front",
        )
        val remote = profile("new", name = "上游名称", server = "new.example.com", port = 8443)
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = old,
            idMap = mapOf("old-front" to "new-front"),
            newIds = setOf("new", "new-front"),
        )
        assertEquals("我的改名", merged.name)
        assertFalse(merged.enabled)
        assertEquals("g-local", merged.groupId)
        assertEquals(listOf("常用"), merged.tags)
        assertEquals(KernelEngine.MIHOMO, merged.engineOverride)
        assertEquals(7, merged.sortOrder)
        assertEquals(123L, merged.createdAt)
        assertEquals("sub-1", merged.subscriptionId)
        assertEquals(ProfileSource.SUBSCRIPTION, merged.source)
        // 远端字段更新
        assertEquals("new.example.com", merged.server)
        assertEquals(8443, merged.port)
        // detour 目标随 idMap 迁移
        assertEquals("new-front", merged.detourProfileId)
    }

    @Test
    fun mergeClearsDetourWhoseTargetDisappeared() {
        // 1.0.16 #5a：只有目标确实是本次订阅被删掉的旧节点（removedIds）才清空。
        val old = profile("old").copy(detourProfileId = "old-front")
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = profile("new"),
            old = old,
            idMap = emptyMap(),
            newIds = setOf("new"),
            removedIds = setOf("old-front"),
        )
        assertNull(merged.detourProfileId)
    }

    @Test
    fun mergeKeepsDetourPointingToManualProfileOutsideSubscription() {
        // 1.0.16 #5a：detour 指向手动节点（非本订阅）时，订阅刷新不得清除/改写该引用。
        val manual = profile("manual-front", name = "手动入口")
        val old = profile("old").copy(detourProfileId = manual.id)
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = profile("new"),
            old = old,
            idMap = emptyMap(),
            newIds = setOf("new"),
            removedIds = emptySet(),
        )
        assertEquals("指向手动节点的 detour 不得被订阅刷新清除", manual.id, merged.detourProfileId)
        // 指向其他订阅节点（同样不在本订阅 newIds/removedIds 内）也保留。
        val otherSubNode = profile("other-sub-node")
        val oldOther = profile("old").copy(detourProfileId = otherSubNode.id)
        val mergedOther = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = profile("new"),
            old = oldOther,
            idMap = emptyMap(),
            newIds = setOf("new"),
            removedIds = emptySet(),
        )
        assertEquals(otherSubNode.id, mergedOther.detourProfileId)
    }

    @Test
    fun mergeKeepsLocalDetourAndDoesNotLetRemoteDetourOverride() {
        // 1.0.16 第三轮：远端 detour 不能无条件覆盖本地已设置的 detour（本地设置优先并随 idMap 迁移）。
        val old = profile("old").copy(detourProfileId = "old-front")
        val remote = profile("new").copy(detourProfileId = "new-front-remote")
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = old,
            idMap = mapOf("old-front" to "new-front"),
            newIds = setOf("new", "new-front", "new-front-remote"),
        )
        assertEquals("本地 detour 不得被远端无条件覆盖：应为迁移后的本地目标", "new-front", merged.detourProfileId)

        // 本地 detour 指向手动节点（订阅外）：即使远端给了 detour 也不能被覆盖。
        val manualOld = profile("old").copy(detourProfileId = "manual-front")
        val mergedManual = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = manualOld,
            idMap = emptyMap(),
            newIds = setOf("new", "new-front-remote"),
            removedIds = emptySet(),
        )
        assertEquals("指向手动节点的本地 detour 不得被远端 detour 覆盖", "manual-front", mergedManual.detourProfileId)

        // 本地没有 detour 定制 → 采用远端 detour。
        val mergedNoLocal = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = profile("old"),
            idMap = emptyMap(),
            newIds = setOf("new", "new-front-remote"),
        )
        assertEquals("本地无 detour 时采用远端 detour", "new-front-remote", mergedNoLocal.detourProfileId)

        // 本地 detour 目标本次被删 → 回落到远端 detour（不留下悬空引用）。
        val mergedTargetRemoved = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = profile("old").copy(detourProfileId = "gone-front"),
            idMap = emptyMap(),
            newIds = setOf("new", "new-front-remote"),
            removedIds = setOf("gone-front"),
        )
        assertEquals("本地 detour 目标被删时回落到远端 detour", "new-front-remote", mergedTargetRemoved.detourProfileId)
        // 本地 detour 目标被删且远端也没有 detour → 清空。
        val mergedTargetRemovedNoRemote = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = profile("new"),
            old = profile("old").copy(detourProfileId = "gone-front"),
            idMap = emptyMap(),
            newIds = setOf("new"),
            removedIds = setOf("gone-front"),
        )
        assertNull("本地 detour 目标被删且远端无 detour 时必须清空", mergedTargetRemovedNoRemote.detourProfileId)
    }

    @Test
    fun urlChangeClearsConditionalCache() {
        val old = Subscription(id = "s", name = "s", url = "https://a.example.com/sub", etag = "\"v1\"", lastModified = "Mon")
        val sameUrl = old.copy(name = "renamed")
        assertEquals("\"v1\"", SubscriptionRefreshPolicy.clearedConditionalCacheOnUrlChange(old.url, sameUrl).etag)
        val newUrl = old.copy(url = "https://b.example.com/sub")
        val cleared = SubscriptionRefreshPolicy.clearedConditionalCacheOnUrlChange(old.url, newUrl)
        assertNull(cleared.etag)
        assertNull(cleared.lastModified)
    }

    @Test
    fun updateTokenDetectsConcurrentChange() {
        val token = SubscriptionRefreshPolicy.UpdateToken.of(
            Subscription(id = "s", name = "s", url = "https://a.example.com/sub", etag = "\"v1\"", lastUpdatedAt = 10),
        )
        val unchanged = Subscription(id = "s", name = "s", url = "https://a.example.com/sub", etag = "\"v1\"", lastUpdatedAt = 10)
        assertEquals(token, SubscriptionRefreshPolicy.UpdateToken.of(unchanged))
        val updated = unchanged.copy(lastUpdatedAt = 11, etag = "\"v2\"")
        assertNotEquals(token, SubscriptionRefreshPolicy.UpdateToken.of(updated))
    }

    // ---------- SubscriptionIds / SubscriptionRemap 名称+连接核对 ----------

    @Test
    fun sameConnectionDifferentNameDoesNotSilentlyMerge() {
        val a = profile("ignored", name = "节点 A")
        val b = profile("ignored", name = "节点 B")
        assertNotEquals(
            SubscriptionIds.profileId("sub", a),
            SubscriptionIds.profileId("sub", b),
        )
    }

    @Test
    fun nameMatchRequiresServerAndProtocol() {
        val old = profile("old", name = "日本", server = "jp.example.com", port = 443)
        val moved = profile("new", name = "日本", server = "jp2.example.com", port = 443)
        assertTrue(SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(moved)).isEmpty())
        val sameEndpoint = profile("new", name = "日本", server = "jp.example.com", port = 443)
        assertEquals(mapOf("old" to "new"), SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(sameEndpoint)))
        val otherType = profile("new", name = "日本", server = "jp.example.com", port = 443, type = Protocols.TROJAN)
        assertTrue(SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(otherType)).isEmpty())
    }

    @Test
    fun upgradeFirstRefreshMatchesLegacyIdByConnectionFingerprintIgnoringName() {
        // 旧版 id 哈希不含名称：升级首刷时旧 id 与新版 id 不同，用户改过名后名称匹配也会落空。
        val old = profile("legacy-id", name = "我的改名", server = "jp.example.com", port = 443)
        val upstreamRenamed = profile("new-id", name = "日本 01", server = "jp.example.com", port = 443)
        assertEquals(
            mapOf("legacy-id" to "new-id"),
            SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(upstreamRenamed)),
        )

        // fields 不同不算同一连接，不迁移。
        val differentFields = profile(
            "new-fields",
            name = "日本 01",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "99999999-8888-7777-6666-555555555555"),
        )
        assertTrue(SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(differentFields)).isEmpty())
        // 端口/协议不同不迁移。
        val differentPort = profile("new-port", name = "日本 01", server = "jp.example.com", port = 8443)
        assertTrue(SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(differentPort)).isEmpty())
        val differentType = profile("new-type", name = "日本 01", server = "jp.example.com", port = 443, type = Protocols.TROJAN)
        assertTrue(SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(differentType)).isEmpty())
        // 同一连接指纹有多个候选（不同名称）时无法唯一确定归属 → 不映射。
        val twinA = profile("new-a", name = "日本 A", server = "jp.example.com", port = 443)
        val twinB = profile("new-b", name = "日本 B", server = "jp.example.com", port = 443)
        assertTrue(SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(twinA, twinB)).isEmpty())
        // 无匹配的旧节点不影响其他节点映射。
        val gone = profile("gone", name = "已删除", server = "gone.example.com", port = 443)
        assertEquals(
            mapOf("legacy-id" to "new-id"),
            SubscriptionRemap.buildProfileIdMap(listOf(old, gone), listOf(upstreamRenamed)),
        )
    }

    @Test
    fun groupDefaultMemberIdFollowsProfileIdRemap() {
        val groups = listOf(
            ProxyGroup(id = "sel", name = "选择", type = GroupType.SELECTOR, defaultMemberId = "old"),
            ProxyGroup(id = "url", name = "测速", type = GroupType.URL_TEST, defaultMemberId = "keep-id"),
            ProxyGroup(id = "chain", name = "链路", type = GroupType.CHAIN, members = listOf("old", "group:g1")),
        )
        val remapped = SubscriptionRemap.remapChainGroups(groups, mapOf("old" to "new"))
        assertEquals("new", remapped[0].defaultMemberId)
        assertEquals("keep-id", remapped[1].defaultMemberId)
        assertEquals(listOf("new", "group:g1"), remapped[2].members)
        // 空映射不改动任何字段。
        assertEquals(groups, SubscriptionRemap.remapGroupDefaults(groups, emptyMap()))
    }

    // ---------- 引用清理 ----------

    @Test
    fun cleanupRetargetsRulesRemovesChainMembersClearsDetoursAndSelected() {
        val groups = listOf(
            ProxyGroup(id = "chain", name = "链路", type = GroupType.CHAIN, members = listOf("removed", "keep", "group:g1")),
            ProxyGroup(id = "sel", name = "组", type = GroupType.SELECTOR, defaultMemberId = "removed"),
        )
        val rules = listOf(
            RouteRule(id = "r1", type = RuleType.DOMAIN_SUFFIX, value = "example.com", outbound = OutboundRefs.profile("removed")),
            RouteRule(id = "r2", type = RuleType.DOMAIN_SUFFIX, value = "keep.example.com", outbound = OutboundRefs.profile("keep")),
        )
        val profiles = listOf(
            profile("keep").copy(detourProfileId = "removed"),
            profile("other"),
        )
        val result = SubscriptionReferenceCleanup.clean(
            removedProfileIds = setOf("removed"),
            groups = groups,
            rules = rules,
            profiles = profiles,
            selectedProfileId = "removed",
        )
        assertEquals(listOf("keep", "group:g1"), result.groups[0].members)
        assertNull(result.groups[1].defaultMemberId)
        assertEquals(OutboundRefs.PROXY, result.rules[0].outbound)
        assertEquals(OutboundRefs.profile("keep"), result.rules[1].outbound)
        assertNull(result.profiles.first { it.id == "keep" }.detourProfileId)
        assertTrue(result.selectedChanged)
        assertEquals("keep", result.selectedProfileId)
        assertEquals(5, result.reports.size)
    }

    @Test
    fun cleanupFallsBackToNullWhenNoProfilesRemain() {
        val result = SubscriptionReferenceCleanup.clean(
            removedProfileIds = setOf("only"),
            groups = emptyList(),
            rules = emptyList(),
            profiles = emptyList(),
            selectedProfileId = "only",
        )
        assertTrue(result.selectedChanged)
        assertNull(result.selectedProfileId)
        assertTrue(result.reports.any { it.contains("清空选中项") })
    }

    @Test
    fun removeGroupRefsStripsChainMembersPointingToDeletedGroup() {
        val groups = listOf(
            ProxyGroup(
                id = "chain",
                name = "链路",
                type = GroupType.CHAIN,
                members = listOf("profile:a", "group:gone", "gone", "keep"),
            ),
            ProxyGroup(id = "keep", name = "保留", type = GroupType.SELECTOR),
        )
        val (updated, reports) = SubscriptionReferenceCleanup.removeGroupRefs(groups, setOf("gone"))
        assertEquals(listOf("profile:a", "keep"), updated[0].members)
        assertEquals(1, reports.size)
        assertEquals(1, updated.size)
    }

    // ---------- 分组默认成员 / 类型转换 ----------

    @Test
    fun groupDefaultMemberPriority() {
        val group = ProxyGroup(id = "g", name = "g", type = GroupType.SELECTOR, defaultMemberId = "b")
        assertEquals("b", GroupDefaults.resolveDefaultMemberId(group, listOf("a", "b", "c"), "a"))
        // 默认成员不在成员内 → 回退到 selected，再回退首项
        assertEquals("a", GroupDefaults.resolveDefaultMemberId(group, listOf("a", "c"), "a"))
        val noDefault = group.copy(defaultMemberId = null)
        assertEquals("c", GroupDefaults.resolveDefaultMemberId(noDefault, listOf("a", "c"), "c"))
        assertEquals("a", GroupDefaults.resolveDefaultMemberId(noDefault, listOf("a", "c"), "zzz"))
        assertNull(GroupDefaults.resolveDefaultMemberId(noDefault, emptyList()))
    }

    @Test
    fun orderDefaultFirstMovesOnlyDefault() {
        val ordered = GroupDefaults.orderDefaultFirst(listOf("a", "b", "c"), "c") { it }
        assertEquals(listOf("c", "a", "b"), ordered)
        assertEquals(listOf("a", "b", "c"), GroupDefaults.orderDefaultFirst(listOf("a", "b", "c"), "zzz") { it })
        assertEquals(listOf("a", "b", "c"), GroupDefaults.orderDefaultFirst(listOf("a", "b", "c"), null) { it })
    }

    @Test
    fun groupTypeMigrationMigratesFields() {
        val folder = ProxyGroup(id = "g", name = "g", type = GroupType.FOLDER)
        val chain = ProxyGroup(id = "g", name = "g", type = GroupType.CHAIN)
        val migratedToChain = GroupTypeMigration.migrate(folder, chain.copy(defaultMemberId = "a"), listOf("a", "b"))
        assertEquals(listOf("a", "b"), migratedToChain.members)
        assertNull(migratedToChain.defaultMemberId)

        val migratedBack = GroupTypeMigration.migrate(chain, folder.copy(members = listOf("a")), listOf("a"))
        assertTrue(migratedBack.members.isEmpty())
        assertNull(migratedBack.defaultMemberId)

        val selector = ProxyGroup(id = "g", name = "g", type = GroupType.SELECTOR, defaultMemberId = "a")
        val migratedSelector = GroupTypeMigration.migrate(chain, selector, listOf("a"))
        assertTrue(migratedSelector.members.isEmpty())
        assertEquals("a", migratedSelector.defaultMemberId)
        val staleDefault = GroupTypeMigration.migrate(chain, selector.copy(defaultMemberId = "gone"), listOf("a"))
        assertNull(staleDefault.defaultMemberId)
    }
}
