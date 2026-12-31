package com.yuybox.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.yuybox.app.BuildConfig
import com.yuybox.app.MainActivity
import com.yuybox.app.R
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.ServiceMode
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * 常驻通知详细版（仿 NekoBox 信息密度）：
 * - 1.0.11：DecoratedCustomViewStyle + RemoteViews；
 *   折叠只显示两行（代理/直连速度，或拆分不可用时显式总速度），展开显示总量 / meta / 失败原因；
 * - 1.0.12 #3：展开次要文字对比度；
 *   总量行用系统 primary 文本色 13sp，meta / Chronometer / 节点行用 values 与 values-night 各自的
 *   70% 不透明色（布局 @color/yuy_notification_secondary）13sp，浅色/深色由 values/values-night 分别定义，不做烘焙覆盖；
 * - 1.0.13：折叠新增标题行「[分组] 节点名」（15sp bold 单行省略），两行速度 14sp、
 *   lineSpacingExtra=3dp，上下 padding=4dp；展开标题 16sp bold，正文/总量 14sp，行距同上；
 *   不再用 ?textColorPrimary，避免 App 浅色主题解析成深字。1.0.14 #3 起通知字色按
 *   values / values-night 分开定义：浅色 #FF000000 / #B3000000（深字），
 *   深色 #FFFFFFFF / #B3FFFFFF（白字）。保留 DecoratedCustomViewStyle + RemoteViews：
 *   BigTextStyle 折叠只能保证一行 contentText，无法保证「标题 + 代理/直连两行」三行信息，
 *   也不能指定 15/14/16sp 与显式颜色，故不采用标准模板；
 * - 标题=当前「[分组] 节点名」（无分组只显示节点名，无节点 YUY-Box）；
 *   时长用 Chronometer（setWhen/setUsesChronometer 保留，不每秒重发刷时长）；
 * - 按钮：断开 + 切换模式（GLOBAL→RULE→DIRECT 走服务 reload）/ 失败重试，使用同一组 PendingIntent；
 * - VISIBILITY_PRIVATE + 脱敏 publicVersion，锁屏不显示节点名/详情/速度；渠道保持 IMPORTANCE_LOW。
 */
object YuyNotifications {
    const val CHANNEL_STATUS = "yuy_status"
    const val CHANNEL_MISC = "yuy_misc"
    const val NOTIFICATION_ID = 11001
    /**
     * 1.0.15 #1 健康检查/自动故障转移的独立提示通知（与常驻状态通知分开，不静默）。
     * 1.0.16 同 ID 覆盖：所有健康提示共用这一个固定 ID，新告警直接覆盖上一条（不堆叠、不刷屏）；
     * 与常驻状态通知（NOTIFICATION_ID）、失败通知（NOTIFICATION_ID+1）互不覆盖。
     */
    const val HEALTH_ALERT_NOTIFICATION_ID = NOTIFICATION_ID + 2
    /** 1.0.15 #6 健康提示通知投递失败后的一次延迟重试间隔（毫秒）。 */
    const val HEALTH_ALERT_RETRY_DELAY_MS = 1_500L
    const val PUBLIC_TITLE = "YUY-Box"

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
            NotificationChannel(CHANNEL_MISC, "YUY-Box Alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            },
        )
    }

    /** No dynamic content or actions can enter the lock-screen version through this API. */
    internal enum class PublicAlert(val zh: String, val en: String) {
        GUARD("连接状态已隐藏（解锁查看详情）", "Connection status hidden (unlock for details)"),
        HEALTH("连接提醒（解锁查看详情）", "Connection alert (unlock for details)"),
        SUBSCRIPTION_FAILURE("订阅更新失败（解锁查看详情）", "Subscription update failed (unlock for details)"),
        SUBSCRIPTION_WARNING("订阅更新需要注意（解锁查看详情）", "Subscription update needs attention (unlock for details)"),
        SELECTION_CHANGED("当前节点状态有变（解锁查看详情）", "Selected profile status changed (unlock for details)"),
    }

    internal fun protectAlert(
        builder: NotificationCompat.Builder,
        context: Context,
        channel: String,
        kind: PublicAlert,
        isChinese: Boolean = Locale.getDefault().language.startsWith("zh"),
    ): NotificationCompat.Builder = builder
        .setSubText("v${BuildConfig.VERSION_NAME}")
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(
            NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle(PUBLIC_TITLE)
                .setContentText(if (isChinese) kind.zh else kind.en)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build(),
        )

    /** 纯文本内容（不含 Android 对象，便于 JVM 单测）。 */
    data class StatusContent(
        val title: String,
        val contentText: String,
        val bigText: String,
        val showChronometer: Boolean,
        val whenMs: Long,
        val isFailed: Boolean,
        /** 折叠视图行：STARTED 拆分可用=代理/直连两行；不可用=一行「总速度」；其他状态=状态文案（可带总速度）。 */
        val collapsedLines: List<String> = emptyList(),
        /** 展开视图总量行：拆分可用=代理/直连总量；不可用=会话总量；无流量信息时为空。 */
        val totalLines: List<String> = emptyList(),
        /** 展开视图 meta 前缀（内核 · 路由 · 绕过大陆），时长由 Chronometer/静态文案接在后面。 */
        val metaPrefix: String = "",
        /** 展开视图失败原因行（"失败：..." / "Error: ..."）。 */
        val errorLine: String? = null,
        /** 展开视图节点行（FAILED 时显示）。 */
        val nodeLabel: String? = null,
        /** Chronometer 格式串（含 %s）；showChronometer=false 时为 null。 */
        val chronometerFormat: String? = null,
        /** 静态时长文案（"时长 01:05"），用于非 Chronometer 状态与 bigText。 */
        val durationLabel: String = "",
        /** RemoteViews Chronometer 的 base（SystemClock.elapsedRealtime 时基）；不显示时为 0。 */
        val chronometerBaseMs: Long = 0L,
        /** 标题分组名；非空且与节点名不同时标题生成「[分组] 节点名」。 */
        val groupName: String = "",
    ) {
        /** 折叠/展开共用的通知标题：有分组时「[分组] 节点名」；组名与节点名相同只显示一次。 */
        val displayTitle: String
            get() {
                val group = groupName.trim()
                val node = title.trim()
                return if (group.isEmpty() || group == node) node else "[$group] $node"
            }
    }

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
        elapsedRealtimeMs: Long = 0L,
        groupName: String = "",
    ): StatusContent {
        val node = LogRedactor.redact(profileName).trim().ifBlank { "YUY-Box" }
        val group = LogRedactor.redact(groupName).trim()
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
        val totalSpeed = (if (isChinese) "总速度 " else "Total ") + speed
        val totals = if (isChinese) {
            "会话总量 ↑ ${formatBytes(traffic.uploadTotal)} ↓ ${formatBytes(traffic.downloadTotal)}"
        } else {
            "Session ↑ ${formatBytes(traffic.uploadTotal)} ↓ ${formatBytes(traffic.downloadTotal)}"
        }
        // 1.0.10 B：有拆分数据时展示代理/直连两行速度与各自总量；拿不到拆分只显示总速度（绝不冒充代理）。
        val splitSpeedLines: List<String>?
        val splitTotalLines: List<String>?
        if (split.available) {
            val proxySpeed = (if (isChinese) "代理 " else "Proxy ") +
                "↑ ${formatSpeed(split.proxyUpBps)}  ↓ ${formatSpeed(split.proxyDownBps)}"
            val directSpeed = (if (isChinese) "直连 " else "Direct ") +
                "↑ ${formatSpeed(split.directUpBps)}  ↓ ${formatSpeed(split.directDownBps)}"
            val proxyTotal = (if (isChinese) "代理总量" else "Proxy total") +
                " ↑ ${formatBytes(split.proxyUploadTotal)} ↓ ${formatBytes(split.proxyDownloadTotal)}"
            val directTotal = (if (isChinese) "直连总量" else "Direct total") +
                " ↑ ${formatBytes(split.directUploadTotal)} ↓ ${formatBytes(split.directDownloadTotal)}"
            splitSpeedLines = listOf(proxySpeed, directSpeed)
            splitTotalLines = listOf(proxyTotal, directTotal)
        } else {
            splitSpeedLines = null
            splitTotalLines = null
        }
        val firstLine = splitSpeedLines?.firstOrNull() ?: speed
        val durationMs = if (startedAt > 0) (now - startedAt).coerceAtLeast(0L) else 0L
        val durationLabel = if (durationMs > 0) {
            if (isChinese) "时长 ${formatDuration(durationMs)}" else "Duration ${formatDuration(durationMs)}"
        } else if (isChinese) "时长 00:00" else "Duration 00:00"
        val metaPrefix = "$engineLabel · $routeLabel · $bypassLabel"
        val meta = "$metaPrefix · $durationLabel"
        val whenMs = if (startedAt > 0) startedAt else now
        val chronometerBase = if (startedAt > 0) {
            if (elapsedRealtimeMs > 0) {
                (elapsedRealtimeMs - durationMs).coerceAtLeast(0L)
            } else {
                // 纯 JVM 调用未给 elapsedRealtime 时退回 whenMs（生产路径始终传入 elapsedRealtime）。
                whenMs
            }
        } else 0L
        val chronometerFormat = if (isChinese) "时长 %s" else "Duration %s"
        // 1.0.16 第三轮：内核/引擎错误原文进入通知前统一脱敏（凭据/链接/UUID 不得原样展示）。
        val safeError = error?.let { LogRedactor.redact(it) }
        val errorLine = safeError?.trim()?.takeIf { it.isNotEmpty() }?.let {
            (if (isChinese) "失败：" else "Error: ") + it.take(240)
        }
        return when (status) {
            ConnectionStatus.STARTED -> {
                val lines = ArrayList<String>()
                if (splitSpeedLines != null && splitTotalLines != null) {
                    lines += splitSpeedLines
                    lines += splitTotalLines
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
                    whenMs = whenMs,
                    isFailed = false,
                    collapsedLines = splitSpeedLines ?: listOf(totalSpeed),
                    totalLines = splitTotalLines ?: listOf(totals),
                    metaPrefix = metaPrefix,
                    errorLine = errorLine,
                    chronometerFormat = if (startedAt > 0) chronometerFormat else null,
                    durationLabel = durationLabel,
                    chronometerBaseMs = chronometerBase,
                    groupName = group,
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
                    collapsedLines = listOf(text, totalSpeed),
                    totalLines = listOf(totals),
                    metaPrefix = metaPrefix,
                    durationLabel = durationLabel,
                    groupName = group,
                )
            }
            ConnectionStatus.STOPPING -> {
                val text = if (isChinese) "正在停止…" else "Stopping…"
                StatusContent(
                    title = node,
                    contentText = text,
                    bigText = text,
                    showChronometer = false,
                    whenMs = now,
                    isFailed = false,
                    collapsedLines = listOf(text),
                    groupName = group,
                )
            }
            ConnectionStatus.FAILED -> {
                val text = if (isChinese) "启动失败：${safeError.orEmpty()}" else "Failed: ${safeError.orEmpty()}"
                val nodeLabel = if (isChinese) "节点：$node" else "Node: $node"
                val lines = listOfNotNull(
                    text,
                    nodeLabel,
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
                    collapsedLines = listOf(text),
                    metaPrefix = metaPrefix,
                    errorLine = errorLine,
                    nodeLabel = nodeLabel,
                    durationLabel = durationLabel,
                    groupName = group,
                )
            }
            ConnectionStatus.STOPPED -> {
                val text = if (isChinese) "未连接" else "Disconnected"
                StatusContent(
                    title = node,
                    contentText = text,
                    bigText = text,
                    showChronometer = false,
                    whenMs = now,
                    isFailed = false,
                    collapsedLines = listOf(text),
                    groupName = group,
                )
            }
        }
    }

    /**
     * 节点健康检查的一次性提示（CHANNEL_MISC，IMPORTANCE_DEFAULT，不静默）：
     * 用于自动切换原因/新节点、无候选保持旧连接、切换失败等。标题与正文由策略层生成，
     * 锁屏 publicVersion 仅显示隐藏文案（不泄露节点名）。
     * 1.0.15 #6：返回通知是否真正发出；通知服务缺失或 notify 抛异常时返回 false，
     * 调用方必须延迟重试并/或记录 WARN，不能静默丢弃。
     * 1.0.16 #34：系统通知权限关闭 / Alerts 渠道被禁用时 `notify` 不抛异常但也**不会显示**，
     * 因此先检查 [notificationsEnabled] 并返回 false——调用方据此改为应用内横幅，不能误报已投递。
     */
    fun postHealthAlert(context: Context, title: String, text: String): Boolean {
        if (!notificationsEnabled(context)) return false
        val manager = runCatching { context.getSystemService(NotificationManager::class.java) }.getOrNull()
            ?: return false
        return runCatching {
            val isChinese = Locale.getDefault().language.startsWith("zh")
            val safeTitle = LogRedactor.redact(title)
            val safeText = LogRedactor.redact(text)
            val contentIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = NotificationCompat.Builder(context, CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle(safeTitle.take(80))
                .setContentText(safeText.take(180))
                .setStyle(NotificationCompat.BigTextStyle().bigText(safeText.take(800)))
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
            val notification = protectAlert(builder, context, CHANNEL_MISC, PublicAlert.HEALTH, isChinese).build()
            manager.notify(HEALTH_ALERT_NOTIFICATION_ID, notification)
        }.isSuccess
    }

    /**
     * 1.0.16 #34：应用级通知开关 + Alerts 渠道是否都允许展示。
     * 读取失败时按「允许」处理（不因查询异常阻断原有通知路径；post 失败仍返回 false）。
     */
    fun notificationsEnabled(context: Context): Boolean {
        val appEnabled = runCatching { NotificationManagerCompat.from(context).areNotificationsEnabled() }
            .getOrDefault(true)
        if (!appEnabled) return false
        val manager = runCatching { context.getSystemService(NotificationManager::class.java) }.getOrNull()
            ?: return true
        val channel = runCatching { manager.getNotificationChannel(CHANNEL_MISC) }.getOrNull() ?: return true
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /**
     * 1.0.16 投递前置检查结果：通知权限关闭或告警渠道被禁用时不得投递、也不得误报“已投递”。
     */
    enum class AlertDeliveryBlocker { NONE, NOTIFICATIONS_DISABLED, CHANNEL_BLOCKED }

    /** 1.0.16 纯逻辑投递前检查（权限 + 渠道）。 */
    fun alertDeliveryBlocker(
        notificationsEnabled: Boolean,
        channelExists: Boolean,
        channelImportance: Int,
    ): AlertDeliveryBlocker = when {
        !notificationsEnabled -> AlertDeliveryBlocker.NOTIFICATIONS_DISABLED
        channelExists && channelImportance == NotificationManager.IMPORTANCE_NONE -> AlertDeliveryBlocker.CHANNEL_BLOCKED
        else -> AlertDeliveryBlocker.NONE
    }

    /** 1.0.16 投递被阻断时的可读原因（写 WARN 日志，不静默）。 */
    fun alertBlockerReason(blocker: AlertDeliveryBlocker, isChinese: Boolean): String? = when (blocker) {
        AlertDeliveryBlocker.NONE -> null
        AlertDeliveryBlocker.NOTIFICATIONS_DISABLED ->
            if (isChinese) "系统通知权限已关闭（POST_NOTIFICATIONS/应用通知）" else "notifications are disabled by the system"
        AlertDeliveryBlocker.CHANNEL_BLOCKED ->
            if (isChinese) "告警渠道 $CHANNEL_MISC 已被关闭" else "alert channel $CHANNEL_MISC is blocked"
    }

    /** 1.0.16 连接失败通知文案（标题/正文/按钮/锁屏脱敏文案；纯逻辑便于单测）。 */
    data class FailureNotificationContent(
        val title: String,
        val text: String,
        val retryLabel: String,
        val publicText: String,
    )

    fun buildFailureNotificationContent(message: String, isChinese: Boolean): FailureNotificationContent {
        // 1.0.16 第三轮：失败通知出口统一脱敏（内核/引擎错误原文不得带凭据/链接原样出门）。
        val body = LogRedactor.redact(message).trim().take(800).ifBlank {
            if (isChinese) "连接失败（无详细信息）" else "Connection failed (no details)"
        }
        return FailureNotificationContent(
            title = if (isChinese) "YUY-Box 连接失败" else "YUY-Box connection failed",
            text = body,
            retryLabel = if (isChinese) "重试连接" else "Retry connection",
            publicText = if (isChinese) "连接失败（解锁查看详情）" else "Connection failed (unlock for details)",
        )
    }

    /** 健康告警通知不可达时的替代提示方式（1.0.16 #34）。 */
    enum class HealthAlertFallback {
        NONE,

        /** 通知权限关闭/渠道禁用：必须改用应用内横幅（ServiceState.healthAlertBanner），不得记为已投递。 */
        IN_APP_BANNER,
    }

    /**
     * 健康提示通知投递结果：是否最终送达、共尝试次数（1=首次成功，2=延迟重试后成功/仍失败）、
     * 以及不可达时的替代方式（IN_APP_BANNER=调用方必须显示应用内横幅）。
     */
    data class HealthAlertDelivery(
        val posted: Boolean,
        val attempts: Int,
        val fallback: HealthAlertFallback = HealthAlertFallback.NONE,
    )

    /**
     * 1.0.15 #6 健康提示通知投递（纯逻辑，post 由调用方注入，可 JVM 单测）：
     * 首次 post 返回 false（通知服务不可用/notify 抛异常）时等待 [retryDelayMs] 重试一次；
     * 仍失败返回 posted=false，由调用方记录 WARN，不静默丢弃。
     * 1.0.16 #34：[notificationsEnabled] 为 false 时不重试，直接返回
     * `posted=false, attempts=0, fallback=IN_APP_BANNER`，调用方改为应用内横幅；
     * 绝不在未送达时返回 posted=true。
     */
    suspend fun deliverHealthAlert(
        post: suspend () -> Boolean,
        retryDelayMs: Long = HEALTH_ALERT_RETRY_DELAY_MS,
        notificationsEnabled: () -> Boolean = { true },
    ): HealthAlertDelivery {
        if (!notificationsEnabled()) {
            return HealthAlertDelivery(
                posted = false,
                attempts = 0,
                fallback = HealthAlertFallback.IN_APP_BANNER,
            )
        }
        if (post()) return HealthAlertDelivery(posted = true, attempts = 1)
        delay(retryDelayMs)
        return HealthAlertDelivery(posted = post(), attempts = 2)
    }

    /** 1.0.16 #34：通知不可达时主页应用内横幅文案（纯函数，便于单测）。 */
    fun healthAlertBannerText(title: String, text: String, isChinese: Boolean): String =
        if (isChinese) "${LogRedactor.redact(title)}：${LogRedactor.redact(text)}" else "${LogRedactor.redact(title)}: ${LogRedactor.redact(text)}"

    /** 锁屏脱敏文案（纯函数，便于单测确认不含节点/详情/速度）。 */
    fun publicStatusText(isChinese: Boolean): String =
        if (isChinese) "状态已隐藏（解锁查看）" else "Status hidden until unlocked"

    fun buildStatusNotification(context: Context): Notification {
        val status = ServiceState.status.value
        val profile = ServiceState.connectedProfileName.value
        val group = ServiceState.connectedGroupName.value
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
            elapsedRealtimeMs = SystemClock.elapsedRealtime(),
            groupName = group,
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
            Intent(context, YuyVpnService::class.java)
                .setAction(YuyVpnService.ACTION_START)
                // 1.0.16 追加审计：这是用户主动点「重试连接」，允许清除 user-stop 后新开会话。
                .putExtra(com.yuybox.app.system.ProcessRestart.EXTRA_USER_INITIATED, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // 锁屏 publicVersion 永不出现节点名/错误细节（VISIBILITY_PRIVATE 之外再兜底一层）。
        val publicNotification = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_yuy)
            .setContentTitle(PUBLIC_TITLE)
            .setContentText(publicStatusText(isChinese))
            .setOngoing(status == ConnectionStatus.STARTED || status == ConnectionStatus.STARTING)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        val collapsedViews = buildCollapsedRemoteViews(context, content, contentIntent)
        val expandedViews = buildExpandedRemoteViews(
            context = context,
            content = content,
            status = status,
            isChinese = isChinese,
            contentIntent = contentIntent,
            stopIntent = stopIntent,
            cycleIntent = cycleIntent,
            retryIntent = retryIntent,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_yuy)
            .setContentTitle(content.displayTitle)
            .setContentText(content.contentText)
            .setSubText("v${BuildConfig.VERSION_NAME}")
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(collapsedViews)
            .setCustomBigContentView(expandedViews)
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
        return builder.build()
    }

    private fun columnLines(content: StatusContent): List<String> =
        content.collapsedLines.ifEmpty { listOf(content.contentText) }

    private fun buildCollapsedRemoteViews(
        context: Context,
        content: StatusContent,
        contentIntent: PendingIntent,
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.notification_collapsed)
        val lines = columnLines(content)
        views.setTextViewText(R.id.notif_collapsed_title, content.displayTitle)
        views.setTextViewText(R.id.notif_collapsed_line1, lines.first())
        val second = lines.getOrNull(1)
        if (second.isNullOrBlank()) {
            views.setViewVisibility(R.id.notif_collapsed_line2, View.GONE)
        } else {
            views.setTextViewText(R.id.notif_collapsed_line2, second)
            views.setViewVisibility(R.id.notif_collapsed_line2, View.VISIBLE)
        }
        views.setOnClickPendingIntent(R.id.notif_collapsed_root, contentIntent)
        return views
    }

    private fun buildExpandedRemoteViews(
        context: Context,
        content: StatusContent,
        status: ConnectionStatus,
        isChinese: Boolean,
        contentIntent: PendingIntent,
        stopIntent: PendingIntent,
        cycleIntent: PendingIntent,
        retryIntent: PendingIntent,
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.notification_expanded)
        views.setTextViewText(R.id.notif_expanded_title, content.displayTitle)
        val lines = columnLines(content)
        views.setTextViewText(R.id.notif_expanded_line1, lines.first())
        setOptionalText(views, R.id.notif_expanded_line2, lines.getOrNull(1))
        setOptionalText(
            views,
            R.id.notif_expanded_totals,
            content.totalLines.takeIf { it.isNotEmpty() }?.joinToString("\n"),
        )
        if (content.metaPrefix.isBlank()) {
            views.setViewVisibility(R.id.notif_expanded_meta, View.GONE)
            views.setViewVisibility(R.id.notif_expanded_chronometer, View.GONE)
        } else {
            val chronometerFormat = content.chronometerFormat
            if (content.showChronometer && chronometerFormat != null) {
                // 时长交给 Chronometer 本地走秒，通知重建只刷新速度/状态；不额外每秒重发刷时长。
                views.setTextViewText(R.id.notif_expanded_meta, "${content.metaPrefix} · ")
                views.setChronometer(
                    R.id.notif_expanded_chronometer,
                    content.chronometerBaseMs,
                    chronometerFormat,
                    true,
                )
                views.setViewVisibility(R.id.notif_expanded_chronometer, View.VISIBLE)
            } else {
                views.setTextViewText(
                    R.id.notif_expanded_meta,
                    "${content.metaPrefix} · ${content.durationLabel}",
                )
                views.setViewVisibility(R.id.notif_expanded_chronometer, View.GONE)
            }
            views.setViewVisibility(R.id.notif_expanded_meta, View.VISIBLE)
        }
        setOptionalText(views, R.id.notif_expanded_node, content.nodeLabel)
        setOptionalText(views, R.id.notif_expanded_error, content.errorLine)

        val showDisconnect = status == ConnectionStatus.STARTED ||
            status == ConnectionStatus.STARTING ||
            status == ConnectionStatus.FAILED
        val showCycle = status == ConnectionStatus.STARTED
        val showRetry = status == ConnectionStatus.FAILED
        bindAction(
            views,
            R.id.notif_action_disconnect,
            showDisconnect,
            if (isChinese) "断开" else "Disconnect",
            stopIntent,
        )
        bindAction(
            views,
            R.id.notif_action_cycle,
            showCycle,
            if (isChinese) "切换模式" else "Switch mode",
            cycleIntent,
        )
        bindAction(
            views,
            R.id.notif_action_retry,
            showRetry,
            if (isChinese) "重试" else "Retry",
            retryIntent,
        )
        views.setViewVisibility(
            R.id.notif_expanded_actions,
            if (showDisconnect || showCycle || showRetry) View.VISIBLE else View.GONE,
        )
        views.setOnClickPendingIntent(R.id.notif_expanded_root, contentIntent)
        return views
    }

    /**
     * 次要文字（meta / Chronometer / 节点行）显式套用 70% 不透明色资源，
     * 颜色值按浅色/深色在 values、values-night 中分别定义；总量行使用布局里的显式主文字色资源。
     */

    private fun setOptionalText(views: RemoteViews, viewId: Int, text: String?) {
        if (text.isNullOrBlank()) {
            views.setViewVisibility(viewId, View.GONE)
        } else {
            views.setTextViewText(viewId, text)
            views.setViewVisibility(viewId, View.VISIBLE)
        }
    }

    private fun bindAction(
        views: RemoteViews,
        viewId: Int,
        visible: Boolean,
        label: String,
        pendingIntent: PendingIntent,
    ) {
        if (!visible) {
            views.setViewVisibility(viewId, View.GONE)
            return
        }
        views.setTextViewText(viewId, label)
        views.setViewVisibility(viewId, View.VISIBLE)
        views.setOnClickPendingIntent(viewId, pendingIntent)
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
