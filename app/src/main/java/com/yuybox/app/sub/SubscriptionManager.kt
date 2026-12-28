package com.yuybox.app.sub

import com.yuybox.core.link.ParseError
import com.yuybox.core.link.SubscriptionParser
import com.yuybox.core.link.SubscriptionUserInfo
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.UpdatePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID

sealed interface SubscriptionUpdateResult {
    data class Updated(val count: Int, val warnings: List<ParseError>, val format: String) : SubscriptionUpdateResult
    data object NotModified : SubscriptionUpdateResult
    data class Failed(val message: String) : SubscriptionUpdateResult
}

/** 订阅更新所需的存储能力；[com.yuybox.app.data.YuyRepository] 提供生产实现，JVM 单测可注入内存 fake。 */
interface SubscriptionUpdateStore {
    suspend fun snapshotSubscriptions(): List<Subscription>
    suspend fun updateSubscription(subscription: Subscription)
    suspend fun replaceSubscriptionProfiles(
        subscriptionId: String,
        profiles: List<ProxyProfile>,
        now: Long = System.currentTimeMillis(),
    ): List<ProxyProfile>
}

/**
 * 订阅拉取与更新。核心保证：
 * - 更新失败（网络/HTTP/解析/代理不可用）只写 lastError/lastPath，**不删除或覆盖旧节点**；
 * - 替换节点在数据库事务中完成，只动该订阅名下的节点，手动节点不受影响；
 * - 解析出错逐条记录，带行号/原因，不静默丢节点；
 * - 默认直连下载；订阅或全局选择「经代理更新」时，强制经当前代理的本地 SOCKS/HTTP 入站
 *   发起请求，本地入口未开启/未连接/请求失败都明确报错并保留旧数据，绝不回退直连；
 * - 每次尝试记录实际路径（direct/proxy）到日志与订阅的 lastPath，失败同时发通知。
 */
class SubscriptionManager(
    private val repository: SubscriptionUpdateStore,
    private val settingsProvider: suspend () -> AppSettings,
    private val http: OkHttpClient = SubscriptionHttpClients.direct(),
    private val proxyConnected: () -> Boolean = { false },
    private val failureNotifier: SubscriptionUpdateFailureNotifier = SubscriptionUpdateFailureNotifier { _, _, _, _, _ -> },
    private val logger: (level: String, message: String) -> Unit = { _, _ -> },
) {
    fun newSubscription(name: String, url: String): Subscription {
        val now = System.currentTimeMillis()
        return Subscription(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { deriveName(url) },
            url = url.trim(),
            createdAt = now,
        )
    }

    private fun deriveName(url: String): String {
        return runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Subscription"
    }

    private data class FetchOutcome(
        val notModified: Boolean = false,
        val profiles: List<ProxyProfile> = emptyList(),
        val errors: List<ParseError> = emptyList(),
        val info: com.yuybox.core.model.SubscriptionInfo? = null,
        val etag: String? = null,
        val lastModified: String? = null,
        val format: String = "",
        val error: String? = null,
        val path: UpdatePath = UpdatePath.DIRECT,
        val endpoint: LocalProxyEndpoint? = null,
    )

    @Volatile
    private var cachedProxyClient: Pair<LocalProxyEndpoint, OkHttpClient>? = null

    /** 同一本地入口复用 OkHttpClient，避免每次更新都新建连接池/线程。 */
    private fun proxyClient(endpoint: LocalProxyEndpoint): OkHttpClient = synchronized(this) {
        cachedProxyClient?.takeIf { it.first == endpoint }?.second
            ?: SubscriptionHttpClients.viaProxy(endpoint).also { cachedProxyClient = endpoint to it }
    }

    private fun fetch(subscription: Subscription, settings: AppSettings): FetchOutcome {
        val path = SubscriptionUpdatePolicy.pathFor(subscription, settings)
        var endpoint: LocalProxyEndpoint? = null
        val client: OkHttpClient = when (path) {
            UpdatePath.DIRECT -> http
            UpdatePath.PROXY -> when (val resolved = SubscriptionUpdatePolicy.proxyEndpoint(settings, proxyConnected())) {
                is ProxyRouteResult.Unavailable -> return FetchOutcome(error = resolved.reason, path = path)
                is ProxyRouteResult.Ready -> {
                    endpoint = resolved.endpoint
                    proxyClient(resolved.endpoint)
                }
            }
        }
        val url = subscription.url.trim()
        if (!(url.startsWith("http://") || url.startsWith("https://"))) {
            return FetchOutcome(error = "订阅地址必须以 http:// 或 https:// 开头", path = path, endpoint = endpoint)
        }
        val builder = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", "YUY-Box/1.0 (Android; sing-box 1.14.11)")
                .header("Accept", "*/*")
                .also { b ->
                    subscription.etag?.takeIf { it.isNotBlank() }?.let { b.header("If-None-Match", it) }
                    subscription.lastModified?.takeIf { it.isNotBlank() }?.let { b.header("If-Modified-Since", it) }
                }
        } catch (t: Throwable) {
            // 畸形订阅 URL（非法字符/端口/主机）此前会抛 IllegalArgumentException 使协程崩溃；
            // 这里明确失败并脱敏，不泄露含 token 的原始 URL。
            val detail = SubscriptionUpdatePolicy.redactSecrets(t.message ?: t.javaClass.simpleName)
            return FetchOutcome(error = "订阅地址无效：$detail（旧节点已保留）", path = path, endpoint = endpoint)
        }
        return try {
            client.newCall(builder.build()).execute().use { response ->
                val etag = response.header("ETag")
                val lastModified = response.header("Last-Modified")
                val info = SubscriptionUserInfo.parse(response.header("subscription-userinfo"))
                if (response.code == 304) {
                    return FetchOutcome(
                        notModified = true,
                        info = info,
                        etag = etag ?: subscription.etag,
                        lastModified = lastModified ?: subscription.lastModified,
                        path = path,
                        endpoint = endpoint,
                    )
                }
                if (!response.isSuccessful) {
                    return FetchOutcome(
                        error = "服务器返回 HTTP ${response.code}（旧节点已保留）",
                        path = path,
                        endpoint = endpoint,
                    )
                }
                val body = (response.body?.string() ?: "")
                if (body.isBlank()) {
                    return FetchOutcome(error = "订阅内容为空（旧节点已保留）", path = path, endpoint = endpoint)
                }
                val parsed = SubscriptionParser.parse(body)
                if (parsed.profiles.isEmpty()) {
                    val detail = parsed.errors.firstOrNull()?.let { "第 ${it.line} 行：${it.message}" } ?: "未发现可用节点"
                    return FetchOutcome(
                        errors = parsed.errors,
                        error = "订阅解析失败：$detail（旧节点已保留）",
                        info = info,
                        path = path,
                        endpoint = endpoint,
                    )
                }
                FetchOutcome(
                    profiles = parsed.profiles,
                    errors = parsed.errors,
                    info = info,
                    etag = etag,
                    lastModified = lastModified,
                    format = parsed.format,
                    path = path,
                    endpoint = endpoint,
                )
            }
        } catch (t: Throwable) {
            val msg = t.message?.take(200)?.ifBlank { t.javaClass.simpleName } ?: t.javaClass.simpleName
            FetchOutcome(
                error = SubscriptionUpdatePolicy.transportFailureMessage(path, endpoint, msg),
                path = path,
                endpoint = endpoint,
            )
        }
    }

    suspend fun update(subscriptionId: String): SubscriptionUpdateResult = withContext(Dispatchers.IO) {
        val sub = repository.snapshotSubscriptions().firstOrNull { it.id == subscriptionId }
            ?: return@withContext SubscriptionUpdateResult.Failed("订阅不存在")
        if (!sub.enabled) return@withContext SubscriptionUpdateResult.Failed("订阅已禁用")
        val settings = settingsProvider()
        val now = System.currentTimeMillis()
        val outcome = fetch(sub, settings)
        val path = outcome.path
        val pathLog = SubscriptionUpdatePolicy.logPath(path, outcome.endpoint)
        val outcomeError = outcome.error?.let { SubscriptionUpdatePolicy.redactSecrets(it) }
        if (outcomeError != null) {
            // 失败只写订阅元数据（lastAttemptAt/lastError/lastPath），旧节点原样保留。
            runCatching {
                repository.updateSubscription(
                    SubscriptionUpdatePolicy.failedSubscription(sub, outcomeError, path, now),
                )
            }.onFailure {
                logger("ERROR", "[SUB] subscription ${sub.name} failure metadata write failed: ${it.javaClass.simpleName}")
            }
            logger("WARN", "[SUB] subscription ${sub.name} update failed: $pathLog reason=$outcomeError")
            notifyFailure(settings, sub, outcomeError, path, now)
            return@withContext SubscriptionUpdateResult.Failed(outcomeError)
        }
        if (outcome.notModified) {
            repository.updateSubscription(
                sub.copy(
                    lastAttemptAt = now,
                    lastError = null,
                    lastPath = path,
                    info = outcome.info ?: sub.info,
                    etag = outcome.etag,
                    lastModified = outcome.lastModified,
                ),
            )
            logger("INFO", "[SUB] subscription ${sub.name} not modified (304): $pathLog")
            return@withContext SubscriptionUpdateResult.NotModified
        }
        try {
            // replaceSubscriptionProfiles 内部已把 CHAIN 组 members、规则 profile:<old>、选中节点
            // 以及其他节点的 detour 引用重映射到新的确定性 id（selectedProfileId 为链组 id 时保持不变），
            // 并把 NodeTrafficStore 里旧 profileId 的累计流量迁移到新 id（旧键删除、目标键合并）。
            repository.replaceSubscriptionProfiles(sub.id, outcome.profiles, now)
            val warning = if (outcome.errors.isEmpty()) {
                null
            } else {
                "有 ${outcome.errors.size} 条节点解析失败，已导入其余 ${outcome.profiles.size} 条（第 ${outcome.errors.first().line} 行：${outcome.errors.first().message}）"
            }
            repository.updateSubscription(
                sub.copy(
                    lastUpdatedAt = now,
                    lastAttemptAt = now,
                    lastError = warning,
                    lastPath = path,
                    info = outcome.info ?: sub.info,
                    etag = outcome.etag,
                    lastModified = outcome.lastModified,
                    format = outcome.format,
                ),
            )
            logger(
                "INFO",
                "[SUB] subscription ${sub.name} updated: ${outcome.profiles.size} nodes, ${outcome.errors.size} errors, format=${outcome.format}, $pathLog",
            )
            SubscriptionUpdateResult.Updated(outcome.profiles.size, outcome.errors, outcome.format)
        } catch (t: Throwable) {
            val msg = "写入节点失败：${SubscriptionUpdatePolicy.redactSecrets(t.message ?: t.javaClass.simpleName)}（旧节点已保留）"
            logger("ERROR", "[SUB] subscription ${sub.name} update transaction failed: $pathLog error=${t.javaClass.simpleName}")
            runCatching {
                repository.updateSubscription(
                    SubscriptionUpdatePolicy.failedSubscription(sub, msg, path, now),
                )
            }
            notifyFailure(settings, sub, msg, path, now)
            SubscriptionUpdateResult.Failed(msg)
        }
    }

    private fun notifyFailure(
        settings: AppSettings,
        subscription: Subscription,
        reason: String,
        path: UpdatePath,
        now: Long,
    ) {
        if (!SubscriptionUpdateNotificationPolicy.shouldNotify(settings)) return
        runCatching {
            failureNotifier.notifyFailure(subscription.id, subscription.name, reason, path, now)
        }.onFailure {
            logger("WARN", "[SUB] failure notification error: ${it.javaClass.simpleName}")
        }
    }

    /** 更新全部启用且自动更新的订阅，返回 (成功数, 失败数)。 */
    suspend fun updateAll(autoOnly: Boolean = true): Pair<Int, Int> {
        val subs = repository.snapshotSubscriptions().filter {
            it.enabled && (!autoOnly || it.autoUpdate)
        }
        var ok = 0
        var failed = 0
        for (sub in subs) {
            when (update(sub.id)) {
                is SubscriptionUpdateResult.Updated, SubscriptionUpdateResult.NotModified -> ok++
                is SubscriptionUpdateResult.Failed -> failed++
            }
        }
        return ok to failed
    }

}
