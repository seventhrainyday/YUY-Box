package com.yuybox.app.sub

import com.yuybox.app.data.SubscriptionReferenceReportStore
import com.yuybox.app.data.SubscriptionRefreshWarningPipeline
import com.yuybox.app.engine.mihomo.FakeHttpResponse
import com.yuybox.app.engine.mihomo.FakeHttpServer
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DetourSource
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionIds
import com.yuybox.core.model.SubscriptionRemap
import com.yuybox.core.model.SubscriptionWarningUi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference

/**
 * 1.0.16 第八轮：warning 真到 UI 的数据流行为测试（SubscriptionManager → 订阅自己的 lastError）。
 * - 刷新产出的引用清理/迁移 warning 必须写进该订阅的 lastError（UI 订阅卡片与手动更新弹窗读这里）；
 * - 多订阅互不覆盖：刷新 A 有 warning，再刷新 B 后 A 的 lastError/warning 仍在（按订阅独立报告）；
 * - 无 warning 且无解析错误时 lastError 清空，不残留旧 warning。
 */
class SubscriptionRefreshWarningFlowTest {
    private val ssLink = "ss://" + Base64.getUrlEncoder().withoutPadding()
        .encodeToString("aes-256-gcm:test-password".toByteArray(Charsets.UTF_8)) +
        "@198.51.100.10:8388#ok1"

    private class FakeStore(
        subscriptions: List<Subscription>,
    ) : SubscriptionUpdateStore {
        val subscriptions = subscriptions.toMutableList()
        val profiles = ArrayList<ProxyProfile>()
        /** 生产按订阅报告存储：走真实 store 验证多订阅 warning 互不覆盖。 */
        val reports = SubscriptionReferenceReportStore()

        fun setReport(subscriptionId: String, reports: List<String>) {
            this.reports.setForSubscription(subscriptionId, reports)
        }

        fun reportFor(subscriptionId: String): List<String> = reports.forSubscription(subscriptionId)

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

    private data class PipelineInput(
        val oldProfiles: List<ProxyProfile>,
        val remapped: List<ProxyProfile>,
        val idMap: Map<String, String>,
        val cleanupReports: List<String> = emptyList(),
    )

    /**
     * 1.0.16 第十轮：模拟 YuyRepository.replaceSubscriptionProfiles 的生产接线。
     * 报告不是测试手写的 warning 字符串，而是调用生产 [SubscriptionRefreshWarningPipeline]
     * （内部使用 SubscriptionRefreshReports.build）生成并写入真实 SubscriptionReferenceReportStore。
     */
    private class PipelineStore(
        subscriptions: List<Subscription>,
    ) : SubscriptionUpdateStore {
        val subscriptions = subscriptions.toMutableList()
        val profiles = ArrayList<ProxyProfile>()
        val reports = SubscriptionReferenceReportStore()
        val globalReports = AtomicReference<List<String>>(emptyList())
        val pipelineInputs = HashMap<String, PipelineInput>()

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
            val input = pipelineInputs[subscriptionId]
                ?: PipelineInput(emptyList(), emptyList(), emptyMap())
            SubscriptionRefreshWarningPipeline.generateAndPublish(
                subscriptionId = subscriptionId,
                oldProfiles = input.oldProfiles,
                remapped = input.remapped,
                idMap = input.idMap,
                cleanupReports = input.cleanupReports,
                store = reports,
                globalReports = globalReports,
            )
            this.profiles.removeAll { it.subscriptionId == subscriptionId }
            val stored = profiles.map { it.copy(subscriptionId = subscriptionId, source = ProfileSource.SUBSCRIPTION) }
            this.profiles += stored
            return stored
        }

        override suspend fun lastReferenceReport(): List<String> = globalReports.get()

        override suspend fun lastReferenceReportFor(subscriptionId: String): List<String> =
            reports.forSubscription(subscriptionId)
    }

    private fun profile(
        id: String,
        name: String,
        server: String = "jp.example.com",
        fields: Map<String, String>,
    ): ProxyProfile = ProxyProfile(
        id = id,
        type = Protocols.VLESS,
        name = name,
        server = server,
        port = 443,
        fields = fields,
    )

    /** 与 YuyRepository 一致：先算 remap 后 id，再算旧 id → 新 id 映射。 */
    private fun pipelineInput(
        subscriptionId: String,
        oldProfiles: List<ProxyProfile>,
        remoteProfiles: List<ProxyProfile>,
        cleanupReports: List<String> = emptyList(),
    ): PipelineInput {
        val remapped = SubscriptionIds.remapForSubscription(subscriptionId, remoteProfiles)
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, remapped)
        return PipelineInput(oldProfiles, remapped, idMap, cleanupReports)
    }

    private fun manager(store: SubscriptionUpdateStore, notifyWarning: (String, String, String, com.yuybox.core.model.UpdatePath) -> Unit = { _, _, _, _ -> }): SubscriptionManager = SubscriptionManager(
        repository = store,
        settingsProvider = { AppSettings() },
        http = SubscriptionHttpClients.direct(),
        proxyConnected = { false },
        warningNotifier = notifyWarning,
    )

    @Test
    fun refreshWarningIsWrittenToThatSubscriptionsLastErrorAndReportedToUi() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val subA = Subscription(id = "s-a", name = "A", url = server.baseUrl + "/a")
            val store = FakeStore(listOf(subA))
            val warning = "节点「Reality 01」的服务端身份（publicKey）已变化，未继承本地改名/禁用/分组等定制；请确认是否仍是同一服务器"
            store.setReport("s-a", listOf(warning))
            val result = manager(store).update("s-a")
            assertTrue("应返回 Updated: $result", result is SubscriptionUpdateResult.Updated)
            assertEquals("Updated.warning 必须带出报告供 UI 弹窗", warning, (result as SubscriptionUpdateResult.Updated).warning)
            val stored = store.subscriptions.first { it.id == "s-a" }
            assertEquals("warning 必须写入该订阅自己的 lastError", warning, stored.lastError)
            assertEquals("UI 订阅卡片必须读到同一 warning", warning, SubscriptionWarningUi.warningOf(stored))
            assertEquals("手动更新弹窗 detail 必须带出 warning", warning, SubscriptionWarningUi.importReportDetail(stored))
        }
    }

    @Test
    fun multiSubscriptionWarningsDoNotOverwriteEachOther() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val subA = Subscription(id = "s-a", name = "A", url = server.baseUrl + "/a")
            val subB = Subscription(id = "s-b", name = "B", url = server.baseUrl + "/b")
            val store = FakeStore(listOf(subA, subB))
            val warningA = "节点「A 节点」的服务端身份（publicKey）已变化，未继承本地改名/禁用/分组等定制；请确认是否仍是同一服务器"
            val warningB = "节点「B 节点」的服务端身份（hostKey）已变化，未继承本地改名/禁用/分组等定制；请确认是否仍是同一服务器"
            store.setReport("s-a", listOf(warningA))
            store.setReport("s-b", listOf(warningB))
            val mgr = manager(store)
            val resultA = mgr.update("s-a")
            assertEquals(warningA, (resultA as SubscriptionUpdateResult.Updated).warning)
            val resultB = mgr.update("s-b")
            assertEquals(warningB, (resultB as SubscriptionUpdateResult.Updated).warning)
            // 刷新 B 之后 A 的 warning 仍在（每订阅自己的 lastError，不互相覆盖）。
            val storedA = store.subscriptions.first { it.id == "s-a" }
            val storedB = store.subscriptions.first { it.id == "s-b" }
            assertEquals("刷新 B 后 A 的 warning 必须仍在", warningA, storedA.lastError)
            assertEquals(warningB, storedB.lastError)
            assertEquals("按订阅读取报告互不影响", listOf(warningA), store.lastReferenceReportFor("s-a"))
            assertEquals(listOf(warningB), store.lastReferenceReportFor("s-b"))
            assertEquals("生产 store 按订阅保存报告", listOf(warningA), store.reportFor("s-a"))
            assertEquals(listOf(warningB), store.reportFor("s-b"))
            assertEquals("UI 卡片按订阅读取互不覆盖", warningA, SubscriptionWarningUi.warningOf(storedA))
            assertEquals(warningB, SubscriptionWarningUi.warningOf(storedB))
        }
    }

    @Test
    fun noWarningClearsStaleLastError() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val subA = Subscription(
                id = "s-a", name = "A", url = server.baseUrl + "/a",
                lastError = "旧 warning 不应残留",
            )
            val store = FakeStore(listOf(subA))
            store.setReport("s-a", emptyList())
            val result = manager(store).update("s-a")
            assertTrue(result is SubscriptionUpdateResult.Updated)
            assertNull("无 warning/解析错误时 lastError 必须清空", (result as SubscriptionUpdateResult.Updated).warning)
            val stored = store.subscriptions.first { it.id == "s-a" }
            assertNull(stored.lastError)
            assertNull("UI 不得残留旧 warning", SubscriptionWarningUi.warningOf(stored))
        }
    }

    // ======================= 1.0.16 第十轮：生产生成路径全链 =======================

    /**
     * 1.0.16 第十轮追加审计 (b)：不再手工 setReport 一条 warning 字符串，而是走
     * 「生产 SubscriptionRefreshWarningPipeline.generate → SubscriptionReferenceReportStore →
     * SubscriptionManager.lastError → SubscriptionWarningUi」全链。
     * 服务端身份变化 + 引用清理报告都必须由生产函数生成并到达 UI。
     */
    @Test
    fun productionPipelineServerIdentityAndCleanupWarningsReachUi() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val subId = "s-server-id"
            val store = PipelineStore(
                listOf(Subscription(id = subId, name = "主订阅", url = server.baseUrl + "/s")),
            )
            val old = profile(
                id = "old",
                name = "Reality 01",
                fields = mapOf(
                    FieldKeys.UUID to "11111111-2222-3333-4444-555555555555",
                    FieldKeys.PUBLIC_KEY to "OLD-KEY",
                ),
            ).copy(subscriptionId = subId, source = ProfileSource.SUBSCRIPTION)
            val remote = profile(
                id = "remote",
                name = "Reality 01",
                fields = mapOf(
                    FieldKeys.UUID to "11111111-2222-3333-4444-555555555555",
                    FieldKeys.PUBLIC_KEY to "NEW-KEY",
                ),
            )
            val input = pipelineInput(
                subscriptionId = subId,
                oldProfiles = listOf(old),
                remoteProfiles = listOf(remote),
                cleanupReports = listOf("引用清理报告示例"),
            )
            assertTrue("服务端身份变化不得映射: ${input.idMap}", input.idMap.isEmpty())
            store.pipelineInputs[subId] = input

            val notices = mutableListOf<String>()
            val result = manager(store) { _, _, warning, _ -> notices += warning }.update(subId)
            assertTrue("应返回 Updated: $result", result is SubscriptionUpdateResult.Updated)
            val warning = (result as SubscriptionUpdateResult.Updated).warning
            assertNotNull("生产流水线必须生成服务端身份/引用清理 warning", warning)
            assertTrue("warning 必须含服务端身份: $warning", warning!!.contains("服务端身份"))
            assertTrue("warning 必须含 publicKey: $warning", warning.contains("publicKey"))
            assertTrue("warning 必须含引用清理报告: $warning", warning.contains("引用清理报告示例"))
            assertEquals("后台身份变化报告必须发出通知", listOf(warning), notices)

            val stored = store.subscriptions.first { it.id == subId }
            assertEquals("warning 必须写入该订阅自己的 lastError", warning, stored.lastError)
            assertEquals("UI 订阅卡片必须读到同一 warning", warning, SubscriptionWarningUi.warningOf(stored))
            assertTrue(
                "手动更新弹窗 detail 必须带出 warning",
                SubscriptionWarningUi.importReportDetail(stored).contains("服务端身份"),
            )
            val report = store.reports.forSubscription(subId)
            assertTrue("生产 store 必须保存本次生成的全部报告: $report", report.size >= 2)
            assertTrue(report.any { it.contains("引用清理报告示例") })
            assertTrue(report.any { it.contains("服务端身份") && it.contains("publicKey") })
            assertEquals("UI 看到的 warning 必须是生产报告 join 结果", report.joinToString("；"), warning)
            assertEquals("全局最近报告必须同步更新", report, store.globalReports.get())
        }
    }

    /**
     * 1.0.16 第十轮追加审计 (b)：歧义拒绝映射（同端点仅凭据不同的多节点无法唯一对应）报告
     * 由生产函数生成，经 store → lastError → UI 全链到达。
     */
    @Test
    fun productionPipelineAmbiguousMappingWarningReachesUi() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val subId = "s-ambiguous"
            val store = PipelineStore(
                listOf(Subscription(id = subId, name = "歧义订阅", url = server.baseUrl + "/a")),
            )
            val oldA = profile("old-a", "A1", fields = mapOf(FieldKeys.UUID to "u1"))
                .copy(subscriptionId = subId, source = ProfileSource.SUBSCRIPTION)
            val oldB = profile("old-b", "A2", fields = mapOf(FieldKeys.UUID to "u2"))
                .copy(subscriptionId = subId, source = ProfileSource.SUBSCRIPTION)
            val remoteA = profile("r-a", "A1", fields = mapOf(FieldKeys.UUID to "u3"))
            val remoteB = profile("r-b", "A2", fields = mapOf(FieldKeys.UUID to "u4"))
            val input = pipelineInput(subId, listOf(oldA, oldB), listOf(remoteA, remoteB))
            assertTrue("同端点仅凭据不同的多节点不得映射: ${input.idMap}", input.idMap.isEmpty())
            store.pipelineInputs[subId] = input

            val result = manager(store).update(subId)
            assertTrue("应返回 Updated: $result", result is SubscriptionUpdateResult.Updated)
            val warning = (result as SubscriptionUpdateResult.Updated).warning
            assertNotNull("歧义拒绝映射必须产出 warning", warning)
            assertTrue("warning 必须说明无法唯一对应: $warning", warning!!.contains("无法唯一对应"))
            assertTrue("warning 必须说明未继承本地定制: $warning", warning.contains("未继承"))

            val stored = store.subscriptions.first { it.id == subId }
            assertEquals(warning, stored.lastError)
            assertEquals(warning, SubscriptionWarningUi.warningOf(stored))
            assertEquals(
                "UI 弹窗 detail 必须带出歧义 warning",
                warning,
                SubscriptionWarningUi.importReportDetail(stored),
            )
            assertEquals(
                "生产 store 必须保存歧义报告",
                warning,
                store.reports.forSubscription(subId).joinToString("；"),
            )
        }
    }

    /**
     * 1.0.16 第十轮追加审计 (b)：LEGACY detour 被上游清除时的迁移提示由生产函数生成，
     * 经 store → lastError → UI 全链到达。
     */
    @Test
    fun productionPipelineLegacyDetourWarningReachesUi() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val subId = "s-legacy-detour"
            val store = PipelineStore(
                listOf(Subscription(id = subId, name = "旧链式订阅", url = server.baseUrl + "/l")),
            )
            val oldB = profile("old-b", "节点 B", fields = mapOf(FieldKeys.UUID to "u-b"))
                .copy(subscriptionId = subId, source = ProfileSource.SUBSCRIPTION)
            val oldA = profile("old-a", "节点 A", fields = mapOf(FieldKeys.UUID to "u-a"))
                .copy(
                    subscriptionId = subId,
                    source = ProfileSource.SUBSCRIPTION,
                    detourProfileId = "old-b",
                    detourSource = DetourSource.LEGACY,
                    lastRemoteDetourId = "old-b",
                    lastRemoteDetourKnown = true,
                )
            val remoteB = profile("remote-b", "节点 B", fields = mapOf(FieldKeys.UUID to "u-b"))
            // 上游已清除 detour：LEGACY 本地链仍冻结在旧目标，必须提示可迁移。
            val remoteA = profile("remote-a", "节点 A", fields = mapOf(FieldKeys.UUID to "u-a"))
            val input = pipelineInput(subId, listOf(oldA, oldB), listOf(remoteA, remoteB))
            assertEquals("两个节点都必须映射到新 id: ${input.idMap}", 2, input.idMap.size)
            store.pipelineInputs[subId] = input

            val result = manager(store).update(subId)
            assertTrue("应返回 Updated: $result", result is SubscriptionUpdateResult.Updated)
            val warning = (result as SubscriptionUpdateResult.Updated).warning
            assertNotNull("LEGACY detour 被上游清除必须产出迁移提示", warning)
            assertTrue("warning 必须说明上游已清除链式代理: $warning", warning!!.contains("上游已清除链式代理"))
            assertTrue("warning 必须提示可迁移: $warning", warning.contains("采用上游"))

            val stored = store.subscriptions.first { it.id == subId }
            assertEquals(warning, stored.lastError)
            assertEquals(warning, SubscriptionWarningUi.warningOf(stored))
            assertTrue(
                "手动更新弹窗 detail 必须带出 LEGACY detour 提示",
                SubscriptionWarningUi.importReportDetail(stored).contains("上游已清除链式代理"),
            )
            assertEquals(
                warning,
                store.reports.forSubscription(subId).joinToString("；"),
            )
        }
    }

    /**
     * 1.0.16 第十轮追加审计 (b)：多订阅 warning 走生产流水线生成也互不覆盖；
     * 某订阅下次刷新无 warning 时只清它自己，不影响其他订阅。
     */
    @Test
    fun productionPipelineMultiSubscriptionWarningsDoNotOverwriteAndNoWarningClears() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val store = PipelineStore(
                listOf(
                    Subscription(id = "s-a", name = "A 订阅", url = server.baseUrl + "/a"),
                    Subscription(id = "s-b", name = "B 订阅", url = server.baseUrl + "/b"),
                ),
            )
            fun serverIdentityInput(subId: String, node: String, oldKey: String, newKey: String): PipelineInput {
                val old = profile(
                    id = "old-$subId",
                    name = node,
                    fields = mapOf(FieldKeys.UUID to "u-$subId", FieldKeys.PUBLIC_KEY to oldKey),
                ).copy(subscriptionId = subId, source = ProfileSource.SUBSCRIPTION)
                val remote = profile(
                    id = "remote-$subId",
                    name = node,
                    fields = mapOf(FieldKeys.UUID to "u-$subId", FieldKeys.PUBLIC_KEY to newKey),
                )
                return pipelineInput(subId, listOf(old), listOf(remote))
            }
            store.pipelineInputs["s-a"] = serverIdentityInput("s-a", "节点 A", "OLD-A", "NEW-A")
            store.pipelineInputs["s-b"] = serverIdentityInput("s-b", "节点 B", "OLD-B", "NEW-B")

            val mgr = manager(store)
            val resultA = mgr.update("s-a")
            val warningA = (resultA as SubscriptionUpdateResult.Updated).warning
            assertNotNull(warningA)
            val resultB = mgr.update("s-b")
            val warningB = (resultB as SubscriptionUpdateResult.Updated).warning
            assertNotNull(warningB)
            assertNotEquals("不同订阅的 warning 不应相同", warningA, warningB)

            val storedA = store.subscriptions.first { it.id == "s-a" }
            val storedB = store.subscriptions.first { it.id == "s-b" }
            assertEquals("刷新 B 后 A 的 lastError 必须仍在", warningA, storedA.lastError)
            assertEquals(warningB, storedB.lastError)
            assertEquals("UI 卡片按订阅读取互不覆盖", warningA, SubscriptionWarningUi.warningOf(storedA))
            assertEquals(warningB, SubscriptionWarningUi.warningOf(storedB))
            assertEquals(
                "A 的报告按订阅独立保存",
                warningA,
                store.reports.forSubscription("s-a").joinToString("；"),
            )
            assertEquals(
                "B 的报告按订阅独立保存",
                warningB,
                store.reports.forSubscription("s-b").joinToString("；"),
            )

            // A 下次刷新无 warning（生产流水线生成空报告）：只清 A，不动 B。
            store.pipelineInputs["s-a"] = PipelineInput(emptyList(), emptyList(), emptyMap())
            val clearedA = mgr.update("s-a")
            assertTrue(clearedA is SubscriptionUpdateResult.Updated)
            assertNull("A 无 warning 时 Updated.warning 为空", (clearedA as SubscriptionUpdateResult.Updated).warning)
            val clearedStoredA = store.subscriptions.first { it.id == "s-a" }
            assertNull("A 的 lastError 必须清空", clearedStoredA.lastError)
            assertNull("A 的 UI warning 必须清空", SubscriptionWarningUi.warningOf(clearedStoredA))
            assertTrue("A 的按订阅报告必须清空", store.reports.forSubscription("s-a").isEmpty())
            assertEquals("清 A 不得影响 B 的 lastError", warningB, store.subscriptions.first { it.id == "s-b" }.lastError)
            assertEquals(
                "清 A 不得影响 B 的按订阅报告",
                warningB,
                store.reports.forSubscription("s-b").joinToString("；"),
            )
            assertEquals("清 A 不得影响 B 的 UI warning", warningB, SubscriptionWarningUi.warningOf(storedB))
        }
    }
}
