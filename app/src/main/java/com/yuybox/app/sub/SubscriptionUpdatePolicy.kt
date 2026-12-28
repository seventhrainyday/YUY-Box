package com.yuybox.app.sub

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.UpdatePath

/** 订阅更新使用的本地 SOCKS/HTTP 混合入口（默认 127.0.0.1:localSocksPort）。 */
data class LocalProxyEndpoint(
    val host: String = "127.0.0.1",
    val port: Int,
    val username: String? = null,
    val password: String? = null,
) {
    val address: String get() = "$host:$port"
}

/** 经代理更新的前置解析结果：Ready 才允许发起请求，Unavailable 必须直接失败（不回退直连）。 */
sealed interface ProxyRouteResult {
    data class Ready(val endpoint: LocalProxyEndpoint) : ProxyRouteResult
    data class Unavailable(val reason: String) : ProxyRouteResult
}

/**
 * 订阅更新路径策略（纯 JVM，无 Android 依赖，便于单测）：
 * - 单个订阅的 [Subscription.updateViaProxy] 为 true/false 时覆盖全局；
 * - 为 null 时跟随 [AppSettings.subscriptionUpdateViaProxy]；
 * - 选择经代理时必须已开启本地入站且当前已连接，否则明确报错，绝不悄悄回退直连。
 */
object SubscriptionUpdatePolicy {
    const val OLD_PROFILES_KEPT_ZH = "旧节点已保留"
    const val OLD_PROFILES_KEPT_EN = "Old profiles kept"

    fun pathFor(subscription: Subscription, settings: AppSettings): UpdatePath =
        when (subscription.updateViaProxy) {
            true -> UpdatePath.PROXY
            false -> UpdatePath.DIRECT
            null -> if (settings.subscriptionUpdateViaProxy) UpdatePath.PROXY else UpdatePath.DIRECT
        }

    fun proxyEndpoint(settings: AppSettings, connected: Boolean): ProxyRouteResult {
        if (!settings.localMixedEnabled) {
            return ProxyRouteResult.Unavailable(
                "已选择经代理更新，但本地 SOCKS/HTTP 入站未开启；请先在设置中开启本地入站并连接（不绕过，旧节点已保留）",
            )
        }
        val port = settings.localSocksPort
        if (port !in 1..65535) {
            return ProxyRouteResult.Unavailable(
                "经代理更新失败：本地入站端口设置无效（$port）；请在设置中修正端口（旧节点已保留）",
            )
        }
        if (!connected) {
            return ProxyRouteResult.Unavailable(
                "已选择经代理更新，但当前未连接代理，本地入口 127.0.0.1:$port 尚未就绪；请先连接后再更新（不绕过，旧节点已保留）",
            )
        }
        val useAuth = settings.lanShareEnabled && settings.lanUsername.isNotBlank()
        return ProxyRouteResult.Ready(
            LocalProxyEndpoint(
                host = "127.0.0.1",
                port = port,
                username = if (useAuth) settings.lanUsername else null,
                password = if (useAuth) settings.lanPassword.takeIf { it.isNotBlank() } else null,
            ),
        )
    }

    /** 日志里的路径标注：始终带 direct/proxy 与代理入口地址，便于核对实际流量路径。 */
    fun logPath(path: UpdatePath, endpoint: LocalProxyEndpoint? = null): String = when (path) {
        UpdatePath.DIRECT -> "route=direct endpoint=direct"
        UpdatePath.PROXY -> "route=proxy endpoint=${endpoint?.address ?: "unavailable"}"
    }

    fun routeLabel(path: UpdatePath, isChinese: Boolean = true): String = when (path) {
        UpdatePath.DIRECT -> if (isChinese) "直连 (direct)" else "Direct (direct)"
        UpdatePath.PROXY -> if (isChinese) "经代理 (proxy)" else "Via proxy (proxy)"
    }

    /** 网络层失败文案：明确写出实际路径（direct 或 proxy + 本地入口地址）与旧节点保留。 */
    fun transportFailureMessage(
        path: UpdatePath,
        endpoint: LocalProxyEndpoint?,
        detail: String,
    ): String = when (path) {
        UpdatePath.DIRECT -> "直连 (direct) 请求失败：${redactSecrets(detail)}（$OLD_PROFILES_KEPT_ZH）"
        UpdatePath.PROXY -> "经代理 (proxy) 请求失败（仍受本地代理规则/路由影响；${endpoint?.address ?: "本地入口未就绪"}）：${redactSecrets(detail)}（$OLD_PROFILES_KEPT_ZH）"
    }

    /**
     * 1.0.15 #1（含 1.0.14 #8）：失败原因/通知/日志不得包含订阅 URL 的 token、userinfo
     * 或 Authorization / Bearer / Basic 凭据。
     * - 先整段脱敏 `Authorization[:=] (Bearer|Basic) <token>` 或 Authorization 整值
     *   （必须先于独立 Bearer/Basic，否则只剩 `Authorization=<redacted>` + 裸 token）；
     * - 再脱敏独立的 Bearer / Basic 令牌；
     * - URL 只保留 `scheme://host[:port]`：http(s) 与 vless://uuid@host:443?... 等非 http scheme
     *   一律去掉 userinfo、路径、query 与 fragment；
     * - token/key/secret/password/auth/uuid 等参数值脱敏。
     */
    fun redactSecrets(text: String): String {
        if (text.isBlank()) return text
        // 1) Authorization / Proxy-Authorization 整值（含 `Authorization: Bearer <token>` / `Basic <token>`）。
        var out = Regex("""(?i)\b((?:proxy-)?authorization)\s*[:=]\s*(?:(?:bearer|basic)\s+)?[^\s,;]+""").replace(text) { m ->
            m.groupValues[1] + "=<redacted>"
        }
        // 2) 独立 Bearer 令牌（不在 Authorization 头里的裸形式）。
        out = Regex("""(?i)\b(bearer)\s+[A-Za-z0-9._~+/=-]{4,}""").replace(out) { m ->
            m.groupValues[1] + " <redacted>"
        }
        // 2b) 独立 Basic 令牌（base64 形态才脱敏，避免误伤 "Basic authentication" 这类普通文本）。
        out = Regex("""\b(Basic)\s+([A-Za-z0-9._~+/=-]{8,})""").replace(out) { m ->
            val token = m.groupValues[2]
            val looksLikeToken = token.any { it.isDigit() || it == '+' || it == '/' || it == '=' } ||
                (token.any { it.isUpperCase() } && token.any { it.isLowerCase() })
            if (looksLikeToken) m.groupValues[1] + " <redacted>" else m.value
        }
        // 3) URL：只保留 scheme://host（非 http(s) 的 vless://uuid@host:443?... 同样去掉 userinfo/路径/query/fragment）。
        out = Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)(?:[^/@\s]+@)?([^/\s?#]+)(?:[/?#][^\s]*)?""").replace(out) { m ->
            m.groupValues[1] + m.groupValues[2]
        }
        // 4) 常见凭据/令牌参数（token/key/secret/password/passwd/auth/uuid 等）。
        out = Regex("""(?i)\b(token|key|secret|password|passwd|auth|uuid|access_token|apikey|api_key)=([^&\s]+)""").replace(out) { m ->
            m.groupValues[1] + "=<redacted>"
        }
        return out.take(400)
    }

    /** 保留旧节点的失败订阅副本（只写本次尝试信息，绝不改写节点列表）。 */
    fun failedSubscription(
        subscription: Subscription,
        reason: String,
        path: UpdatePath,
        now: Long,
    ): Subscription = subscription.copy(
        lastAttemptAt = now,
        lastError = reason,
        lastPath = path,
    )
}

/** 订阅更新失败通知回调：由 Android 层实现；JVM 单测可注入 fake 校验调用。 */
fun interface SubscriptionUpdateFailureNotifier {
    fun notifyFailure(
        subscriptionId: String,
        subscriptionName: String,
        reason: String,
        path: UpdatePath,
        attemptedAt: Long,
    )
}
