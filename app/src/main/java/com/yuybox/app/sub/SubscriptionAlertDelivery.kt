package com.yuybox.app.sub

/** Android 通知以 tag + id 为身份；不截断订阅 ID，避免 hash 碰撞互相覆盖。 */
internal object SubscriptionAlertIdentity {
    fun failureTag(subscriptionId: String): String = "yuybox.subscription.failure:$subscriptionId"
    const val SELECTION_TAG = "yuybox.subscription.selection"
}

/** 生产投递与恢复共用的状态转换：投递失败须展示应用内横幅，恢复只撤销自身告警。 */
internal class SubscriptionAlertDelivery(
    private val post: () -> Boolean,
    private val cancel: () -> Unit,
    private val fallback: (String?) -> Unit,
) {
    fun failure(message: String) {
        val delivered = runCatching(post).getOrDefault(false)
        fallback(if (delivered) null else message)
    }

    fun recovered() {
        // 撤销失败也不能阻止应用内旧错误被清理；平台错误由 Android 层记录。
        try { cancel() } finally { fallback(null) }
    }
}
