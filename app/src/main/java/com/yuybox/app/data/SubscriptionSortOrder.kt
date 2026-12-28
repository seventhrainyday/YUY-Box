package com.yuybox.app.data

import com.yuybox.core.model.ProxyProfile

/**
 * 1.0.14 #8：订阅刷新替换节点时保留旧节点的手动顺序，并避免多个订阅 sortOrder 撞号。
 * - 通过 idMap（旧 id → 新 id）把旧 sortOrder 迁到新 profile；
 * - 新出现/映射不到的节点排在当前全局最大 sortOrder 之后；
 * - 不修改其他订阅/手动节点的 sortOrder，保证全局唯一、不撞号。
 */
object SubscriptionSortOrder {
    fun assign(
        oldProfiles: List<ProxyProfile>,
        idMap: Map<String, String>,
        remapped: List<ProxyProfile>,
        otherSortOrders: List<Int>,
    ): Map<String, Int> {
        val oldSortById = oldProfiles.associate { it.id to it.sortOrder }
        val newIds = remapped.map { it.id }.toSet()
        val retained = HashMap<String, Int>()
        for ((oldId, newId) in idMap) {
            if (newId in newIds) {
                val oldSort = oldSortById[oldId] ?: continue
                // 多个旧 id 映射到同一新 id 时取较小（更靠前）的排序值
                retained[newId] = minOf(retained[newId] ?: Int.MAX_VALUE, oldSort)
            }
        }
        // 未走 idMap 但 id 未变的节点（例如同 id 保留）也保留旧顺序
        for (p in remapped) {
            if (p.id in oldSortById && p.id !in retained) retained[p.id] = oldSortById.getValue(p.id)
        }
        val used = HashSet<Int>()
        otherSortOrders.forEach { used += it }
        val result = HashMap<String, Int>()
        // 先保留旧 order（若与其他订阅/手动节点撞号则不保留，交给后面顺延）
        for (p in remapped) {
            val kept = retained[p.id] ?: continue
            if (used.add(kept)) result[p.id] = kept
        }
        var next = (used.maxOrNull() ?: -1) + 1
        for (p in remapped) {
            if (p.id in result) continue
            while (used.contains(next)) next++
            result[p.id] = next
            used.add(next)
            next++
        }
        return result
    }
}
