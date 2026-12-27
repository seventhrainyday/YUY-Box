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
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.ServiceMode
import java.util.Locale

/**
 * 常驻通知详细版（仿 NekoBox 信息密度）：
 * - 标题=当前节点名（无节点 YUY-Box）；第一行速度；展开后：总量 / 内核·路由·绕过大陆·时长 / 失败原因；
 * - 时长用系统 chronometer（setWhen=连接开始时间，不单独每秒重发）；
 * - 按钮：断开 + 切换模式（GLOBAL→RULE→DIRECT 走服务 reload），失败显示错误原因；
 * - VISIBILITY_PRIVATE + 脱敏 publicVersion，锁屏不显示节点名；渠道保持 IMPORTANCE_LOW。
 */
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
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MISC, "YUY-Box Alerts", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    /** 纯文本内容（不含 Android 对象，便于 JVM 单测）。 */
    data class StatusContent(
        val title: String,
        val contentText: String,
        val bigText: String,
        val showChronometer: Boolean,
        val whenMs: Long,
        val isFailed: Boolean,
    )

    fun buildStatusContent(
        status: ConnectionStatus,
        profileName: String,
        engine: KernelEngine,
        routeMode: RouteMode,
        bypassCn: Boolean,
        error: String?,
        traffic: TrafficStats,
        startedAt: Long,
        now: Long,
        isChinese: Boolean,
        split: TrafficSplit = TrafficSplit(),
    ): StatusContent {
        val node = profileName.trim().ifBlank { "YUY-Box" }
        val engineLabel = when (engine) {
            KernelEngine.SING_BOX -> "sing-box"
            KernelEngine.MIHOMO -> "Mihomo"
            KernelEngine.XRAY -> "Xray"
        }
        val routeLabel = when (routeMode) {
            RouteMode.GLOBAL -> if (isChinese) "全局" else "Global"
            RouteMode.RULE -> if (isChinese) "规则" else "Rule"
            RouteMode.DIRECT -> if (isChinese) "直连" else "Direct"
        }
        val bypassLabel = if (bypassCn) (if (isChinese) "绕过大陆开" else "Bypass CN on") else (if (isChinese) "绕过大陆关" else "Bypass CN off")
        val speed = "↑ ${formatSpeed(traffic.uplinkBps)}  ↓ ${formatSpeed(traffic.downlinkBps)}"
        val totals = if (isChinese) {
            "会话总量 ↑ ${formatBytes(traffic.uploadTotal)} ↓ ${formatBytes(traffic.downloadTotal)}"
        } else {
            "Session ↑ ${formatBytes(traffic.uploadTotal)} ↓ ${formatBytes(traffic.downloadTotal)}"
        }
        // 1.0.10 B：有拆分数据时展示代理/直连两行速度与各自总量；拿不到拆分只显示总速度（绝不冒充代理）。
        val splitSpeedLines: List<String>? = if (split.available) {
            val proxySpeed = (if (isChinese) "代理 " else "Proxy ") +
                "↑ ${formatSpeed(split.proxyUpBps)}  ↓ ${formatSpeed(split.proxyDownBps)}"
            val directSpeed = (if (isChinese) "直连 " else "Direct ") +
                "↑ ${formatSpeed(split.directUpBps)}  ↓ ${formatSpeed(split.directDownBps)}"
            val proxyTotal = (if (isChinese) "代理总量" else "Proxy total") +
                " ↑ ${formatBytes(split.proxyUploadTotal)} ↓ ${formatBytes(split.proxyDownloadTotal)}"
            val directTotal = (if (isChinese) "直连总量" else "Direct total") +
                " ↑ ${formatBytes(split.directUploadTotal)} ↓ ${formatBytes(split.directDownloadTotal)}"
            listOf(proxySpeed, directSpeed, proxyTotal, directTotal)
        } else null
        val firstLine = splitSpeedLines?.firstOrNull() ?: speed
        val durationMs = if (startedAt > 0) (now - startedAt).coerceAtLeast(0L) else 0L
        val durationLabel = if (durationMs > 0) {
            if (isChinese) "时长 ${formatDuration(durationMs)}" else "Duration ${formatDuration(durationMs)}"
        } else if (isChinese) "时长 00:00" else "Duration 00:00"
        val meta = "$engineLabel · $routeLabel · $bypassLabel · $durationLabel"
        val errorLine = error?.trim()?.takeIf { it.isNotEmpty() }?.let {
            (if (isChinese) "失败：" else "Error: ") + it.take(240)
        }
        return when (status) {
            ConnectionStatus.STARTED -> {
                val lines = ArrayList<String>()
                if (splitSpeedLines != null) {
                    lines += splitSpeedLines
                } else {
                    lines += speed
                    lines += totals
                }
                lines += meta
                if (errorLine != null) lines += errorLine
                val contentText = if (errorLine != null) "$firstLine · $errorLine" else firstLine
                StatusContent(
                    title = node,
                    contentText = contentText.take(240),
                    bigText = lines.joinToString("\n"),
                    showChronometer = startedAt > 0,
                    whenMs = if (startedAt > 0) startedAt else now,
                    isFailed = false,
                )
            }
            ConnectionStatus.STARTING -> {
                val text = if (isChinese) "正在启动 · $node" else "Starting · $node"
                val lines = listOf(text, speed, totals, meta)
                StatusContent(
                    title = node,
                    contentText = text,
                    bigText = lines.joinToString("\n"),
                    showChronometer = false,
                    whenMs = now,
                    isFailed = false,
                )
            }
            ConnectionStatus.STOPPING -> {
                val text = if (isChinese) "正在停止…" else "Stopping…"
                StatusContent(node, text, text, showChronometer = false, whenMs = now, isFailed = false)
            }
            ConnectionStatus.FAILED -> {
                val text = if (isChinese) "启动失败：${error.orEmpty()}" else "Failed: ${error.orEmpty()}"
                val lines = listOfNotNull(
                    text,
                    (if (isChinese) "节点：$node" else "Node: $node"),
                    meta,
                    errorLine,
                ).distinct()
                StatusContent(
                    title = node,
                    contentText = text.take(180),
                    bigText = lines.joinToString("\n"),
                    showChronometer = false,
                    whenMs = now,
                    isFailed = true,
                )
            }
            ConnectionStatus.STOPPED -> {
                val text = if (isChinese) "未连接" else "Disconnected"
                StatusContent(node, text, text, showChronometer = false, whenMs = now, isFailed = false)
            }
        }
    }

    fun buildStatusNotification(context: Context): Notification {
        val status = ServiceState.status.value
        val profile = ServiceState.connectedProfileName.value
        val traffic = ServiceState.traffic.value
        val startedAt = ServiceState.startedAt.value
        val engine = ServiceState.engine.value
        val routeMode = ServiceState.routeMode.value
        val bypassCn = ServiceState.bypassCn.value
        val error = ServiceState.error.value
        val isChinese = Locale.getDefault().language.startsWith("zh")
        val now = System.currentTimeMillis()
        val content = buildStatusContent(
            status = status,
            profileName = profile,
            engine = engine,
            routeMode = routeMode,
            bypassCn = bypassCn,
            error = error,
            traffic = traffic,
            startedAt = startedAt,
            now = now,
            isChinese = isChinese,
            split = ServiceState.trafficSplit.value,
        )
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
        val cycleIntent = PendingIntent.getForegroundService(
            context,
            2,
            Intent(context, YuyVpnService::class.java).setAction(YuyVpnService.ACTION_CYCLE_MODE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val retryIntent = PendingIntent.getForegroundService(
            context,
            3,
            Intent(context, YuyVpnService::class.java).setAction(YuyVpnService.ACTION_START),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // 锁屏 publicVersion 永不出现节点名/错误细节（VISIBILITY_PRIVATE 之外再兜底一层）。
        val publicNotification = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_yuy)
            .setContentTitle("YUY-Box")
            .setContentText(if (isChinese) "状态已隐藏（解锁查看）" else "Status hidden until unlocked")
            .setOngoing(status == ConnectionStatus.STARTED || status == ConnectionStatus.STARTING)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        val builder = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_yuy)
            .setContentTitle(content.title)
            .setContentText(content.contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.bigText))
            .setContentIntent(contentIntent)
            .setOngoing(status == ConnectionStatus.STARTED || status == ConnectionStatus.STARTING || status == ConnectionStatus.STOPPING)
            .setOnlyAlertOnce(true)
            .setShowWhen(content.showChronometer)
            .setWhen(content.whenMs)
            .setUsesChronometer(content.showChronometer)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicNotification)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setSilent(true)
        when (status) {
            ConnectionStatus.STARTED -> {
                builder.addAction(0, if (isChinese) "断开" else "Disconnect", stopIntent)
                builder.addAction(0, if (isChinese) "切换模式" else "Switch mode", cycleIntent)
            }
            ConnectionStatus.STARTING -> builder.addAction(0, if (isChinese) "断开" else "Disconnect", stopIntent)
            ConnectionStatus.FAILED -> {
                builder.addAction(0, if (isChinese) "重试" else "Retry", retryIntent)
                builder.addAction(0, if (isChinese) "断开" else "Disconnect", stopIntent)
            }
            else -> Unit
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

    fun formatBytes(bytes: Long): String {
        val value = bytes.coerceAtLeast(0L)
        return when {
            value >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", value / 1024.0 / 1024.0 / 1024.0)
            value >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", value / 1024.0 / 1024.0)
            value >= 1024L -> String.format(Locale.US, "%.1f KB", value / 1024.0)
            else -> "$value B"
        }
    }

    fun formatDuration(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0) String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        else String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}
