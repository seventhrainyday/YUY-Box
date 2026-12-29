package com.yuybox.app.service

import com.yuybox.app.system.GuardRestorePolicy
import kotlinx.coroutines.withTimeoutOrNull

/** 1.0.16 第四轮追加审计：守卫停止后的实测证据（供 SessionStopFlow 写终态与测试断言）。 */
data class GuardStopEvidence(
    /** GuardVpnService.stop 返回值（stopService 返回 + 实测守卫消失）。 */
    val stopConfirmed: Boolean,
    val blocking: Boolean,
    val alive: Boolean,
)

/**
 * 1.0.16 第十轮追加审计：一次停止执行的完整结果（供自动重试驱动器判断是否继续重试）。
 */
data class StopFlowOutcome(
    /** 本次停止是否真正执行（stale 丢弃为 false）。 */
    val handled: Boolean,
    /** 引擎是否确认停止。 */
    val engineStopOk: Boolean,
    /** 守卫是否确认消失（非用户停止时恒 true）。 */
    val guardConfirmed: Boolean,
    /** 是否仍需重试（引擎未确认停止或守卫未确认消失）。 */
    val retryRequired: Boolean,
)

/**
 * 1.0.16 第四轮追加审计：一次停止请求的执行体（从 YuyVpnService.stopEverything 抽出，纯 JVM 可测）。
 *
 * 不变量：
 * - 同一时间只处理一个「当前代次」的停止：stale（generation 已前进）只做有限清理，绝不触碰新会话；
 * - 用户停止意图取 `userStop || user-stop marker`：并发/重复停止（onRevoke / StopRequested / 双 ACTION_STOP）
 *   任何一个带用户意图，守卫停止确认都必须执行，不能被 stale 清理吞掉；
 * - 停止体不再重写 user-stop marker（入口已同步写；重写会覆盖用户新 START 刚清掉的 marker，
 *   导致 stop→start 交叉时 START 被误判成 user-stop 拒绝吞掉）；
 * - stopInProgress 只由当前代次的停止清理（不把排队中新停止的标记清掉）；
 * - stopSelf 用发起停止时的 startId（StopSelfPolicy）：期间有新 ACTION_START 就不停止服务，START 不被吞；
 * - 守卫停止后以实测 blocking/alive 复核：仍存在时写 FAILED（不谎报 STOPPED）。
 */
class SessionStopFlow(
    private val generation: SessionGeneration,
    private val effects: Effects,
    /**
     * 1.0.16 第十一轮追加审计：总预算计时源（onDestroy finalizer 传入的剩余预算从这里扣减）。
     * 默认单调时钟，纯 JVM 测试可用虚拟时间。
     */
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    interface Effects {
        fun isStopInProgress(): Boolean
        fun setStopInProgress(value: Boolean)
        fun isStopping(): Boolean
        fun setStopping(value: Boolean)
        fun hasUserStopMarker(): Boolean
        fun persistGeneration(token: Long)

        /** status STOPPING + 清 pending reload/defer/guardTakeover/traffic。 */
        fun beginStop()

        /**
         * 停引擎/关 TUN/重置会话状态（对应服务 cleanupSession）：返回引擎是否确认停止。
         * [budgetMs] 是本次 cleanup 可用的等待预算（onDestroy finalizer 的剩余总预算）；
         * 生产侧必须把它传入 engine.stop 的有界 join，不能固定等满 2s。
         */
        suspend fun cleanupEngineAndSession(budgetMs: Long = Long.MAX_VALUE): Boolean
        fun commitStopped()
        fun commitEngineStopFailed()
        fun stopForeground()

        /**
         * GuardVpnService.stop（不重写 user-stop marker）+ 实测 blocking/alive。
         * [timeoutMs] 由调用方按剩余总预算截断（onDestroy finalizer 的 FINALIZE_BUDGET_MS 是硬上限）。
         */
        suspend fun stopGuard(
            timeoutMs: Long = EngineStopBoundPolicy.STOPFLOW_GUARD_STOP_TIMEOUT_MS,
        ): GuardStopEvidence
        fun commitGuardStillBlocking(evidence: GuardStopEvidence)

        fun stopSelf(stopStartId: Int?)

        /** stale 停止的有限清理：只清旧代次 pending reload；用户停止时仍确认守卫消失。 */
        suspend fun cleanupStale(stopGeneration: Long, effectiveUserStop: Boolean)
        fun log(level: Int, message: String)

        /**
         * 1.0.16 第十轮追加审计：停止失败（引擎未确认停止/守卫未确认消失）后调度自动重试。
         * 返回 true 表示已调度（后台按有界次数/间隔重试）；false 表示同代次已有在途重试（去重）
         * 或无法调度。默认 false：旧实现/测试可不调度。
         */
        fun scheduleStopRetry(
            stopGeneration: Long,
            userStop: Boolean,
            stopStartId: Int?,
            nextAttempt: Int,
        ): Boolean = false
    }

    suspend fun run(
        stopGeneration: Long? = null,
        userStop: Boolean = false,
        stopSelf: Boolean = true,
        stopStartId: Int? = null,
        budgetMs: Long = Long.MAX_VALUE,
    ): Boolean = runDetailed(
        stopGeneration = stopGeneration,
        userStop = userStop,
        stopSelf = stopSelf,
        stopStartId = stopStartId,
        budgetMs = budgetMs,
    ).handled

    /**
     * 1.0.16 第十轮追加审计：返回完整结果，并在失败时真正调度自动重试（有界次数/间隔）。
     *
     * @param retryAttempt 已执行的自动重试次数（首次停止为 0，由自动重试驱动器传入）。
     * @param autoScheduleRetry 是否由本函数调度下一次自动重试；自动重试驱动器自己循环时传 false，
     *        避免在重试任务内部再次调度造成并发重复重试。
     */
    suspend fun runDetailed(
        stopGeneration: Long? = null,
        userStop: Boolean = false,
        stopSelf: Boolean = true,
        stopStartId: Int? = null,
        retryAttempt: Int = 0,
        autoScheduleRetry: Boolean = true,
        /**
         * 1.0.16 第十一轮：本次停止可用的总预算（毫秒）。Long.MAX_VALUE 表示不额外限制（旧行为）。
         * cleanup engine.stop 与守卫停止确认都从同一预算里按剩余量截断，绝不各给一份完整超时。
         */
        budgetMs: Long = Long.MAX_VALUE,
    ): StopFlowOutcome {
        val hasBudget = budgetMs < Long.MAX_VALUE / 2
        val budgetDeadlineMs = if (hasBudget) nowMs() + budgetMs.coerceAtLeast(0L) else Long.MAX_VALUE
        fun remainingBudgetMs(): Long = if (!hasBudget) {
            Long.MAX_VALUE
        } else {
            (budgetDeadlineMs - nowMs()).coerceAtLeast(0L)
        }
        fun budgetExhausted(): Boolean = hasBudget && remainingBudgetMs() <= 0L
        fun logBudgetExhausted(stage: String) {
            effects.log(
                ServiceState.LEVEL_ERROR,
                FinalizeDestroyPolicy.budgetExhaustedMessage("stopFlow.$stage"),
            )
        }
        // 1.0.16 第十三轮追加审计：预算在进入 stopFlow 前就已耗尽时，连 beginStop 状态写入、
        // 代次推进与 stopInProgress/stopping 标记都不得执行（保留收尾入口，由外层按未确认处理）。
        if (budgetExhausted()) {
            logBudgetExhausted("entry")
            return StopFlowOutcome(handled = false, engineStopOk = false, guardConfirmed = false, retryRequired = true)
        }
        if (effects.isStopping() && !stopSelf) {
            return StopFlowOutcome(handled = false, engineStopOk = true, guardConfirmed = true, retryRequired = false)
        }
        // 22：停止先递增 session generation（ACTION_STOP/onRevoke 已同步推进并传入的沿用其值）。
        val token = stopGeneration ?: generation.next().also { effects.persistGeneration(it) }
        if (StopRequestPolicy.decide(token, generation.current()) == StopRequestPolicy.Decision.STALE_IGNORE) {
            effects.cleanupStale(
                token,
                StopIntentPolicy.effectiveUserStop(userStop, effects.hasUserStopMarker()),
            )
            return StopFlowOutcome(handled = false, engineStopOk = true, guardConfirmed = true, retryRequired = false)
        }
        effects.setStopInProgress(true)
        effects.setStopping(true)
        effects.beginStop()
        // 1.0.16 第九轮追加审计：cleanupSession/engine.stop 必须有界——生产侧在工作线程内
        // 有界 join（非协作 native stop 不会占满 sessionMutex），这里再加一层协程级兜底超时；
        // 超时/异常一律按「引擎未确认停止」处理（commitEngineStopFailed，绝不写 STOPPED）。
        val cleanupTimeoutMs = minOf(
            EngineStopBoundPolicy.STOPFLOW_CLEANUP_TIMEOUT_MS,
            remainingBudgetMs(),
        )
        val cleanupOutcome = if (cleanupTimeoutMs <= 0L) {
            effects.log(
                ServiceState.LEVEL_ERROR,
                FinalizeDestroyPolicy.budgetExhaustedMessage("stopFlow.cleanup"),
            )
            null
        } else try {
            withTimeoutOrNull(cleanupTimeoutMs) {
                effects.cleanupEngineAndSession(cleanupTimeoutMs)
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            effects.log(
                ServiceState.LEVEL_ERROR,
                "stop cleanup failed: ${t.javaClass.simpleName}: ${t.message}",
            )
            false
        }
        val engineStopOk = cleanupOutcome ?: false
        if (cleanupOutcome == null) {
            effects.log(
                ServiceState.LEVEL_ERROR,
                EngineStopBoundPolicy.cleanupTimeoutMessage("stopFlow"),
            )
        }
        // 26 + 第四轮：只有用户停止才允许停守卫；并发停止任一携带用户意图都算（marker 仍在也算）。
        // 1.0.16 修正轮：先停守卫并确认消失，确认完成后才允许写 STOPPED——旧顺序在引擎停成功
        // 后就先写 STOPPED、再停守卫，守卫仍阻断时会一度出现假 STOPPED。
        val effectiveUserStop = StopIntentPolicy.effectiveUserStop(userStop, effects.hasUserStopMarker())
        var guardConfirmed = true
        var guardFailureEvidence: GuardStopEvidence? = null
        if (effectiveUserStop) {
            val guardStopBudgetMs = minOf(
                EngineStopBoundPolicy.STOPFLOW_GUARD_STOP_TIMEOUT_MS,
                remainingBudgetMs(),
            )
            if (guardStopBudgetMs <= 0L) {
                // 总预算已耗尽：不得再等守卫确认，按未确认处理（保留收尾入口，不谎报 STOPPED）。
                guardConfirmed = false
                effects.log(
                    ServiceState.LEVEL_ERROR,
                    EngineStopBoundPolicy.guardStopBudgetExhaustedMessage("stopFlow"),
                )
            } else {
                val evidence = effects.stopGuard(guardStopBudgetMs)
                val stillPresent = GuardRestorePolicy.userStopUiOutcome(evidence.blocking, evidence.alive) ==
                    GuardRestorePolicy.UserStopUiOutcome.GUARD_STILL_PRESENT
                guardConfirmed = evidence.stopConfirmed && !stillPresent
                if (!guardConfirmed) guardFailureEvidence = evidence
            }
        }
        // 1.0.16 第十三轮追加审计：内层终态写入同样受预算约束——cleanup 超时/异常后预算已耗尽时，
        // commitStopped/commitEngineStopFailed/commitGuardStillBlocking/stopForeground 一律不得执行
        // （不写假状态、不掩盖未确认）。
        if (budgetExhausted()) {
            logBudgetExhausted("commit")
        } else {
            when {
                // 引擎 stop 异常/未能确认：绝不能写成 STOPPED（引擎在跑而 UI 显示已停止 = 假状态）。
                !engineStopOk -> effects.commitEngineStopFailed()
                // 1.0.16 修正轮：引擎停成功但守卫仍阻断/未确认消失：写 FAILED，绝不假 STOPPED。
                !guardConfirmed -> {
                    val evidence = guardFailureEvidence ?: GuardStopEvidence(
                        stopConfirmed = false,
                        blocking = true,
                        alive = true,
                    )
                    effects.commitGuardStillBlocking(evidence)
                }
                // 引擎确认停止 + 守卫确认消失（或无需停守卫）后才写 STOPPED。
                else -> effects.commitStopped()
            }
            effects.stopForeground()
        }
        // 1.0.16 第九轮追加审计：引擎停失败/守卫确认失败必须保留可重试收尾入口（不静默丢弃失败）。
        val retryRequired = StopFlowRetryPolicy.retryRequired(engineStopOk, guardConfirmed)
        if (retryRequired) {
            effects.log(
                ServiceState.LEVEL_WARN,
                StopFlowRetryPolicy.retryMessage(engineStopOk, guardConfirmed),
            )
            if (budgetExhausted()) {
                // 1.0.16 第十三轮：预算耗尽后不得再调度后台重试（否则会在预算之外继续产生副作用）。
                logBudgetExhausted("scheduleStopRetry")
            } else {
                when {
                    !StopFlowRetryPolicy.canScheduleAutoRetry(retryAttempt) -> {
                        effects.log(
                            ServiceState.LEVEL_ERROR,
                            StopFlowRetryPolicy.retryExhaustedMessage("stopFlow", retryAttempt),
                        )
                    }
                    autoScheduleRetry -> {
                        val nextAttempt = retryAttempt + 1
                        val scheduled = effects.scheduleStopRetry(token, userStop, stopStartId, nextAttempt)
                        effects.log(
                            if (scheduled) ServiceState.LEVEL_INFO else ServiceState.LEVEL_WARN,
                            StopFlowRetryPolicy.retryScheduledMessage("stopFlow", token, nextAttempt, scheduled),
                        )
                    }
                    // else：自动重试驱动器自己负责下一次尝试（不在这里重复调度，避免并发重复重试）。
                }
            }
        }
        // 只清自己代次的 stop 标记：期间若有更新停止/启动推进了 generation，保留 stopInProgress 给新请求。
        if (StopIntentPolicy.clearsStopInProgress(token, generation.current())) {
            // 1.0.16 第十三轮：预算耗尽后内层标记写入同样不得执行（保留收尾入口给外层/下次断开）。
            if (budgetExhausted()) {
                logBudgetExhausted("clearStopInProgress")
            } else {
                effects.setStopInProgress(false)
            }
        }
        if (stopSelf) {
            if (budgetExhausted()) {
                logBudgetExhausted("stopSelf")
            } else {
                effects.stopSelf(stopStartId)
            }
        }
        effects.log(
            ServiceState.LEVEL_INFO,
            "stop finished: generation=$token userStop=$userStop effectiveUserStop=$effectiveUserStop " +
                "engineStopOk=$engineStopOk stopStartId=$stopStartId",
        )
        return StopFlowOutcome(
            handled = true,
            engineStopOk = engineStopOk,
            guardConfirmed = guardConfirmed,
            retryRequired = retryRequired,
        )
    }
}
