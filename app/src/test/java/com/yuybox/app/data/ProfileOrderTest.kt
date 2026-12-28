package com.yuybox.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** 节点手动排序的纯逻辑单测：移动算法、写回编号、过滤下不误写其他节点。 */
class ProfileOrderTest {
    @Test
    fun moveReordersAndClampsTarget() {
        val ids = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "c", "a", "d"), ProfileOrder.move(ids, 0, 2))
        assertEquals(listOf("d", "a", "b", "c"), ProfileOrder.move(ids, 3, 0))
        assertEquals(listOf("a", "d", "b", "c"), ProfileOrder.move(ids, 3, 1))
        assertEquals(ids, ProfileOrder.move(ids, 1, 1))
        assertEquals(ids, ProfileOrder.move(ids, -1, 2))
        assertEquals(ids, ProfileOrder.move(ids, 4, 2))
        assertEquals(listOf("b", "c", "d", "a"), ProfileOrder.move(ids, 0, 99))
    }

    @Test
    fun fullOrderWriteBackRenumbersSortOrder() {
        val all = listOf("a", "b", "c")
        assertEquals(
            listOf("c" to 0, "a" to 1, "b" to 2),
            ProfileOrder.renumbered(all, listOf("c", "a", "b")),
        )
        val partial = ProfileOrder.renumbered(
            listOf("a1", "a2", "b1", "a3", "b2"),
            listOf("a2", "a3", "a1"),
        )
        assertEquals(listOf("a2", "a3", "b1", "a1", "b2"), partial.map { it.first })
        assertEquals(listOf(0, 1, 2, 3, 4), partial.map { it.second })
        assertEquals(listOf("a2", "a3", "b1", "a1", "b2").toSet(), partial.map { it.first }.toSet())
    }

    @Test
    fun groupFilteredMoveKeepsOtherGroupsInPlace() {
        val all = listOf("a1", "a2", "b1", "a3", "b2")
        val visible = listOf("a1", "a2", "a3")
        assertEquals(
            listOf("a2", "a3", "b1", "a1", "b2"),
            ProfileOrder.moveVisible(all, visible, 0, 2),
        )
        val b = ProfileOrder.moveVisible(all, listOf("b1", "b2"), 0, 1)
        assertEquals(listOf("a1", "a2", "b2", "a3", "b1"), b)
    }

    @Test
    fun searchFilteredMoveOnlyPermutesVisibleSlots() {
        val all = listOf("a", "b", "c", "d")
        assertEquals(
            listOf("a", "d", "c", "b"),
            ProfileOrder.moveVisible(all, listOf("b", "d"), 0, 1),
        )
    }

    @Test
    fun mergeSubsetNeverDropsOrDuplicatesIds() {
        val all = listOf("a", "b", "c", "d")
        val merged = ProfileOrder.mergeSubset(all, listOf("d", "ghost", "b", "d"))
        assertEquals(listOf("a", "d", "c", "b"), merged)
        assertEquals(all.toSet(), merged.toSet())
        assertEquals(all.size, merged.size)
        assertEquals(all, ProfileOrder.mergeSubset(all, emptyList()))
        assertEquals(all, ProfileOrder.mergeSubset(all, listOf("ghost")))
    }

    @Test
    fun moveVisibleIsNoOpWhenVisibleIndicesAreInvalid() {
        val all = listOf("a", "b", "c")
        assertEquals(all, ProfileOrder.moveVisible(all, listOf("a", "c"), 5, 0))
        assertEquals(all, ProfileOrder.moveVisible(all, listOf("a", "c"), 0, 0))
        assertEquals(all, ProfileOrder.moveVisible(all, listOf("x"), 0, 1))
    }
}
