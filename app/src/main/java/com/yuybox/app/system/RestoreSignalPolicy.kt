package com.yuybox.app.system

/**
 * 1.0.16 第十一轮追加审计：自动恢复终态信号（started/failed）的归属校验策略。
 *
 * 服务收到 ACTION_START(EXTRA_RESTORE_AFTER_SWITCH=true) 后登记一个 pending restore 信号，
 * 等待真实启动结果写出终态。信号必须带 generation/target：
 * - 只有匹配当前 pending 的 generation（以及双方都已知时的 target）才允许消费；
 * - 无关失败（其他 START/RELOAD、旧代次、旧目标内核）不得误消费本轮的 pending 信号；
 * - 任何提前返回/preserve 路径都必须给出终态（健康 STARTED 记 started，否则 failed）。
 * 纯逻辑，JVM 单测可直接覆盖。
 */
object RestoreSignalPolicy {
    /**
     * 1.0.16 第十二轮：执行期等待 TTL。
     * restore 请求从登记 pending 起超过该时长仍未得到服务确认（started）或明确失败，
     * 必须写 failed(timeout) 终局，不能因为重启交接/命令悬挂而永远停在 starting。
     */
    const val RESTORE_EXECUTION_TTL_MS = 20_000L
    const val TIMEOUT_REASON = "timeout"

    data class Pending(
        val generation: Long,
        val target: String?,
        val restartToken: String? = null,
        /** 服务 ACTION_START 的 startId：同一代次内并发/重试恢复请求的额外归属标识。 */
        val startId: Int = 0,
    )

    data class Event(
        val generation: Long? = null,
        val target: String? = null,
        /** 用户停止/服务销毁等全局事件：无论 generation 都必须终结本轮恢复信号。 */
        val force: Boolean = false,
        /** 事件所属的 START startId（已知时校验，防止旧命令消费同代次新恢复请求的 pending）。 */
        val startId: Int? = null,
        /** 1.0.16 第十二轮：事件携带的 restartToken（跳板/看门狗 requestToken），必须真实匹配 pending。 */
        val restartToken: String? = null,
    )

    fun matches(pending: Pending, event: Event): Boolean {
        if (event.force) return true
        // 非全局事件必须带 generation；空 generation 不能消费任何 pending（避免无关失败误消费）。
        val eventGeneration = event.generation ?: return false
        if (eventGeneration != pending.generation) return false
        val pendingTarget = pending.target?.trim().orEmpty()
        val eventTarget = event.target?.trim().orEmpty()
        if (pendingTarget.isNotEmpty() && eventTarget.isNotEmpty() && pendingTarget != eventTarget) return false
        // 1.0.16 第十二轮：restartToken 不再只是保存字段，必须与 pending 记录的令牌真实相等。
        val pendingToken = pending.restartToken?.trim().orEmpty()
        val eventToken = event.restartToken?.trim().orEmpty()
        if (pendingToken != eventToken) return false
        if (event.startId != null && pending.startId != 0 && event.startId != pending.startId) return false
        return true
    }

    /** 1.0.16 第十二轮：执行期 TTL 终局状态。 */
    fun timeoutStatus(reason: String = TIMEOUT_REASON): String =
        RestoreHandoffPolicy.failedStatus(reason)

    /** 1.0.16 第十二轮：pending restore 是否已超过执行期等待上限。 */
    fun isExecutionTtlExpired(
        startedAtMs: Long,
        nowMs: Long,
        ttlMs: Long = RESTORE_EXECUTION_TTL_MS,
    ): Boolean = startedAtMs > 0L && nowMs - startedAtMs >= ttlMs

    /**
     * 1.0.16 第十二轮：restart-in-flight 不假成功。
     * 正在切内核重启交接时，即使旧服务状态看起来已启动，也不能把「已发起/已启动」写成 started；
     * 必须等服务真正确认或由 TTL/销毁兜底写明确失败。
     */
    fun startedAllowed(restartInFlight: Boolean, serviceConfirmed: Boolean): Boolean =
        serviceConfirmed && !restartInFlight

    /**
     * 1.0.16 第十二轮：restore 终局信号写入与 pending START 重派的原子判定规则。
     * 销毁已为 restore 写出终局时，不得再把同一 restore START 重派给新实例（避免两处同时写/重复派发）。
     */
    fun shouldRedispatchAfterTerminal(startRestore: Boolean, terminalWritten: Boolean): Boolean =
        !(startRestore && terminalWritten)

    /**
     * 停止类事件的终结判定：pendingStartId > stopStartId 说明该恢复 START 在停止命令之后才到达
     * （FIFO 里排在 STOP 之后的新请求），旧停止不得终结它；否则停止必须终结 pending。
     * stopStartId 为空（无法判断）时保守终结。
     */
    fun stopShouldTerminatePending(pendingStartId: Int, stopStartId: Int?): Boolean =
        stopStartId == null || pendingStartId <= stopStartId

    /**
     * 正在处理的 restore 命令（inFlightStartId）与 pending 归属不一致时，旧命令的终态信号必须被拒绝；
     * 但显式携带 pending startId 的归属方（例如队列拒绝时命令未入队）仍可写自己的终态。
     */
    fun shouldRejectInFlightSignal(
        pendingStartId: Int,
        inFlightStartId: Int,
        eventStartId: Int?,
    ): Boolean = inFlightStartId != 0 &&
        pendingStartId != inFlightStartId &&
        !(eventStartId != null && eventStartId == pendingStartId)

    /**
     * 命令提前返回（preserve/代次变化/队列拒绝保留等）时的终态：
     * 健康 STARTED 记 started（恢复目标已达成），否则必须写 failed，不能留下 pending 悬挂。
     */
    fun terminalStatusForPreserved(generationStale: Boolean, healthyStarted: Boolean): String = when {
        generationStale -> RestoreHandoffPolicy.failedStatus("stale-generation")
        healthyStarted -> RestoreHandoffPolicy.STATUS_STARTED
        else -> RestoreHandoffPolicy.failedStatus("restore-preserved-without-terminal")
    }

    /** 命令正常返回但没有任何路径写终态时的兜底终态。 */
    fun terminalStatusForEarlyReturn(healthyStarted: Boolean): String =
        if (healthyStarted) {
            RestoreHandoffPolicy.STATUS_STARTED
        } else {
            RestoreHandoffPolicy.failedStatus("restore-early-return")
        }
}
