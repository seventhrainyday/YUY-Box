package com.yuybox.app.sub

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.yuybox.app.MainActivity
import com.yuybox.app.R
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.service.YuyNotifications
import com.yuybox.app.service.ServiceState
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.UpdatePath
import java.util.Locale
import kotlinx.coroutines.flow.update

/**
 * 订阅更新失败通知（手动与定时更新共用）：
 * - 明确展示订阅名、失败原因、实际更新路径（direct/proxy）与「旧节点已保留」；
 * - 点击通知打开 App 的订阅页（MainActivity EXTRA_OPEN_SCREEN=subscriptions）；
 * - 使用现有 Alerts 渠道与标准 BigText 模板，不修改常驻通知布局；
 * - 用户关闭了系统通知权限或应用通知设置时，失败仍写入日志与订阅卡片 lastError，不静默丢失。
 */
object SubscriptionNotifier {
    private val BASE_NOTIFICATION_ID = YuyNotifications.NOTIFICATION_ID + 20

    fun notifyFailure(
        context: Context,
        subscriptionId: String,
        subscriptionName: String,
        reason: String,
        path: UpdatePath?,
    ) {
        val isChinese = Locale.getDefault().language.startsWith("zh")
        val notice = SubscriptionUpdateNotificationPolicy.buildFailureNotice(subscriptionName, reason, path, isChinese)
        notifyNotice(context, subscriptionId, notice, isChinese, YuyNotifications.PublicAlert.SUBSCRIPTION_FAILURE)
    }

    fun notifyWarning(context: Context, subscriptionId: String, subscriptionName: String, warning: String, path: UpdatePath) {
        val isChinese = Locale.getDefault().language.startsWith("zh")
        val notice = SubscriptionUpdateNotificationPolicy.buildWarningNotice(subscriptionName, warning, path, isChinese)
        notifyNotice(context, subscriptionId, notice, isChinese, YuyNotifications.PublicAlert.SUBSCRIPTION_WARNING)
    }

    fun notifyReloadFailure(context: Context, reason: String) {
        val chinese = Locale.getDefault().language.startsWith("zh")
        val detail = LogRedactor.redact(reason)
        notifyNotice(context, "background-reload", SubscriptionFailureNotice(
            title = if (chinese) "后台更新尚未生效" else "Background update not applied",
            contentText = detail.take(180), bigText = detail, path = null,
            targetScreen = SubscriptionUpdateNotificationPolicy.TARGET_SCREEN,
        ), chinese, YuyNotifications.PublicAlert.SUBSCRIPTION_FAILURE)
    }

    private fun notifyNotice(context: Context, subscriptionId: String, notice: SubscriptionFailureNotice, isChinese: Boolean, publicAlert: YuyNotifications.PublicAlert) {
        delivery(context, subscriptionId) {
            if (!YuyNotifications.notificationsEnabled(context)) {
                PersistentLog.append("WARN", "[SUB] failure notification unavailable: permission or channel disabled; showing in-app banner")
                return@delivery false
            }
            val notificationId = BASE_NOTIFICATION_ID
            val contentIntent = PendingIntent.getActivity(
                context,
                notificationId,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(MainActivity.EXTRA_OPEN_SCREEN, notice.targetScreen)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = NotificationCompat.Builder(context, YuyNotifications.CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle(notice.title)
                .setContentText(notice.contentText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(notice.bigText))
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
            val notification = YuyNotifications.protectAlert(
                builder, context, YuyNotifications.CHANNEL_MISC, publicAlert, isChinese,
            ).build()
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.notify(SubscriptionAlertIdentity.failureTag(subscriptionId), notificationId, notification)
            true
        }.failure("${notice.title}：${notice.bigText}")
    }

    private fun delivery(context: Context, subscriptionId: String, post: () -> Boolean = { false }): SubscriptionAlertDelivery =
        SubscriptionAlertDelivery(
            post = {
                runCatching(post).onFailure {
                    PersistentLog.append("WARN", "[SUB] failure notification error: ${it.javaClass.simpleName}; showing in-app banner")
                }.getOrDefault(false)
            },
            cancel = {
                runCatching {
                    context.getSystemService(NotificationManager::class.java)
                        .cancel(SubscriptionAlertIdentity.failureTag(subscriptionId), BASE_NOTIFICATION_ID)
                }.onFailure { PersistentLog.append("WARN", "[SUB] cancel notification failed: ${it.javaClass.simpleName}") }
            },
            fallback = { message ->
                ServiceState.subscriptionAlertBanners.update { current ->
                    if (message == null) current - subscriptionId else current + (subscriptionId to message)
                }
            },
        )

    fun clearFailure(context: Context, subscriptionId: String) = delivery(context, subscriptionId).recovered()

    /** 定时 Worker 自身异常（不是单个订阅失败）时也明确通知，避免后台静默失败。 */
    fun notifyWorkerError(context: Context, reason: String) {
        notifyFailure(
            context = context,
            subscriptionId = "worker",
            subscriptionName = if (Locale.getDefault().language.startsWith("zh")) "定时更新" else "Scheduled update",
            reason = reason,
            path = null,
        )
    }

    /**
     * 1.0.16 #5b：后台更新删掉了当前选中节点并自动切到 fallback 时的用户通知（不是失败，但必须可见）。
     * 点击打开节点页；通知权限关闭/失败时仍由调用方写日志，不静默丢失。
     */
    fun notifySelectionFallback(context: Context, notice: BackgroundSelectionFallbackPolicy.Notice) {
        runCatching {
            if (!YuyNotifications.notificationsEnabled(context)) {
                PersistentLog.append("INFO", "[SUB] selection fallback notification skipped: notifications disabled")
                ServiceState.subscriptionAlertBanners.update { it + (SubscriptionAlertIdentity.SELECTION_TAG to LogRedactor.redact("${notice.title}：${notice.bigText}")) }
                return
            }
            val notificationId = BASE_NOTIFICATION_ID + 0x0F00
            val contentIntent = PendingIntent.getActivity(
                context,
                notificationId,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(MainActivity.EXTRA_OPEN_SCREEN, notice.targetScreen)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = NotificationCompat.Builder(context, YuyNotifications.CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle(LogRedactor.redact(notice.title))
                .setContentText(LogRedactor.redact(notice.contentText))
                .setStyle(NotificationCompat.BigTextStyle().bigText(LogRedactor.redact(notice.bigText)))
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
            val notification = YuyNotifications.protectAlert(
                builder, context, YuyNotifications.CHANNEL_MISC, YuyNotifications.PublicAlert.SELECTION_CHANGED,
            ).build()
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.notify(SubscriptionAlertIdentity.SELECTION_TAG, notificationId, notification)
            ServiceState.subscriptionAlertBanners.update { it - SubscriptionAlertIdentity.SELECTION_TAG }
        }.onFailure {
            runCatching {
                PersistentLog.append("WARN", "[SUB] selection fallback notification error: ${it.javaClass.simpleName}")
                ServiceState.subscriptionAlertBanners.update { current -> current + (SubscriptionAlertIdentity.SELECTION_TAG to LogRedactor.redact("${notice.title}：${notice.bigText}")) }
            }
        }
    }
}
