package com.yuybox.core.config

import com.yuybox.core.model.GroupType
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile

internal fun ProxyProfile.detourId(): String? = detourProfileId?.trim()?.takeIf { it.isNotEmpty() }

/** 同一套前跳依赖用于确认硬引用和收集实际需要写入的出站。 */
internal fun MutableSet<String>.includeDetours(profilesById: Map<String, ProxyProfile>) {
    val pending = ArrayDeque(this)
    while (pending.isNotEmpty()) {
        val target = profilesById[pending.removeFirst()]?.detourId() ?: continue
        if (add(target)) pending.addLast(target)
    }
}

/**
 * 在字段和前跳检查后分配标签。先保留显式引用及其前跳，再处理活动组，最后才是休眠节点。
 * 只返回标签冲突本身，调用方按引用强度报告，并用 [invalidDetours] 剔除失去前跳的节点。
 */
internal fun conflictingProfileIds(
    profilesById: Map<String, ProxyProfile>,
    candidates: Set<String>,
    hardProfileIds: Set<String>,
    groups: List<ProxyGroup>,
    referencedGroupIds: Set<String>,
    tagFor: (String) -> String,
): Set<String> {
    val claimed = HashSet<String>()
    val conflicts = LinkedHashSet<String>()
    val reserved = HashSet<String>()
    for (id in candidates) {
        if (id !in hardProfileIds) continue
        if (claimed.add(tagFor(id))) reserved += id else conflicts += id
    }

    // 整条路径可用时才占用标签。否则失效候选的前跳可能挡住下一个健康成员。
    val path = LinkedHashMap<String, String>()
    val blocked = HashSet<String>()
    fun reserve(id: String) {
        if (id in reserved || id in blocked || id in conflicts) return
        path.clear()
        var cursor: String? = id
        while (cursor != null && cursor !in reserved) {
            if (cursor !in candidates || cursor in blocked || cursor in conflicts) {
                blocked += path.values
                return
            }
            val tag = tagFor(cursor)
            if (tag in claimed) {
                conflicts += cursor
                blocked += path.values
                return
            }
            // 同一路径上的两个节点不能共用标签。拒绝依赖者，前跳仍可供别的路径使用。
            val dependent = path.putIfAbsent(tag, cursor)
            if (dependent != null) {
                conflicts += dependent
                return
            }
            cursor = profilesById.getValue(cursor).detourId()
        }
        claimed += path.keys
        reserved += path.values
    }
    // 只给仍属于该选择组的默认成员及其完整前跳留位。显式选中和规则固定的节点始终优先。
    fun reserveDefaults(active: Boolean) {
        for (group in groups) {
            if (group.type != GroupType.SELECTOR || (group.id in referencedGroupIds) != active) continue
            val id = group.defaultMemberId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (id in candidates && profilesById.getValue(id).groupId == group.id) reserve(id)
        }
    }
    reserveDefaults(active = true)
    for (id in candidates) if (profilesById.getValue(id).groupId in referencedGroupIds) reserve(id)
    reserveDefaults(active = false)
    for (id in candidates) reserve(id)
    return conflicts
}

/** 在内核特有的字段校验之后检查完整路径。每条路径只走一次，避免长链递归和反复全表扫描。 */
internal fun invalidDetours(profilesById: Map<String, ProxyProfile>, candidates: Set<String>): Map<String, String> {
    val checked = HashSet<String>()
    val errors = LinkedHashMap<String, String>()
    for (id in candidates) {
        if (id in checked || profilesById.getValue(id).detourId() == null) continue
        val path = LinkedHashSet<String>()
        var current: String? = id
        while (current != null && current in candidates && current !in checked && path.add(current)) {
            current = profilesById.getValue(current).detourId()
        }
        checked.addAll(path)
        if (current == null || (current in candidates && current !in path && current !in errors)) continue

        // 从第一次重复的节点开始才是环，其余节点只是依赖了不可用的前跳。
        var cycle = false
        for (member in path) {
            if (member == current) cycle = true
            errors[member] = if (cycle) "DETOUR_CYCLE" else "MISSING_DETOUR"
        }
    }
    return errors
}
