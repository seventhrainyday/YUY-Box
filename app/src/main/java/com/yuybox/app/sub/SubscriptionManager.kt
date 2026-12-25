package com.yuybox.app.sub

import android.util.Log
import com.yuybox.app.data.SettingsRepository
import com.yuybox.app.data.YuyRepository
import com.yuybox.core.link.ParseError
import com.yuybox.core.link.SubscriptionParser
import com.yuybox.core.link.SubscriptionUserInfo
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import java.util.concurrent.TimeUnit

sealed interface SubscriptionUpdateResult {
    data class Updated(val count: Int, val warnings: List<ParseError>, val format: String) : SubscriptionUpdateResult
    data object NotModified : SubscriptionUpdateResult
    data class Failed(val message: String) : SubscriptionUpdateResult
}

/**
 * 订阅拉取与更新。核心保证：
 * - 更新失败（网络/HTTP/解析）只写 lastError，**不删除或覆盖旧节点**；
 * - 替换节点在数据库事务中完成，只动该订阅名下的节点，手动节点不受影响；
 * - 解析出错逐条记录，带行号/原因，不静默丢节点。
 */
class SubscriptionManager(
    private val repository: YuyRepository,
    private val settingsRepository: SettingsRepository,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build(),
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
    )

    private fun fetch(subscription: Subscription): FetchOutcome {
        val url = subscription.url.trim()
        if (!(url.startsWith("http://") || url.startsWith("https://"))) {
            return FetchOutcome(error = "订阅地址必须以 http:// 或 https:// 开头")
        }
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", "YUY-Box/1.0 (Android; sing-box 1.14.11)")
            .header("Accept", "*/*")
        subscription.etag?.takeIf { it.isNotBlank() }?.let { builder.header("If-None-Match", it) }
        subscription.lastModified?.takeIf { it.isNotBlank() }?.let { builder.header("If-Modified-Since", it) }
        return try {
            http.newCall(builder.build()).execute().use { response ->
                val etag = response.header("ETag")
                val lastModified = response.header("Last-Modified")
                val info = SubscriptionUserInfo.parse(response.header("subscription-userinfo"))
                if (response.code == 304) {
                    return FetchOutcome(
                        notModified = true,
                        info = info,
                        etag = etag ?: subscription.etag,
                        lastModified = lastModified ?: subscription.lastModified,
                    )
                }
                if (!response.isSuccessful) {
                    return FetchOutcome(error = "服务器返回 HTTP ${response.code}（旧节点已保留）")
                }
                val body = (response.body?.string() ?: "")
                if (body.isBlank()) return FetchOutcome(error = "订阅内容为空（旧节点已保留）")
                val parsed = SubscriptionParser.parse(body)
                if (parsed.profiles.isEmpty()) {
                    val detail = parsed.errors.firstOrNull()?.let { "第 ${it.line} 行：${it.message}" } ?: "未发现可用节点"
                    return FetchOutcome(
                        errors = parsed.errors,
                        error = "订阅解析失败：$detail（旧节点已保留）",
                        info = info,
                    )
                }
                FetchOutcome(
                    profiles = parsed.profiles,
                    errors = parsed.errors,
                    info = info,
                    etag = etag,
                    lastModified = lastModified,
                    format = parsed.format,
                )
            }
        } catch (t: Throwable) {
            val msg = t.message?.take(200)?.ifBlank { t.javaClass.simpleName } ?: t.javaClass.simpleName
            FetchOutcome(error = "网络请求失败：$msg（旧节点已保留）")
        }
    }

    suspend fun update(subscriptionId: String): SubscriptionUpdateResult = withContext(Dispatchers.IO) {
        val sub = repository.snapshotSubscriptions().firstOrNull { it.id == subscriptionId }
            ?: return@withContext SubscriptionUpdateResult.Failed("订阅不存在")
        if (!sub.enabled) return@withContext SubscriptionUpdateResult.Failed("订阅已禁用")
        val now = System.currentTimeMillis()
        val outcome = fetch(sub)
        if (outcome.error != null) {
            repository.updateSubscription(sub.copy(lastAttemptAt = now, lastError = outcome.error))
            Log.w(TAG, "subscription ${sub.id} update failed: ${outcome.error}")
            return@withContext SubscriptionUpdateResult.Failed(outcome.error)
        }
        if (outcome.notModified) {
            repository.updateSubscription(
                sub.copy(
                    lastAttemptAt = now,
                    lastError = null,
                    info = outcome.info ?: sub.info,
                    etag = outcome.etag,
                    lastModified = outcome.lastModified,
                ),
            )
            return@withContext SubscriptionUpdateResult.NotModified
        }
        try {
            val before = repository.snapshotProfiles()
            val selectedId = settingsRepository.current().selectedProfileId
            val selectedBelongedToThisSub = before.any { it.id == selectedId && it.subscriptionId == sub.id }
            repository.replaceSubscriptionProfiles(sub.id, outcome.profiles, now)
            val newIds = outcome.profiles.map { repository.deterministicSubscriptionProfileId(sub.id, it) }
            if (selectedBelongedToThisSub && selectedId !in newIds) {
                settingsRepository.update { it.copy(selectedProfileId = newIds.firstOrNull()) }
            }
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
                    info = outcome.info ?: sub.info,
                    etag = outcome.etag,
                    lastModified = outcome.lastModified,
                    format = outcome.format,
                ),
            )
            Log.i(TAG, "subscription ${sub.id} updated: ${outcome.profiles.size} nodes, ${outcome.errors.size} errors, format=${outcome.format}")
            SubscriptionUpdateResult.Updated(outcome.profiles.size, outcome.errors, outcome.format)
        } catch (t: Throwable) {
            val msg = "写入节点失败：${t.message ?: t.javaClass.simpleName}（旧节点已保留）"
            Log.e(TAG, "subscription update transaction failed", t)
            runCatching { repository.updateSubscription(sub.copy(lastAttemptAt = now, lastError = msg)) }
            SubscriptionUpdateResult.Failed(msg)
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

    companion object {
        private const val TAG = "SubscriptionManager"
    }
}
