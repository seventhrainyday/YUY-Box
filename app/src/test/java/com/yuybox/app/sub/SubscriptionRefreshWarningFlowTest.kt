package com.yuybox.app.sub

import com.yuybox.app.engine.mihomo.FakeHttpResponse
import com.yuybox.app.engine.mihomo.FakeHttpServer
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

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
        private val reports = ConcurrentHashMap<String, List<String>>()

        fun setReport(subscriptionId: String, reports: List<String>) {
            this.reports[subscriptionId] = reports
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

        override suspend fun lastReferenceReport(): List<String> = reports.values.flatten()

        override suspend fun lastReferenceReportFor(subscriptionId: String): List<String> =
            reports[subscriptionId].orEmpty()
    }

    private fun manager(store: FakeStore): SubscriptionManager = SubscriptionManager(
        repository = store,
        settingsProvider = { AppSettings() },
        http = SubscriptionHttpClients.direct(),
        proxyConnected = { false },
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
            assertEquals("warning 必须写入该订阅自己的 lastError", warning, store.subscriptions.first { it.id == "s-a" }.lastError)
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
            assertEquals("刷新 B 后 A 的 warning 必须仍在", warningA, store.subscriptions.first { it.id == "s-a" }.lastError)
            assertEquals(warningB, store.subscriptions.first { it.id == "s-b" }.lastError)
            assertEquals("按订阅读取报告互不影响", listOf(warningA), store.lastReferenceReportFor("s-a"))
            assertEquals(listOf(warningB), store.lastReferenceReportFor("s-b"))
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
            assertNull(store.subscriptions.first { it.id == "s-a" }.lastError)
        }
    }
}
