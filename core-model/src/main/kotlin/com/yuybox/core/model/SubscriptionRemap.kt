package com.yuybox.core.model

/**
 * 订阅刷新后保留跨表引用：节点 id 由 [SubscriptionIds] 重新生成（确定性 id）时，
 * 把 CHAIN 组 members、分组 defaultMemberId、规则 `profile:<old>`、选中节点以及其他节点的
 * detourProfileId 从旧 id 同步映射到新 id。纯 JVM 函数，便于单测；repository 在落库事务内调用。
 *
 * 注意：`selectedProfileId` 若为 CHAIN 组 id 不能被节点映射覆盖（组 id 不随订阅刷新变化）。
 */
object SubscriptionRemap {
    /**
     * 计算旧订阅节点 id → 新确定性 id 的映射。
     * 1. 新节点 id 与旧 id 相同（节点内容未变，确定性 id 稳定）时直接保持；
     * 2. 否则按名称匹配（订阅刷新常保留节点名称），但名称匹配必须叠加协议/服务器/端口核对：
     *    同名但换了服务器/协议/端口的条目视为不同节点，不做映射（避免把引用悄悄指到另一个节点）；
     *    多个同名且端点一致时优先全部 fields 也一致者，仍无法唯一确定则不做映射；
     * 3. 1.0.16 升级首刷：节点 id 哈希纳入名称后，旧版（不含名称的 id）节点在首刷时 id 必然变化；
     *    用户改过名或上游改名时名称匹配也会落空。对仍未匹配的旧节点按连接指纹
     *    （协议 + 服务器 + 端口 + 全部 fields，忽略名称）匹配尚未被认领的新节点，
     *    只有唯一候选才迁移，保住 enabled/groupId/tags/改名/engineOverride/detour 等本地定制；
     * 4. 仍无法唯一匹配则不做映射（保持旧 id，让配置生成报错而不是悄悄指向别的节点）。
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
        // 剩余旧节点按名称匹配尚未被认领的新节点；必须同时核对协议/服务器/端口。
        val remainingNew = newProfiles.filter { it.id !in claimedNewIds }.toMutableList()
        val stillUnmatched = ArrayList<ProxyProfile>()
        for (old in unmatchedOld) {
            val sameName = remainingNew.filter { it.name == old.name && it.name.isNotBlank() }
            val endpointMatches = sameName.filter {
                it.type == old.type && it.server == old.server && it.port == old.port
            }
            val chosen = when {
                endpointMatches.size == 1 -> endpointMatches.single()
                endpointMatches.size > 1 -> endpointMatches.filter { it.fields == old.fields }.singleOrNull()
                else -> null
            }
            if (chosen != null) {
                result[old.id] = chosen.id
                remainingNew.remove(chosen)
            } else {
                stillUnmatched += old
            }
        }
        // 3. 升级首刷兜底：忽略名称，按连接指纹（协议+服务器+端口+全部 fields）匹配；
        //    同一指纹有多个候选时无法确定归属，宁可不迁移，避免把本地定制套到别的节点上。
        for (old in stillUnmatched) {
            val candidates = remainingNew.filter { sameConnectionIgnoringName(it, old) }
            if (candidates.size != 1) continue
            val chosen = candidates.single()
            result[old.id] = chosen.id
            remainingNew.remove(chosen)
        }
        // 旧 id 与新 id 相同的条目无需改写，但保留映射以统一处理。
        return result
    }

    /** 连接指纹是否一致：协议 + 服务器 + 端口 + 全部 fields，忽略名称（旧版 id 哈希不含名称）。 */
    fun sameConnectionIgnoringName(a: ProxyProfile, b: ProxyProfile): Boolean =
        a.type.trim().lowercase() == b.type.trim().lowercase() &&
            a.server.trim().lowercase() == b.server.trim().lowercase() &&
            a.port == b.port &&
            a.fields == b.fields

    /**
     * 通过旧 id 映射 CHAIN 组的 members（保留 `profile:` / `group:` 前缀；组引用不变），
     * 并同步重映射各组的 defaultMemberId（SELECTOR / URL_TEST 的默认成员，见 [remapGroupDefaults]）。
     */
    fun remapChainGroups(groups: List<ProxyGroup>, idMap: Map<String, String>): List<ProxyGroup> {
        if (idMap.isEmpty()) return groups
        val withMembers = groups.map { group ->
            if (group.type != GroupType.CHAIN) {
                group
            } else {
                val mapped = group.members.map { remapChainMember(it, idMap) }
                if (mapped == group.members) group else group.copy(members = mapped)
            }
        }
        return remapGroupDefaults(withMembers, idMap)
    }

    /**
     * 重映射组上的 defaultMemberId（节点 id → 新 id），避免订阅刷新后默认成员留下悬空旧 id。
     * 未映射的 id 原样保留：节点已消失的情况由 [SubscriptionReferenceCleanup.clean] 清除。
     */
    fun remapGroupDefaults(groups: List<ProxyGroup>, idMap: Map<String, String>): List<ProxyGroup> {
        if (idMap.isEmpty()) return groups
        return groups.map { group ->
            val current = group.defaultMemberId
            val mapped = current?.trim()?.takeIf { it.isNotEmpty() }?.let { idMap[it] }
            if (mapped == null || mapped == current) group else group.copy(defaultMemberId = mapped)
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
