package com.yuybox.app.ui.state

import com.yuybox.core.config.ChainTags
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile

/**
 * 链式构建器的可测试草稿状态：有序跳列表（节点 id 或 `group:<id>`）。
 * UI 只负责展示与拖拽手势，增删/移动/去重逻辑都在这里，便于单测。
 */
data class ChainDraft(
    val groupId: String = "",
    val name: String = "",
    val members: List<String> = emptyList(),
    val createdAt: Long = 0L,
) {
    /** 添加节点跳（裸节点 id）；重复或空 id 不重复添加。 */
    fun addNode(profileId: String): ChainDraft {
        val id = profileId.trim()
        if (id.isEmpty() || id in members) return this
        return copy(members = members + id)
    }

    /** 添加分组跳（保存为 `group:<id>`，与 CHAIN 契约一致）。分组跳只能作为首跳，因此插到最前。 */
    fun addGroup(groupId: String): ChainDraft {
        val id = groupId.trim()
        if (id.isEmpty()) return this
        val ref = if (id.startsWith("group:")) id else "group:$id"
        if (ref in members) return this
        return copy(members = listOf(ref) + members)
    }

    fun removeAt(index: Int): ChainDraft {
        if (index !in members.indices) return this
        return copy(members = members.filterIndexed { i, _ -> i != index })
    }

    /** 拖拽重排：把 [from] 移到 [to]（两端越界自动收敛，非法 from 不修改）。 */
    fun move(from: Int, to: Int): ChainDraft {
        if (from !in members.indices) return this
        val target = to.coerceIn(0, members.lastIndex)
        if (target == from) return this
        val list = members.toMutableList()
        val item = list.removeAt(from)
        list.add(target, item)
        return copy(members = list)
    }

    fun toGroup(): ProxyGroup = ProxyGroup(
        id = groupId,
        name = name.trim().ifBlank { "未命名链路" },
        type = GroupType.CHAIN,
        members = members,
        createdAt = createdAt,
    )

    companion object {
        fun fromGroup(group: ProxyGroup): ChainDraft = ChainDraft(
            groupId = group.id,
            name = group.name,
            members = group.members,
            createdAt = group.createdAt,
        )
    }
}

/**
 * 在尚未连接/配置未生成时按契约推算链跳出站 tag（与 ConfigGenerator 一致）：
 * 节点跳用 [ChainTags.hopTag]（下标为 members 下标），组跳用分组出站 tag，
 * 嵌套 CHAIN 取嵌套链末跳 tag。生成器已输出的 tag 优先（见 [known] 参数）。
 */
object ChainTagsResolver {
    fun hopTags(
        group: ProxyGroup,
        groups: List<ProxyGroup>,
        profiles: List<ProxyProfile>,
        known: Map<String, List<String>> = emptyMap(),
    ): List<String> = hopTagsInternal(group, groups, profiles, known, HashSet())

    private fun hopTagsInternal(
        group: ProxyGroup,
        groups: List<ProxyGroup>,
        profiles: List<ProxyProfile>,
        known: Map<String, List<String>>,
        visiting: MutableSet<String>,
    ): List<String> {
        known[group.id]?.takeIf { it.isNotEmpty() }?.let { return it }
        if (!visiting.add(group.id)) return emptyList()
        val profilesById = profiles.associateBy { it.id }
        val groupsById = groups.associateBy { it.id }
        val result = ArrayList<String>()
        for ((index, raw) in group.members.withIndex()) {
            val ref = raw.trim()
            if (ref.isEmpty()) continue
            val explicitGroup = ref.startsWith("group:")
            val explicitProfile = ref.startsWith("profile:")
            val id = when {
                explicitGroup -> ref.removePrefix("group:")
                explicitProfile -> ref.removePrefix("profile:")
                else -> ref
            }
            val isGroup = explicitGroup || (!explicitProfile && profilesById[id] == null && groupsById[id] != null)
            if (isGroup) {
                val hopGroup = groupsById[id]
                if (hopGroup != null) {
                    if (hopGroup.type == GroupType.CHAIN) {
                        val last = hopTagsInternal(hopGroup, groups, profiles, known, visiting).lastOrNull()
                        if (last != null) result += last
                    } else {
                        result += "g_" + id.filter { it.isLetterOrDigit() || it == '_' }
                    }
                }
            } else {
                result += ChainTags.hopTag(group.id, index)
            }
        }
        visiting.remove(group.id)
        return result
    }
}

/** 主页/链式构建器共用的链路跳展示信息（名称、类型、延迟 tag、缺失标记）。 */
object ChainView {
    data class Hop(
        val reference: String,
        val name: String,
        val type: String,
        val isGroup: Boolean,
        val missing: Boolean,
        val tag: String?,
    )

    fun hops(
        group: ProxyGroup,
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup>,
        known: Map<String, List<String>> = emptyMap(),
    ): List<Hop> {
        val profilesById = profiles.associateBy { it.id }
        val groupsById = groups.associateBy { it.id }
        val tags = known[group.id]?.takeIf { it.isNotEmpty() }
            ?: ChainTagsResolver.hopTags(group, groups, profiles, known)
        return group.members.mapIndexed { index, raw ->
            val ref = raw.trim()
            val explicitGroup = ref.startsWith("group:")
            val explicitProfile = ref.startsWith("profile:")
            val id = when {
                explicitGroup -> ref.removePrefix("group:")
                explicitProfile -> ref.removePrefix("profile:")
                else -> ref
            }
            val profile = if (explicitGroup) null else profilesById[id]
            val hopGroup = if (!explicitProfile && (explicitGroup || profile == null)) groupsById[id] else null
            when {
                profile != null -> Hop(
                    reference = ref,
                    name = profile.name.ifBlank { profile.id },
                    type = profile.type,
                    isGroup = false,
                    missing = false,
                    tag = tags.getOrNull(index),
                )
                hopGroup != null -> Hop(
                    reference = ref,
                    name = hopGroup.name,
                    type = hopGroup.type.name,
                    isGroup = true,
                    missing = false,
                    tag = tags.getOrNull(index),
                )
                else -> Hop(
                    reference = ref,
                    name = ref.ifBlank { "?" },
                    type = "",
                    isGroup = false,
                    missing = true,
                    tag = tags.getOrNull(index),
                )
            }
        }
    }
}
