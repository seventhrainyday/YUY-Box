package com.yuybox.app.data

/**
 * 节点手动排序的纯逻辑，拖拽 UI 与仓库写回共用。
 *
 * 手动顺序是「所有节点」的一条全量序列；搜索/分组过滤只是在其上挑出一个可见子集。
 * 过滤状态下拖拽只重排可见节点原本占用的槽位，其他节点（其他分组、未命中的节点、
 * 不同订阅的节点）保持自己的位置，避免把跨组/跨订阅的顺序一起改掉。
 */
object ProfileOrder {
    /** 把 [from] 位置的元素移动到 [to]（越界的目标夹到列表两端，非法源位置返回原列表）。 */
    fun move(ids: List<String>, from: Int, to: Int): List<String> {
        if (from !in ids.indices) return ids
        val target = to.coerceIn(0, ids.lastIndex)
        if (from == target) return ids
        val result = ids.toMutableList()
        val moved = result.removeAt(from)
        result.add(target, moved)
        return result
    }

    /**
     * 把有序子集 [orderedSubset] 写回全量顺序 [allIds]：只替换这些 id 原本占用的槽位。
     * 未知 id 与重复 id 会被忽略；结果始终包含 [allIds] 的全部 id，不丢不重。
     */
    fun mergeSubset(allIds: List<String>, orderedSubset: List<String>): List<String> {
        if (allIds.isEmpty() || orderedSubset.isEmpty()) return allIds
        val subset = orderedSubset.filter { it in allIds }.distinct()
        if (subset.isEmpty()) return allIds
        val subsetSet = subset.toHashSet()
        val slots = allIds.indices.filter { allIds[it] in subsetSet }
        if (slots.size != subset.size) return allIds
        val result = allIds.toMutableList()
        slots.forEachIndexed { position, slot -> result[slot] = subset[position] }
        return result
    }

    /** 仅重排可见列表 [visibleIds] 的第 [from] 项到第 [to] 项，再合并进全量顺序。 */
    fun moveVisible(
        allIds: List<String>,
        visibleIds: List<String>,
        from: Int,
        to: Int,
    ): List<String> {
        val visible = visibleIds.filter { it in allIds }.distinct()
        val moved = move(visible, from, to)
        if (moved == visible) return allIds
        return mergeSubset(allIds, moved)
    }

    /** 写回 repository 的 sortOrder：按全量顺序重编号为 0..n-1。 */
    fun renumbered(allIds: List<String>, orderedSubset: List<String>): List<Pair<String, Int>> =
        mergeSubset(allIds, orderedSubset).mapIndexed { index, id -> id to index }
}
