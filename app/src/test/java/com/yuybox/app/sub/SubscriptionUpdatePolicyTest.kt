package com.yuybox.app.sub

import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.UpdatePath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 订阅更新路径/代理前置/路径标注/失败保留/旧数据兼容的纯 JVM 策略测试。 */
class SubscriptionUpdatePolicyTest {
    @Test fun proxyCannotClaimProxyPathWhileKernelIsInDirectMode() {
        val result = SubscriptionUpdatePolicy.proxyEndpoint(AppSettings(localMixedEnabled = true,
            routeMode = com.yuybox.core.model.RouteMode.DIRECT), connected = true)
        assertTrue(result is ProxyRouteResult.Unavailable)
        assertTrue((result as ProxyRouteResult.Unavailable).reason.contains("直连模式"))
    }

    private val subscription = Subscription(id = "s1", name = "Sub", url = "https://example.com/sub")

    @Test
    fun pathDefaultsToDirectAndFollowsGlobalSetting() {
        assertEquals(UpdatePath.DIRECT, SubscriptionUpdatePolicy.pathFor(subscription, AppSettings()))
        assertEquals(
            UpdatePath.PROXY,
            SubscriptionUpdatePolicy.pathFor(subscription, AppSettings(subscriptionUpdateViaProxy = true)),
        )
    }

    @Test
    fun perSubscriptionOverrideWinsOverGlobal() {
        val forceDirect = subscription.copy(updateViaProxy = false)
        assertEquals(
            UpdatePath.DIRECT,
            SubscriptionUpdatePolicy.pathFor(forceDirect, AppSettings(subscriptionUpdateViaProxy = true)),
        )
        val forceProxy = subscription.copy(updateViaProxy = true)
        assertEquals(
            UpdatePath.PROXY,
            SubscriptionUpdatePolicy.pathFor(forceProxy, AppSettings(subscriptionUpdateViaProxy = false)),
        )
    }

    @Test
    fun proxyRequiresLocalInboundEnabled() {
        val result = SubscriptionUpdatePolicy.proxyEndpoint(
            AppSettings(localMixedEnabled = false, localSocksPort = 2080),
            connected = true,
        )
        assertTrue(result is ProxyRouteResult.Unavailable)
        val reason = (result as ProxyRouteResult.Unavailable).reason
        assertTrue(reason.contains("本地 SOCKS/HTTP 入站未开启"))
        assertTrue(reason.contains("旧节点已保留"))
    }

    @Test
    fun proxyRequiresActiveConnection() {
        val result = SubscriptionUpdatePolicy.proxyEndpoint(
            AppSettings(localMixedEnabled = true, localSocksPort = 2080),
            connected = false,
        )
        assertTrue(result is ProxyRouteResult.Unavailable)
        val reason = (result as ProxyRouteResult.Unavailable).reason
        assertTrue(reason.contains("未连接"))
        assertTrue(reason.contains("127.0.0.1:2080"))
        assertTrue(reason.contains("旧节点已保留"))
    }

    @Test
    fun proxyRejectsInvalidPort() {
        val result = SubscriptionUpdatePolicy.proxyEndpoint(
            AppSettings(localMixedEnabled = true, localSocksPort = 0),
            connected = true,
        )
        assertTrue(result is ProxyRouteResult.Unavailable)
        assertTrue((result as ProxyRouteResult.Unavailable).reason.contains("端口设置无效"))
    }

    @Test
    fun proxyReturnsLoopbackEndpointAndOptionalLanAuth() {
        val ready = SubscriptionUpdatePolicy.proxyEndpoint(
            AppSettings(
                localMixedEnabled = true,
                localSocksPort = 2081,
                lanShareEnabled = true,
                lanUsername = "u",
                lanPassword = "p",
            ),
            connected = true,
        )
        assertEquals(
            LocalProxyEndpoint(host = "127.0.0.1", port = 2081, username = "u", password = "p"),
            (ready as ProxyRouteResult.Ready).endpoint,
        )

        val noAuth = SubscriptionUpdatePolicy.proxyEndpoint(
            AppSettings(localMixedEnabled = true, localSocksPort = 2081, lanShareEnabled = false),
            connected = true,
        )
        val endpoint = (noAuth as ProxyRouteResult.Ready).endpoint
        assertEquals("127.0.0.1", endpoint.host)
        assertNull(endpoint.username)
    }

    @Test
    fun logsAndFailureMessagesLabelActualPath() {
        val endpoint = LocalProxyEndpoint(port = 2080)
        assertEquals("route=direct endpoint=direct", SubscriptionUpdatePolicy.logPath(UpdatePath.DIRECT))
        assertEquals(
            "route=proxy endpoint=127.0.0.1:2080",
            SubscriptionUpdatePolicy.logPath(UpdatePath.PROXY, endpoint),
        )
        val proxyFailure = SubscriptionUpdatePolicy.transportFailureMessage(
            UpdatePath.PROXY,
            endpoint,
            "Connection refused",
        )
        assertTrue(proxyFailure.contains("经代理 (proxy)"))
        assertTrue(proxyFailure.contains("127.0.0.1:2080"))
        assertTrue(proxyFailure.contains("旧节点已保留"))
        val directFailure = SubscriptionUpdatePolicy.transportFailureMessage(UpdatePath.DIRECT, null, "timeout")
        assertTrue(directFailure.contains("直连 (direct)"))
        assertTrue(directFailure.contains("旧节点已保留"))
    }

    @Test
    fun failedSubscriptionOnlyTouchesAttemptMetadata() {
        val original = subscription.copy(
            url = "https://example.com/keep",
            autoUpdate = true,
            intervalHours = 12,
            updateViaProxy = true,
            lastUpdatedAt = 123L,
            lastError = null,
        )
        val failed = SubscriptionUpdatePolicy.failedSubscription(
            original,
            reason = "服务器返回 HTTP 500（旧节点已保留）",
            path = UpdatePath.PROXY,
            now = 999L,
        )
        assertEquals(original.id, failed.id)
        assertEquals(original.url, failed.url)
        assertEquals(original.autoUpdate, failed.autoUpdate)
        assertEquals(original.intervalHours, failed.intervalHours)
        assertEquals(original.updateViaProxy, failed.updateViaProxy)
        assertEquals(123L, failed.lastUpdatedAt)
        assertEquals(999L, failed.lastAttemptAt)
        assertEquals(UpdatePath.PROXY, failed.lastPath)
        assertEquals("服务器返回 HTTP 500（旧节点已保留）", failed.lastError)
    }

    @Test
    fun legacySubscriptionAndSettingsJsonStillDecode() {
        val legacySubscription = """{"id":"s1","name":"Legacy","url":"https://example.com/sub"}"""
        val decodedSub = AppJson.decodeFromString(Subscription.serializer(), legacySubscription)
        assertNull(decodedSub.updateViaProxy)
        assertNull(decodedSub.lastPath)

        val legacySettings = """{"themeMode":"SYSTEM"}"""
        val decodedSettings = AppJson.decodeFromString(AppSettings.serializer(), legacySettings)
        assertFalse(decodedSettings.subscriptionUpdateViaProxy)

        val encodedSub = AppJson.encodeToString(
            Subscription.serializer(),
            decodedSub.copy(updateViaProxy = true, lastPath = UpdatePath.PROXY),
        )
        val redecoded = AppJson.decodeFromString(Subscription.serializer(), encodedSub)
        assertEquals(true, redecoded.updateViaProxy)
        assertEquals(UpdatePath.PROXY, redecoded.lastPath)
        assertTrue(encodedSub.contains("\"lastPath\":\"proxy\""))

        val encodedSettings = AppJson.encodeToString(
            AppSettings.serializer(),
            decodedSettings.copy(subscriptionUpdateViaProxy = true),
        )
        assertTrue(AppJson.decodeFromString(AppSettings.serializer(), encodedSettings).subscriptionUpdateViaProxy)
    }

    @Test
    fun redactSecretsDropsPathTokensQueryAuthAndBearer() {
        val raw = "failed https://sub.example.com/abcdef0123456789token/link?token=SECRET123&x=1 " +
            "Authorization: Bearer abc.def.ghi uuid=11111111-2222-3333-4444-555555555555 auth=zzz"
        val safe = SubscriptionUpdatePolicy.redactSecrets(raw)
        assertTrue(safe.contains("https://[REDACTED]"))
        assertFalse(safe.contains("sub.example.com"))
        assertTrue("路径段 token 不应泄漏: $safe", !safe.contains("abcdef0123456789token"))
        assertTrue("query token 不应泄漏: $safe", !safe.contains("SECRET123"))
        assertTrue("query 整体应被丢弃: $safe", !safe.contains("x=1"))
        assertTrue("Bearer 值不应泄漏: $safe", !safe.contains("abc.def.ghi"))
        assertTrue(safe.contains("Authorization: ***"))
        assertTrue("Bearer 关键字不应残留: $safe", !safe.contains("Bearer"))
        assertTrue("uuid 不应泄漏: $safe", !safe.contains("11111111-2222"))
        assertTrue("auth 参数值不应泄漏: $safe", !safe.contains("auth=zzz"))
        val userinfo = SubscriptionUpdatePolicy.redactSecrets("https://user:pass@host.example/p/token123")
        assertEquals("https://[REDACTED]", userinfo)
        assertTrue(!userinfo.contains("pass") && !userinfo.contains("token123"))
    }

    @Test
    fun redactSecretsDropsWholeAuthorizationValueBeforeBareBearer() {
        val bearer = SubscriptionUpdatePolicy.redactSecrets(
            "GET https://sub.example.com/sub failed: Authorization: Bearer abc.def.ghi",
        )
        assertTrue(bearer.contains("Authorization: ***"))
        assertTrue("Bearer token 不应残留: $bearer", !bearer.contains("abc.def.ghi"))
        assertTrue("Bearer 关键字不应残留: $bearer", !bearer.contains("Bearer"))

        val basic = SubscriptionUpdatePolicy.redactSecrets("Proxy-Authorization: Basic dXNlcjpwYXNz extra=1")
        assertEquals("Proxy-Authorization: ***", basic)
        assertTrue("Basic token 不应残留: $basic", !basic.contains("dXNlcjpwYXNz"))

        val equalsForm = SubscriptionUpdatePolicy.redactSecrets("authorization=Bearer abcdef012345")
        assertTrue(!equalsForm.contains("abcdef012345"))
        assertTrue(!equalsForm.contains("Bearer"))
    }

    @Test
    fun redactSecretsDropsBareBearerAndBasicTokens() {
        val bearer = SubscriptionUpdatePolicy.redactSecrets(
            "token rejected: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig",
        )
        assertTrue(bearer.contains("Bearer ***"))
        assertTrue("裸 Bearer token 不应泄漏: $bearer", !bearer.contains("eyJhbGciOiJIUzI1NiJ9"))

        val basic = SubscriptionUpdatePolicy.redactSecrets("gateway rejected Basic dXNlcjpwYXNz")
        assertTrue(basic.contains("Basic ***"))
        assertTrue("裸 Basic token 不应泄漏: $basic", !basic.contains("dXNlcjpwYXNz"))
    }

    @Test
    fun redactSecretsHandlesNonHttpSchemeUrlUserinfoAndQuery() {
        val raw = "subscribe failed: vless://11111111-2222-3333-4444-555555555555@node.example.com:443" +
            "?security=reality&pbk=PUBKEY123456&token=SECRET123#NodeName"
        val safe = SubscriptionUpdatePolicy.redactSecrets(raw)
        assertTrue(safe.contains("vless://[REDACTED]"))
        assertFalse(safe.contains("node.example.com"))
        assertTrue("userinfo uuid 不应泄漏: $safe", !safe.contains("11111111-2222"))
        assertTrue("query 参数不应泄漏: $safe", !safe.contains("PUBKEY123456"))
        assertTrue("query token 不应泄漏: $safe", !safe.contains("SECRET123"))
        assertTrue("fragment 不应泄漏: $safe", !safe.contains("#NodeName"))
        assertTrue(safe.contains("subscribe failed"))
    }

    @Test
    fun redactBeforeTruncationAndPersistence() {
        val raw = "naive://demo@example.org Basic YTpi\n" + "ok ".repeat(120) + "Q".repeat(43) + " end".repeat(10)
        val safe = SubscriptionUpdatePolicy.redactSecrets(raw)
        assertEquals(LogRedactor.redact(raw).take(400), safe)
        assertFalse(safe.contains("example.org") || safe.contains("YTpi") || safe.contains("QQ"))
        assertEquals(safe, SubscriptionUpdatePolicy.failedSubscription(subscription, raw, UpdatePath.DIRECT, 1L).lastError)
    }

    @Test
    fun redactSecretsLeavesOrdinaryTextUnchanged() {
        val plain = "Connection refused: timeout after 5000ms (basic check failed)"
        assertEquals(plain, SubscriptionUpdatePolicy.redactSecrets(plain))
        val plainBasic = "Basic check failed: retry later"
        assertEquals(plainBasic, SubscriptionUpdatePolicy.redactSecrets(plainBasic))
        val plain2 = "HTTP 407 Proxy Authentication Required: Basic authentication needed"
        assertEquals(plain2, SubscriptionUpdatePolicy.redactSecrets(plain2))
    }
}
