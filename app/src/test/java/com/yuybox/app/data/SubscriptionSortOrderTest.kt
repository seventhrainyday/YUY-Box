package com.yuybox.app.data

import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionSortOrderTest {
    private fun p(id: String, sort: Int = 0) = ProxyProfile(id = id, type = "vless", name = id, sortOrder = sort)

    @Test
    fun preservesOldManualOrderAcrossIdRemapAndAvoidsCollisionsWithOtherSubscriptions() {
        val old = listOf(p("old-a", 5), p("old-b", 1))
        val idMap = mapOf("old-a" to "new-a", "old-b" to "new-b")
        val remapped = listOf(p("new-b"), p("new-a"), p("new-c"))
        val otherSorts = listOf(1, 5, 10)
        val assigned = SubscriptionSortOrder.assign(old, idMap, remapped, otherSorts)
        // new-a 原 old-a 的 5 与其他订阅冲突 → 顺延；new-b 原 old-b 的 1 也冲突 → 顺延
        assertTrue(assigned.values.toSet().size == 3)
        assertTrue((assigned.values.toSet() intersect setOf(1, 5, 10)).isEmpty())
        assertEquals(remapped.map { assigned[it.id]!! }.sorted(), assigned.values.sorted())
    }

    @Test
    fun keepsOrderWhenNoCollision() {
        val old = listOf(p("a", 0), p("b", 1))
        val remapped = listOf(p("b"), p("a"))
        val assigned = SubscriptionSortOrder.assign(old, emptyMap(), remapped, listOf(7))
        assertEquals(0, assigned["a"])
        assertEquals(1, assigned["b"])
    }
}
