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

        /** 停引擎/关 TUN/重置会话状态（对应服务 cleanupSession）：返回引擎是否确认停止。 */
        suspend fun cleanupEngineAndSession(): Boolean
        fun commitStopped()
        fun commitEngineStopFailed()
        fun stopForeground()

        /** GuardVpnService.stop（不重写 user-stop marker）+ 实测 blocking/alive。 */
        suspend fun stopGuard(): GuardStopEvidence
        fun commitGuardStillBlocking(evidence: GuardStopEvidence)

        fun stopSelf(stopStartId: Int?)

        /** stale 停止的有限清理：只清旧代次 pending reload；用户停止时仍确认守卫消失。 */
        suspend fun cleanupStale(stopGeneration: Long, effectiveUserStop: Boolean)
        fun log(level: Int, message: String)
    }

    suspend fun run(
        stopGeneration: Long? = null,
        userStop: Boolean = false,
        stopSelf: Boolean = true,
        stopStartId: Int? = null,
    ): Boolean {
        if (effects.isStopping() && !stopSelf) return false
        // 22：停止先递增 session generation（ACTION_STOP/onRevoke 已同步推进并传入的沿用其值）。
        val token = stopGeneration ?: generation.next().also { effects.persistGeneration(it) }
        if (StopRequestPolicy.decide(token, generation.current()) == StopRequestPolicy.Decision.STALE_IGNORE) {
            effects.cleanupStale(
                token,
                StopIntentPolicy.effectiveUserStop(userStop, effects.hasUserStopMarker()),
            )
            return false
        }
        effects.setStopInProgress(true)
        effects.setStopping(true)
        effects.beginStop()
        // 1.0.16 第九轮追加审计：cleanupSession/engine.stop 必须有界——生产侧在工作线程内
        // 有界 join（非协作 native stop 不会占满 sessionMutex），这里再加一层协程级兜底超时；
        // 超时/异常一律按「引擎未确认停止」处理（commitEngineStopFailed，绝不写 STOPPED）。
        val cleanupOutcome = try {
            withTimeoutOrNull(EngineStopBoundPolicy.STOPFLOW_CLEANUP_TIMEOUT_MS) {
                effects.cleanupEngineAndSession()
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
        if (engineStopOk) {
            effects.commitStopped()
        } else {
            // 引擎 stop 异常/未能确认：绝不能写成 STOPPED（引擎在跑而 UI 显示已停止 = 假状态）。
            effects.commitEngineStopFailed()
        }
        effects.stopForeground()
        // 26 + 第四轮：只有用户停止才允许停守卫；并发停止任一携带用户意图都算（marker 仍在也算）。
        val effectiveUserStop = StopIntentPolicy.effectiveUserStop(userStop, effects.hasUserStopMarker())
        var guardConfirmed = true
        if (effectiveUserStop) {
            val evidence = effects.stopGuard()
            val stillPresent = GuardRestorePolicy.userStopUiOutcome(evidence.blocking, evidence.alive) ==
                GuardRestorePolicy.UserStopUiOutcome.GUARD_STILL_PRESENT
            guardConfirmed = evidence.stopConfirmed && !stillPresent
            if (!evidence.stopConfirmed || stillPresent) {
                effects.commitGuardStillBlocking(evidence)
            }
        }
        // 1.0.16 第九轮追加审计：引擎停失败/守卫确认失败必须保留可重试收尾入口（不静默丢弃失败）。
        if (StopFlowRetryPolicy.retryRequired(engineStopOk, guardConfirmed)) {
            effects.log(
                ServiceState.LEVEL_WARN,
                StopFlowRetryPolicy.retryMessage(engineStopOk, guardConfirmed),
            )
        }
        // 只清自己代次的 stop 标记：期间若有更新停止/启动推进了 generation，保留 stopInProgress 给新请求。
        if (StopIntentPolicy.clearsStopInProgress(token, generation.current())) {
            effects.setStopInProgress(false)
        }
        if (stopSelf) effects.stopSelf(stopStartId)
        effects.log(
            ServiceState.LEVEL_INFO,
            "stop finished: generation=$token userStop=$userStop effectiveUserStop=$effectiveUserStop " +
                "engineStopOk=$engineStopOk stopStartId=$stopStartId",
        )
        return true
    }
}
