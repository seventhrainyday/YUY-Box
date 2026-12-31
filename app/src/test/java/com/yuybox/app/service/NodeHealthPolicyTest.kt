package com.yuybox.app.service

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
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
    fun skippedProbeIsNotCountedAndKeepsExistingFailureCount() {
        val tracker = NodeHealthTracker()
        assertEquals(NodeHealthDecision.FailureCounted(1), tracker.onProbe(HealthProbeOutcome.FAILURE))
        // 无网络/未连接/本地入站不可用等环境问题：不算节点死、不递增也不清零已有失败计数。
        assertEquals(NodeHealthDecision.Skipped, tracker.onProbe(HealthProbeOutcome.SKIPPED))
        assertEquals(1, tracker.consecutiveFailures)
        assertEquals(NodeHealthDecision.FailureCounted(2), tracker.onProbe(HealthProbeOutcome.FAILURE))
        assertEquals(NodeHealthDecision.Skipped, tracker.onProbe(HealthProbeOutcome.SKIPPED))
        assertEquals(NodeHealthDecision.Failover(3), tracker.onProbe(HealthProbeOutcome.FAILURE))
    }

    @Test
    fun probePrecheckSkipsEnvironmentProblemsInsteadOfCountingNodeFailure() {
        assertEquals(
            HealthProbeAttribution.VPN_NOT_CONNECTED,
            NodeHealthPolicy.probePrecheck(
                serviceStarted = false, vpnMode = true, vpnTunActive = true,
                hasUnderlyingNetwork = true, engine = KernelEngine.SING_BOX,
                privateListenerAvailable = true, probeTag = "tag",
            ),
        )
        assertEquals(
            HealthProbeAttribution.VPN_NOT_CONNECTED,
            NodeHealthPolicy.probePrecheck(
                serviceStarted = true, vpnMode = true, vpnTunActive = false,
                hasUnderlyingNetwork = true, engine = KernelEngine.SING_BOX,
                privateListenerAvailable = true, probeTag = "tag",
            ),
        )
        assertEquals(
            HealthProbeAttribution.NO_UNDERLYING_NETWORK,
            NodeHealthPolicy.probePrecheck(
                serviceStarted = true, vpnMode = true, vpnTunActive = true,
                hasUnderlyingNetwork = false, engine = KernelEngine.SING_BOX,
                privateListenerAvailable = true, probeTag = "tag",
            ),
        )
        assertEquals(
            HealthProbeAttribution.LOCAL_INBOUND_UNAVAILABLE,
            NodeHealthPolicy.probePrecheck(
                serviceStarted = true, vpnMode = true, vpnTunActive = true,
                hasUnderlyingNetwork = true, engine = KernelEngine.XRAY,
                privateListenerAvailable = false, probeTag = "tag",
            ),
        )
        assertEquals(
            HealthProbeAttribution.NOT_PROBEABLE,
            NodeHealthPolicy.probePrecheck(
                serviceStarted = true, vpnMode = true, vpnTunActive = true,
                hasUnderlyingNetwork = true, engine = KernelEngine.SING_BOX,
                privateListenerAvailable = true, probeTag = null,
            ),
        )
        assertEquals(
            HealthProbeAttribution.NOT_PROBEABLE,
            NodeHealthPolicy.probePrecheck(
                serviceStarted = true, vpnMode = true, vpnTunActive = true,
                hasUnderlyingNetwork = true, engine = KernelEngine.SING_BOX,
                privateListenerAvailable = true, probeTag = " ",
            ),
        )
        // 环境正常：允许探活（返回 null，由 URL 探活结果决定是否计次）。
        assertNull(
            NodeHealthPolicy.probePrecheck(
                serviceStarted = true, vpnMode = true, vpnTunActive = true,
                hasUnderlyingNetwork = true, engine = KernelEngine.SING_BOX,
                privateListenerAvailable = true, probeTag = "tag",
            ),
        )
        // PROXY_ONLY（非 VPN）不需要 TUN；非 Xray 不依赖本地入站。
        assertNull(
            NodeHealthPolicy.probePrecheck(
                serviceStarted = true, vpnMode = false, vpnTunActive = false,
                hasUnderlyingNetwork = true, engine = KernelEngine.MIHOMO,
                privateListenerAvailable = false, probeTag = "tag",
            ),
        )
        assertTrue(HealthProbeAttribution.NODE_FAILURE.countsAsNodeFailure)
        assertFalse(HealthProbeAttribution.NO_UNDERLYING_NETWORK.countsAsNodeFailure)
        assertFalse(HealthProbeAttribution.VPN_NOT_CONNECTED.countsAsNodeFailure)
        assertFalse(HealthProbeAttribution.LOCAL_INBOUND_UNAVAILABLE.countsAsNodeFailure)
        assertFalse(HealthProbeAttribution.NOT_PROBEABLE.countsAsNodeFailure)
    }

    @Test
    fun triggerErrorAttributionSkipsOnlyEnvironmentReasons() {
        assertEquals(
            HealthProbeAttribution.LOCAL_INBOUND_UNAVAILABLE,
            NodeHealthPolicy.skippedAttributionForTriggerError("Xray 需要开启本地混合入站后才能进行应用层 URL 测速"),
        )
        assertEquals(
            HealthProbeAttribution.VPN_NOT_CONNECTED,
            NodeHealthPolicy.skippedAttributionForTriggerError("内核未运行，无法 URL 测速"),
        )
        assertEquals(
            HealthProbeAttribution.VPN_NOT_CONNECTED,
            NodeHealthPolicy.skippedAttributionForTriggerError("Xray 请先连接后测速（未连接时不会返回假延迟）"),
        )
        // 节点自身 URL 探活失败/超时：返回 null，应由调用方计入节点失败。
        assertNull(NodeHealthPolicy.skippedAttributionForTriggerError("应用层 URL 测速失败：请求超时"))
        assertNull(NodeHealthPolicy.skippedAttributionForTriggerError(null))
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
    fun candidatesRequiringDifferentKernelAreSkippedByDefault() {
        val settings = AppSettings(defaultEngine = KernelEngine.SING_BOX)
        val sameOverride = profile("same").copy(engineOverride = KernelEngine.SING_BOX)
        val inherited = profile("inherited")
        val otherKernel = profile("other").copy(engineOverride = KernelEngine.MIHOMO)

        assertEquals(
            listOf("same", "inherited"),
            NodeHealthPolicy.engineCompatibleCandidates(
                listOf(sameOverride, inherited, otherKernel),
                settings,
                KernelEngine.SING_BOX,
            ).map { it.id },
        )
        // 候选全部需要切换内核：过滤后为空 -> 调用方走无候选通知，不自动切内核。
        assertTrue(
            NodeHealthPolicy.engineCompatibleCandidates(
                listOf(otherKernel),
                settings,
                KernelEngine.SING_BOX,
            ).isEmpty(),
        )
        assertTrue(NodeHealthPolicy.isSameEngineCandidate(inherited, settings, KernelEngine.SING_BOX))
        assertFalse(NodeHealthPolicy.isSameEngineCandidate(otherKernel, settings, KernelEngine.SING_BOX))
        // 默认内核与当前运行内核不同（未覆盖候选也解析到默认内核）：同样视为异内核。
        assertFalse(
            NodeHealthPolicy.isSameEngineCandidate(
                inherited,
                settings.copy(defaultEngine = KernelEngine.XRAY),
                KernelEngine.SING_BOX,
            ),
        )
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
        assertEquals(NodeHealthPolicy.DEFAULT_COOLDOWN_SECONDS, defaults.nodeHealthCheckCooldownSeconds)

        val p = profile("p1", groupId = "g_sel")
        val groups = listOf(group("g_sel", GroupType.SELECTOR))
        assertFalse(NodeHealthPolicy.isEnabled(false, p.id, listOf(p), groups, RouteMode.RULE))
        assertTrue(NodeHealthPolicy.isEnabled(true, p.id, listOf(p), groups, RouteMode.RULE))
    }

    @Test
    fun failoverCooldownBlocksRapidReswitchAndIsClamped() {
        var now = 1_000_000L
        val guard = NodeHealthFailoverGuard { now }
        assertTrue(guard.canSwitch(60))
        assertEquals(0L, guard.cooldownRemainingMs(60))

        guard.onSwitched()
        assertFalse(guard.canSwitch(60))
        assertEquals(60_000L, guard.cooldownRemainingMs(60))
        now += 59_999L
        assertFalse(guard.canSwitch(60))
        now += 1L
        assertTrue(guard.canSwitch(60))
        assertEquals(0L, guard.cooldownRemainingMs(60))

        // 冷却秒数夹紧到 10–600：过小/过大不会产生过短或过长熔断。
        assertEquals(10, NodeHealthPolicy.normalizeCooldownSeconds(1))
        assertEquals(600, NodeHealthPolicy.normalizeCooldownSeconds(9_999))
        guard.onSwitched()
        assertEquals(10_000L, guard.cooldownRemainingMs(1))
        assertEquals(600_000L, guard.cooldownRemainingMs(9_999))

        guard.reset()
        assertTrue(guard.canSwitch(60))
        assertEquals(0L, guard.cooldownRemainingMs(60))
    }

    @Test
    fun repeatedNoCandidateNotificationsAreRateLimited() {
        var now = 5_000_000L
        val guard = NodeHealthFailoverGuard { now }
        assertTrue(guard.shouldNotifyNoCandidate())
        guard.onNoCandidateNotified()
        assertFalse(guard.shouldNotifyNoCandidate())
        now += NodeHealthPolicy.NO_CANDIDATE_NOTIFY_INTERVAL_SECONDS * 1_000L - 1
        assertFalse(guard.shouldNotifyNoCandidate())
        now += 1L
        assertTrue(guard.shouldNotifyNoCandidate())
        guard.onNoCandidateNotified()
        now += 1_000L
        // 节点恢复健康/切换成功清空连续无候选状态：下一次无候选立即通知。
        guard.resetNoCandidate()
        assertTrue(guard.shouldNotifyNoCandidate())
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
        val engineSkipped = NodeHealthPolicy.noCandidateNotice(true, "旧节点", 3, engineSkipped = 2)
        assertTrue(engineSkipped.contains("2 个候选需要切换内核"))
        assertTrue(engineSkipped.contains("保持当前连接"))
    }

    @Test
    fun persistFailureDetailAndNoPreviousTagNoticeTellActualState() {
        // 有旧选中 tag 且回滚成功：只说明保存失败（内核/设置已回到旧节点）。
        val rolledBack = NodeHealthPolicy.persistSelectionFailedDetail(
            saveError = "磁盘已满",
            rollbackError = null,
            hasPreviousTag = true,
        )
        assertTrue(rolledBack.contains("保存选中节点失败：磁盘已满"))
        assertFalse(rolledBack.contains("回滚"))

        // 有旧选中 tag 但回滚失败：如实说明回滚失败。
        val rollbackFailed = NodeHealthPolicy.persistSelectionFailedDetail(
            saveError = "磁盘已满",
            rollbackError = "组内节点不存在",
            hasPreviousTag = true,
        )
        assertTrue(rollbackFailed.contains("回滚组内选择失败：组内节点不存在"))
        assertFalse(rollbackFailed.contains("无旧选中 tag"))

        // 无旧选中 tag：回滚无法执行，detail 必须如实说明内核已选新节点但无法回滚。
        val noPreviousTag = NodeHealthPolicy.persistSelectionFailedDetail(
            saveError = "磁盘已满",
            rollbackError = null,
            hasPreviousTag = false,
        )
        assertTrue(noPreviousTag.contains("保存选中节点失败：磁盘已满"))
        assertTrue(noPreviousTag.contains("内核已选新节点但无法回滚（无旧选中 tag）"))

        val notice = NodeHealthPolicy.switchRollbackUnavailableNotice(
            isChinese = true,
            fromName = "旧节点",
            toName = "新节点",
            failures = 3,
            detail = noPreviousTag,
        )
        assertTrue(notice.contains("旧节点"))
        assertTrue(notice.contains("新节点"))
        assertTrue(notice.contains("3 次"))
        assertTrue(notice.contains("内核已选新节点但无法回滚（无旧选中 tag）"))
        assertTrue(notice.contains("内核当前实际使用新节点"))
        assertTrue(notice.contains("设置仍指向旧节点"))
        // 不能谎称保持旧连接。
        assertFalse(notice.contains("保持当前连接"))

        val english = NodeHealthPolicy.switchRollbackUnavailableNotice(
            isChinese = false,
            fromName = "Old",
            toName = "New",
            failures = 3,
            detail = noPreviousTag,
        )
        assertTrue(english.contains("The kernel now actually uses the new node"))
        assertTrue(english.contains("may revert after restart/reload"))
    }

    // ===================== 1.0.16 #32 新策略单测 =====================

    @Test
    fun probePrecheckRequiresValidatedUnderlyingNetwork() {
        val attribution = NodeHealthPolicy.probePrecheck(
            serviceStarted = true, vpnMode = true, vpnTunActive = true,
            hasUnderlyingNetwork = true, engine = KernelEngine.SING_BOX,
            privateListenerAvailable = true, probeTag = "tag",
            underlyingNetworkValidated = false,
        )
        assertEquals(HealthProbeAttribution.UNDERLYING_NETWORK_NOT_VALIDATED, attribution)
        assertFalse(attribution!!.countsAsNodeFailure)
        assertTrue(
            NodeHealthPolicy.probePrecheck(
                serviceStarted = true, vpnMode = true, vpnTunActive = true,
                hasUnderlyingNetwork = true, engine = KernelEngine.SING_BOX,
                privateListenerAvailable = true, probeTag = "tag",
                underlyingNetworkValidated = true,
            ) == null,
        )
    }

    @Test
    fun triggerErrorStructuredCodeTakesPriorityOverText() {
        val apiError = HealthProbeErrorCode.encode(HealthProbeErrorCode.ENGINE_API_ERROR, "Clash API HTTP 500")
        assertEquals(
            HealthProbeAttribution.ENGINE_API_ERROR,
            NodeHealthPolicy.skippedAttributionForTriggerError(apiError),
        )
        assertFalse(HealthProbeAttribution.ENGINE_API_ERROR.countsAsNodeFailure)
        // 结构化错误码优先于中文文案：即使文案里含“未连接”，按码归因为 API 异常。
        val misleading = HealthProbeErrorCode.encode(HealthProbeErrorCode.ENGINE_API_ERROR, "未连接")
        assertEquals(
            HealthProbeAttribution.ENGINE_API_ERROR,
            NodeHealthPolicy.skippedAttributionForTriggerError(misleading),
        )
        // 未分类触发失败仍按节点失败处理。
        assertNull(NodeHealthPolicy.skippedAttributionForTriggerError("应用层 URL 测速失败：请求超时"))
        // 被手动测速抢占：跳过而非节点失败。
        assertEquals(
            HealthProbeAttribution.SKIPPED,
            NodeHealthPolicy.skippedAttributionForTriggerError(
                HealthProbeErrorCode.encode(HealthProbeErrorCode.PROBE_REQUEST_SUPERSEDED, "superseded"),
            ),
        )
    }

    @Test
    fun candidateLatencyUsesFreshStoredOnlyAndLiveFailureDoesNotFallBack() {
        val freshness = NodeHealthPolicy.CANDIDATE_LATENCY_FRESHNESS_SECONDS * 1_000L
        // live 成功优先。
        assertEquals(30, NodeHealthPolicy.candidateLatencyMs(30, 200, 1_000L, freshness))
        // live 明确失败（0/负）不得回退旧正延迟。
        assertNull(NodeHealthPolicy.candidateLatencyMs(0, 120, 1_000L, freshness))
        assertNull(NodeHealthPolicy.candidateLatencyMs(-1, 120, 1_000L, freshness))
        // 没有 live 记录时才用持久化延迟，且必须在新鲜度窗口内。
        assertEquals(120, NodeHealthPolicy.candidateLatencyMs(null, 120, freshness - 1, freshness))
        assertNull(NodeHealthPolicy.candidateLatencyMs(null, 120, freshness + 1, freshness))
        assertNull(NodeHealthPolicy.candidateLatencyMs(null, 120, null, freshness))
        assertNull(NodeHealthPolicy.candidateLatencyMs(null, 0, 1_000L, freshness))
    }

    @Test
    fun failoverAttemptOrderTakesTopNByLatency() {
        val a = profile("a", sortOrder = 1)
        val b = profile("b", sortOrder = 2)
        val c = profile("c", sortOrder = 3)
        val d = profile("d", sortOrder = 4)
        val order = NodeHealthPolicy.failoverAttemptOrder(
            candidates = listOf(a, b, c, d),
            latencyMs = mapOf("a" to 120, "b" to 40, "c" to 60, "d" to 0),
            maxAttempts = 2,
        )
        assertEquals(listOf("b", "c"), order.map { it.id })
        // 无正延迟候选：空（调用方走无候选通知）。
        assertTrue(NodeHealthPolicy.failoverAttemptOrder(listOf(a), mapOf("a" to 0)).isEmpty())
    }

    @Test
    fun postSwitchVerificationAndReloadTerminalClassification() {
        assertEquals(
            NodeHealthPolicy.FailoverVerification.VERIFIED,
            NodeHealthPolicy.verificationFor(HealthProbeOutcome.SUCCESS),
        )
        assertEquals(
            NodeHealthPolicy.FailoverVerification.FAILED,
            NodeHealthPolicy.verificationFor(HealthProbeOutcome.FAILURE),
        )
        assertEquals(
            NodeHealthPolicy.FailoverVerification.UNVERIFIED,
            NodeHealthPolicy.verificationFor(HealthProbeOutcome.SKIPPED),
        )
        assertTrue(NodeHealthPolicy.shouldTryNextCandidate(NodeHealthPolicy.FailoverVerification.FAILED, 1, 3))
        assertFalse(NodeHealthPolicy.shouldTryNextCandidate(NodeHealthPolicy.FailoverVerification.FAILED, 3, 3))
        assertFalse(NodeHealthPolicy.shouldTryNextCandidate(NodeHealthPolicy.FailoverVerification.VERIFIED, 1, 3))

        // reload 终态：只有新配置真正生效才算 APPLIED；回滚旧会话是 ROLLED_BACK；未恢复是 FAILED。
        assertEquals(
            NodeHealthPolicy.FailoverReloadOutcome.APPLIED,
            NodeHealthPolicy.classifyFailoverReload(started = true, newConfigApplied = true),
        )
        assertEquals(
            NodeHealthPolicy.FailoverReloadOutcome.ROLLED_BACK,
            NodeHealthPolicy.classifyFailoverReload(started = true, newConfigApplied = false),
        )
        assertEquals(
            NodeHealthPolicy.FailoverReloadOutcome.FAILED,
            NodeHealthPolicy.classifyFailoverReload(started = false, newConfigApplied = false),
        )
    }

    @Test
    fun reloadFailureNoticesTellRolledBackOldNode() {
        val rolledBack = NodeHealthPolicy.switchReloadRolledBackNotice(true, "旧节点", "新节点", 3, "配置校验失败")
        assertTrue(rolledBack.contains("切换失败已恢复旧节点"))
        assertTrue(rolledBack.contains("旧节点"))
        assertTrue(rolledBack.contains("新节点"))
        assertTrue(rolledBack.contains("配置校验失败"))
        assertTrue(rolledBack.contains("当前连接保持不变"))

        val failed = NodeHealthPolicy.switchReloadFailedNotice(true, "旧节点", "新节点", 3, "重载异常")
        assertTrue(failed.contains("未能恢复"))
        assertFalse(failed.contains("已恢复旧节点"))

        val verified = NodeHealthPolicy.switchVerifiedNotice(true, "旧节点", "新节点", 3)
        assertTrue(verified.contains("复测通过"))
        assertTrue(verified.contains("新节点"))

        val postVerify = NodeHealthPolicy.switchPostVerifyFailedNotice(true, "旧节点", "新节点", 3, "请求超时")
        assertTrue(postVerify.contains("复测失败"))
        assertTrue(postVerify.contains("请求超时"))
        assertFalse(postVerify.contains("复测通过"))

        assertTrue(NodeHealthPolicy.longLivedConnectionsNote(true).contains("存量长连接"))
        assertTrue(NodeHealthPolicy.longLivedConnectionsNote(false).contains("long-lived connections"))
    }

    @Test
    fun selectorSwitchMetaUpdatesTitleAndGroup() {
        val meta = ActiveMeta(
            profileName = "旧节点",
            groupName = "节点分组",
            finalTag = "g_sel",
            profileTags = mapOf("p1" to "p_p1"),
        )
        val updated = NodeHealthPolicy.selectorSwitchedMeta(meta, " 新节点 ", " 节点分组 ")
        assertEquals("新节点", updated.profileName)
        assertEquals("节点分组", updated.groupName)
        // finalTag/tag 映射不变（组内切换不改配置）。
        assertEquals("g_sel", updated.finalTag)
        assertEquals(mapOf("p1" to "p_p1"), updated.profileTags)
    }

    @Test
    fun failedProfileRegistryExpiresEntries() {
        var now = 1_000L
        val registry = FailedProfileRegistry(ttlMs = 10_000L) { now }
        registry.mark("p1")
        assertTrue(registry.isFailed("p1"))
        assertEquals(setOf("p1"), registry.snapshot())
        now += 10_001L
        assertFalse(registry.isFailed("p1"))
        assertTrue(registry.snapshot().isEmpty())

        registry.mark("p2")
        registry.clear()
        assertFalse(registry.isFailed("p2"))
    }

    @Test
    fun cooldownUsesMonotonicClockAndTryBeginSwitchIsAtomic() {
        var now = 50_000L
        val guard = NodeHealthFailoverGuard { now }
        assertTrue(guard.tryBeginSwitch(60))
        // 冷却期内再次尝试被原子拒绝（不可绕过）。
        assertFalse(guard.tryBeginSwitch(60))
        assertFalse(guard.canSwitch(60))
        now += 59_999L
        assertFalse(guard.canSwitch(60))
        now += 1L
        assertTrue(guard.canSwitch(60))
        assertTrue(guard.tryBeginSwitch(60))
        // 时钟回拨（单调时钟不会发生；即使注入回拨也只会延长冷却，不会缩短/绕过）。
        now -= 100_000L
        assertFalse(guard.canSwitch(60))
        assertEquals(60_000L, guard.cooldownRemainingMs(60))
    }

    @Test
    fun directlySelectedGroupUsesOnlyItsLiveSingleMember() {
        val chosen = profile("a", groupId = "g")
        val actual = profile("b", groupId = "g")
        val selector = group("g", GroupType.SELECTOR).copy(defaultMemberId = " b ")
        val members = listOf(chosen, actual)
        for (type in GroupType.entries) {
            assertEquals(type == GroupType.SELECTOR, NodeHealthPolicy.isEnabled(
                true, selector.id, members, listOf(selector.copy(type = type)), RouteMode.RULE,
            ))
        }
        fun resolve(tag: String?, member: ProxyProfile = actual, states: Map<String, GroupView> = emptyMap()) =
            NodeHealthPolicy.currentProfile(
                selector.id, listOf(chosen, member), listOf(selector),
                tag?.let { mapOf(selector.id to it) }.orEmpty(), states, mapOf("p_b" to actual.id),
            )
        // Xray exposes the resolved profile tag directly. Other engines expose a group selection.
        assertEquals(actual, resolve("p_b"))
        assertTrue(NodeHealthPolicy.monitorOnly(KernelEngine.XRAY, selector, actual))
        assertEquals(actual, resolve("g_g", states = mapOf(
            "g_g" to GroupView(tag = "g_g", type = "Selector", selectedTag = "p_b", selectable = true),
        )))
        assertNull(resolve(null))
        assertNull(resolve("unknown"))
        assertNull(resolve("p_b", actual.copy(groupId = "other")))
        assertNull(resolve("p_b", actual.copy(enabled = false)))
        assertNull(resolve("p_b", actual.copy(detourProfileId = chosen.id)))
    }

    @Test
    fun onlyTheEffectivePinnedXraySelectorIsMonitorOnly() {
        val active = profile("b", groupId = "g")
        val pinned = group("g", GroupType.SELECTOR).copy(defaultMemberId = active.id)
        for (engine in KernelEngine.entries) {
            assertEquals(engine == KernelEngine.XRAY, NodeHealthPolicy.monitorOnly(engine, pinned, active))
        }
        for (other in listOf(null, pinned.copy(defaultMemberId = null), pinned.copy(defaultMemberId = "missing"),
            pinned.copy(id = "other"), pinned.copy(type = GroupType.FOLDER))) {
            assertFalse(NodeHealthPolicy.monitorOnly(KernelEngine.XRAY, other, active))
        }
        val scope = NodeHealthPolicy.monitorScopeDescription(true, KernelEngine.XRAY, RouteMode.RULE, pinned.type, true)
        assertTrue("仅监控" in scope && "不自动切换" in scope)
        assertTrue("清除" in NodeHealthPolicy.fixedSelectorNotice(true, 3))
        assertTrue("Monitoring only" in NodeHealthPolicy.fixedSelectorNotice(false, 3))
    }

    @Test
    fun xrayMonitorsTheFixedSelectorMemberAndAllowsItsPrivateProbe() {
        val chosen = profile("a", groupId = "g")
        val actual = profile("b", groupId = "g")
        val current = NodeHealthPolicy.currentProfile(
            chosen.id, listOf(chosen, actual), listOf(group("g", GroupType.SELECTOR)),
            groupTags = mapOf("g" to "p_b"), groupStates = emptyMap(), tagProfiles = mapOf("p_b" to actual.id),
        )
        assertEquals(actual, current)
        assertNull(NodeHealthPolicy.probePrecheck(
            serviceStarted = true, vpnMode = true, vpnTunActive = true, hasUnderlyingNetwork = true,
            engine = KernelEngine.XRAY, privateListenerAvailable = true, probeTag = "p_b",
        ))
    }

    @Test
    fun monitorScopeDescriptionMentionsDetourChainAndRuleMode() {
        val zh = NodeHealthPolicy.monitorScopeDescription(
            isChinese = true,
            engine = KernelEngine.XRAY,
            routeMode = RouteMode.RULE,
            groupType = GroupType.SELECTOR,
        )
        assertTrue(zh.contains("SELECTOR"))
        assertTrue(zh.contains("detour"))
        assertTrue(zh.contains("URL_TEST/CHAIN"))
        assertTrue(zh.contains("Xray"))
        assertTrue(zh.contains("不经用户路由规则"))
        assertTrue(zh.contains("独立认证通道"))
        assertFalse(zh.contains("mixed"))
        val en = NodeHealthPolicy.monitorScopeDescription(
            isChinese = false,
            engine = KernelEngine.SING_BOX,
            routeMode = RouteMode.RULE,
            groupType = null,
        )
        assertTrue(en.contains("single node only"))
        assertTrue(en.contains("detour chains"))
        // detour 链节点不接管。
        val detourProfile = profile("chain-node").copy(detourProfileId = "hop1")
        assertFalse(
            NodeHealthPolicy.isEnabled(true, detourProfile.id, listOf(detourProfile), emptyList(), RouteMode.RULE),
        )
    }

    @Test
    fun environmentSkipBreakerTripsAfterConsecutiveSkipsAndResetsOnRealProbe() {
        val breaker = HealthSkipBreaker(threshold = 3)
        assertFalse(breaker.tripped)
        assertFalse(breaker.onSkipped())
        assertFalse(breaker.onSkipped())
        assertTrue(breaker.onSkipped())
        assertTrue(breaker.tripped)
        assertEquals(3, breaker.consecutiveSkips)
        // 得到真实探活结果（成功/失败）后复位：下一次环境跳过重新计数。
        breaker.onProbed()
        assertFalse(breaker.tripped)
        assertEquals(0, breaker.consecutiveSkips)
        assertFalse(breaker.onSkipped())
    }
}
