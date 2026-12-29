package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoreHandoffPolicyTest {
    @Test
    fun onlyConnectedVpnSwitchStartsRestoreService() {
        assertTrue(RestoreHandoffPolicy.shouldStartRestoreService(wasConnected = true, vpnMode = true))
        assertFalse(RestoreHandoffPolicy.shouldStartRestoreService(wasConnected = false, vpnMode = true))
        assertFalse(RestoreHandoffPolicy.shouldStartRestoreService(wasConnected = true, vpnMode = false))
    }

    @Test
    fun targetEngineMustMatchActiveConfig() {
        assertTrue(RestoreHandoffPolicy.targetMatches(null, "mihomo"))
        assertTrue(RestoreHandoffPolicy.targetMatches("", "mihomo"))
        assertTrue(RestoreHandoffPolicy.targetMatches("xray", "xray"))
        assertFalse("目标内核不一致必须拒绝自动恢复", RestoreHandoffPolicy.targetMatches("mihomo", "xray"))
    }

    @Test
    fun waitUntilTerminalStatusThenLaunchUi() {
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_STARTED))
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.failedStatus("no-tun")))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_STARTING))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(null))
        assertTrue(RestoreHandoffPolicy.shouldWaitMore(RestoreHandoffPolicy.STATUS_STARTING, 0, 80))
        assertFalse("超时后也要拉起 UI，不能影响已恢复连接", RestoreHandoffPolicy.shouldWaitMore(RestoreHandoffPolicy.STATUS_STARTING, 80, 80))
        assertFalse(RestoreHandoffPolicy.shouldWaitMore(RestoreHandoffPolicy.STATUS_STARTED, 0, 80))
    }

    @Test
    fun trampolineLaunchesUiAsSoonAsServiceAcknowledgesStart() {
        val maxAttempts = (RestoreHandoffPolicy.SERVICE_ACK_TIMEOUT_MS / 50L).toInt() - 1
        assertEquals("500ms / 50ms 轮询 = 10 次回调（attempt 0..9）", 9, maxAttempts)
        assertTrue(RestoreHandoffPolicy.shouldWaitForServiceAck(null, 0, maxAttempts))
        assertTrue(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_REQUESTED, maxAttempts - 1, maxAttempts))
        assertFalse(
            "服务确认收到 ACTION_START（starting）后立即拉起 UI，不再等终态",
            RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_STARTING, 0, maxAttempts),
        )
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_STARTED, 0, maxAttempts))
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.failedStatus("no-tun"), 0, maxAttempts))
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(null, maxAttempts, maxAttempts))
        assertFalse(RestoreHandoffPolicy.shouldWaitForServiceAck(RestoreHandoffPolicy.STATUS_REQUESTED, maxAttempts, maxAttempts))
    }

    @Test
    fun userStopOrStaleGenerationAbortsTrampolineAndBlocksResurrection() {
        assertTrue(RestoreHandoffPolicy.shouldAbortTrampoline(userStopMarker = true, generationCurrent = true))
        assertTrue(RestoreHandoffPolicy.shouldAbortTrampoline(userStopMarker = true, generationCurrent = false))
        assertTrue(RestoreHandoffPolicy.shouldAbortTrampoline(userStopMarker = false, generationCurrent = false))
        assertFalse(RestoreHandoffPolicy.shouldAbortTrampoline(userStopMarker = false, generationCurrent = true))
        assertTrue(RestoreHandoffPolicy.shouldRejectForUserStop(true))
        assertFalse(RestoreHandoffPolicy.shouldRejectForUserStop(false))
    }

    @Test
    fun terminalAndFailedStatusRecognition() {
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_STARTED))
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.failedStatus("no-tun")))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_STARTING))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_REQUESTED))
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(null))
        assertTrue(RestoreHandoffPolicy.isFailedStatus(RestoreHandoffPolicy.failedStatus("target-mismatch")))
        assertFalse(RestoreHandoffPolicy.isFailedStatus(RestoreHandoffPolicy.STATUS_STARTED))
        assertFalse(RestoreHandoffPolicy.isFailedStatus(RestoreHandoffPolicy.STATUS_STARTING))
        assertFalse(RestoreHandoffPolicy.isFailedStatus(null))
    }

    @Test
    fun uiAutoConnectSkippedWhenServiceOwnsRestoreOrAfterExplicitFailure() {
        assertTrue(
            "自动恢复已失败时 UI 不能再自动重复 startEngine（保持守卫阻断与失败通知）",
            RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.failedStatus("target-mismatch")),
        )
        assertTrue(
            "服务已 started：UI 只同步真实状态，不重复 connect",
            RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.STATUS_STARTED),
        )
        assertTrue(
            "服务已 ack（starting）：UI 不能再并行 startEngine",
            RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.STATUS_STARTING),
        )
        assertFalse(RestoreHandoffPolicy.shouldSkipUiAutoConnect(RestoreHandoffPolicy.STATUS_REQUESTED))
        assertFalse("无 auto-restore 记录时仍允许 UI 兜底恢复", RestoreHandoffPolicy.shouldSkipUiAutoConnect(null))
    }

    @Test
    fun ackTimeoutBudgetIs500ms() {
        assertEquals(500L, RestoreHandoffPolicy.SERVICE_ACK_TIMEOUT_MS)
    }

    @Test
    fun reusedTrampolineWithStaleGenerationIsRejected() {
        assertTrue(
            "同一轮重启的跳板令牌一致才允许继续",
            RestoreHandoffPolicy.trampolineGenerationMatches("1000-42", "1000-42"),
        )
        assertFalse(
            "系统复用的旧跳板实例读到新令牌必须退出，不得再发 ACTION_START/拉 UI",
            RestoreHandoffPolicy.trampolineGenerationMatches("2000-42", "1000-42"),
        )
        assertFalse(
            "第十二轮：旧版 Intent 无令牌不再放行（令牌必须真实匹配）",
            RestoreHandoffPolicy.trampolineGenerationMatches("1000-42", null),
        )
        assertFalse(
            "第十二轮：磁盘无记录不再放行（fail-closed）",
            RestoreHandoffPolicy.trampolineGenerationMatches(null, "1000-42"),
        )
        assertFalse(
            "第十二轮：空令牌/空文件不再放行",
            RestoreHandoffPolicy.trampolineGenerationMatches("", ""),
        )
    }

    @Test
    fun failedStatusIsBoundedAndRecognizable() {
        val status = RestoreHandoffPolicy.failedStatus("x".repeat(500))
        assertTrue(status.startsWith(RestoreHandoffPolicy.STATUS_FAILED))
        assertTrue(status.length < 180)
    }

    @Test
    fun restoreRequestRoundTripsAndKeepsTarget() {
        val decoded = RestoreHandoffPolicy.decodeRestoreRequest(
            RestoreHandoffPolicy.encodeRestoreRequest(enabled = true, targetEngine = "xray"),
        )
        assertNotNull(decoded)
        assertTrue(decoded!!.enabled)
        assertEquals("xray", decoded.targetEngine)

        val disabled = RestoreHandoffPolicy.decodeRestoreRequest(
            RestoreHandoffPolicy.encodeRestoreRequest(enabled = false, targetEngine = null),
        )
        assertNotNull(disabled)
        assertFalse(disabled!!.enabled)
        assertNull(disabled.targetEngine)
    }

    @Test
    fun restoreRequestParsingRejectsMalformedInput() {
        assertNull(RestoreHandoffPolicy.decodeRestoreRequest(null))
        assertNull(RestoreHandoffPolicy.decodeRestoreRequest(""))
        assertNull(RestoreHandoffPolicy.decodeRestoreRequest("garbage"))
        assertNull(RestoreHandoffPolicy.decodeRestoreRequest("maybe\nxray"))
        val onlyFlag = RestoreHandoffPolicy.decodeRestoreRequest("1")
        assertNotNull(onlyFlag)
        assertTrue(onlyFlag!!.enabled)
        assertNull(onlyFlag.targetEngine)
    }

    @Test
    fun requestFileIsAuthoritativeSoOldProcessAbortCancelsRestore() {
        // 旧进程 abort 写入 enabled=false 后，即使跳板 Intent extra 仍是 true 也必须取消自动恢复，
        // 不能在旧进程仍存活时把 ACTION_START 发给旧进程（会复用旧内核/触发重复重启）。
        val resolved = RestoreHandoffPolicy.resolveRestoreRequest(
            requestFileText = RestoreHandoffPolicy.encodeRestoreRequest(enabled = false, targetEngine = null),
            extraRestore = true,
            extraTargetEngine = "xray",
        )
        assertNotNull(resolved)
        assertFalse(resolved!!.enabled)
        assertNull(resolved.targetEngine)
    }

    @Test
    fun requestFileTargetWinsOverStaleTrampolineExtra() {
        val resolved = RestoreHandoffPolicy.resolveRestoreRequest(
            requestFileText = RestoreHandoffPolicy.encodeRestoreRequest(enabled = true, targetEngine = "xray"),
            extraRestore = true,
            extraTargetEngine = "mihomo",
        )
        assertNotNull(resolved)
        assertTrue(resolved!!.enabled)
        assertEquals("xray", resolved.targetEngine)
    }

    @Test
    fun missingRequestFileFallsBackToIntentExtras() {
        assertNull(RestoreHandoffPolicy.resolveRestoreRequest(null, extraRestore = false, extraTargetEngine = "xray"))
        val fromExtra = RestoreHandoffPolicy.resolveRestoreRequest(null, extraRestore = true, extraTargetEngine = " xray ")
        assertNotNull(fromExtra)
        assertTrue(fromExtra!!.enabled)
        assertEquals("xray", fromExtra.targetEngine)
    }

    // ===== 1.0.16 第十一轮追加审计：restore 终态信号归属校验 =====

    @Test
    fun restoreSignalConsumesOnlyMatchingGenerationAndTarget() {
        val pending = RestoreSignalPolicy.Pending(generation = 7L, target = "xray", restartToken = "1000-42")
        assertTrue(
            "同代次同目标的 started/failed 才能消费本轮恢复信号",
            RestoreSignalPolicy.matches(
                pending,
                RestoreSignalPolicy.Event(generation = 7L, target = "xray", restartToken = "1000-42"),
            ),
        )
        assertTrue(
            "事件未带 target 时只按 generation 校验",
            RestoreSignalPolicy.matches(
                pending,
                RestoreSignalPolicy.Event(generation = 7L, restartToken = "1000-42"),
            ),
        )
        assertFalse(
            "旧代次失败不得误消费本轮恢复信号",
            RestoreSignalPolicy.matches(
                pending,
                RestoreSignalPolicy.Event(generation = 6L, target = "xray", restartToken = "1000-42"),
            ),
        )
        assertFalse(
            "空 generation 的非全局事件不得消费任何 pending",
            RestoreSignalPolicy.matches(
                pending,
                RestoreSignalPolicy.Event(target = "xray", restartToken = "1000-42"),
            ),
        )
        assertFalse(
            "目标内核不一致不得消费",
            RestoreSignalPolicy.matches(
                pending,
                RestoreSignalPolicy.Event(generation = 7L, target = "mihomo", restartToken = "1000-42"),
            ),
        )
        assertFalse(
            "第十二轮：restartToken 不一致不得消费",
            RestoreSignalPolicy.matches(
                pending,
                RestoreSignalPolicy.Event(generation = 7L, target = "xray", restartToken = "2000-42"),
            ),
        )
        assertFalse(
            "第十二轮：pending 带 restartToken 时事件空令牌不得消费",
            RestoreSignalPolicy.matches(pending, RestoreSignalPolicy.Event(generation = 7L, target = "xray")),
        )
        assertTrue(
            "用户停止/服务销毁是全局终态，必须能终结任意 pending",
            RestoreSignalPolicy.matches(pending, RestoreSignalPolicy.Event(force = true)),
        )
        // pending 目标为空（active 任意内核）：带 target 的事件仍匹配。
        val activeTarget = RestoreSignalPolicy.Pending(generation = 7L, target = null)
        assertTrue(
            RestoreSignalPolicy.matches(
                activeTarget,
                RestoreSignalPolicy.Event(generation = 7L, target = "mihomo", restartToken = null),
            ),
        )
        // 同一代次内新旧恢复请求重叠：startId 不匹配的旧命令不得消费新 pending。
        val withStartId = RestoreSignalPolicy.Pending(generation = 7L, target = "xray", startId = 9)
        assertFalse(
            RestoreSignalPolicy.matches(
                withStartId,
                RestoreSignalPolicy.Event(generation = 7L, target = "xray", startId = 8),
            ),
        )
        assertTrue(
            RestoreSignalPolicy.matches(
                withStartId,
                RestoreSignalPolicy.Event(generation = 7L, target = "xray", startId = 9),
            ),
        )
        assertTrue(
            "事件未带 startId 时不做额外限制（内部路径仍按 generation/target）",
            RestoreSignalPolicy.matches(withStartId, RestoreSignalPolicy.Event(generation = 7L, target = "xray")),
        )
    }

    @Test
    fun restorePreservedOrEarlyReturnPathsAlwaysWriteTerminalStatus() {
        // 健康 STARTED 已达成恢复目标 → started。
        assertEquals(
            RestoreHandoffPolicy.STATUS_STARTED,
            RestoreSignalPolicy.terminalStatusForPreserved(generationStale = false, healthyStarted = true),
        )
        // 非健康（在途 STARTING/被取代）→ 必须写 failed，不能悬挂。
        val preservedFailed = RestoreSignalPolicy.terminalStatusForPreserved(
            generationStale = false,
            healthyStarted = false,
        )
        assertTrue(RestoreHandoffPolicy.isFailedStatus(preservedFailed))
        assertTrue(preservedFailed.contains("restore-preserved-without-terminal"))
        // 代次已变：即使当前有健康会话也不是本轮恢复的结果 → failed(stale-generation)。
        val stale = RestoreSignalPolicy.terminalStatusForPreserved(
            generationStale = true,
            healthyStarted = true,
        )
        assertTrue(RestoreHandoffPolicy.isFailedStatus(stale))
        assertTrue(stale.contains("stale-generation"))
        // 命令正常返回但没有任何路径写终态的兜底。
        assertEquals(
            RestoreHandoffPolicy.STATUS_STARTED,
            RestoreSignalPolicy.terminalStatusForEarlyReturn(healthyStarted = true),
        )
        val earlyFailed = RestoreSignalPolicy.terminalStatusForEarlyReturn(healthyStarted = false)
        assertTrue(RestoreHandoffPolicy.isFailedStatus(earlyFailed))
        assertTrue(earlyFailed.contains("restore-early-return"))
    }

    @Test
    fun stopOnlyTerminatesRestoreRequestsThatArrivedBeforeIt() {
        // 恢复 START 在 STOP 之前到达：STOP 必须终结它。
        assertTrue(RestoreSignalPolicy.stopShouldTerminatePending(pendingStartId = 5, stopStartId = 6))
        assertTrue(RestoreSignalPolicy.stopShouldTerminatePending(pendingStartId = 6, stopStartId = 6))
        // 恢复 START 在 STOP 之后才到达（startId 更大）：旧 STOP 不得误消费它。
        assertFalse(RestoreSignalPolicy.stopShouldTerminatePending(pendingStartId = 7, stopStartId = 6))
        // 无法判断停止序号时保守终结。
        assertTrue(RestoreSignalPolicy.stopShouldTerminatePending(pendingStartId = 7, stopStartId = null))
    }

    @Test
    fun inFlightRestoreCommandCannotConsumeNewerPendingButQueueRejectionCanFinalizeItsOwn() {
        // 旧命令（startId=5）还在处理，pending 已被新恢复请求（startId=6）取代：
        // 旧命令不带 startId 的内部信号必须被拒绝。
        assertTrue(
            RestoreSignalPolicy.shouldRejectInFlightSignal(
                pendingStartId = 6,
                inFlightStartId = 5,
                eventStartId = null,
            ),
        )
        assertTrue(
            RestoreSignalPolicy.shouldRejectInFlightSignal(
                pendingStartId = 6,
                inFlightStartId = 5,
                eventStartId = 5,
            ),
        )
        // 显式携带 pending startId 的归属方（队列满拒绝时命令未入队）可以写自己的终态。
        assertFalse(
            RestoreSignalPolicy.shouldRejectInFlightSignal(
                pendingStartId = 6,
                inFlightStartId = 5,
                eventStartId = 6,
            ),
        )
        // 没有 in-flight 命令，或 in-flight 就是 pending 归属方：放行。
        assertFalse(RestoreSignalPolicy.shouldRejectInFlightSignal(6, 0, null))
        assertFalse(RestoreSignalPolicy.shouldRejectInFlightSignal(6, 6, null))
    }

    // ===== 1.0.16 第十二轮追加审计：TTL 终局 / restart-in-flight / 令牌真校验 / 原子重派 =====

    @Test
    fun pendingRestoreExecutionTtlAlwaysProducesTimeoutTerminal() {
        assertTrue(RestoreSignalPolicy.RESTORE_EXECUTION_TTL_MS in 1..60_000L)
        assertFalse(RestoreSignalPolicy.isExecutionTtlExpired(0L, 99_999L))
        assertFalse(
            RestoreSignalPolicy.isExecutionTtlExpired(
                startedAtMs = 1_000L,
                nowMs = 1_000L + RestoreSignalPolicy.RESTORE_EXECUTION_TTL_MS - 1L,
            ),
        )
        assertTrue(
            "执行期等待达到 TTL 必须判定超时",
            RestoreSignalPolicy.isExecutionTtlExpired(
                startedAtMs = 1_000L,
                nowMs = 1_000L + RestoreSignalPolicy.RESTORE_EXECUTION_TTL_MS,
            ),
        )
        val timeout = RestoreSignalPolicy.timeoutStatus()
        assertTrue(RestoreHandoffPolicy.isFailedStatus(timeout))
        assertTrue(timeout.contains("timeout"))
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(timeout))
    }

    @Test
    fun restartInFlightNeverReportsStartedAsSuccess() {
        assertFalse(
            "重启交接中即使旧服务状态已启动也不能写 started",
            RestoreSignalPolicy.startedAllowed(restartInFlight = true, serviceConfirmed = true),
        )
        assertFalse(RestoreSignalPolicy.startedAllowed(restartInFlight = false, serviceConfirmed = false))
        assertTrue(
            "只有无重启交接且服务真正确认启动才允许 started",
            RestoreSignalPolicy.startedAllowed(restartInFlight = false, serviceConfirmed = true),
        )
    }

    @Test
    fun restartTokenMustBePresentAndMatchTrampolineAndRequestGeneration() {
        assertTrue(
            RestoreHandoffPolicy.restoreRestartTokenMatches("1000-42", "1000-42", "1000-42"),
        )
        assertFalse(
            "空 incoming 令牌不得放行",
            RestoreHandoffPolicy.restoreRestartTokenMatches("1000-42", "1000-42", null),
        )
        assertFalse(
            "旧令牌不得放行",
            RestoreHandoffPolicy.restoreRestartTokenMatches("2000-42", "2000-42", "1000-42"),
        )
        assertFalse(
            "restore-request 与跳板 generation 不一致不得放行",
            RestoreHandoffPolicy.restoreRestartTokenMatches("2000-42", "1000-42", "1000-42"),
        )
        assertFalse(
            "磁盘令牌缺失不得放行",
            RestoreHandoffPolicy.restoreRestartTokenMatches(null, null, "1000-42"),
        )
    }

    @Test
    fun restoreTerminalAndRedispatchDecisionIsShared() {
        assertFalse(
            "销毁已写 restore 终局时不得重派 restore START",
            RestoreSignalPolicy.shouldRedispatchAfterTerminal(startRestore = true, terminalWritten = true),
        )
        assertTrue(
            "非 restore 的用户 START 仍可重派",
            RestoreSignalPolicy.shouldRedispatchAfterTerminal(startRestore = false, terminalWritten = true),
        )
        assertTrue(
            "未写终局时 restore START 可重派",
            RestoreSignalPolicy.shouldRedispatchAfterTerminal(startRestore = true, terminalWritten = false),
        )
    }
}
