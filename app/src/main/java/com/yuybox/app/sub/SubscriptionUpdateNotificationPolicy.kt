package com.yuybox.app.sub

import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.UpdatePath

/** 订阅更新失败通知内容（纯数据，便于 JVM 单测；Android 层只负责构建/发送通知）。 */
data class SubscriptionFailureNotice(
    val title: String,
    val contentText: String,
    val bigText: String,
    val path: UpdatePath?,
    /** 点开通知后 App 应打开的页面名（MainActivity.EXTRA_OPEN_SCREEN）。 */
    val targetScreen: String,
)

/**
 * 失败通知策略（纯 JVM）：
 * - 只有更新失败（且用户未关闭通知）才发通知，成功/304 不打扰；
 * - 内容必须包含订阅名、明确失败原因、旧节点已保留、实际路径 direct/proxy；
 * - 点开通知固定进入订阅页。
 */
object SubscriptionUpdateNotificationPolicy {
    const val TARGET_SCREEN = "subscriptions"

    fun shouldNotify(settings: AppSettings): Boolean = settings.notificationEnabled

    fun buildWarningNotice(subscriptionName: String, warning: String, path: UpdatePath, isChinese: Boolean = true): SubscriptionFailureNotice {
        val name = LogRedactor.redact(subscriptionName).trim().ifBlank { if (isChinese) "订阅" else "Subscription" }
        val detail = LogRedactor.redact(warning).trim()
        return SubscriptionFailureNotice(
            title = if (isChinese) "订阅更新需要注意：$name" else "Subscription update needs attention: $name",
            contentText = detail.take(180),
            bigText = detail + "\n" + if (isChinese) "更新路径：${SubscriptionUpdatePolicy.routeLabel(path, true)}" else "Update path: ${SubscriptionUpdatePolicy.routeLabel(path, false)}",
            path = path,
            targetScreen = TARGET_SCREEN,
        )
    }

    fun buildFailureNotice(
        subscriptionName: String,
        reason: String,
        path: UpdatePath?,
        isChinese: Boolean = true,
    ): SubscriptionFailureNotice {
        val name = LogRedactor.redact(subscriptionName).trim().ifBlank { if (isChinese) "订阅" else "Subscription" }
        val detail = LogRedactor.redact(reason).trim().ifBlank { if (isChinese) "未知错误" else "Unknown error" }
        val pathLabel = path?.let { SubscriptionUpdatePolicy.routeLabel(it, isChinese) }
            ?: if (isChinese) "未知" else "unknown"
        val keepLabel = if (isChinese) {
            SubscriptionUpdatePolicy.OLD_PROFILES_KEPT_ZH
        } else {
            SubscriptionUpdatePolicy.OLD_PROFILES_KEPT_EN
        }
        val title = if (isChinese) "订阅更新失败：$name" else "Subscription update failed: $name"
        val bigText = buildString {
            append(detail)
            if (!detail.contains(keepLabel)) {
                append('\n').append(if (isChinese) "$keepLabel；节点未改动" else "$keepLabel; profiles unchanged")
            }
            append('\n').append(if (isChinese) "更新路径：$pathLabel" else "Update path: $pathLabel")
        }
        return SubscriptionFailureNotice(
            title = title,
            contentText = detail.take(180),
            bigText = bigText,
            path = path,
            targetScreen = TARGET_SCREEN,
        )
    }
}
