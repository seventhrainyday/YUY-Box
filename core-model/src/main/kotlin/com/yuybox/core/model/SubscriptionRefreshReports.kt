package com.yuybox.core.model

/**
 * 1.0.16 第八轮：订阅刷新 warning 的纯逻辑汇总（便于行为测试与 repository 共用）：
 * 一次刷新产生的全部 warning = 引用清理报告 + LEGACY detour 迁移提示 + 服务端身份变化提示 +
 * 歧义拒绝映射丢定制提示。repository 把结果写入按订阅独立的报告存储，并由 SubscriptionManager
 * 写入该订阅自己的 lastError（不覆盖其他订阅）。
 */
object SubscriptionRefreshReports {
    fun build(
        oldProfiles: List<ProxyProfile>,
        remapped: List<ProxyProfile>,
        idMap: Map<String, String>,
        cleanupReports: List<String> = emptyList(),
    ): List<String> {
        val oldById = oldProfiles.associateBy { it.id }
        val oldIdByNewId = HashMap<String, String>()
        for ((oldId, newId) in idMap) oldIdByNewId.putIfAbsent(newId, oldId)
        val newIds = remapped.mapTo(HashSet()) { it.id }
        val legacyDetourReports = remapped.mapNotNull { remote ->
            val old = oldIdByNewId[remote.id]?.let { oldById[it] } ?: return@mapNotNull null
            SubscriptionRefreshPolicy.legacyDetourMigrationHint(old, remote, idMap, newIds)
        }
        val serverIdentityReports = SubscriptionRemap.serverIdentityChangeHints(oldProfiles, remapped, idMap)
        val unmappedSimilarReports = SubscriptionRemap.unmappedSimilarNodeHints(oldProfiles, remapped, idMap)
        return cleanupReports + legacyDetourReports + serverIdentityReports + unmappedSimilarReports
    }
}
