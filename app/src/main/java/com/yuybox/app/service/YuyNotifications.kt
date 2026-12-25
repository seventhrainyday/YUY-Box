package com.yuybox.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.yuybox.app.MainActivity
import com.yuybox.app.R
import com.yuybox.app.YuyBoxApp
import com.yuybox.core.model.ServiceMode
import java.util.Locale

object YuyNotifications {
    const val CHANNEL_STATUS = "yuy_status"
    const val CHANNEL_MISC = "yuy_misc"
    const val NOTIFICATION_ID = 11001

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "YUY-Box", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Proxy connection status"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MISC, "YUY-Box Alerts", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    fun buildStatusNotification(context: Context): Notification {
        val status = ServiceState.status.value
        val mode = ServiceState.serviceMode.value
        val profile = ServiceState.connectedProfileName.value
        val traffic = ServiceState.traffic.value
        val isChinese = Locale.getDefault().language.startsWith("zh")
        val title = "YUY-Box"
        val text = when (status) {
            ConnectionStatus.STARTED -> {
                val via = if (mode == ServiceMode.VPN) (if (isChinese) "VPN" else "VPN") else (if (isChinese) "本地代理" else "Local proxy")
                val exit = if (profile.isBlank()) via else "$profile · $via"
                val speed = "↑ ${formatSpeed(traffic.uplinkBps)}  ↓ ${formatSpeed(traffic.downlinkBps)}"
                "$exit · $speed"
            }
            ConnectionStatus.STARTING -> if (isChinese) "正在启动…" else "Starting…"
            ConnectionStatus.STOPPING -> if (isChinese) "正在停止…" else "Stopping…"
            ConnectionStatus.FAILED -> if (isChinese) "启动失败：${ServiceState.error.value.orEmpty()}" else "Failed: ${ServiceState.error.value.orEmpty()}"
            ConnectionStatus.STOPPED -> if (isChinese) "未连接" else "Disconnected"
        }
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            context,
            1,
            Intent(context, YuyVpnService::class.java).setAction(YuyVpnService.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_yuy)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(status != ConnectionStatus.FAILED && status != ConnectionStatus.STOPPED)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (status == ConnectionStatus.STARTED || status == ConnectionStatus.STARTING) {
            builder.addAction(0, if (isChinese) "断开" else "Disconnect", stopIntent)
        }
        return builder.build()
    }

    fun formatSpeed(bytesPerSecond: Long): String {
        val value = bytesPerSecond.coerceAtLeast(0)
        return when {
            value >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", value / 1024.0 / 1024.0)
            value >= 1024L -> String.format(Locale.US, "%.1f KB/s", value / 1024.0)
            else -> "$value B/s"
        }
    }
}
