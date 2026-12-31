package com.yuybox.app.data

import com.yuybox.app.ui.state.ChainDraft
import com.yuybox.app.ui.state.ChainTagsResolver
import com.yuybox.app.ui.state.ChainView
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 链式构建器/主页链路全貌的纯逻辑单测（UI 手势之外的可验证部分）。 */
class ChainUiLogicTest {
    private fun node(id: String, name: String = "node-$id") = ProxyProfile(
        id = id,
        type = Protocols.SHADOWSOCKS,
        name = name,
        server = "example.com",
        port = 8388,
        fields = mapOf(FieldKeys.METHOD to "aes-256-gcm", FieldKeys.PASSWORD to "test-password"),
    )

    @Test
    fun draftAddRemoveAndDragMoveReorder() {
        var draft = ChainDraft(groupId = "chain-1", name = "链路")
        draft = draft.addNode("a").addNode("b").addNode("a") // 重复节点不重复添加
        assertEquals(listOf("a", "b"), draft.members)
        draft = draft.addGroup("sel").addGroup("group:sel")
        assertEquals(listOf("group:sel", "a", "b"), draft.members)
        val base = ChainDraft(members = listOf("a", "b", "c"))
        assertEquals(listOf("b", "c", "a"), base.move(0, 2).members)
        assertEquals(listOf("c", "a", "b"), base.move(2, 0).members)
        assertEquals(base.members, base.move(-1, 0).members)
        assertEquals(listOf("b", "c", "a"), base.move(0, 99).members)
        assertEquals(base.members, base.move(0, 0).members)
        assertEquals(listOf("a", "c"), base.removeAt(1).members)
        assertEquals(base.members, base.removeAt(9).members)
        assertEquals(listOf("group:sel", "a"), draft.removeAt(2).members)
    }

    @Test
    fun draftToGroupRoundTripKeepsOrderAndChainType() {
        val draft = ChainDraft(groupId = "chain-1", name = " 主力 ", members = listOf("a", "group:sel", "b"))
        val group = draft.toGroup()
        assertEquals(GroupType.CHAIN, group.type)
        assertEquals("主力", group.name)
        assertEquals(listOf("a", "group:sel", "b"), group.members)
        assertEquals(draft.copy(name = "主力"), ChainDraft.fromGroup(group))
    }

    @Test
    fun resolverMatchesGeneratorTagsForNodeGroupAndNestedHops() {
        val a = node("a")
        val b = node("b")
        val c = node("c")
        val sel = ProxyGroup(id = "sel", name = "选择组", type = GroupType.SELECTOR)
        val profiles = listOf(a, b, c)
        val simple = ProxyGroup(id = "chain-1", name = "简单链", type = GroupType.CHAIN, members = listOf("a", "b"))
        assertEquals(
            listOf("c_chain1_0", "c_chain1_1"),
            ChainTagsResolver.hopTags(simple, emptyList(), profiles),
        )
        val withGroup = simple.copy(members = listOf("group:sel", "b"))
        assertEquals(
            listOf("g_sel", "c_chain1_1"),
            ChainTagsResolver.hopTags(withGroup, listOf(sel), profiles),
        )
        val inner = ProxyGroup(id = "inner", name = "内链", type = GroupType.CHAIN, members = listOf("a", "b"))
        val outer = ProxyGroup(id = "outer", name = "外链", type = GroupType.CHAIN, members = listOf("group:inner", "c"))
        assertEquals(
            listOf("c_inner_1", "c_outer_1"),
            ChainTagsResolver.hopTags(outer, listOf(inner), profiles),
        )
    }

    @Test
    fun chainViewUsesGeneratedTagsAndReportsMissingHops() {
        val a = node("a", "入口")
        val b = node("b", "出口")
        val sel = ProxyGroup(id = "sel", name = "选择组", type = GroupType.SELECTOR)
        val group = ProxyGroup(id = "chain-1", name = "链路", type = GroupType.CHAIN, members = listOf("group:sel", "b"))
        val known = mapOf("chain-1" to listOf("g_sel", "c_chain1_1"))
        val hops = ChainView.hops(group, listOf(a, b), listOf(sel), known)
        assertEquals(2, hops.size)
        assertTrue(hops[0].isGroup)
        assertEquals("选择组", hops[0].name)
        assertEquals("g_sel", hops[0].tag)
        assertFalse(hops[0].missing)
        assertEquals("出口", hops[1].name)
        assertEquals("c_chain1_1", hops[1].tag)

        val broken = group.copy(members = listOf("group:sel", "ghost"))
        val brokenHops = ChainView.hops(broken, listOf(a, b), listOf(sel), known)
        assertTrue(brokenHops[1].missing)
    }

    @Test
    fun skippedChainNeverBorrowsTheTagsOfAnActiveChain() {
        val active = ProxyGroup("x-y", "Active", GroupType.CHAIN, members = listOf("a", "b"))
        val skipped = active.copy(id = "xy", members = active.members.reversed())
        val known = mapOf(active.id to listOf("c_xy_0", "c_xy_1"))
        val hops = ChainView.hops(skipped, listOf(node("a"), node("b")), listOf(active, skipped), known)
        assertTrue(hops.all { it.tag == null })
        assertTrue(ChainTagsResolver.hopTags(skipped, emptyList(), emptyList(), emptyMap()).isEmpty())
    }
}
