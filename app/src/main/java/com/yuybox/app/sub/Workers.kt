package com.yuybox.app.sub

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.logging.PersistentLog
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.RuleSets
import java.util.concurrent.TimeUnit

/** 订阅自动更新（WorkManager，最少 15 分钟；间隔来自设置）。失败只写 lastError，旧节点保留。 */
class SubscriptionUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as YuyBoxApp
        return runCatching {
            // 删除当前节点只清空选中项并通知，不把任意首项带入后台重载。
            val previousSelectedId = app.settingsRepository.current().selectedProfileId
            val previousSelectedName = previousSelectedId?.let { id ->
                app.repository.snapshotProfiles().firstOrNull { it.id == id }?.name
            }
            val summary = app.subscriptionManager.updateAllDetailed(autoOnly = true)
            SubscriptionNotifier.clearFailure(app, "worker")
            Log.i(TAG, "subscription worker done: ok=${summary.ok} failed=${summary.failed} updated=${summary.updated} notModified=${summary.notModified}")
            PersistentLog.append(
                "INFO",
                "[SUB] scheduled worker done: ok=${summary.ok} failed=${summary.failed} updated=${summary.updated} notModified=${summary.notModified}",
            )
            BackgroundUpdateReload.notifySelectionFallbackIfChanged(
                app = app,
                source = "subscription-worker",
                previousSelectedId = previousSelectedId,
                previousSelectedName = previousSelectedName,
                idMap = app.repository.lastReplaceIdMap(),
            )
            // 只有节点数据实际变化（Updated，不是 304 未变化）才触发 reload；无连接只落盘。
            if (!app.settingsRepository.current().selectedProfileId.isNullOrBlank()) {
                BackgroundUpdateReload.afterDataUpdate(app, "subscription-worker", dataChanged = summary.updated > 0)
            }
            workerResult(app, operationFailed = summary.failed > 0)
        }.getOrElse {
            val reason = "定时订阅更新异常：${it.message ?: it.javaClass.simpleName}（旧节点已保留）"
            // 1.0.16 第五轮追加审计 (d)：异常只记类名/脱敏消息，不把 Throwable 直接交给 Log.e（会打印原始 message/stack）。
            Log.e(TAG, "subscription worker error: ${LogRedactor.redactThrowable(it)}")
            PersistentLog.append("ERROR", "[SUB] scheduled worker error: $reason")
            runCatching {
                val settings = app.settingsRepository.current()
                if (SubscriptionUpdateNotificationPolicy.shouldNotify(settings)) {
                    SubscriptionNotifier.notifyWorkerError(applicationContext, reason)
                }
            }.onFailure { notifyError ->
                Log.w(TAG, LogRedactor.redact("subscription worker error notification failed: ${notifyError.javaClass.simpleName}"))
            }
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "SubscriptionWorker"
        const val UNIQUE_NAME = "yuybox_subscription_update"
    }
}

/** 规则集后台更新：只刷新已缓存文件，失败保留旧缓存。 */
class RuleSetUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as YuyBoxApp
        return runCatching {
            val settings = app.settingsRepository.current()
            val needed = RuleSets.requiredTags(settings, app.repository.snapshotRules())
            val summary = app.ruleSetUpdater.refreshCached(settings.geoDataMode, includeGfw = "geosite-gfw" in needed)
            Log.i(TAG, "ruleset worker: updated=${summary.updated} failed=${summary.failed}")
            // 规则集缓存实际更新（updated>0）才触发 reload；无连接只落盘（缓存已写入磁盘）。
            BackgroundUpdateReload.afterDataUpdate(app, "ruleset-worker", dataChanged = summary.updated > 0)
            workerResult(app, operationFailed = summary.failed > 0)
        }.getOrElse {
            Log.e(TAG, "ruleset worker error: ${LogRedactor.redactThrowable(it)}")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "RuleSetWorker"
        const val UNIQUE_NAME = "yuybox_ruleset_update"
    }
}

/**
 * GeoIP/GeoSite（Mihomo/Xray 的 geosite.dat/geoip.dat）后台更新：
 * 与 sing-box .srs 规则集同为 12h 周期；先比对 SHA256 边车，未变化不下载主文件。
 * 失败保留旧数据（GeoDataUpdater 内回滚并记录日志），不持 WakeLock。
 */
class GeoDataUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as YuyBoxApp
        return runCatching {
            val settings = app.settingsRepository.current()
            val withGfw = RuleSets.requiresGfw(settings, app.repository.snapshotRules())
            val summary = app.geoDataUpdater.update(includeGfw = withGfw, mode = settings.geoDataMode, mirror = settings.geoDataMirror)
            if (summary.success) {
                Log.i(TAG, "geodata worker: route=${summary.path} changed=${summary.changed} date=${summary.dataDate ?: "-"}")
                // 只有数据真的变了（SHA256 边车确认 changed）才触发 reload；无连接只落盘。
                BackgroundUpdateReload.afterDataUpdate(app, "geodata-worker", dataChanged = summary.changed)
            } else {
                Log.w(TAG, LogRedactor.redact("geodata worker failed (old data kept): ${summary.message}"))
            }
            workerResult(app, operationFailed = !summary.success)
        }.getOrElse {
            Log.e(TAG, "geodata worker error: ${LogRedactor.redactThrowable(it)}")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "GeoDataWorker"
        const val UNIQUE_NAME = "yuybox_geodata_update"
    }
}

private fun workerResult(app: YuyBoxApp, operationFailed: Boolean): androidx.work.ListenableWorker.Result =
    if (BackgroundWorkerOutcomePolicy.shouldRetry(
            operationFailed = operationFailed,
            reloadPending = BackgroundUpdateReload.hasPending(app),
            connected = BackgroundUpdateReloadPolicy.isConnected(com.yuybox.app.service.ServiceState.status.value),
        )) androidx.work.ListenableWorker.Result.retry() else androidx.work.ListenableWorker.Result.success()

object SubscriptionScheduler {
    fun ensureScheduled(context: Context, intervalHours: Int) {
        val interval = intervalHours.coerceAtLeast(1).toLong()
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<SubscriptionUpdateWorker>(interval, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                SubscriptionUpdateWorker.UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
        val ruleSetRequest = PeriodicWorkRequestBuilder<RuleSetUpdateWorker>(12, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                RuleSetUpdateWorker.UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                ruleSetRequest,
            )
        }
        // geodata 与 .srs 规则集保持同一 12h 刷新节奏；只约束联网，不申请 WakeLock。
        val geoDataRequest = PeriodicWorkRequestBuilder<GeoDataUpdateWorker>(12, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                GeoDataUpdateWorker.UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                geoDataRequest,
            )
        }
    }

    fun cancelSubscriptionUpdates(context: Context) {
        runCatching {
            WorkManager.getInstance(context).cancelUniqueWork(SubscriptionUpdateWorker.UNIQUE_NAME)
        }
    }
}
