package com.yuybox.core.config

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
