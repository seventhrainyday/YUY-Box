package com.yuybox.app.sub

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.yuybox.app.MainActivity
import com.yuybox.app.R
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.service.YuyNotifications
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.UpdatePath
import java.util.Locale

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
        runCatching {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                PersistentLog.append("INFO", "[SUB] failure notification skipped: notifications disabled")
                return
            }
            val isChinese = Locale.getDefault().language.startsWith("zh")
            val notice = SubscriptionUpdateNotificationPolicy.buildFailureNotice(
                subscriptionName = subscriptionName,
                // 1.0.15 #2：通知出口统一走脱敏，绝不展示 URL 路径 token / Authorization / Bearer。
                // 1.0.16 第三轮：与日志/UI 出口共用 LogRedactor（→ ConfigRedactor.redactText 唯一实现）。
                // 1.0.16 第四轮 (a)：ConfigRedactor 已补齐行中冒号形与下划线变量名裸参数（key=/access_token=/
                // api_key= 等），覆盖面不窄于上一版 SubscriptionUpdatePolicy.redactSecrets。
                reason = LogRedactor.redact(reason),
                path = path,
                isChinese = isChinese,
            )
            val notificationId = BASE_NOTIFICATION_ID + (subscriptionId.hashCode() and 0x0FFF)
            val contentIntent = PendingIntent.getActivity(
                context,
                notificationId,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(MainActivity.EXTRA_OPEN_SCREEN, notice.targetScreen)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val publicNotification = NotificationCompat.Builder(context, YuyNotifications.CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle("YUY-Box")
                .setContentText(
                    if (isChinese) "订阅更新失败（解锁查看详情）" else "Subscription update failed (unlock for details)",
                )
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
            val notification = NotificationCompat.Builder(context, YuyNotifications.CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle(notice.title)
                .setContentText(notice.contentText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(notice.bigText))
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .build()
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.notify(notificationId, notification)
        }.onFailure {
            runCatching {
                PersistentLog.append("WARN", "[SUB] failure notification error: ${it.javaClass.simpleName}")
            }
        }
    }

    /** 定时 Worker 自身异常（不是单个订阅失败）时也明确通知，避免后台静默失败。 */
    fun notifyWorkerError(context: Context, reason: String) {
        notifyFailure(
            context = context,
            subscriptionId = "worker",
            subscriptionName = if (Locale.getDefault().language.startsWith("zh")) "定时更新" else "Scheduled update",
            reason = LogRedactor.redact(reason),
            path = null,
        )
    }

    /**
     * 1.0.16 #5b：后台更新删掉了当前选中节点并自动切到 fallback 时的用户通知（不是失败，但必须可见）。
     * 点击打开节点页；通知权限关闭/失败时仍由调用方写日志，不静默丢失。
     */
    fun notifySelectionFallback(context: Context, notice: BackgroundSelectionFallbackPolicy.Notice) {
        runCatching {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                PersistentLog.append("INFO", "[SUB] selection fallback notification skipped: notifications disabled")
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
            val publicNotification = NotificationCompat.Builder(context, YuyNotifications.CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle("YUY-Box")
                .setContentText(
                    if (Locale.getDefault().language.startsWith("zh")) {
                        "当前节点已更改（解锁查看详情）"
                    } else {
                        "Selected profile changed (unlock for details)"
                    },
                )
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
            val notification = NotificationCompat.Builder(context, YuyNotifications.CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle(notice.title)
                .setContentText(notice.contentText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(notice.bigText))
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .build()
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.notify(notificationId, notification)
        }.onFailure {
            runCatching {
                PersistentLog.append("WARN", "[SUB] selection fallback notification error: ${it.javaClass.simpleName}")
            }
        }
    }
}
