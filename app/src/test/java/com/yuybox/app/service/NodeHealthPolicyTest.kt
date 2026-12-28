package com.yuybox.app.service

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.15 #1 节点健康检查策略 JVM 单测：
 * 连续失败 3 次触发、URL_TEST/CHAIN 组不接管、候选范围与延迟挑选、无候选、
 * 息屏间隔拉长、开关默认值、通知文案包含原因与新节点。
 */
class NodeHealthPolicyTest {

    private fun profile(
        id: String,
        name: String = id,
        groupId: String? = null,
        subscriptionId: String? = null,
        enabled: Boolean = true,
        sortOrder: Int = 0,
        type: String = "vless",
    ): ProxyProfile = ProxyProfile(
        id = id,
        type = type,
        name = name,
        server = "example.com",
        port = 443,
        groupId = groupId,
        subscriptionId = subscriptionId,
        enabled = enabled,
        sortOrder = sortOrder,
    )

    private fun group(id: String, type: GroupType): ProxyGroup = ProxyGroup(id = id, name = id, type = type)

    @Test
    fun threeConsecutiveFailuresTriggerFailoverAndSuccessResetsCounter() {
        val tracker = NodeHealthTracker()
        assertEquals(NodeHealthDecision.FailureCounted(1), tracker.onProbe(HealthProbeOutcome.FAILURE))
        assertEquals(NodeHealthDecision.FailureCounted(2), tracker.onProbe(HealthProbeOutcome.FAILURE))
        assertEquals(NodeHealthDecision.Failover(3), tracker.onProbe(HealthProbeOutcome.FAILURE))
        // 达到阈值触发一次转移后计数清零，下一次失败重新从 1 开始。
        assertEquals(NodeHealthDecision.FailureCounted(1), tracker.onProbe(HealthProbeOutcome.FAILURE))

        val reset = NodeHealthTracker()
        reset.onProbe(HealthProbeOutcome.FAILURE)
        reset.onProbe(HealthProbeOutcome.FAILURE)
        assertEquals(NodeHealthDecision.Healthy, reset.onProbe(HealthProbeOutcome.SUCCESS))
        assertEquals(0, reset.consecutiveFailures)
        assertEquals(NodeHealthDecision.FailureCounted(1), reset.onProbe(HealthProbeOutcome.FAILURE))
    }

    @Test
    fun urlTestAndChainGroupsAreNotTakenOver() {
        val profileInUrlTest = profile("p_ut", groupId = "g_ut")
        val profileInChain = profile("p_chain", groupId = "g_chain")
        val profileInSelector = profile("p_sel", groupId = "g_sel")
        val groups = listOf(
            group("g_ut", GroupType.URL_TEST),
            group("g_chain", GroupType.CHAIN),
            group("g_sel", GroupType.SELECTOR),
        )

        assertFalse(NodeHealthPolicy.isEnabled(true, "g_ut", listOf(profileInUrlTest), groups, RouteMode.RULE))
        assertFalse(NodeHealthPolicy.isEnabled(true, "p_ut", listOf(profileInUrlTest), groups, RouteMode.RULE))
        assertFalse(NodeHealthPolicy.isEnabled(true, "g_chain", listOf(profileInChain), groups, RouteMode.RULE))
        assertFalse(NodeHealthPolicy.isEnabled(true, "p_chain", listOf(profileInChain), groups, RouteMode.RULE))
        assertTrue(NodeHealthPolicy.isEnabled(true, "p_sel", listOf(profileInSelector), groups, RouteMode.RULE))
        // 关闭开关、直连路由模式都不探活/不接管。
        assertFalse(NodeHealthPolicy.isEnabled(false, "p_sel", listOf(profileInSelector), groups, RouteMode.RULE))
        assertFalse(NodeHealthPolicy.isEnabled(true, "p_sel", listOf(profileInSelector), groups, RouteMode.DIRECT))
        // URL_TEST/CHAIN 组的候选范围为空（不重复接管）。
        assertTrue(NodeHealthPolicy.candidates(listOf(profileInUrlTest, profile("p2", groupId = "g_ut")), profileInUrlTest, groups).isEmpty())
        assertTrue(NodeHealthPolicy.candidates(listOf(profileInChain, profile("p2", groupId = "g_chain")), profileInChain, groups).isEmpty())
    }

    @Test
    fun candidatesStayInSameGroupOrSubscriptionAndSkipCurrentFailedDisabled() {
        val current = profile("cur", "当前", subscriptionId = "sub", sortOrder = 0)
        val failed = profile("failed", "失败", subscriptionId = "sub", sortOrder = 1)
        val usable = profile("usable", "可用", subscriptionId = "sub", sortOrder = 2)
        val disabled = profile("disabled", "禁用", subscriptionId = "sub", enabled = false, sortOrder = 3)
        val grouped = profile("grouped", "分组", subscriptionId = "sub", groupId = "g", sortOrder = 4)
        val otherSub = profile("other", "其它订阅", subscriptionId = "sub2", sortOrder = 5)
        val profiles = listOf(current, failed, usable, disabled, grouped, otherSub)

        val candidates = NodeHealthPolicy.candidates(
            profiles = profiles,
            current = current,
            groups = listOf(group("g", GroupType.SELECTOR)),
            excludedIds = setOf(failed.id),
        )
        assertEquals(listOf("usable"), candidates.map { it.id })
        // 当前节点不会被选为候选。
        assertTrue(NodeHealthPolicy.candidates(listOf(current), current, emptyList()).isEmpty())
    }

    @Test
    fun selectorAndFolderCandidatesComeOnlyFromTheirGroup() {
        val groups = listOf(group("g", GroupType.SELECTOR), group("f", GroupType.FOLDER))
        val selectorCurrent = profile("s1", "S1", groupId = "g")
        val selectorOther = profile("s2", "S2", groupId = "g")
        val selectorCandidates = NodeHealthPolicy.candidates(
            profiles = listOf(selectorCurrent, selectorOther, profile("x", "X")),
            current = selectorCurrent,
            groups = groups,
        )
        assertEquals(listOf("s2"), selectorCandidates.map { it.id })

        val folderCurrent = profile("f1", "F1", groupId = "f")
        val folderOther = profile("f2", "F2", groupId = "f")
        val folderCandidates = NodeHealthPolicy.candidates(
            profiles = listOf(folderCurrent, folderOther, profile("x", "X")),
            current = folderCurrent,
            groups = groups,
        )
        assertEquals(listOf("f2"), folderCandidates.map { it.id })
    }

    @Test
    fun lowestPositiveLatencyWinsWithStableTieBreak() {
        val a = profile("a", sortOrder = 2)
        val b = profile("b", sortOrder = 1)
        val c = profile("c", sortOrder = 3)
        val candidates = listOf(a, b, c)
        assertEquals(
            "b",
            NodeHealthPolicy.selectLowestLatency(candidates, mapOf("a" to 100, "b" to 40, "c" to 40))?.id,
        )
        // 延迟为 0 / 缺失的候选不参与挑选。
        assertEquals("a", NodeHealthPolicy.selectLowestLatency(candidates, mapOf("a" to 120, "b" to 0, "c" to -1))?.id)
        // 没有任何已知正延迟的候选：保持原连接（返回 null）。
        assertNull(NodeHealthPolicy.selectLowestLatency(candidates, mapOf("a" to 0, "b" to -1)))
        assertNull(NodeHealthPolicy.selectLowestLatency(candidates, emptyMap()))
    }

    @Test
    fun screenOffIntervalIsLongerAndSettingsAreClamped() {
        assertEquals(60_000L, NodeHealthPolicy.probeIntervalMs(60, interactive = true))
        assertEquals(180_000L, NodeHealthPolicy.probeIntervalMs(60, interactive = false))
        assertTrue(
            NodeHealthPolicy.probeIntervalMs(60, interactive = false) >
                NodeHealthPolicy.probeIntervalMs(60, interactive = true),
        )
        // 15–600 秒范围夹紧，非法小值/大值不会产生过短或过长间隔。
        assertEquals(15_000L, NodeHealthPolicy.probeIntervalMs(1, interactive = true))
        assertEquals(600_000L, NodeHealthPolicy.probeIntervalMs(9_999, interactive = true))
    }

    @Test
    fun healthCheckDefaultsOnAndIsToggleable() {
        val defaults = AppSettings()
        assertTrue(defaults.nodeHealthCheckEnabled)
        assertEquals(NodeHealthPolicy.DEFAULT_INTERVAL_SECONDS, defaults.nodeHealthCheckIntervalSeconds)

        val p = profile("p1", groupId = "g_sel")
        val groups = listOf(group("g_sel", GroupType.SELECTOR))
        assertFalse(NodeHealthPolicy.isEnabled(false, p.id, listOf(p), groups, RouteMode.RULE))
        assertTrue(NodeHealthPolicy.isEnabled(true, p.id, listOf(p), groups, RouteMode.RULE))
    }

    @Test
    fun currentProfileFollowsSelectorSelectionThenFallsBackToSettings() {
        val selected = profile("p_sel", "设置选中的节点", groupId = "g_sel")
        val switched = profile("p_other", "组内已切换的节点", groupId = "g_sel")
        val groups = listOf(group("g_sel", GroupType.SELECTOR))
        val groupTags = mapOf("g_sel" to "g_sel")
        val groupStates = mapOf(
            "g_sel" to GroupView(tag = "g_sel", type = "Selector", selectedTag = "p_other", selectable = true),
        )
        val tagProfiles = mapOf("p_other" to "p_other")

        assertEquals(
            "p_other",
            NodeHealthPolicy.currentProfile(
                selectedId = selected.id,
                profiles = listOf(selected, switched),
                groups = groups,
                groupTags = groupTags,
                groupStates = groupStates,
                tagProfiles = tagProfiles,
            )?.id,
        )
        // 组状态/tag 映射缺失时回退到设置选中的节点，不误判为无节点。
        assertEquals(
            "p_sel",
            NodeHealthPolicy.currentProfile(
                selectedId = selected.id,
                profiles = listOf(selected, switched),
                groups = groups,
                groupTags = emptyMap(),
                groupStates = emptyMap(),
                tagProfiles = emptyMap(),
            )?.id,
        )
    }

    @Test
    fun noticesStateReasonAndNewNodeWithoutSilentFallback() {
        val switched = NodeHealthPolicy.switchNotice(true, "旧节点", "新节点", 3)
        assertTrue(switched.contains("旧节点"))
        assertTrue(switched.contains("新节点"))
        assertTrue(switched.contains("3 次"))
        val requested = NodeHealthPolicy.switchRequestedNotice(true, "旧节点", "新节点", 3)
        assertTrue(requested.contains("新节点"))
        assertTrue(requested.contains("3 次"))
        val none = NodeHealthPolicy.noCandidateNotice(true, "旧节点", 3)
        assertTrue(none.contains("旧节点"))
        assertTrue(none.contains("保持当前连接"))
        assertTrue(none.contains("3 次"))
        val failed = NodeHealthPolicy.switchFailedNotice(true, "旧节点", "新节点", 3, "配置校验失败")
        assertTrue(failed.contains("新节点"))
        assertTrue(failed.contains("配置校验失败"))
        assertTrue(failed.contains("保持当前连接"))
    }
}
