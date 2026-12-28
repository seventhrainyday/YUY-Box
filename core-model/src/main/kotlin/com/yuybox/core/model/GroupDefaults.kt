package com.yuybox.core.model

/**
 * 分组默认成员（[ProxyGroup.defaultMemberId]）的统一解析与排序规则，三内核生成器共用。
 *
 * 优先级：组上显式设置的 defaultMemberId（且仍在可用成员内）→ 当前 selectedProfileId（若属于该组）
 * → 成员列表首项。这样用户在组内切节点（selectOutbound）后会把默认成员持久化到组上，
 * reload / 重启 / 换内核后配置仍按同一成员生成，选中不漂移。
 */
object GroupDefaults {
    /** 解析组的默认成员 id；成员为空返回 null。 */
    fun resolveDefaultMemberId(
        group: ProxyGroup,
        memberIds: List<String>,
        selectedMemberId: String? = null,
    ): String? {
        if (memberIds.isEmpty()) return null
        group.defaultMemberId?.trim()?.takeIf { it.isNotEmpty() }?.let { preferred ->
            if (preferred in memberIds) return preferred
        }
        selectedMemberId?.trim()?.takeIf { it.isNotEmpty() && it in memberIds }?.let { return it }
        return memberIds.first()
    }

    /** 把默认成员排到列表首位（其他成员保持原顺序）；defaultId 为空或不在列表时原样返回。 */
    fun <T> orderDefaultFirst(items: List<T>, defaultId: String?, idOf: (T) -> String): List<T> {
        if (defaultId.isNullOrEmpty() || items.size < 2) return items
        val index = items.indexOfFirst { idOf(it) == defaultId }
        if (index <= 0) return items
        return listOf(items[index]) + items.filterIndexed { i, _ -> i != index }
    }

    /** 组上显式设置的默认成员是否等于 [memberId]。 */
    fun isDefaultMember(group: ProxyGroup, memberId: String): Boolean =
        group.defaultMemberId?.trim() == memberId
}

/**
 * 分组类型转换时的字段迁移：不同组类型使用的字段不同，转换时补齐/清空对应字段，
 * 避免遗留悬空引用（CHAIN members 引用的节点已移出组、FOLDER 仍带 defaultMemberId 等）。
 */
object GroupTypeMigration {
    fun migrate(existing: ProxyGroup, incoming: ProxyGroup, memberProfileIds: List<String>): ProxyGroup {
        if (existing.type == incoming.type) return incoming
        val validDefault = incoming.defaultMemberId?.trim()?.takeIf { it.isNotEmpty() && it in memberProfileIds }
        return when (incoming.type) {
            GroupType.CHAIN -> incoming.copy(
                // FOLDER/SELECTOR/URL_TEST → CHAIN：members 为空时用组内节点补齐，默认成员字段不适用。
                members = incoming.members.ifEmpty { memberProfileIds },
                defaultMemberId = null,
            )
            GroupType.FOLDER -> incoming.copy(members = emptyList(), defaultMemberId = null)
            GroupType.SELECTOR, GroupType.URL_TEST -> incoming.copy(
                members = emptyList(),
                defaultMemberId = validDefault,
            )
        }
    }
}
