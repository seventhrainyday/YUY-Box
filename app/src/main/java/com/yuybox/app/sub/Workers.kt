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
import java.util.concurrent.TimeUnit

/** 订阅自动更新（WorkManager，最少 15 分钟；间隔来自设置）。失败只写 lastError，旧节点保留。 */
class SubscriptionUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as YuyBoxApp
        return runCatching {
            val (ok, failed) = app.subscriptionManager.updateAll(autoOnly = true)
            Log.i(TAG, "subscription worker done: ok=$ok failed=$failed")
            Result.success()
        }.getOrElse {
            Log.e(TAG, "subscription worker error", it)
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
            val summary = app.ruleSetUpdater.refreshCached()
            Log.i(TAG, "ruleset worker: updated=${summary.updated} failed=${summary.failed}")
            Result.success()
        }.getOrElse {
            Log.e(TAG, "ruleset worker error", it)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "RuleSetWorker"
        const val UNIQUE_NAME = "yuybox_ruleset_update"
    }
}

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
    }

    fun cancelSubscriptionUpdates(context: Context) {
        runCatching {
            WorkManager.getInstance(context).cancelUniqueWork(SubscriptionUpdateWorker.UNIQUE_NAME)
        }
    }
}
