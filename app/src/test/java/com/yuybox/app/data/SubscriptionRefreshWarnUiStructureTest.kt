package com.yuybox.app.data

import com.yuybox.app.engine.mihomo.FakeHttpResponse
import com.yuybox.app.engine.mihomo.FakeHttpServer
import com.yuybox.app.sub.SubscriptionHttpClients
import com.yuybox.app.sub.SubscriptionManager
import com.yuybox.app.sub.SubscriptionUpdateResult
import com.yuybox.app.sub.SubscriptionUpdateStore
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DetourSource
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionRefreshPolicy
import com.yuybox.core.model.SubscriptionRefreshReports
import com.yuybox.core.model.SubscriptionRemap
import com.yuybox.core.model.SubscriptionWarningUi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 1.0.16 第七/八轮追加审计：订阅刷新 warning 与 detour 编辑/采用上游的真行为测试
 * （不依赖 Compose/Room，直接驱动生产用的纯函数与报告存储，不是源码字符串断言）。
 *
 * 覆盖：
 * - 手动选空 detour 记 CLEARED + null，下次刷新不复活（采用上游后再选空同样如此）；
 * - known=false 但残留旧 lastRemoteDetourId：采用上游不假生效，followUpstreamBlockedReason 返回原因；
 * - 服务端身份多候选（同名/不同名）也产出 warning；
 * - warning 真到 UI：报告 → subscription.lastError → 订阅卡片映射 / 手动更新 ImportReport.detail；
 * - 多订阅 warning 互不覆盖：刷新 A 有 warning，再刷新 B 后 A 的 warning 仍在。
 */
class SubscriptionRefreshWarnUiStructureTest {
    private fun profile(
        id: String,
        name: String = "node-$id",
        server: String = "example.com",
        port: Int = 443,
        type: String = Protocols.VLESS,
        fields: Map<String, String> = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555"),
    ) = ProxyProfile(id = id, type = type, name = name, server = server, port = port, fields = fields)

    private fun sub(id: String, name: String = id, lastError: String? = null) =
        Subscription(id = id, name = name, url = "https://example.com/$id", lastError = lastError)

    /** 内存 fake repository：按生产 YuyRepository 的连线，把报告读取委托给真实 SubscriptionReferenceReportStore。 */
    private class StoreBackedRepository(
        subscriptions: List<Subscription>,
    ) : SubscriptionUpdateStore {
        val subscriptions = subscriptions.toMutableList()
        val profiles = ArrayList<ProxyProfile>()
        val reports = SubscriptionReferenceReportStore()

        fun setReport(subscriptionId: String, reports: List<String>) {
            this.reports.setForSubscription(subscriptionId, reports)
        }

        override suspend fun snapshotSubscriptions(): List<Subscription> = subscriptions.toList()

        override suspend fun updateSubscription(subscription: Subscription) {
            val index = subscriptions.indexOfFirst { it.id == subscription.id }
            if (index >= 0) subscriptions[index] = subscription else subscriptions += subscription
        }

        override suspend fun replaceSubscriptionProfiles(
            subscriptionId: String,
            profiles: List<ProxyProfile>,
            now: Long,
        ): List<ProxyProfile> {
            this.profiles.removeAll { it.subscriptionId == subscriptionId }
            val stored = profiles.map { it.copy(subscriptionId = subscriptionId, source = ProfileSource.SUBSCRIPTION) }
            this.profiles += stored
            return stored
        }

        override suspend fun lastReferenceReport(): List<String> = reports.forSubscription(null)

        override suspend fun lastReferenceReportFor(subscriptionId: String): List<String> =
            reports.forSubscription(subscriptionId)
    }

    private fun manager(repo: StoreBackedRepository): SubscriptionManager = SubscriptionManager(
        repository = repo,
        settingsProvider = { AppSettings() },
        http = SubscriptionHttpClients.direct(),
        proxyConnected = { false },
    )

    private val ssLink = "ss://" + Base64.getUrlEncoder().withoutPadding()
        .encodeToString("aes-256-gcm:test-password".toByteArray(Charsets.UTF_8)) +
        "@198.51.100.10:8388#ok1"

    @Test
    fun manualClearFromDropdownRecordsLocalNullAndNeverRevives() {
        // 1.0.16 第八轮：编辑页下拉选空（applyDetourSelection）必须记 LOCAL + null，刷新不复活。
        val upstream = profile("p").copy(
            detourProfileId = "remote-front",
            detourSource = DetourSource.UPSTREAM,
            lastRemoteDetourId = "remote-front",
            lastRemoteDetourKnown = true,
        )
        val clearedDraft = SubscriptionRefreshPolicy.applyDetourSelection(upstream, null)
        assertNull("下拉选空后 detour 必须为 null", clearedDraft.detourProfileId)
        assertEquals("下拉选空必须记 LOCAL（本地手动选无）", DetourSource.LOCAL, clearedDraft.detourSource)

        // 保存路径：detourSourceAfterUserEdit 必须保留 LOCAL（即使目标从 remote 变 null）。
        val savedSource = SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
            existingDetourId = upstream.detourProfileId,
            existingSource = upstream.detourSource,
            editedDetourId = clearedDraft.detourProfileId,
            editedSource = clearedDraft.detourSource,
        )
        assertEquals(DetourSource.LOCAL, savedSource)
        val saved = upstream.copy(detourProfileId = clearedDraft.detourProfileId, detourSource = savedSource)

        // 下次刷新：上游又下发 detour → 必须保持 null（不复活）。
        val merged = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = profile("p").copy(detourProfileId = "remote-front"),
            old = saved,
            newIds = setOf("p", "remote-front"),
        )
        assertNull("下拉选空后刷新不得复活", merged.detourProfileId)
        assertEquals(DetourSource.LOCAL, merged.detourSource)

        // 先点「采用上游」（UPSTREAM + null，上游已清除）再下拉选空：也必须记 LOCAL + null。
        val adoptedCleared = SubscriptionRefreshPolicy.migrateLegacyDetour(
            profile("p").copy(detourProfileId = "front-local", detourSource = DetourSource.LEGACY),
            com.yuybox.core.model.LegacyDetourAction.FOLLOW_UPSTREAM,
            remoteDetourId = null,
            remoteDetourKnown = true,
        )
        assertEquals(DetourSource.UPSTREAM, adoptedCleared.detourSource)
        assertNull(adoptedCleared.detourProfileId)
        val afterManualClear = SubscriptionRefreshPolicy.applyDetourSelection(adoptedCleared, "")
        assertEquals("采用上游（清除）后再手动选空必须记 LOCAL + null（不是 UPSTREAM）", DetourSource.LOCAL, afterManualClear.detourSource)
        assertNull(afterManualClear.detourProfileId)
        val mergedAgain = SubscriptionRefreshPolicy.mergeLocalCustomization(
            remote = profile("p").copy(detourProfileId = "remote-front"),
            old = afterManualClear.copy(lastRemoteDetourKnown = true),
            newIds = setOf("p", "remote-front"),
        )
        assertNull("采用上游后再手动选空，刷新不得复活", mergedAgain.detourProfileId)
        assertEquals(DetourSource.LOCAL, mergedAgain.detourSource)

        // 重选同一目标不改来源；选新目标 → LOCAL；再次选空 → LOCAL + null。
        assertEquals(
            "重选同一目标不得改来源",
            DetourSource.UPSTREAM,
            SubscriptionRefreshPolicy.applyDetourSelection(upstream, "remote-front").detourSource,
        )
        val localDraft = SubscriptionRefreshPolicy.applyDetourSelection(upstream, "other-front")
        assertEquals("other-front", localDraft.detourProfileId)
        assertEquals(DetourSource.LOCAL, localDraft.detourSource)
        val clearedAgain = SubscriptionRefreshPolicy.applyDetourSelection(localDraft, null)
        assertNull(clearedAgain.detourProfileId)
        assertEquals("已选本地目标后再选空 → LOCAL + null", DetourSource.LOCAL, clearedAgain.detourSource)
        // 已经是 LOCAL + null 时再选空是 no-op。
        val alreadyCleared = upstream.copy(detourProfileId = null, detourSource = DetourSource.LOCAL)
        assertEquals(alreadyCleared, SubscriptionRefreshPolicy.applyDetourSelection(alreadyCleared, null))
    }

    @Test
    fun staleLastRemoteDetourWithKnownFalseCannotBeAdoptedOrTreatedAsRemote() {
        // 1.0.16 第八轮：known=false 但残留旧 lastRemoteDetourId 非空——过期记录不是上游当前值。
        val stale = profile("p").copy(
            detourProfileId = "front-local",
            detourSource = DetourSource.LEGACY,
            lastRemoteDetourId = "stale-remote-front",
            lastRemoteDetourKnown = false,
        )
        val blocked = SubscriptionRefreshPolicy.followUpstreamBlockedReason(stale)
        assertTrue("known=false 且残留旧 id 必须提示需先刷新订阅: $blocked", blocked != null && blocked.contains("刷新"))

        // 调用方若误传 remoteDetourId=stale 但 known=false，也不得采用（不翻来源、不改 detour）。
        val notApplied = SubscriptionRefreshPolicy.migrateLegacyDetour(
            stale,
            com.yuybox.core.model.LegacyDetourAction.FOLLOW_UPSTREAM,
            remoteDetourId = stale.lastRemoteDetourId,
            remoteDetourKnown = stale.lastRemoteDetourKnown,
        )
        assertEquals("known=false 时不得假生效", stale, notApplied)
        assertEquals("front-local", notApplied.detourProfileId)
        assertEquals(DetourSource.LEGACY, notApplied.detourSource)

        // 生产入口（ProfilesScreen）的 remoteKnown 只取 lastRemoteDetourKnown：
        // 残留 id 非空但 known=false 时必须仍是「未知」，不得显示成已知远端目标。
        assertTrue("残留 lastRemoteDetourId 非空（前置条件）", !stale.lastRemoteDetourId.isNullOrBlank())
        assertFalse("残留 lastRemoteDetourId 非空但 known=false 不得被当已知", stale.lastRemoteDetourKnown)
        val known = stale.copy(lastRemoteDetourKnown = true)
        assertNull("known=true 时才可即时采用", SubscriptionRefreshPolicy.followUpstreamBlockedReason(known))
        val applied = SubscriptionRefreshPolicy.migrateLegacyDetour(
            known,
            com.yuybox.core.model.LegacyDetourAction.FOLLOW_UPSTREAM,
            remoteDetourId = known.lastRemoteDetourId,
            remoteDetourKnown = known.lastRemoteDetourKnown,
        )
        assertEquals("stale-remote-front", applied.detourProfileId)
        assertEquals(DetourSource.UPSTREAM, applied.detourSource)
    }

    @Test
    fun serverIdentityChangeWithMultipleCandidatesProducesWarning() {
        // 1.0.16 第八轮：同端点多个旧节点都换了服务端身份（含同名多候选）无法唯一配对时必须 warning。
        val uuid = "11111111-2222-3333-4444-555555555555"
        val oldA = profile(
            "old-a", name = "Reality 01", server = "jp.example.com",
            fields = mapOf(FieldKeys.UUID to uuid, FieldKeys.PUBLIC_KEY to "OLD-KEY-A"),
        )
        val oldB = profile(
            "old-b", name = "Reality 02", server = "jp.example.com",
            fields = mapOf(FieldKeys.UUID to uuid, FieldKeys.PUBLIC_KEY to "OLD-KEY-B"),
        )
        val renamed = profile(
            "new", name = "Reality 01", server = "jp.example.com",
            fields = mapOf(FieldKeys.UUID to uuid, FieldKeys.PUBLIC_KEY to "NEW-KEY"),
        )
        val hints = SubscriptionRemap.serverIdentityChangeHints(listOf(oldA, oldB), listOf(renamed), emptyMap())
        assertEquals("同名多候选无法唯一对应必须出一条 warning", 1, hints.size)
        val hint = hints.single()
        assertTrue("warning 必须说明多候选无法唯一对应: $hint", hint.contains("无法唯一对应"))
        assertTrue("warning 必须列出候选名: $hint", hint.contains("Reality 01") && hint.contains("Reality 02"))
        assertTrue("warning 必须说明未继承本地定制: $hint", hint.contains("未继承"))

        // 不同名多候选（都换了服务端身份）也要 warning，不能因为 sameName 为空就静默。
        val oldC = oldA.copy(id = "old-c", name = "A 1")
        val oldD = oldA.copy(id = "old-d", name = "A 2")
        val hintsDifferent = SubscriptionRemap.serverIdentityChangeHints(
            listOf(oldC, oldD),
            listOf(renamed.copy(name = "A 3")),
            emptyMap(),
        )
        assertEquals("不同名多候选也必须 warning", 1, hintsDifferent.size)
        assertTrue(hintsDifferent.single().contains("无法唯一对应"))

        // 唯一候选仍走单节点提示（含改名提示），不误报「多候选」。
        val single = SubscriptionRemap.serverIdentityChangeHints(listOf(oldA), listOf(renamed), emptyMap())
        assertEquals(1, single.size)
        assertTrue(single.single().contains("publicKey"))
        assertFalse(single.single().contains("无法唯一对应"))
    }

    @Test
    fun refreshReportReachesUiThroughSubscriptionLastErrorAndImportReport() = runBlocking {
        // 1.0.16 第九轮：真行为连线——SubscriptionRefreshReports.build → 生产 SubscriptionReferenceReportStore
        // → SubscriptionManager.update 写 lastError → SubscriptionWarningUi 卡片/弹窗取值。
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val subId = "sub-ui-warn"
            val uuid = "11111111-2222-3333-4444-555555555555"
            val old = profile(
                "legacy-id", name = "Reality 01", server = "jp.example.com",
                fields = mapOf(FieldKeys.UUID to uuid, FieldKeys.PUBLIC_KEY to "OLD-KEY"),
            ).copy(subscriptionId = subId, source = ProfileSource.SUBSCRIPTION)
            val remapped = listOf(
                profile(
                    "new-id", name = "Reality 01", server = "jp.example.com",
                    fields = mapOf(FieldKeys.UUID to uuid, FieldKeys.PUBLIC_KEY to "NEW-KEY"),
                ),
            )
            val idMap = SubscriptionRemap.buildProfileIdMap(listOf(old), remapped)
            assertTrue("服务端身份变化不得映射", idMap.isEmpty())
            val report = SubscriptionRefreshReports.build(
                oldProfiles = listOf(old),
                remapped = remapped,
                idMap = idMap,
                cleanupReports = listOf("引用清理报告示例"),
            )
            assertTrue("报告必须包含引用清理 + 服务端身份 warning: $report", report.size >= 2)
            assertTrue(report.any { it.contains("引用清理报告示例") })
            assertTrue(report.any { it.contains("服务端身份") && it.contains("publicKey") })

            // 生产连线：repository 在 replaceSubscriptionProfiles 事务内把本次报告写入按订阅 store。
            val repo = StoreBackedRepository(
                listOf(sub(subId, "主订阅").copy(url = server.baseUrl + "/s")),
            )
            repo.setReport(subId, report)
            val mgr = manager(repo)

            val result = mgr.update(subId)
            assertTrue("应返回 Updated: $result", result is SubscriptionUpdateResult.Updated)
            val expectedWarning = report.joinToString("；")
            assertEquals(
                "Updated.warning 必须带出报告供 UI 弹窗",
                expectedWarning,
                (result as SubscriptionUpdateResult.Updated).warning,
            )
            // SubscriptionManager 把报告 join 后写入该订阅自己的 lastError。
            val stored = repo.subscriptions.first { it.id == subId }
            assertEquals("warning 必须写入该订阅自己的 lastError", expectedWarning, stored.lastError)
            // UI 卡片映射（SubscriptionsScreen 用的同一函数）必须看到 warning。
            val cardWarning = SubscriptionWarningUi.warningOf(stored)
            assertEquals(expectedWarning, cardWarning)
            assertTrue("订阅卡片必须拿到 warning: $cardWarning", cardWarning!!.contains("publicKey"))
            // 手动更新弹窗映射：warning 原样进 ImportReport.detail（不丢）。
            val detail = SubscriptionWarningUi.warningText(stored.lastError)
            assertTrue("手动更新弹窗 detail 必须含 warning: $detail", detail.contains("服务端身份") && detail.contains("引用清理报告示例"))
            assertEquals(expectedWarning, SubscriptionWarningUi.importReportDetail(stored))
            // 新增订阅路径：warning + 解析错误计数都在 detail。
            val combined = SubscriptionWarningUi.updatedDetail(stored.lastError, 2)
            assertTrue(combined.contains("服务端身份"))
            assertTrue(combined.contains("2 条解析失败"))

            // 无 warning：报告清空后再次刷新，lastError 清空、UI 不误显示。
            repo.setReport(subId, emptyList())
            val second = mgr.update(subId)
            assertTrue("第二次刷新应成功: $second", second is SubscriptionUpdateResult.Updated)
            assertNull("无 warning 时 Updated.warning 为空", (second as SubscriptionUpdateResult.Updated).warning)
            val cleared = repo.subscriptions.first { it.id == subId }
            assertNull("无 warning 时 lastError 必须清空", cleared.lastError)
            assertNull(SubscriptionWarningUi.warningOf(cleared))
            assertEquals("", SubscriptionWarningUi.warningText(cleared.lastError))
            assertEquals("", SubscriptionWarningUi.updatedDetail(cleared.lastError, 0))
            // 空白 lastError 视为无 warning；null 输入不产生 detail。
            assertNull(SubscriptionWarningUi.warningOf(sub(subId, "主订阅", lastError = "  ")))
            assertEquals("", SubscriptionWarningUi.warningText(null))
            assertEquals("", SubscriptionWarningUi.updatedDetail(null, 0))
        }
    }

    @Test
    fun multiSubscriptionWarningsDoNotOverwriteEachOther() = runBlocking {
        // 1.0.16 第九轮：多订阅 warning 走生产 SubscriptionManager + SubscriptionReferenceReportStore + UI 映射。
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val warningA = "节点「A」的服务端身份（publicKey）已变化，未继承本地改名/禁用/分组等定制；请确认是否仍是同一服务器"
            val warningB = "节点「B」的服务端身份（hostKey）已变化，未继承本地改名/禁用/分组等定制；请确认是否仍是同一服务器"
            val repo = StoreBackedRepository(
                listOf(
                    sub("sub-a", "A 订阅").copy(url = server.baseUrl + "/a"),
                    sub("sub-b", "B 订阅").copy(url = server.baseUrl + "/b"),
                ),
            )
            val mgr = manager(repo)

            // 刷新 A 有 warning，再刷新 B：A 的 warning 仍在（按订阅独立，不共享全局单例）。
            repo.setReport("sub-a", listOf(warningA))
            val resultA = mgr.update("sub-a")
            assertEquals(warningA, (resultA as SubscriptionUpdateResult.Updated).warning)

            repo.setReport("sub-b", listOf(warningB))
            val resultB = mgr.update("sub-b")
            assertEquals(warningB, (resultB as SubscriptionUpdateResult.Updated).warning)

            // 生产 store：按订阅读取互不影响。
            assertEquals("刷新 B 后 A 的 warning 仍在", listOf(warningA), repo.reports.forSubscription("sub-a"))
            assertEquals(listOf(warningB), repo.reports.forSubscription("sub-b"))
            val storedA = repo.subscriptions.first { it.id == "sub-a" }
            val storedB = repo.subscriptions.first { it.id == "sub-b" }
            assertEquals("刷新 B 后 A 的 lastError 必须仍在", warningA, storedA.lastError)
            assertEquals(warningB, storedB.lastError)

            // 订阅对象模型层面：每个 Subscription 自己带 lastError，UI 卡片按订阅读取互不覆盖。
            val listed = listOf(storedA, storedB)
            assertEquals(warningA, SubscriptionWarningUi.warningOf(listed.first { it.id == "sub-a" }))
            assertEquals(warningB, SubscriptionWarningUi.warningOf(listed.first { it.id == "sub-b" }))
            assertNotEquals(SubscriptionWarningUi.warningOf(storedA), SubscriptionWarningUi.warningOf(storedB))

            // 刷新 A 为无 warning 时只清 A，不动 B。
            repo.setReport("sub-a", emptyList())
            val clearedA = mgr.update("sub-a")
            assertTrue(clearedA is SubscriptionUpdateResult.Updated)
            assertNull((clearedA as SubscriptionUpdateResult.Updated).warning)
            assertNull("A 清空 lastError", repo.subscriptions.first { it.id == "sub-a" }.lastError)
            assertNull(SubscriptionWarningUi.warningOf(repo.subscriptions.first { it.id == "sub-a" }))
            assertEquals("A 清空不得影响 B", warningB, repo.subscriptions.first { it.id == "sub-b" }.lastError)
            assertEquals(listOf(warningB), repo.reports.forSubscription("sub-b"))

            // 删除订阅只清自己。
            repo.reports.removeSubscription("sub-b")
            assertTrue(repo.reports.forSubscription("sub-b").isEmpty())
            repo.setReport("sub-a", listOf(warningA))
            repo.reports.removeSubscription("sub-b")
            assertEquals("删除 B 不得清掉 A", listOf(warningA), repo.reports.forSubscription("sub-a"))
        }
    }
}
