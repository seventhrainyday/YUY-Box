package com.yuybox.core.model

/**
 * 订阅刷新后保留跨表引用：节点 id 由 [SubscriptionIds] 重新生成（确定性 id）时，
 * 把 CHAIN 组 members、规则 `profile:<old>`、选中节点以及其他节点的 detourProfileId
 * 从旧 id 同步映射到新 id。纯 JVM 函数，便于单测；repository 在落库事务内调用。
 *
 * 注意：`selectedProfileId` 若为 CHAIN 组 id 不能被节点映射覆盖（组 id 不随订阅刷新变化）。
 */
object SubscriptionRemap {
    /**
     * 计算旧订阅节点 id → 新确定性 id 的映射。
     * 1. 新节点 id 与旧 id 相同（节点内容未变，确定性 id 稳定）时直接保持；
     * 2. 否则按名称匹配（订阅刷新常保留节点名称），多个同名时优先 type/server/port 一致者；
     * 3. 仍无法唯一匹配则不做映射（保持旧 id，让配置生成报错而不是悄悄指向别的节点）。
     */
    fun buildProfileIdMap(oldProfiles: List<ProxyProfile>, newProfiles: List<ProxyProfile>): Map<String, String> {
        if (oldProfiles.isEmpty() || newProfiles.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        val newById = newProfiles.associateBy { it.id }
        val claimedNewIds = HashSet<String>()
        val unmatchedOld = ArrayList<ProxyProfile>()
        for (old in oldProfiles) {
            val same = newById[old.id]
            if (same != null) {
                result[old.id] = same.id
                claimedNewIds += same.id
            } else {
                unmatchedOld += old
            }
        }
        // 剩余旧节点按名称匹配尚未被认领的新节点。
        val remainingNew = newProfiles.filter { it.id !in claimedNewIds }.toMutableList()
        for (old in unmatchedOld) {
            val sameName = remainingNew.filter { it.name == old.name && it.name.isNotBlank() }
            val chosen = when {
                sameName.size == 1 -> sameName.first()
                sameName.size > 1 -> {
                    val exact = sameName.filter {
                        it.type == old.type && it.server == old.server && it.port == old.port && it.fields == old.fields
                    }
                    exact.singleOrNull()
                        ?: sameName.filter { it.type == old.type && it.server == old.server && it.port == old.port }.singleOrNull()
                }
                else -> null
            }
            if (chosen != null) {
                result[old.id] = chosen.id
                remainingNew.remove(chosen)
            }
        }
        // 旧 id 与新 id 相同的条目无需改写，但保留映射以统一处理。
        return result
    }

    /** 通过旧 id 映射 CHAIN 组的 members（保留 `profile:` / `group:` 前缀；组引用不变）。 */
    fun remapChainGroups(groups: List<ProxyGroup>, idMap: Map<String, String>): List<ProxyGroup> {
        if (idMap.isEmpty()) return groups
        return groups.map { group ->
            if (group.type != GroupType.CHAIN) {
                group
            } else {
                val mapped = group.members.map { remapChainMember(it, idMap) }
                if (mapped == group.members) group else group.copy(members = mapped)
            }
        }
    }

    /** 重映射单个 CHAIN member：`group:` 前缀不动，`profile:` 前缀保留，裸 id 直接替换。 */
    fun remapChainMember(raw: String, idMap: Map<String, String>): String {
        if (idMap.isEmpty()) return raw
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("group:")) return raw
        if (trimmed.startsWith("profile:")) {
            val id = OutboundRefs.profileId(trimmed)
            val mapped = idMap[id] ?: return raw
            return OutboundRefs.profile(mapped)
        }
        val trimmedId = idMap[trimmed] ?: return raw
        return trimmedId
    }

    /** 重映射规则中 `profile:<old>` 出站；`group:` / 内置出站不变。 */
    fun remapRules(rules: List<RouteRule>, idMap: Map<String, String>): List<RouteRule> {
        if (idMap.isEmpty()) return rules
        return rules.map { rule ->
            if (!OutboundRefs.isProfile(rule.outbound)) {
                rule
            } else {
                val oldId = OutboundRefs.profileId(rule.outbound)
                val mapped = idMap[oldId]
                if (mapped == null) rule else rule.copy(outbound = OutboundRefs.profile(mapped))
            }
        }
    }

    /**
     * 选中节点重映射：
     * - 选中项等于旧节点 id 且存在映射 → 新 id；
     * - 选中项是被替换订阅的旧节点但已消失（无映射）→ [fallbackId]（与旧行为一致重置到首个新节点）；
     * - 选中项是 CHAIN 组 id / 其他节点 / 为空 → 保持不变。
     */
    fun remapSelected(
        selectedProfileId: String?,
        idMap: Map<String, String>,
        replacedOldIds: Set<String>,
        fallbackId: String?,
    ): String? {
        if (selectedProfileId == null) return null
        idMap[selectedProfileId]?.let { return it }
        if (selectedProfileId in replacedOldIds) return fallbackId
        return selectedProfileId
    }

    /** 其他节点（手动节点/其他订阅）的 detourProfileId 若指向被替换的旧订阅节点，也同步映射。 */
    fun remapProfileDetours(profiles: List<ProxyProfile>, idMap: Map<String, String>): List<ProxyProfile> {
        if (idMap.isEmpty()) return profiles
        return profiles.map { profile ->
            val oldDetour = profile.detourProfileId
            val mapped = oldDetour?.let { idMap[it] }
            if (oldDetour == null || mapped == null || mapped == oldDetour) profile
            else profile.copy(detourProfileId = mapped)
        }
    }
}
