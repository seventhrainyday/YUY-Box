package com.yuybox.app.sub

import com.yuybox.core.link.ParseError
import com.yuybox.core.link.SubscriptionParser
import com.yuybox.core.link.SubscriptionUserInfo
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionRefreshPolicy
import com.yuybox.core.model.UpdatePath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

sealed interface SubscriptionUpdateResult {
    data class Updated(
        val count: Int,
        val warnings: List<ParseError>,
        val format: String,
        /** 1.0.16 第八轮：本次刷新写入订阅 lastError 的引用清理/迁移 warning（无则 null），供 UI 弹窗展示。 */
        val warning: String? = null,
    ) : SubscriptionUpdateResult
    data object NotModified : SubscriptionUpdateResult
    data class Failed(val message: String) : SubscriptionUpdateResult
}

/** 订阅更新所需的存储能力；[com.yuybox.app.data.YuyRepository] 提供生产实现，JVM 单测可注入内存 fake。 */
interface SubscriptionUpdateStore {
    suspend fun snapshotSubscriptions(): List<Subscription>
    suspend fun updateSubscription(subscription: Subscription)
    /** Must replay a prior committed Room outbox before accepting a fresh response, including 304. */
    suspend fun replayPendingLocalSync(subscriptionId: String) {}

    /** 生产实现必须把版本检查、节点替换、元数据写入放在同一个事务。默认用于串行内存测试。 */
    suspend fun commitRefresh(
        expected: Subscription,
        profiles: List<ProxyProfile>?,
        now: Long,
        metadata: (List<String>) -> Subscription,
    ): Boolean {
        val current = snapshotSubscriptions().firstOrNull { it.id == expected.id }
        if (!SubscriptionRefreshPolicy.UpdateToken.of(expected).matches(current)) return false
        if (profiles != null) replaceSubscriptionProfiles(expected.id, profiles, now)
        updateSubscription(metadata(if (profiles == null) emptyList() else lastReferenceReportFor(expected.id)))
        return true
    }
    suspend fun replaceSubscriptionProfiles(
        subscriptionId: String,
        profiles: List<ProxyProfile>,
        now: Long = System.currentTimeMillis(),
    ): List<ProxyProfile>

    /** 该订阅当前已落库节点数（用于数量骤降阈值与「304 但本地缺失」检测）；未知返回 -1。 */
    suspend fun countProfiles(subscriptionId: String): Int = -1

    /** 最近一次 replaceSubscriptionProfiles 事务内做引用清理的报告（节点消失时改指/移除的说明）。 */
    suspend fun lastReferenceReport(): List<String> = emptyList()

    /**
     * 1.0.16 第八轮：指定订阅最近一次刷新产出的 warning（引用清理 + 迁移/服务端身份/歧义提示）。
     * 默认退回全局报告；YuyRepository 按 subscriptionId 独立保存，多个订阅互不覆盖。
     */
    suspend fun lastReferenceReportFor(subscriptionId: String): List<String> =
        lastReferenceReport()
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
    private val successNotifier: (String) -> Unit = {},
    private val warningNotifier: (String, String, String, UpdatePath) -> Unit = { _, _, _, _ -> },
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
                .header("User-Agent", "YUY-Box/1.0 (Android; sing-box 1.14.12)")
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
                // 重定向降级拦截：原始地址 https 却最终落到 http（明文）→ 拒绝，不把订阅凭据降级传输。
                val finalUrl = response.request.url.toString()
                if (SubscriptionRefreshPolicy.isRedirectDowngrade(url, finalUrl)) {
                    return FetchOutcome(
                        error = "订阅发生 HTTPS→HTTP 重定向降级（${SubscriptionUpdatePolicy.redactSecrets(finalUrl)}），已拒绝并保留旧节点",
                        path = path,
                        endpoint = endpoint,
                    )
                }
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
                // 响应体大小上限：先看 Content-Length，再按 8 KiB 分块有界读取（超过 8 MiB 立即中止）。
                SubscriptionRefreshPolicy.declaredSizeError(response.body?.contentLength())?.let { tooLarge ->
                    return FetchOutcome(error = "$tooLarge", path = path, endpoint = endpoint)
                }
                val byteOut = java.io.ByteArrayOutputStream()
                val stream = response.body?.byteStream()
                var tooLarge: String? = null
                if (stream != null) {
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = stream.read(buf)
                        if (n == -1) break
                        byteOut.write(buf, 0, n)
                        if (byteOut.size().toLong() > SubscriptionRefreshPolicy.MAX_RESPONSE_BYTES) {
                            tooLarge = SubscriptionRefreshPolicy.readSizeError(byteOut.size().toLong())
                            break
                        }
                    }
                }
                if (tooLarge != null) {
                    return FetchOutcome(error = tooLarge, path = path, endpoint = endpoint)
                }
                val body = String(byteOut.toByteArray(), Charsets.UTF_8)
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

    private val updateLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(subscriptionId: String): Mutex = updateLocks.computeIfAbsent(subscriptionId) { Mutex() }

    /** 更新单个订阅：同一订阅串行（每订阅锁）+ fetch 前后版本校验，防并发更新互相覆盖/复活旧节点。 */
    suspend fun update(subscriptionId: String): SubscriptionUpdateResult = withContext(Dispatchers.IO) {
        lockFor(subscriptionId).withLock { updateLocked(subscriptionId) }
    }

    private suspend fun updateLocked(subscriptionId: String): SubscriptionUpdateResult {
        try {
            repository.replayPendingLocalSync(subscriptionId)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val message = "已写入节点的本地同步仍未完成，已保留待恢复记录；请恢复存储后重试"
            logger("WARN", "[SUB] pending committed synchronization failed: ${failure.javaClass.simpleName}")
            try {
                val pendingSubscription = repository.snapshotSubscriptions().firstOrNull { it.id == subscriptionId }
                if (pendingSubscription != null) {
                    val warningCommitted = repository.commitRefresh(pendingSubscription, null, System.currentTimeMillis()) {
                        pendingSubscription.copy(lastError = message)
                    }
                    if (warningCommitted && SubscriptionUpdateNotificationPolicy.shouldNotify(settingsProvider())) {
                        warningNotifier(subscriptionId, pendingSubscription.name, message, pendingSubscription.lastPath ?: UpdatePath.DIRECT)
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (warningFailure: Exception) {
                logger("WARN", "[SUB] pending synchronization warning delivery failed: ${warningFailure.javaClass.simpleName}")
            }
            return SubscriptionUpdateResult.Failed(message)
        }
        val sub = repository.snapshotSubscriptions().firstOrNull { it.id == subscriptionId }
            ?: return SubscriptionUpdateResult.Failed("订阅不存在")
        if (!sub.enabled) return SubscriptionUpdateResult.Failed("订阅已禁用")
        val token = SubscriptionRefreshPolicy.UpdateToken.of(sub)
        val settings = settingsProvider()
        val now = System.currentTimeMillis()
        var outcome = fetch(sub, settings)
        val path = outcome.path
        val pathLog = SubscriptionUpdatePolicy.logPath(path, outcome.endpoint)

        // 版本校验：fetch 期间订阅被用户改 URL / 其他任务完成更新 → 放弃本次结果（不覆盖、不复活旧节点）。
        fun discarded(): SubscriptionUpdateResult.Failed {
            val msg = "订阅在更新期间被修改或删除，已放弃本次结果"
            logger("WARN", "[SUB] subscription ${sub.name} update discarded: concurrent change detected $pathLog")
            return SubscriptionUpdateResult.Failed(msg)
        }
        if (!token.matches(repository.snapshotSubscriptions().firstOrNull { it.id == subscriptionId })) return discarded()

        suspend fun saveFailure(message: String): Boolean = try {
            repository.commitRefresh(sub, null, now) { SubscriptionUpdatePolicy.failedSubscription(sub, message, path, now) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logger("ERROR", "[SUB] subscription ${sub.name} failure metadata write failed: ${e.javaClass.simpleName}")
            true // 仍需展示原始失败原因；仅版本冲突时丢弃过期通知。
        }

        // 304 不能掩盖本地节点缺失（例如节点被删/事务回滚后只剩 etag）：去掉条件头重新拉取一次。
        if (outcome.notModified && repository.countProfiles(subscriptionId) == 0) {
            logger("WARN", "[SUB] subscription ${sub.name} returned 304 but local profiles are missing; retrying without conditional headers")
            val retry = fetch(sub.copy(etag = null, lastModified = null), settings)
            outcome = if (retry.notModified) {
                FetchOutcome(
                    error = "服务器返回 304，但本地没有该订阅的节点（可能已被删除）；已清除条件缓存，请稍后重试或重新添加订阅（旧节点已保留）",
                    path = retry.path,
                    endpoint = retry.endpoint,
                )
            } else {
                retry
            }
        }
        val outcomeError = outcome.error?.let { SubscriptionUpdatePolicy.redactSecrets(it) }
        if (outcomeError != null) {
            // 失败只写订阅元数据（lastAttemptAt/lastError/lastPath），旧节点原样保留。
            if (!saveFailure(outcomeError)) return discarded()
            logger("WARN", "[SUB] subscription ${sub.name} update failed: $pathLog reason=$outcomeError")
            notifyFailure(settings, sub, outcomeError, path, now)
            return SubscriptionUpdateResult.Failed(outcomeError)
        }
        if (outcome.notModified) {
            val committed = repository.commitRefresh(sub, null, now) {
                sub.copy(
                    lastAttemptAt = now,
                    lastError = null,
                    lastPath = path,
                    info = outcome.info ?: sub.info,
                    etag = outcome.etag,
                    lastModified = outcome.lastModified,
                )
            }
            if (!committed) return discarded()
            runCatching { successNotifier(subscriptionId) }.onFailure { logger("WARN", "[SUB] notification cleanup failed: ${it.javaClass.simpleName}") }
            logger("INFO", "[SUB] subscription ${sub.name} not modified (304): $pathLog")
            return SubscriptionUpdateResult.NotModified
        }

        // 解析数量骤降阈值：旧节点 >= 4 且新数量 <= 旧/4 时拒绝全量替换（例如订阅返回错误页/被截断）。
        val oldCount = repository.countProfiles(subscriptionId)
        if (oldCount > 0 && SubscriptionRefreshPolicy.shouldRejectCountDrop(oldCount, outcome.profiles.size)) {
            val msg = SubscriptionRefreshPolicy.countDropMessage(oldCount, outcome.profiles.size)
            logger("WARN", "[SUB] subscription ${sub.name} update rejected: $msg $pathLog")
            if (!saveFailure(msg)) return discarded()
            notifyFailure(settings, sub, msg, path, now)
            return SubscriptionUpdateResult.Failed(msg)
        }

        return try {
            // replaceSubscriptionProfiles 内部已把 CHAIN 组 members、规则 profile:<old>、选中节点
            // 以及其他节点的 detour 引用重映射到新的确定性 id（selectedProfileId 为链组 id 时保持不变），
            // 并把 NodeTrafficStore 里旧 profileId 的累计流量迁移到新 id（旧键删除、目标键合并）。
            var refreshWarning: String? = null
            var referenceFixes = 0
            val committed = repository.commitRefresh(sub, outcome.profiles, now) { reports ->
                referenceFixes = reports.size
                refreshWarning = reports.takeIf { it.isNotEmpty() }?.joinToString("；")
                val warning = refreshWarning ?: outcome.errors.firstOrNull()?.let { first ->
                    "有 ${outcome.errors.size} 条节点解析失败，已导入其余 ${outcome.profiles.size} 条（第 ${first.line} 行：${first.message}）"
                }
                sub.copy(
                    lastUpdatedAt = now,
                    lastAttemptAt = now,
                    lastError = warning,
                    lastPath = path,
                    info = outcome.info ?: sub.info,
                    etag = outcome.etag,
                    lastModified = outcome.lastModified,
                    format = outcome.format,
                )
            }
            if (!committed) return discarded()
            runCatching { successNotifier(subscriptionId) }.onFailure { logger("WARN", "[SUB] notification cleanup failed: ${it.javaClass.simpleName}") }
            val warning = refreshWarning ?: outcome.errors.firstOrNull()?.let { first ->
                "有 ${outcome.errors.size} 条节点解析失败，已导入其余 ${outcome.profiles.size} 条（第 ${first.line} 行：${first.message}）"
            }
            if (warning != null && SubscriptionUpdateNotificationPolicy.shouldNotify(settings)) {
                runCatching { warningNotifier(sub.id, sub.name, SubscriptionUpdatePolicy.redactSecrets(warning), path) }
                    .onFailure { logger("WARN", "[SUB] warning notification failed: ${it.javaClass.simpleName}") }
            }
            logger(
                "INFO",
                "[SUB] subscription ${sub.name} updated: ${outcome.profiles.size} nodes, ${outcome.errors.size} errors, format=${outcome.format}, $pathLog" +
                    if (referenceFixes == 0) "" else ", referenceFixes=$referenceFixes",
            )
            SubscriptionUpdateResult.Updated(outcome.profiles.size, outcome.errors, outcome.format, refreshWarning)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: SubscriptionPostCommitException) {
            // The transaction has committed. Reporting “old profiles kept” here would be false.
            // Surface a persistent warning and let the normal reload path validate the new state.
            val warning = "节点已写入，但选中项或流量记录的本地同步未完成；请核对当前节点，必要时重新选择后连接"
            logger("WARN", "[SUB] subscription ${sub.name} committed; follow-up synchronization incomplete: ${e.cause?.javaClass?.simpleName}")
            try {
                repository.commitRefresh(e.committedSubscription, null, now) { _ ->
                    e.committedSubscription.copy(lastError = listOfNotNull(e.committedSubscription.lastError, warning).joinToString("；"))
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (metadataFailure: Exception) {
                logger("ERROR", "[SUB] committed-update warning metadata write failed: ${metadataFailure.javaClass.simpleName}")
            }
            runCatching { successNotifier(subscriptionId) }
                .onFailure { logger("WARN", "[SUB] notification cleanup failed: ${it.javaClass.simpleName}") }
            if (SubscriptionUpdateNotificationPolicy.shouldNotify(settings)) {
                runCatching { warningNotifier(sub.id, sub.name, warning, path) }
                    .onFailure { logger("WARN", "[SUB] warning notification failed: ${it.javaClass.simpleName}") }
            }
            SubscriptionUpdateResult.Updated(outcome.profiles.size, outcome.errors, outcome.format, warning)
        } catch (t: Throwable) {
            val msg = "写入节点失败：${SubscriptionUpdatePolicy.redactSecrets(t.message ?: t.javaClass.simpleName)}（旧节点已保留）"
            logger("ERROR", "[SUB] subscription ${sub.name} update transaction failed: $pathLog error=${t.javaClass.simpleName}")
            if (!saveFailure(msg)) return discarded()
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
    suspend fun updateAll(autoOnly: Boolean = true): Pair<Int, Int> =
        updateAllDetailed(autoOnly).let { it.ok to it.failed }

    /**
     * 同上，但区分「实际更新了节点（Updated）」与「304 未变化（NotModified）」。
     * 后台任务用 [updated] 判断数据是否真的变化：只有变化才触发会话 reload（无连接只落盘）。
     */
    suspend fun updateAllDetailed(autoOnly: Boolean = true): UpdateAllSummary {
        // WorkManager 任务可能在取消前已启动；在实际请求前复查持久化的全局开关。
        if (autoOnly && !settingsProvider().subscriptionAutoUpdate) return UpdateAllSummary(0, 0, 0, 0)
        val subs = repository.snapshotSubscriptions().filter {
            it.enabled && (!autoOnly || it.autoUpdate)
        }
        var ok = 0
        var failed = 0
        var updated = 0
        var notModified = 0
        for (sub in subs) {
            when (update(sub.id)) {
                is SubscriptionUpdateResult.Updated -> {
                    ok++
                    updated++
                }
                SubscriptionUpdateResult.NotModified -> {
                    ok++
                    notModified++
                }
                is SubscriptionUpdateResult.Failed -> failed++
            }
        }
        return UpdateAllSummary(ok = ok, failed = failed, updated = updated, notModified = notModified)
    }

}

/** [SubscriptionManager.updateAllDetailed] 的结果（ok 含 304 未变化）。 */
data class UpdateAllSummary(
    val ok: Int,
    val failed: Int,
    val updated: Int,
    val notModified: Int,
)
