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
    fun upstreamDetourFollowsRemoteUpdatesIncludingClear() {
        // 1.0.16 第四轮：订阅下发的 detour（UPSTREAM）跟随上游更新，不被当成本地定制钉死。
        val old = profile("old").copy(detourProfileId = "old-front", detourSource = DetourSource.UPSTREAM)
        val remote = profile("new").copy(detourProfileId = "new-front")
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = old,
            idMap = mapOf("old-front" to "new-front"),
            newIds = setOf("new", "new-front", "new-front-2"),
        )
        assertEquals("上游 detour 变化应更新到节点", "new-front", merged.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, merged.detourSource)

        // 上游再次改 detour 目标 → 继续跟随。
        val remote2 = remote.copy(id = "new2", detourProfileId = "new-front-2")
        val merged2 = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote2,
            old = merged.copy(id = "new"),
            newIds = setOf("new2", "new-front-2"),
        )
        assertEquals("上游 detour 再次变化仍应更新", "new-front-2", merged2.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, merged2.detourSource)

        // 上游清除 detour → 节点 detour 清空（不保留旧值）。
        val mergedCleared = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote.copy(id = "new3", detourProfileId = null),
            old = merged2.copy(id = "new2"),
            newIds = setOf("new3"),
        )
        assertNull("上游清除 detour 时应清空", mergedCleared.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, mergedCleared.detourSource)
    }

    @Test
    fun localDetourIsPreservedAcrossRefresh() {
        // LOCAL：用户手动设置 → 刷新保留（随 idMap 迁移），远端不得覆盖。
        val old = profile("old").copy(detourProfileId = "old-front", detourSource = DetourSource.LOCAL)
        val remote = profile("new").copy(detourProfileId = "new-front-remote")
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = old,
            idMap = mapOf("old-front" to "new-front"),
            newIds = setOf("new", "new-front", "new-front-remote"),
        )
        assertEquals("本地手动 detour 必须保留并迁移", "new-front", merged.detourProfileId)
        assertEquals(DetourSource.LOCAL, merged.detourSource)

        // 本地 detour 指向手动节点（订阅外）：原样保留。
        val manual = profile("manual-front")
        val mergedManual = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = profile("old").copy(detourProfileId = manual.id, detourSource = DetourSource.LOCAL),
            newIds = setOf("new", "new-front-remote"),
        )
        assertEquals(manual.id, mergedManual.detourProfileId)
        assertEquals(DetourSource.LOCAL, mergedManual.detourSource)

        // 本地 detour 目标本次被删 → 回落远端 detour，此后跟随上游。
        val mergedRemoved = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = profile("old").copy(detourProfileId = "gone-front", detourSource = DetourSource.LOCAL),
            newIds = setOf("new", "new-front-remote"),
            removedIds = setOf("gone-front"),
        )
        assertEquals("new-front-remote", mergedRemoved.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, mergedRemoved.detourSource)
    }

    @Test
    fun userClearedDetourDoesNotResurrectOnRefresh() {
        // CLEARED：用户显式清空 → 远端即使给了 detour 也保持为空。
        val old = profile("old").copy(detourProfileId = null, detourSource = DetourSource.CLEARED)
        val remote = profile("new").copy(detourProfileId = "new-front-remote")
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remote,
            old = old,
            newIds = setOf("new", "new-front-remote"),
        )
        assertNull("用户清空 detour 后刷新不得复活", merged.detourProfileId)
        assertEquals(DetourSource.CLEARED, merged.detourSource)

        // 编辑页保存规则：设置 detour→LOCAL，清空→CLEARED，未改动→保持原来源。
        assertEquals(
            DetourSource.LOCAL,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(null, DetourSource.LEGACY, "front"),
        )
        assertEquals(
            DetourSource.CLEARED,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit("front", DetourSource.LOCAL, null),
        )
        assertEquals(
            DetourSource.LOCAL,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit("front", DetourSource.LOCAL, "other"),
        )
        assertEquals(
            DetourSource.UPSTREAM,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit("front", DetourSource.UPSTREAM, " front "),
        )
        assertEquals(
            DetourSource.CLEARED,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(null, DetourSource.CLEARED, null),
        )
    }

    @Test
    fun legacyDetourCanBeUnfrozenFromEditorAndHintsOnRemoteChange() {
        // 1.0.16 第五轮：存量 LEGACY detour 保守冻结，必须提供解冻路径。
        val legacy = profile("old").copy(detourProfileId = "front-local", detourSource = DetourSource.LEGACY)
        assertTrue(SubscriptionRefreshPolicy.legacyDetourNeedsMigration(legacy))
        assertFalse(
            SubscriptionRefreshPolicy.legacyDetourNeedsMigration(
                legacy.copy(detourProfileId = null),
            ),
        )
        assertFalse(
            SubscriptionRefreshPolicy.legacyDetourNeedsMigration(
                legacy.copy(detourSource = DetourSource.LOCAL),
            ),
        )

        // 一键迁移：采用上游 / 标记本地 / 清除。
        val follow = SubscriptionRefreshPolicy.migrateLegacyDetour(
            legacy,
            LegacyDetourAction.FOLLOW_UPSTREAM,
            remoteDetourId = "remote-front",
        )
        assertEquals("remote-front", follow.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, follow.detourSource)
        val followNoRemote = SubscriptionRefreshPolicy.migrateLegacyDetour(legacy, LegacyDetourAction.FOLLOW_UPSTREAM)
        assertEquals("未知远端时保留当前目标，等待下次刷新跟随", "front-local", followNoRemote.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, followNoRemote.detourSource)
        val local = SubscriptionRefreshPolicy.migrateLegacyDetour(legacy, LegacyDetourAction.MARK_LOCAL)
        assertEquals("front-local", local.detourProfileId)
        assertEquals(DetourSource.LOCAL, local.detourSource)
        val cleared = SubscriptionRefreshPolicy.migrateLegacyDetour(legacy, LegacyDetourAction.CLEAR)
        assertNull(cleared.detourProfileId)
        assertEquals(DetourSource.CLEARED, cleared.detourSource)

        // 编辑页保存：仅改来源（目标未变）也必须采用用户的一键迁移结果，而不是被旧来源覆盖。
        assertEquals(
            DetourSource.UPSTREAM,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
                "front-local", DetourSource.LEGACY, "front-local", editedSource = DetourSource.UPSTREAM,
            ),
        )
        assertEquals(
            DetourSource.LOCAL,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
                "front-local", DetourSource.LEGACY, "front-local", editedSource = DetourSource.LOCAL,
            ),
        )
        // 1.0.16 第六轮：显式来源（一键迁移）优先于目标变化判定——否则「采用上游」把 detour
        // 改成远端值（或上游已清除的空值）后，保存又会被「目标变了」改回 LOCAL / CLEARED。
        assertEquals(
            DetourSource.UPSTREAM,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
                "front-local", DetourSource.LEGACY, "other", editedSource = DetourSource.UPSTREAM,
            ),
        )
        assertEquals(
            DetourSource.UPSTREAM,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
                "front-local", DetourSource.LEGACY, null, editedSource = DetourSource.UPSTREAM,
            ),
        )
        // 下拉改成本地目标时（UI 会同时把来源置 LOCAL）仍按 LOCAL；清空仍是 CLEARED。
        assertEquals(
            DetourSource.LOCAL,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
                "front-local", DetourSource.LEGACY, "other", editedSource = DetourSource.LOCAL,
            ),
        )
        assertEquals(
            DetourSource.CLEARED,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
                "front-local", DetourSource.LEGACY, null, editedSource = DetourSource.LEGACY,
            ),
        )

        // 刷新检测：远端 detour 与本地 LEGACY 不同 → 提示可迁移；相同 / 非 LEGACY / 指向订阅外则不提示。
        val remote = profile("new").copy(detourProfileId = "remote-front")
        val old = legacy.copy(detourProfileId = "old-front")
        val hint = SubscriptionRefreshPolicy.legacyDetourMigrationHint(
            old = old,
            remote = remote,
            idMap = mapOf("old-front" to "new-front"),
            newIds = setOf("new", "new-front", "remote-front"),
        )
        assertTrue("远端改链被 LEGACY 冻结时必须给出迁移提示: $hint", hint != null && hint.contains("采用上游"))
        assertNull(
            SubscriptionRefreshPolicy.legacyDetourMigrationHint(
                old = old,
                remote = remote.copy(detourProfileId = "new-front"),
                idMap = mapOf("old-front" to "new-front"),
                newIds = setOf("new", "new-front", "remote-front"),
            ),
        )
        assertNull(
            SubscriptionRefreshPolicy.legacyDetourMigrationHint(
                old = old.copy(detourSource = DetourSource.LOCAL),
                remote = remote,
                idMap = mapOf("old-front" to "new-front"),
                newIds = setOf("new", "new-front", "remote-front"),
            ),
        )
        assertNull(
            SubscriptionRefreshPolicy.legacyDetourMigrationHint(
                old = old.copy(detourProfileId = "manual-front"),
                remote = remote,
                idMap = emptyMap(),
                newIds = setOf("new", "new-front", "remote-front"),
            ),
        )
    }

    @Test
    fun legacyDetourAdoptsObservedRemoteImmediatelyAndHintsWhenUpstreamClears() {
        // 1.0.16 第六轮：刷新观察到的远端 detour 存在 profile 里（含「上游没有 detour」= 已知空值），
        // 编辑页「采用上游」据此立即生效，不必等下一次刷新。
        val remoteWithDetour = profile("new").copy(detourProfileId = "remote-front")
        val legacy = profile("old")
            .copy(detourProfileId = "front-local", detourSource = DetourSource.LEGACY)
            .copy(lastRemoteDetourId = "remote-front", lastRemoteDetourKnown = true)
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = remoteWithDetour,
            old = legacy,
            newIds = setOf("new", "front-local", "remote-front"),
        )
        assertEquals("合并后记录上游 detour 供编辑页即时采用", "remote-front", merged.lastRemoteDetourId)
        assertTrue(merged.lastRemoteDetourKnown)
        assertEquals("LEGACY 仍保守保留本地 detour", "front-local", merged.detourProfileId)
        // 新建节点也记录上游 detour（便于后续直接采用）。
        val firstSync = SubscriptionRefreshPolicy.mergeLocalCustomization(remoteWithDetour, old = null)
        assertEquals("remote-front", firstSync.lastRemoteDetourId)
        assertTrue(firstSync.lastRemoteDetourKnown)

        // 「采用上游」传已知远端目标：立即改成远端值并置 UPSTREAM（不必等刷新）。
        val immediate = SubscriptionRefreshPolicy.migrateLegacyDetour(
            legacy,
            LegacyDetourAction.FOLLOW_UPSTREAM,
            remoteDetourId = remoteWithDetour.detourProfileId,
            remoteDetourKnown = true,
        )
        assertEquals("remote-front", immediate.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, immediate.detourSource)

        // 上游已清除 detour：known=true 且 id=null → 采用上游空值，立即清空并置 UPSTREAM。
        val upstreamCleared = SubscriptionRefreshPolicy.migrateLegacyDetour(
            legacy,
            LegacyDetourAction.FOLLOW_UPSTREAM,
            remoteDetourId = null,
            remoteDetourKnown = true,
        )
        assertNull("上游已清除时采用空值", upstreamCleared.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, upstreamCleared.detourSource)
        // 远端未知（从未刷新）仍保留当前目标，等下次刷新跟随。
        val unknownRemote = SubscriptionRefreshPolicy.migrateLegacyDetour(
            legacy,
            LegacyDetourAction.FOLLOW_UPSTREAM,
            remoteDetourId = null,
            remoteDetourKnown = false,
        )
        assertEquals("front-local", unknownRemote.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, unknownRemote.detourSource)

        // 刷新检测：本地 LEGACY 有 detour 而远端已无 detour → 必须提示「可清除/采用上游空值」。
        val clearedRemote = profile("new").copy(detourProfileId = null)
        val clearHint = SubscriptionRefreshPolicy.legacyDetourMigrationHint(
            old = legacy.copy(detourProfileId = "old-front"),
            remote = clearedRemote,
            idMap = mapOf("old-front" to "new-front"),
            newIds = setOf("new", "new-front"),
        )
        assertTrue("上游清除 detour 时必须提示可清除/采用上游空值: $clearHint", clearHint != null && clearHint.contains("采用上游"))
        // 本地 LEGACY detour 指向订阅外手动节点：上游清除与本地无关，不提示。
        assertNull(
            SubscriptionRefreshPolicy.legacyDetourMigrationHint(
                old = legacy.copy(detourProfileId = "manual-front"),
                remote = clearedRemote,
                idMap = emptyMap(),
                newIds = setOf("new", "new-front"),
            ),
        )

        // 仅打开编辑页点保存（没改 detour、没点迁移按钮）：来源必须原样保留，不得被改成 LOCAL。
        assertEquals(
            DetourSource.LEGACY,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
                existingDetourId = "front-local",
                existingSource = DetourSource.LEGACY,
                editedDetourId = "front-local",
                editedSource = DetourSource.LEGACY,
            ),
        )
        assertEquals(
            DetourSource.UPSTREAM,
            SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
                existingDetourId = "remote-front",
                existingSource = DetourSource.UPSTREAM,
                editedDetourId = "remote-front",
                editedSource = DetourSource.UPSTREAM,
            ),
        )

        // 引用清理：上游 detour 记录指向已删除节点时清掉，避免「采用上游」指向不存在的节点。
        val cleaned = SubscriptionReferenceCleanup.clean(
            removedProfileIds = setOf("gone-remote"),
            groups = emptyList(),
            rules = emptyList(),
            profiles = listOf(
                profile("keep").copy(
                    detourProfileId = null,
                    lastRemoteDetourId = "gone-remote",
                    lastRemoteDetourKnown = true,
                ),
            ),
            selectedProfileId = null,
        )
        val kept = cleaned.profiles.single()
        assertNull("已删除节点的上游 detour 记录必须清掉", kept.lastRemoteDetourId)
        assertTrue(kept.lastRemoteDetourKnown)

        // 其他节点的上游 detour 记录若指向被替换的旧订阅节点，也随 idMap 迁移。
        val remappedOther = SubscriptionRemap.remapProfileDetours(
            listOf(
                profile("other").copy(
                    detourProfileId = "old-a",
                    lastRemoteDetourId = "old-b",
                    lastRemoteDetourKnown = true,
                ),
            ),
            mapOf("old-a" to "new-a", "old-b" to "new-b"),
        ).single()
        assertEquals("new-a", remappedOther.detourProfileId)
        assertEquals("new-b", remappedOther.lastRemoteDetourId)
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
        // 1.0.16 第五轮（恢复 N2 前原场景）：同名同端点、凭据轮换（UUID/密码变化）仍是同一节点，
        // 必须按名称 + 非凭据连接指纹迁移本地定制，不得把节点当成新节点。
        val otherFields = profile(
            "new",
            name = "日本",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "99999999-8888-7777-6666-555555555555"),
        )
        assertEquals(
            "同名同端点仅凭据变化仍应迁移本地定制",
            mapOf("old" to "new"),
            SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(otherFields)),
        )
        // 但非凭据连接指纹（协议 + 服务器 + 端口 + 非凭据 fields）不同 → 仍视为不同连接，不误配。
        val otherTransport = profile(
            "new",
            name = "日本",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to "11111111-2222-3333-4444-555555555555",
                FieldKeys.SNI to "other.example.com",
            ),
        )
        assertTrue(
            "同名同端点但非凭据连接指纹不同不得映射",
            SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(otherTransport)).isEmpty(),
        )
    }

    @Test
    fun renamedSwappedOrCollidingNamesDoNotMismatch() {
        // 连接指纹不含凭据，但仍含协议 + 服务器 + 端口 + 非凭据 fields：用 SNI 区分两条同端点节点。
        val uuid = mapOf(FieldKeys.UUID to "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
        val fieldsA = uuid + (FieldKeys.SNI to "a.example.com")
        val fieldsB = uuid + (FieldKeys.SNI to "b.example.com")
        val oldA = profile("old-a", name = "节点 A", server = "s1.example.com", port = 443, fields = fieldsA)
        val oldB = profile("old-b", name = "节点 B", server = "s1.example.com", port = 443, fields = fieldsB)

        // 上游把两个节点改名互换（连接内容各自不变）：必须按连接指纹映射回各自节点，不能按名称错配。
        val swappedA = profile("new-a", name = "节点 B", server = "s1.example.com", port = 443, fields = fieldsA)
        val swappedB = profile("new-b", name = "节点 A", server = "s1.example.com", port = 443, fields = fieldsB)
        assertEquals(
            "改名互换后必须按连接指纹映射，不得按名称对调",
            mapOf("old-a" to "new-a", "old-b" to "new-b"),
            SubscriptionRemap.buildProfileIdMap(listOf(oldA, oldB), listOf(swappedA, swappedB)),
        )

        // 两节点改名后同名：按连接指纹区分，不混。
        val sameNameA = profile("new-a", name = "同名节点", server = "s1.example.com", port = 443, fields = fieldsA)
        val sameNameB = profile("new-b", name = "同名节点", server = "s1.example.com", port = 443, fields = fieldsB)
        assertEquals(
            mapOf("old-a" to "new-a", "old-b" to "new-b"),
            SubscriptionRemap.buildProfileIdMap(listOf(oldA, oldB), listOf(sameNameA, sameNameB)),
        )

        // 同名同端点但非凭据 fields（SNI）不同 → 不同连接，不迁移本地定制。
        val changedFields = profile("new-c", name = "节点 A", server = "s1.example.com", port = 443, fields = fieldsB)
        assertTrue(
            "同名但非凭据连接指纹不同不得映射",
            SubscriptionRemap.buildProfileIdMap(listOf(oldA), listOf(changedFields)).isEmpty(),
        )

        // 同名且连接指纹的重复候选：无法唯一确定归属 → 不映射。
        val dupA = profile("new-d1", name = "节点 A", server = "s1.example.com", port = 443, fields = fieldsA)
        val dupB = profile("new-d2", name = "节点 A", server = "s1.example.com", port = 443, fields = fieldsA)
        assertTrue(
            "同名同指纹重复候选不得任选其一",
            SubscriptionRemap.buildProfileIdMap(listOf(oldA), listOf(dupA, dupB)).isEmpty(),
        )

        // 1.0.16 第六轮（恢复原场景）：同端点双节点仅凭据（UUID）不同，上游把名称互换（凭据也轮换）
        // → 「名称 + 非凭据指纹」无从判断谁是谁 → 不映射（绝不把错配写死为预期）。
        val credOldA = profile(
            "cred-old-a",
            name = "节点 A",
            server = "s2.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
        )
        val credOldB = profile(
            "cred-old-b",
            name = "节点 B",
            server = "s2.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555"),
        )
        val credSwappedA = profile(
            "cred-new-a",
            name = "节点 B",
            server = "s2.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "22222222-3333-4444-5555-666666666666"),
        )
        val credSwappedB = profile(
            "cred-new-b",
            name = "节点 A",
            server = "s2.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "77777777-8888-9999-aaaa-bbbbbbbbbbbb"),
        )
        assertTrue(
            "同端点仅凭据区分双节点改名互换不得串配",
            SubscriptionRemap.buildProfileIdMap(listOf(credOldA, credOldB), listOf(credSwappedA, credSwappedB)).isEmpty(),
        )
    }

    @Test
    fun sameEndpointCredentialOnlyNodesDoNotMismatchOnRenameSwap() {
        // 1.0.16 第六轮：同端点两个节点仅凭据（UUID/密码）不同，上游把名称互换时，
        // 「名称 + 非凭据指纹」无法判断谁是谁（凭据不参与指纹）；必须不映射、绝不把本地定制串配。
        val uuidA = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        val uuidB = "11111111-2222-3333-4444-555555555555"
        val oldA = profile(
            "old-a",
            name = "节点 A",
            server = "s1.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to uuidA),
        )
        val oldB = profile(
            "old-b",
            name = "节点 B",
            server = "s1.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to uuidB),
        )
        // 上游轮换凭据 + 名称互换：无从判断归属 → 整体不映射（宁可不迁移）。
        val rotatedA = profile(
            "new-a",
            name = "节点 A",
            server = "s1.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "22222222-3333-4444-5555-666666666666"),
        )
        val rotatedB = profile(
            "new-b",
            name = "节点 B",
            server = "s1.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "77777777-8888-9999-aaaa-bbbbbbbbbbbb"),
        )
        assertTrue(
            "同端点仅凭据区分的双节点：凭据轮换 + 改名时不得按名称串配",
            SubscriptionRemap.buildProfileIdMap(listOf(oldA, oldB), listOf(rotatedA, rotatedB)).isEmpty(),
        )
        // 同端点仅剩一个候选且同名、仅凭据轮换：仍必须迁移本地定制（歧义保护不得一刀切）。
        val singleRotated = profile(
            "new-only",
            name = "节点 A",
            server = "s1.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "99999999-8888-7777-6666-555555555555"),
        )
        assertEquals(
            "单候选凭据轮换仍迁移本地定制",
            mapOf("old-a" to "new-only"),
            SubscriptionRemap.buildProfileIdMap(listOf(oldA), listOf(singleRotated)),
        )
        // 凭据未变、只是两个节点改名互换：完整连接指纹（含凭据）能确定真实身份，按指纹映射，不按名称。
        val swappedNameA = profile(
            "new-a",
            name = "节点 B",
            server = "s1.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to uuidA),
        )
        val swappedNameB = profile(
            "new-b",
            name = "节点 A",
            server = "s1.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to uuidB),
        )
        assertEquals(
            "凭据未变的改名互换应按凭据指纹映射回各自节点",
            mapOf("old-a" to "new-a", "old-b" to "new-b"),
            SubscriptionRemap.buildProfileIdMap(listOf(oldA, oldB), listOf(swappedNameA, swappedNameB)),
        )
    }

    @Test
    fun usernameAndPluginOptsAreCredentialRotationFields() {
        // 1.0.16 第六轮：username / pluginOpts 属客户端凭据，轮换后仍识别为同一节点并迁移本地定制。
        assertTrue("username 应算凭据字段", SubscriptionRemap.isCredentialField(FieldKeys.USERNAME))
        assertTrue("pluginOpts 应算凭据字段", SubscriptionRemap.isCredentialField(FieldKeys.PLUGIN_OPTS))
        val old = profile(
            "old",
            name = "日本",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to "11111111-2222-3333-4444-555555555555",
                FieldKeys.USERNAME to "alice",
                FieldKeys.PLUGIN_OPTS to "v2ray-plugin;token=old-token",
            ),
        )
        val rotated = profile(
            "new",
            name = "日本",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to "11111111-2222-3333-4444-555555555555",
                FieldKeys.USERNAME to "bob",
                FieldKeys.PLUGIN_OPTS to "v2ray-plugin;token=new-token",
            ),
        )
        assertEquals(
            "username/pluginOpts 轮换仍应迁移本地定制",
            mapOf("old" to "new"),
            SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(rotated)),
        )
    }

    @Test
    fun serverIdentityFieldsAreNotCredentialsAndChangesProduceHint() {
        // 1.0.16 第六轮：publicKey/peerPublicKey/hostKey 属服务端身份（不是客户端凭据）：
        // 上游变化时不得静默继承本地定制，必须产出提示。
        listOf(FieldKeys.PUBLIC_KEY, FieldKeys.PEER_PUBLIC_KEY, FieldKeys.HOST_KEY).forEach { key ->
            assertTrue("$key 应识别为服务端身份字段", SubscriptionRemap.isServerIdentityField(key))
            assertFalse("$key 不是客户端凭据", SubscriptionRemap.isCredentialField(key))
        }
        val uuid = "11111111-2222-3333-4444-555555555555"
        val old = profile(
            "old",
            name = "Reality 01",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to uuid, FieldKeys.PUBLIC_KEY to "OLD-SERVER-PUBLIC-KEY"),
        )
        val changed = profile(
            "new",
            name = "Reality 01",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to uuid, FieldKeys.PUBLIC_KEY to "NEW-SERVER-PUBLIC-KEY"),
        )
        assertTrue(
            "服务端身份变化不得按凭据轮换迁移（不静默继承本地定制）",
            SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(changed)).isEmpty(),
        )
        val hint = SubscriptionRemap.serverIdentityChangeHint(old, changed)
        assertTrue("应给出服务端身份变化提示: $hint", hint != null && hint.contains("publicKey"))
        val hints = SubscriptionRemap.serverIdentityChangeHints(listOf(old), listOf(changed), emptyMap())
        assertEquals("未映射的同名同端点节点应产出一条提示", 1, hints.size)
        assertTrue(hints.single().contains("Reality 01"))
        // 同一节点仅凭据轮换（publicKey 不变）→ 正常映射且不产生服务端身份提示。
        val rotated = profile(
            "rot",
            name = "Reality 01",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to "99999999-8888-7777-6666-555555555555",
                FieldKeys.PUBLIC_KEY to "OLD-SERVER-PUBLIC-KEY",
            ),
        )
        val idMap = SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(rotated))
        assertEquals(mapOf("old" to "rot"), idMap)
        assertNull(SubscriptionRemap.serverIdentityChangeHint(old, rotated))
        assertTrue(SubscriptionRemap.serverIdentityChangeHints(listOf(old), listOf(rotated), idMap).isEmpty())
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

        // 凭据轮换（UUID/密码变化）但非凭据连接指纹一致 → 仍是同一节点，迁移本地定制（1.0.16 第五轮）。
        val rotatedCredentials = profile(
            "new-rotated",
            name = "日本 01",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(FieldKeys.UUID to "99999999-8888-7777-6666-555555555555"),
        )
        assertEquals(
            mapOf("legacy-id" to "new-rotated"),
            SubscriptionRemap.buildProfileIdMap(listOf(old), listOf(rotatedCredentials)),
        )
        // 非凭据 fields 不同不算同一连接，不迁移（连接指纹不含凭据但含协议+服务器+端口+非凭据 fields）。
        val differentFields = profile(
            "new-fields",
            name = "日本 01",
            server = "jp.example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to "11111111-2222-3333-4444-555555555555",
                FieldKeys.SNI to "other.example.com",
            ),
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
