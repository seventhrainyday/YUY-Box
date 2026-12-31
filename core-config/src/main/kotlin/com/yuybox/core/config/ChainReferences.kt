package com.yuybox.core.config

import com.yuybox.core.model.GroupType
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProxyGroup

/** 校验和生成共用同一套跳引用解析。裸 id 同名时优先节点，带前缀时只查指定类型。 */
internal class ChainReferences(
    private val groups: List<ProxyGroup>,
    private val groupIndex: Map<String, Int>,
    private val profileIndex: Map<String, Int>,
) {
    /** 返回 id 与分组类型。节点的类型为 null，缺失引用由调用方定位到原始成员。 */
    fun parse(raw: String): Pair<String, GroupType?>? {
        val ref = raw.trim()
        if (ref.isEmpty()) return null
        if (OutboundRefs.isProfile(ref)) {
            val id = OutboundRefs.profileId(ref)
            return if (id in profileIndex) id to null else null
        }
        if (ref in profileIndex && !OutboundRefs.isGroup(ref)) return ref to null
        val id = OutboundRefs.groupId(ref)
        return groupIndex[id]?.let { id to groups[it].type }
    }

    /** 保留组跳和直接选中/规则引用的区别。共享子链和环只需访问一次。 */
    fun collectHops(roots: Set<String>, onProfile: (String) -> Unit): Set<String> {
        val pending = ArrayDeque(roots)
        val hops = HashSet<String>()
        while (pending.isNotEmpty()) {
            val group = groups[groupIndex[pending.removeFirst()] ?: continue]
            if (group.type != GroupType.CHAIN) continue
            for (member in group.members) {
                val (id, type) = parse(member) ?: continue
                if (type == null) {
                    onProfile(id)
                } else if (hops.add(id) && type == GroupType.CHAIN && id !in roots) {
                    pending.addLast(id)
                }
            }
        }
        return hops
    }
}
