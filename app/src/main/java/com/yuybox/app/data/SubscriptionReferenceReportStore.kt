package com.yuybox.app.data

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * 1.0.16 第八轮：订阅刷新引用清理/迁移 warning 的按订阅存储。
 *
 * 旧实现是全局单一 [AtomicReference]，刷新 A 产生 warning 后刷新 B 会把全局报告覆盖掉，
 * A 尚未被读取/展示的 warning 丢失（多订阅警告互相覆盖）。改为按 subscriptionId 独立保存，
 * 同时保留一个全局最近报告供删除分组/去重等非订阅路径使用。
 */
class SubscriptionReferenceReportStore {
    private val bySubscription = ConcurrentHashMap<String, List<String>>()
    private val global = AtomicReference<List<String>>(emptyList())

    /** 写入某订阅本次刷新产出的 warning（不影响其他订阅的 warning）。 */
    fun setForSubscription(subscriptionId: String, reports: List<String>) {
        if (subscriptionId.isBlank()) {
            global.set(reports)
        } else {
            bySubscription[subscriptionId] = reports
        }
    }

    /** 读取指定订阅的 warning；subscriptionId 为空时返回全局最近报告。 */
    fun forSubscription(subscriptionId: String?): List<String> =
        if (subscriptionId.isNullOrBlank()) global.get() else bySubscription[subscriptionId].orEmpty()

    /** 非订阅路径（删除节点/分组/去重）的全局清理报告。 */
    fun setGlobal(reports: List<String>) {
        global.set(reports)
    }

    /** 删除订阅时清掉其 warning，避免同 id 重建后读到旧报告。 */
    fun removeSubscription(subscriptionId: String) {
        bySubscription.remove(subscriptionId)
    }
}
