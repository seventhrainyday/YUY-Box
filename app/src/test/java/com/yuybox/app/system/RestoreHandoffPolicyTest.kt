package com.yuybox.app.system

import com.yuybox.app.system.RestoreAckWait.Action
import com.yuybox.core.config.ConfigRedactor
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
        val wait = RestoreAckWait(dispatchMs = 100)
        assertEquals(Action.WAIT, wait.poll(null, 150, true))
        assertEquals(Action.WAIT, wait.poll(RestoreHandoffPolicy.STATUS_REQUESTED, 200, true))
        assertEquals(Action.ACKNOWLEDGED, wait.poll(RestoreHandoffPolicy.STATUS_STARTING, 300, true))
        assertEquals(Action.ACKNOWLEDGED, wait.poll(RestoreHandoffPolicy.STATUS_STARTED, 600, true))
        assertEquals(Action.FAILED, wait.poll(RestoreHandoffPolicy.failedStatus("no-tun"), 600, true))
    }

    @Test
    fun coldProcessGetsOneForegroundLaunchBeforeTheOriginalAckDeadline() {
        val wait = RestoreAckWait(dispatchMs = 400)
        val pending = RestoreHandoffPolicy.STATUS_REQUESTED
        assertEquals(Action.WAIT, wait.poll(pending, 899, true))
        assertEquals(Action.OPEN_FOREGROUND, wait.poll(pending, 900, true))
        assertEquals(Action.WAIT, wait.poll(pending, 950, true))
        assertEquals(Action.WAIT, wait.poll(pending, 5_399, true))
        assertEquals(Action.TIMED_OUT, wait.poll(pending, 5_400, true))
        // 晚到的回执仍有效，不能捏造 failed，也不能将唤起主页本身算作 ack。
        assertEquals(Action.ACKNOWLEDGED, wait.poll(RestoreHandoffPolicy.STATUS_STARTING, 5_526, true))
    }

    @Test
    fun foregroundLaunchRequiresResumedTrampolineAndPendingService() {
        val wait = RestoreAckWait(dispatchMs = 0)
        assertEquals(Action.WAIT, wait.poll(null, 700, false))
        assertEquals(Action.OPEN_FOREGROUND, wait.poll(null, 800, true))
        assertEquals(Action.ACKNOWLEDGED, wait.poll(RestoreHandoffPolicy.STATUS_STARTING, 950, true))
        val delivered = RestoreAckWait(dispatchMs = 0)
        assertEquals(Action.ACKNOWLEDGED, delivered.poll(RestoreHandoffPolicy.STATUS_STARTING, 500, true))
        assertEquals(Action.TIMED_OUT, RestoreAckWait(0).poll(null, 5_500, true))
    }

    @Test
    fun foregroundRetryRechecksStopRequestTargetTokenExpiryAndAck() {
        val token = RestoreHandoffPolicy.newRestoreTokenWithNonce(10_000L, "11223344")
        val other = RestoreHandoffPolicy.newRestoreTokenWithNonce(10_000L, "aabbccdd")
        val request = RestoreHandoffPolicy.RestoreRequest(true, "mihomo", token)
        fun allowed(
            disk: RestoreHandoffPolicy.RestoreRequest? = request,
            generation: String? = token,
            status: String? = RestoreHandoffPolicy.STATUS_REQUESTED,
            stopped: Boolean = false,
            now: Long = 11_000L,
        ) = RestoreHandoffPolicy.canDispatchForegroundRestore(disk, generation, token, "mihomo", status, stopped, now)
        assertTrue(allowed())
        assertTrue(allowed(status = null))
        assertFalse(allowed(disk = null))
        assertFalse(allowed(disk = request.copy(enabled = false)))
        assertFalse(allowed(disk = request.copy(targetEngine = "xray")))
        assertFalse(allowed(disk = request.copy(generation = other)))
        assertFalse(allowed(generation = other))
        assertFalse(allowed(generation = null))
        assertFalse(allowed(now = 70_001L))
        assertFalse(allowed(stopped = true))
        for (status in listOf("starting", "started", "failed:error", "corrupt")) {
            assertFalse(allowed(status = status))
        }
    }

    @Test
    fun onlyFirstForegroundDeliveryOwnsThePendingStartInEachRound() {
        val gate = ForegroundRestoreGate()
        assertFalse(gate.claim("", "requested"))
        assertTrue(gate.claim("round-1", "requested"))
        assertFalse(gate.claim("round-1", "requested"))
        assertTrue(gate.claim("round-2", "requested"))
        assertFalse(gate.claim("round-2", "requested"))
        assertFalse(ForegroundRestoreGate().claim("round-2", "started"))
        assertFalse(ForegroundRestoreGate().claim("round-2", "failed:stop"))
        assertTrue("服务重建后不能误杀待确认请求", ForegroundRestoreGate().claim("round-2", "requested"))
    }

    @Test
    fun trampolineAckTimeoutDoesNotMakeRestoreTerminalAndLateAckRemainsValid() {
        assertEquals(5_000L, RestoreHandoffPolicy.SERVICE_ACK_TIMEOUT_MS)
        val wait = RestoreAckWait(0)
        assertEquals(Action.WAIT, wait.poll(RestoreHandoffPolicy.STATUS_REQUESTED, 50, true))
        assertEquals(Action.TIMED_OUT, wait.poll(RestoreHandoffPolicy.STATUS_REQUESTED, 5_000, true))

        // 超时后跳板只拉起主页；requested 本身仍非终局，迟到的同轮服务 ack 可继续推进。
        assertFalse(RestoreHandoffPolicy.isTerminalStatus(RestoreHandoffPolicy.STATUS_REQUESTED))
        assertTrue(RestoreHandoffPolicy.canUpdateRestoreStatus(
            currentStatus = RestoreHandoffPolicy.STATUS_REQUESTED,
            nextStatus = RestoreHandoffPolicy.STATUS_STARTING,
            writerGeneration = "round-1",
            currentGeneration = "round-1",
        ))
        assertTrue(RestoreHandoffPolicy.canUpdateRestoreStatus(
            currentStatus = RestoreHandoffPolicy.STATUS_STARTING,
            nextStatus = RestoreHandoffPolicy.STATUS_STARTED,
            writerGeneration = "round-1",
            currentGeneration = "round-1",
        ))
        assertFalse(RestoreHandoffPolicy.canUpdateRestoreStatus(
            currentStatus = RestoreHandoffPolicy.failedStatus("service-failed"),
            nextStatus = RestoreHandoffPolicy.STATUS_STARTING,
            writerGeneration = "round-1",
            currentGeneration = "round-1",
        ))
        assertTrue("真实的同轮 started 可纠正此前 failed",
            RestoreHandoffPolicy.canUpdateRestoreStatus(
                currentStatus = RestoreHandoffPolicy.failedStatus("service-failed"),
                nextStatus = RestoreHandoffPolicy.STATUS_STARTED,
                writerGeneration = "round-1",
                currentGeneration = "round-1",
            ),
        )
        assertFalse("starting 不得回退到 requested",
            RestoreHandoffPolicy.canUpdateRestoreStatus(
                currentStatus = RestoreHandoffPolicy.STATUS_STARTING,
                nextStatus = RestoreHandoffPolicy.STATUS_REQUESTED,
                writerGeneration = "round-1",
                currentGeneration = "round-1",
            ),
        )
        assertFalse(RestoreHandoffPolicy.canUpdateRestoreStatus(
            currentStatus = RestoreHandoffPolicy.STATUS_REQUESTED,
            nextStatus = RestoreHandoffPolicy.STATUS_STARTING,
            writerGeneration = "old-round",
            currentGeneration = "round-1",
        ))
        assertFalse(RestoreHandoffPolicy.canUpdateRestoreStatus(
            currentStatus = RestoreHandoffPolicy.STATUS_STARTED,
            nextStatus = RestoreHandoffPolicy.STATUS_FAILED,
            writerGeneration = "round-1",
            currentGeneration = "round-1",
        ))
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
    fun reusedTrampolineWithStaleGenerationIsRejected() {
        val now = 1_000_000L
        val token = RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "a1b2c3d4")
        val other = RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "f9e8d7c6")
        assertTrue(
            "同一轮重启的跳板令牌一致且未过期才允许继续",
            RestoreHandoffPolicy.trampolineGenerationMatches(token, token, now),
        )
        assertFalse(
            "系统复用的旧跳板实例读到新令牌必须退出，不得再发 ACTION_START/拉 UI",
            RestoreHandoffPolicy.trampolineGenerationMatches(other, token, now),
        )
        assertFalse(
            "第十二轮：旧版 Intent 无令牌不再放行（令牌必须真实匹配）",
            RestoreHandoffPolicy.trampolineGenerationMatches(token, null, now),
        )
        assertFalse(
            "第十二轮：磁盘无记录不再放行（fail-closed）",
            RestoreHandoffPolicy.trampolineGenerationMatches(null, token, now),
        )
        assertFalse(
            "第十二轮：空令牌/空文件不再放行",
            RestoreHandoffPolicy.trampolineGenerationMatches("", "", now),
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
        val now = 1_000_000L
        val token = RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "a1b2c3d4")
        val other = RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "f9e8d7c6")
        assertTrue(
            RestoreHandoffPolicy.restoreRestartTokenMatches(token, token, token, now),
        )
        assertFalse(
            "空 incoming 令牌不得放行",
            RestoreHandoffPolicy.restoreRestartTokenMatches(token, token, null, now),
        )
        assertFalse(
            "旧令牌不得放行",
            RestoreHandoffPolicy.restoreRestartTokenMatches(other, other, token, now),
        )
        assertFalse(
            "restore-request 与跳板 generation 不一致不得放行",
            RestoreHandoffPolicy.restoreRestartTokenMatches(other, token, token, now),
        )
        assertFalse(
            "磁盘令牌缺失不得放行",
            RestoreHandoffPolicy.restoreRestartTokenMatches(null, null, token, now),
        )
        assertFalse(
            "第十三轮：过期令牌不得放行",
            RestoreHandoffPolicy.restoreRestartTokenMatches(
                token,
                token,
                token,
                now + RestoreHandoffPolicy.RESTORE_TOKEN_TTL_MS + 1L,
            ),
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

    // ===== 1.0.16 第十三轮：restore token 随机+TTL / 跳板 TTL 终局 / abort 收尾顺序 =====

    @Test
    fun restoreTokenCarriesRandomNonceAndRejectsExpiredOrForgedTokens() {
        val now = 1_000_000L
        val first = RestoreHandoffPolicy.newRestoreToken(now)
        val second = RestoreHandoffPolicy.newRestoreToken(now)
        assertTrue("同一毫秒生成的两个令牌必须带不同随机部分", first != second)
        val parsed = RestoreHandoffPolicy.parseRestoreToken(first)
        assertNotNull(parsed)
        assertEquals(now, parsed!!.issuedAtMs)
        assertEquals(now + RestoreHandoffPolicy.RESTORE_TOKEN_TTL_MS, parsed.expiresAtMs)
        assertTrue(parsed.nonce.matches(Regex("^[0-9a-f]{32}$")))

        assertTrue(RestoreHandoffPolicy.isRestoreTokenValid(first, now))
        assertTrue(
            "到期时刻本身仍有效",
            RestoreHandoffPolicy.isRestoreTokenValid(first, now + RestoreHandoffPolicy.RESTORE_TOKEN_TTL_MS),
        )
        assertFalse(
            "过期令牌不得被接受",
            RestoreHandoffPolicy.isRestoreTokenValid(first, now + RestoreHandoffPolicy.RESTORE_TOKEN_TTL_MS + 1L),
        )
        assertTrue(
            RestoreHandoffPolicy.isRestoreTokenExpired(first, now + RestoreHandoffPolicy.RESTORE_TOKEN_TTL_MS + 1L),
        )
        assertFalse(
            "旧版无随机/无时效令牌不得被接受",
            RestoreHandoffPolicy.isRestoreTokenValid("1000-42", now),
        )
        assertFalse(
            "随机部分非十六进制不得被接受",
            RestoreHandoffPolicy.isRestoreTokenValid("v2:$now:${now + 1000L}:xyz", now),
        )
        assertFalse(
            "随机部分不足 8 位不得被接受",
            RestoreHandoffPolicy.isRestoreTokenValid(
                "v2:$now:${now + 1000L}:abcd1234".dropLast(4),
                now,
            ),
        )
        assertFalse(
            "伪造超长寿命（expiresAt 超出 TTL）不得被接受",
            RestoreHandoffPolicy.isRestoreTokenValid(
                "v2:$now:${now + RestoreHandoffPolicy.RESTORE_TOKEN_TTL_MS + 1L}:a1b2c3d4",
                now,
            ),
        )
        assertFalse(
            "issuedAt 在未来的令牌不得被接受",
            RestoreHandoffPolicy.isRestoreTokenValid(first, now - 1L),
        )
    }

    @Test
    fun trampolineTtlTimeoutWritesFailedTerminalOnlyWhenNoTerminal() {
        assertNull(
            "已有 started 终局时 TTL 不得覆盖",
            RestoreHandoffPolicy.timeoutTerminalIfNotTerminal(
                RestoreHandoffPolicy.STATUS_STARTED,
                "trampoline-ack-timeout",
            ),
        )
        assertNull(
            "已有 failed 终局时 TTL 不得覆盖",
            RestoreHandoffPolicy.timeoutTerminalIfNotTerminal(
                RestoreHandoffPolicy.failedStatus("service-start-failed"),
                "trampoline-start-timeout",
            ),
        )
        val ackTimeout = RestoreHandoffPolicy.timeoutTerminalIfNotTerminal(
            RestoreHandoffPolicy.STATUS_REQUESTED,
            "trampoline-ack-timeout",
        )
        assertNotNull(ackTimeout)
        assertTrue(RestoreHandoffPolicy.isFailedStatus(ackTimeout))
        assertTrue(ackTimeout!!.contains("trampoline-ack-timeout"))
        assertTrue(RestoreHandoffPolicy.isTerminalStatus(ackTimeout))
        val startTimeout = RestoreHandoffPolicy.timeoutTerminalIfNotTerminal(null, "trampoline-start-timeout")
        assertNotNull(startTimeout)
        assertTrue(startTimeout!!.contains("trampoline-start-timeout"))
        assertTrue(RestoreHandoffPolicy.isFailedStatus(startTimeout))
        assertNotNull(
            "无状态/starting 超时也必须写 failed 终局",
            RestoreHandoffPolicy.timeoutTerminalIfNotTerminal(
                RestoreHandoffPolicy.STATUS_STARTING,
                "trampoline-ack-timeout",
            ),
        )
    }

    @Test
    fun abortWritesTerminalBeforeClearingFlagsAndNeverClobbersNewerRound() {
        val steps = RestoreHandoffPolicy.abortCleanupSteps(
            roundOwnsGeneration = true,
            terminalAlreadyWritten = false,
        )
        assertEquals(
            listOf(
                RestoreHandoffPolicy.AbortCleanupStep.WRITE_TERMINAL,
                RestoreHandoffPolicy.AbortCleanupStep.CLEAR_RESTORE_REQUEST,
                RestoreHandoffPolicy.AbortCleanupStep.INVALIDATE_GENERATION,
            ),
            steps,
        )
        assertTrue(
            "终局必须先于清 restore-request/失效 generation 写入",
            steps.indexOf(RestoreHandoffPolicy.AbortCleanupStep.WRITE_TERMINAL) <
                steps.indexOf(RestoreHandoffPolicy.AbortCleanupStep.CLEAR_RESTORE_REQUEST),
        )
        assertEquals(
            "已有终局时只清标志，不覆盖终局",
            listOf(
                RestoreHandoffPolicy.AbortCleanupStep.CLEAR_RESTORE_REQUEST,
                RestoreHandoffPolicy.AbortCleanupStep.INVALIDATE_GENERATION,
            ),
            RestoreHandoffPolicy.abortCleanupSteps(
                roundOwnsGeneration = true,
                terminalAlreadyWritten = true,
            ),
        )
        assertTrue(
            "旧轮次 abort 不得动新轮次的终局/恢复请求/generation",
            RestoreHandoffPolicy.abortCleanupSteps(
                roundOwnsGeneration = false,
                terminalAlreadyWritten = false,
            ).isEmpty(),
        )
        val now = 1_000_000L
        val current = RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "a1b2c3d4")
        val newer = RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "f9e8d7c6")
        assertTrue(RestoreHandoffPolicy.abortOwnsGeneration(current, current))
        assertFalse(RestoreHandoffPolicy.abortOwnsGeneration(current, newer))
        assertTrue("尚未创建 token 的轮次在磁盘为空时拥有", RestoreHandoffPolicy.abortOwnsGeneration(null, null))
        assertFalse(RestoreHandoffPolicy.abortOwnsGeneration(null, current))
    }

    // ===== 1.0.16 第十四轮：started 终局不可覆盖 / token 脱敏 / 跳板 TTL 对齐 =====

    @Test
    fun startedTerminalCannotBeOverwrittenByLateTokensOrSameRoundFailure() {
        val now = 1_000_000L
        val round = RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "a1b2c3d4")
        val other = RestoreHandoffPolicy.newRestoreTokenWithNonce(now, "f9e8d7c6")
        assertTrue(RestoreHandoffPolicy.isStartedTerminal(RestoreHandoffPolicy.STATUS_STARTED))
        assertFalse(RestoreHandoffPolicy.isStartedTerminal(RestoreHandoffPolicy.failedStatus("x")))
        assertFalse(
            "started 是真正终局：同轮 token 的迟到 failed 不得覆盖",
            RestoreHandoffPolicy.canUpdateRestoreStatus(
                currentStatus = RestoreHandoffPolicy.STATUS_STARTED,
                nextStatus = RestoreHandoffPolicy.STATUS_FAILED,
                writerGeneration = round,
                currentGeneration = round,
            ),
        )
        assertFalse(
            "started 终局：不同/过期 token 不得覆盖",
            RestoreHandoffPolicy.canUpdateRestoreStatus(
                currentStatus = RestoreHandoffPolicy.STATUS_STARTED,
                nextStatus = RestoreHandoffPolicy.STATUS_FAILED,
                writerGeneration = other,
                currentGeneration = round,
            ),
        )
        assertFalse(
            "started 终局：只允许 not-acked 超时的写法也不得覆盖",
            RestoreHandoffPolicy.canWriteFailedTerminal(
                currentStatus = RestoreHandoffPolicy.STATUS_STARTED,
                terminalStatus = RestoreHandoffPolicy.failedStatus("late"),
                writerGeneration = round,
                currentGeneration = round,
                onlyIfNotAcked = true,
            ),
        )
        assertNull(
            "started 终局：超时兜底判定不产出新终局",
            RestoreHandoffPolicy.timeoutTerminalIfNotTerminal(RestoreHandoffPolicy.STATUS_STARTED, "timeout"),
        )
        assertTrue(
            "非终局的 starting 同轮可继续更新（服务写 started）",
            RestoreHandoffPolicy.canUpdateRestoreStatus(
                currentStatus = RestoreHandoffPolicy.STATUS_STARTING,
                nextStatus = RestoreHandoffPolicy.STATUS_STARTED,
                writerGeneration = round,
                currentGeneration = round,
            ),
        )
        assertFalse(
            "非本轮 token 不得写 starting/started",
            RestoreHandoffPolicy.canUpdateRestoreStatus(
                currentStatus = RestoreHandoffPolicy.STATUS_REQUESTED,
                nextStatus = RestoreHandoffPolicy.STATUS_STARTING,
                writerGeneration = other,
                currentGeneration = round,
            ),
        )
        assertFalse(
            "同轮 failed 不得被 requested 洗白",
            RestoreHandoffPolicy.canUpdateRestoreStatus(
                currentStatus = RestoreHandoffPolicy.failedStatus("old-failure"),
                nextStatus = RestoreHandoffPolicy.STATUS_REQUESTED,
                writerGeneration = round,
                currentGeneration = round,
            ),
        )
        assertTrue(
            "同轮真实服务 started 可纠正 failed",
            RestoreHandoffPolicy.canUpdateRestoreStatus(
                currentStatus = RestoreHandoffPolicy.failedStatus("ack-timeout"),
                nextStatus = RestoreHandoffPolicy.STATUS_STARTED,
                writerGeneration = round,
                currentGeneration = round,
            ),
        )
        assertFalse(
            "旧 token 即使提交 started 也不能纠正当前轮 failed",
            RestoreHandoffPolicy.canUpdateRestoreStatus(
                currentStatus = RestoreHandoffPolicy.failedStatus("ack-timeout"),
                nextStatus = RestoreHandoffPolicy.STATUS_STARTED,
                writerGeneration = other,
                currentGeneration = round,
            ),
        )
    }

    @Test
    fun restoreTokenFingerprintNeverLeaksPlainToken() {
        val token = RestoreHandoffPolicy.newRestoreTokenWithNonce(1_000_000L, "a1b2c3d4")
        val fp = RestoreHandoffPolicy.tokenFingerprintForLog(token)
        assertTrue(fp.startsWith("tok#"))
        assertFalse("指纹不得包含明文 token", fp.contains(token))
        assertFalse("指纹不得包含 nonce 明文", fp.contains("a1b2c3d4"))
        assertEquals("none", RestoreHandoffPolicy.tokenFingerprintForLog(null))
        assertEquals("none", RestoreHandoffPolicy.tokenFingerprintForLog("  "))
        assertEquals(
            "同一令牌被持久日志脱敏后不得再出现",
            ConfigRedactor.redactText("restartToken=$token status=starting").contains(token),
            false,
        )
    }

    @Test
    fun trampolineStartTtlIsNotShorterThanReadyBudget() {
        assertEquals(
            "跳板启动段 TTL 必须等于旧进程 ready 等待预算（不收窄正常恢复窗口）",
            RestoreHandoffPolicy.TRAMPOLINE_READY_BUDGET_MS,
            RestoreHandoffPolicy.TRAMPOLINE_START_TTL_MS,
        )
        assertEquals(
            80,
            RestoreHandoffPolicy.TRAMPOLINE_READY_WAIT_ATTEMPTS,
        )
        assertEquals(
            4050L,
            RestoreHandoffPolicy.TRAMPOLINE_READY_BUDGET_MS,
        )
        assertTrue(
            RestoreHandoffPolicy.TRAMPOLINE_START_TTL_MS >= RestoreHandoffPolicy.TRAMPOLINE_READY_BUDGET_MS,
        )
    }
}
