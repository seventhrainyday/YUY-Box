package com.yuybox.app.sub

import com.yuybox.app.engine.mihomo.FakeHttpResponse
import com.yuybox.app.engine.mihomo.FakeHttpServer
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.UpdatePath
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64

/**
 * SubscriptionManager 的 JVM 行为测试（无 Room/Android）：
 * - 默认直连 / 经本地代理入口真实走 HTTP 代理；
 * - 代理不可用/未连接/本地入口未开启时明确失败，不回退直连；
 * - 任何失败都保留旧节点/旧订阅，只写 lastError/lastPath 并触发失败通知；
 * - 日志与 lastPath 明确标注 direct/proxy。
 */
class SubscriptionManagerRouteTest {
    private val ssLink = "ss://" + Base64.getUrlEncoder().withoutPadding()
        .encodeToString("aes-256-gcm:test-password".toByteArray(Charsets.UTF_8)) +
        "@198.51.100.10:8388#ok1"

    private val oldProfile = ProxyProfile(
        id = "old-node",
        type = "shadowsocks",
        name = "Old",
        server = "old.example.com",
        port = 8388,
        subscriptionId = "s1",
        source = ProfileSource.SUBSCRIPTION,
    )

    private val baseSubscription = Subscription(
        id = "s1",
        name = "Main",
        url = "https://example.com/sub",
    )

    private class FakeStore(
        initialSubscriptions: List<Subscription>,
        initialProfiles: List<ProxyProfile>,
    ) : SubscriptionUpdateStore {
        val subscriptions = initialSubscriptions.toMutableList()
        val profiles = initialProfiles.toMutableList()
        var replaceCalls = 0
        var beforeCommit: () -> Unit = {}
        var afterProfileCommit: suspend () -> Unit = {}
        var replayLocalSync: suspend () -> Unit = {}
        override suspend fun replayPendingLocalSync(subscriptionId: String) = replayLocalSync()

        override suspend fun commitRefresh(
            expected: Subscription,
            profiles: List<ProxyProfile>?,
            now: Long,
            metadata: (List<String>) -> Subscription,
        ): Boolean {
            beforeCommit()
            val committed = super<SubscriptionUpdateStore>.commitRefresh(expected, profiles, now, metadata)
            if (committed && profiles != null) {
                SubscriptionPostCommit.run(subscriptions.first { it.id == expected.id }, afterProfileCommit)
            }
            return committed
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
            replaceCalls++
            this.profiles.removeAll { it.subscriptionId == subscriptionId }
            val stored = profiles.map {
                it.copy(subscriptionId = subscriptionId, source = ProfileSource.SUBSCRIPTION)
            }
            this.profiles += stored
            return stored
        }
    }

    private data class Notified(
        val id: String,
        val name: String,
        val reason: String,
        val path: UpdatePath,
    )

    private class Harness(
        val store: FakeStore,
        val logs: MutableList<String>,
        val notified: MutableList<Notified>,
        val manager: SubscriptionManager,
        val recovered: MutableList<String>,
        val warned: MutableList<String>,
    )

    private fun harness(
        settings: AppSettings,
        connected: Boolean = true,
        subscription: Subscription = baseSubscription,
        initialProfiles: List<ProxyProfile> = listOf(oldProfile),
        http: okhttp3.OkHttpClient = SubscriptionHttpClients.direct(),
    ): Harness {
        val store = FakeStore(listOf(subscription), initialProfiles)
        val logs = mutableListOf<String>()
        val notified = mutableListOf<Notified>()
        val recovered = mutableListOf<String>()
        val warned = mutableListOf<String>()
        val manager = SubscriptionManager(
            repository = store,
            settingsProvider = { settings },
            http = http,
            proxyConnected = { connected },
            failureNotifier = SubscriptionUpdateFailureNotifier { id, name, reason, path, _ ->
                notified += Notified(id, name, reason, path)
            },
            successNotifier = { recovered += it },
            warningNotifier = { _, _, warning, _ -> warned += warning },
            logger = { _, message -> logs += message },
        )
        return Harness(store, logs, notified, manager, recovered, warned)
    }

    @Test fun failureAfterCommittedProfilesReportsSynchronizationWarningWithoutClaimingRollback() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val h = harness(AppSettings(), subscription = baseSubscription.copy(url = server.baseUrl + "/sub"))
            h.store.afterProfileCommit = { throw java.io.IOException("follow-up storage unavailable") }
            val result = h.manager.update("s1")
            assertTrue(result is SubscriptionUpdateResult.Updated)
            assertTrue((result as SubscriptionUpdateResult.Updated).warning!!.contains("节点已写入"))
            assertTrue(h.store.profiles.none { it.id == oldProfile.id })
            assertTrue(h.store.subscriptions.single().lastError!!.contains("本地同步未完成"))
            assertTrue(h.notified.isEmpty())
            assertEquals(1, h.warned.size)
            assertTrue(h.warned.none { it.contains(SubscriptionUpdatePolicy.OLD_PROFILES_KEPT_ZH) })
        }
    }

    @Test fun pendingCommittedSyncMustReplayBefore304CanClearWarning() = runBlocking {
        FakeHttpServer().use { server ->
            var requests = 0
            server.responder = { requests++; FakeHttpResponse(304, "") }
            val pending = com.yuybox.core.model.SubscriptionLocalSync("pending-operation")
            val h = harness(AppSettings(), subscription = baseSubscription.copy(
                url = server.baseUrl + "/sub", pendingLocalSync = pending, lastError = "local synchronization incomplete",
            ))
            h.store.replayLocalSync = { throw java.io.IOException("storage unavailable") }
            assertTrue(h.manager.update("s1") is SubscriptionUpdateResult.Failed)
            assertEquals(0, requests)
            assertEquals(pending, h.store.subscriptions.single().pendingLocalSync)
            assertTrue(h.store.subscriptions.single().lastError!!.contains("本地同步仍未完成"))
            assertEquals(1, h.warned.size)
            assertTrue(h.recovered.isEmpty())
            h.store.replayLocalSync = {
                h.store.subscriptions[0] = h.store.subscriptions[0].copy(pendingLocalSync = null, lastError = null)
            }
            assertTrue(h.manager.update("s1") is SubscriptionUpdateResult.NotModified)
            assertEquals(1, requests)
            assertEquals(null, h.store.subscriptions.single().pendingLocalSync)
            assertEquals(listOf("s1"), h.recovered)
        }
    }

    @Test fun queuedAutomaticUpdateHonorsDisabledGlobalSwitchButManualUpdateWorks() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val h = harness(AppSettings(subscriptionAutoUpdate = false), subscription = baseSubscription.copy(url = server.baseUrl + "/sub"))
            assertEquals(UpdateAllSummary(0, 0, 0, 0), h.manager.updateAllDetailed(autoOnly = true))
            assertTrue(server.requests.isEmpty())
            assertEquals(1, h.manager.updateAllDetailed(autoOnly = false).updated)
            assertEquals(1, server.requests.size)
        }
    }

    @Test fun partialParseSuccessNotifiesWarningWithoutClaimingAllOldNodesWereKept() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink + "\nss://broken") }
            val h = harness(AppSettings(), subscription = baseSubscription.copy(url = server.baseUrl + "/sub"))
            assertTrue(h.manager.update("s1") is SubscriptionUpdateResult.Updated)
            assertEquals(1, h.warned.size)
            assertTrue(h.warned.single().contains("解析失败"))
            assertTrue(h.notified.isEmpty())
            val notice = SubscriptionUpdateNotificationPolicy.buildWarningNotice("Main", h.warned.single(), UpdatePath.DIRECT)
            assertTrue(notice.title.contains("需要注意"))
            assertTrue(!notice.bigText.contains("旧节点已保留"))
        }
    }

    @Test fun retrySuccessOr304ClearsFailureNoticeOnlyAfterCommit() = runBlocking {
        FakeHttpServer().use { server ->
            val h = harness(AppSettings(), subscription = baseSubscription.copy(url = server.baseUrl + "/sub"))
            server.responder = { FakeHttpResponse(500, "upstream failed") }
            assertTrue(h.manager.update("s1") is SubscriptionUpdateResult.Failed)
            assertTrue(h.recovered.isEmpty())
            server.responder = { FakeHttpResponse(200, ssLink) }
            assertTrue(h.manager.update("s1") is SubscriptionUpdateResult.Updated)
            assertEquals(listOf("s1"), h.recovered)
            server.responder = { FakeHttpResponse(304, "") }
            assertTrue(h.manager.update("s1") is SubscriptionUpdateResult.NotModified)
            assertEquals(listOf("s1", "s1"), h.recovered)
            h.store.beforeCommit = { h.store.subscriptions.clear() }
            assertTrue(h.manager.update("s1") is SubscriptionUpdateResult.Failed)
            assertEquals(listOf("s1", "s1"), h.recovered)
        }
    }

    @Test
    fun editsAfterFetchAndBeforeCommitAreNotOverwritten() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val old = baseSubscription.copy(url = server.baseUrl + "/sub")
            for (edited in listOf(old.copy(name = "用户改名"), old.copy(enabled = false), old.copy(url = server.baseUrl + "/new"))) {
                val h = harness(AppSettings(), subscription = old)
                h.store.beforeCommit = { h.store.subscriptions[0] = edited }
                val result = h.manager.update(old.id)
                assertTrue(result is SubscriptionUpdateResult.Failed && result.message.contains("放弃"))
                assertEquals(edited, h.store.subscriptions.single())
                assertEquals(listOf(oldProfile), h.store.profiles)
                assertEquals(0, h.store.replaceCalls)
            }
        }
    }

    @Test
    fun deletionBeforeSuccessNotModifiedOrFailureCommitCannotResurrectSubscription() = runBlocking {
        FakeHttpServer().use { server ->
            for (status in listOf(200, 304, 500)) {
                server.responder = { FakeHttpResponse(status, if (status == 200) ssLink else "") }
                val h = harness(AppSettings(), subscription = baseSubscription.copy(url = server.baseUrl + "/sub"))
                h.store.beforeCommit = {
                    h.store.subscriptions.clear()
                    h.store.profiles.clear()
                }
                val result = h.manager.update("s1")
                assertTrue(result is SubscriptionUpdateResult.Failed && result.message.contains("删除"))
                assertTrue(h.store.subscriptions.isEmpty() && h.store.profiles.isEmpty())
                assertEquals(0, h.store.replaceCalls)
                assertTrue(h.notified.isEmpty())
            }
        }
    }

    @Test
    fun directUpdateSucceedsLogsDirectPathAndReplacesProfiles() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(200, ssLink) }
            val h = harness(
                settings = AppSettings(),
                subscription = baseSubscription.copy(url = server.baseUrl + "/sub"),
            )
            val result = h.manager.update("s1")
            assertTrue(result is SubscriptionUpdateResult.Updated)
            assertEquals(1, h.store.replaceCalls)
            assertEquals(UpdatePath.DIRECT, h.store.subscriptions.single().lastPath)
            assertTrue(h.logs.single().contains("route=direct"))
            assertTrue(h.notified.isEmpty())
        }
    }

    @Test
    fun proxyUpdateUsesLocalProxyAndNeverDirect() = runBlocking {
        FakeHttpServer().use { proxy ->
            proxy.responder = { FakeHttpResponse(200, ssLink) }
            val settings = AppSettings(localMixedEnabled = true, localSocksPort = proxy.port)
            val h = harness(
                settings = settings,
                subscription = baseSubscription.copy(
                    url = "http://sub.example.invalid/list",
                    updateViaProxy = true,
                ),
            )
            val result = h.manager.update("s1")
            assertTrue(result is SubscriptionUpdateResult.Updated)
            assertEquals(1, h.store.replaceCalls)
            assertEquals(UpdatePath.PROXY, h.store.subscriptions.single().lastPath)
            assertEquals(1, proxy.requests.size)
            assertTrue(
                "经代理请求应以绝对 URL 发给本地代理入口",
                proxy.requests[0].path.startsWith("http://sub.example.invalid/"),
            )
            assertTrue(
                h.logs.any {
                    it.contains("route=proxy") &&
                        it.contains("endpoint=127.0.0.1:${proxy.port}")
                },
            )
            assertTrue(h.notified.isEmpty())
        }
    }

    @Test
    fun proxyUnavailableWhenLocalInboundOffKeepsOldProfilesAndNotifies() = runBlocking {
        val h = harness(
            settings = AppSettings(localMixedEnabled = false),
            subscription = baseSubscription.copy(updateViaProxy = true),
        )
        val result = h.manager.update("s1")
        assertTrue(result is SubscriptionUpdateResult.Failed)
        val message = (result as SubscriptionUpdateResult.Failed).message
        assertTrue(message.contains("本地 SOCKS/HTTP 入站未开启"))
        assertTrue(message.contains("旧节点已保留"))
        assertEquals(0, h.store.replaceCalls)
        assertEquals(listOf(oldProfile), h.store.profiles)
        val stored = h.store.subscriptions.single()
        assertEquals(message, stored.lastError)
        assertEquals(UpdatePath.PROXY, stored.lastPath)
        assertEquals(1, h.notified.size)
        assertEquals(UpdatePath.PROXY, h.notified.single().path)
        assertTrue(h.logs.single().contains("route=proxy"))
    }

    @Test
    fun proxyUnavailableWhenNotConnectedKeepsOldProfilesAndNotifies() = runBlocking {
        val h = harness(
            settings = AppSettings(localMixedEnabled = true, localSocksPort = 2080),
            connected = false,
            subscription = baseSubscription.copy(updateViaProxy = true),
        )
        val result = h.manager.update("s1")
        assertTrue(result is SubscriptionUpdateResult.Failed)
        val message = (result as SubscriptionUpdateResult.Failed).message
        assertTrue(message.contains("未连接"))
        assertTrue(message.contains("127.0.0.1:2080"))
        assertEquals(0, h.store.replaceCalls)
        assertEquals(listOf(oldProfile), h.store.profiles)
        assertEquals(UpdatePath.PROXY, h.store.subscriptions.single().lastPath)
        assertEquals(UpdatePath.PROXY, h.notified.single().path)
    }

    @Test
    fun proxyConnectionFailureIsExplicitAndNeverFallsBackToDirect() = runBlocking {
        val closedPort = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val h = harness(
            settings = AppSettings(localMixedEnabled = true, localSocksPort = closedPort),
            connected = true,
            subscription = baseSubscription.copy(
                url = "http://sub.example.invalid/list",
                updateViaProxy = true,
            ),
        )
        val result = h.manager.update("s1")
        assertTrue(result is SubscriptionUpdateResult.Failed)
        val message = (result as SubscriptionUpdateResult.Failed).message
        assertTrue(message.contains("经代理 (proxy)"))
        assertTrue(message.contains("127.0.0.1:$closedPort"))
        assertTrue(message.contains("旧节点已保留"))
        assertEquals(0, h.store.replaceCalls)
        assertEquals(listOf(oldProfile), h.store.profiles)
        assertEquals(UpdatePath.PROXY, h.store.subscriptions.single().lastPath)
        assertTrue(h.logs.single().contains("route=proxy"))
    }

    @Test
    fun httpFailureKeepsOldProfilesAndNotifiesWithPath() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(500, "{}") }
            val h = harness(
                settings = AppSettings(),
                subscription = baseSubscription.copy(url = server.baseUrl + "/sub"),
            )
            val result = h.manager.update("s1")
            assertTrue(result is SubscriptionUpdateResult.Failed)
            val message = (result as SubscriptionUpdateResult.Failed).message
            assertTrue(message.contains("HTTP 500"))
            assertTrue(message.contains("旧节点已保留"))
            assertEquals(0, h.store.replaceCalls)
            assertEquals(listOf(oldProfile), h.store.profiles)
            val stored = h.store.subscriptions.single()
            assertEquals(message, stored.lastError)
            assertEquals(UpdatePath.DIRECT, stored.lastPath)
            assertEquals(1, h.notified.size)
            assertEquals(UpdatePath.DIRECT, h.notified.single().path)
            assertTrue(h.logs.single().contains("route=direct"))
        }
    }

    @Test
    fun notificationsDisabledSkipsNotifierButStillRecordsFailure() = runBlocking {
        FakeHttpServer().use { server ->
            server.responder = { FakeHttpResponse(404, "{}") }
            val h = harness(
                settings = AppSettings(notificationEnabled = false),
                subscription = baseSubscription.copy(url = server.baseUrl + "/sub"),
            )
            val result = h.manager.update("s1")
            assertTrue(result is SubscriptionUpdateResult.Failed)
            assertTrue(h.notified.isEmpty())
            assertEquals(0, h.store.replaceCalls)
            assertTrue(h.store.subscriptions.single().lastError!!.contains("HTTP 404"))
        }
    }

    @Test
    fun updateAllResolvesPerSubscriptionProxyOptionAndKeepsFailures() = runBlocking {
        FakeHttpServer().use { directServer ->
            directServer.responder = { FakeHttpResponse(200, ssLink) }
            val directSub = Subscription(
                id = "direct",
                name = "Direct",
                url = directServer.baseUrl + "/direct",
            )
            val proxySub = Subscription(
                id = "proxy",
                name = "Proxy",
                url = "https://sub.example.invalid/proxy",
                updateViaProxy = true,
            )
            val oldDirect = oldProfile.copy(id = "old-direct", subscriptionId = "direct")
            val oldProxy = oldProfile.copy(id = "old-proxy", subscriptionId = "proxy")
            val store = FakeStore(listOf(directSub, proxySub), listOf(oldDirect, oldProxy))
            val notified = mutableListOf<Notified>()
            val manager = SubscriptionManager(
                repository = store,
                settingsProvider = { AppSettings(localMixedEnabled = false) },
                http = SubscriptionHttpClients.direct(),
                proxyConnected = { true },
                failureNotifier = SubscriptionUpdateFailureNotifier { id, name, reason, path, _ ->
                    notified += Notified(id, name, reason, path)
                },
            )
            val (ok, failed) = manager.updateAll(autoOnly = false)
            assertEquals(1, ok)
            assertEquals(1, failed)
            assertTrue(store.profiles.any { it.id == "old-proxy" })
            assertTrue(store.profiles.none { it.subscriptionId == "direct" && it.id == "old-direct" })
            assertTrue(store.profiles.any { it.subscriptionId == "direct" })
            assertEquals(UpdatePath.DIRECT, store.subscriptions.first { it.id == "direct" }.lastPath)
            assertEquals(UpdatePath.PROXY, store.subscriptions.first { it.id == "proxy" }.lastPath)
            assertTrue(store.subscriptions.first { it.id == "proxy" }.lastError!!.contains("本地 SOCKS/HTTP 入站未开启"))
            assertEquals(1, notified.size)
            assertEquals("proxy", notified.single().id)
            assertEquals(UpdatePath.PROXY, notified.single().path)
        }
    }

    @Test
    fun updateAllDetailedSeparatesUpdatedFromNotModified() = runBlocking {
        // 1.0.16 F 线 31：后台 worker 用 updated 判断是否真的变化（304 不该触发 reload）。
        FakeHttpServer().use { server ->
            server.responder = { request ->
                if (request.headers["if-none-match"] == "\"v1\"") FakeHttpResponse(304, "")
                else FakeHttpResponse(200, ssLink, mapOf("ETag" to "\"v1\""))
            }
            val sub = baseSubscription.copy(url = server.baseUrl + "/sub")
            val store = FakeStore(listOf(sub), listOf(oldProfile))
            val manager = SubscriptionManager(
                repository = store,
                settingsProvider = { AppSettings() },
                http = SubscriptionHttpClients.direct(),
                proxyConnected = { false },
            )
            val first = manager.updateAllDetailed(autoOnly = false)
            assertEquals(1, first.ok)
            assertEquals(0, first.failed)
            assertEquals(1, first.updated)
            assertEquals(0, first.notModified)
            val second = manager.updateAllDetailed(autoOnly = false)
            assertEquals(1, second.ok)
            assertEquals(0, second.failed)
            assertEquals(0, second.updated)
            assertEquals(1, second.notModified)
        }
    }
}
