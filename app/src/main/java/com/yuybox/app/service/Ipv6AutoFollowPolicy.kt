package com.yuybox.app.service

import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.effectiveIpv6

/**
 * IPv6 AUTO 网络能力跟随策略（纯 JVM，可单测；不依赖 Android，时钟可注入）。
 *
 * 目标：`IPv6Mode.AUTO` 会话在底层非 VPN 网络全局 IPv6 能力变化时自动重载会话，
 * 不需要用户手动断开重连；其他模式一律不自动重建。
 *
 * 规则：
 * - 只有 configuredMode == AUTO 才跟随；ENABLED / DISABLED / PROXY_ONLY 返回 [Decision.None]。
 * - 当前会话 effectiveMode 必须是已解析的 ENABLED/DISABLED；未知（旧 meta / 未解析）不跟随，
 *   避免把「不知道旧会话用的什么模式」误判成能力变化。
 * - 新能力解析出的目标模式与当前会话生效模式相同 -> 不触发（无 IPv6 能力变化不重复 reload）。
 * - 目标在 [debounceMs] 窗口内反复变化 -> 重置计时；同一目标重复回调只等待一次稳定窗口，
 *   稳定后只产出一次 [Decision.Reload]（避免同一网络回调风暴触发多次重载）。
 * - 已派发过同一 (from -> to) 的重载（无论成功/失败）后，能力未变不再触发；
 *   重载成功后 active meta 的 effectiveMode 变为 to，由自身幂等；失败后旧会话继续运行，
 *   只有网络能力再次回到旧模式或变成新模式（真实变化）后才允许下一次触发。
 */
class Ipv6AutoFollowPolicy(
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    init {
        require(debounceMs > 0L) { "debounceMs must be > 0" }
    }

    /**
     * 一次评估的输入：当前配置的 IPv6 模式（用户设置或 active meta 固化的 configured 模式）、
     * 当前会话实际生效的 IPv6 模式（active meta 固化的 effective 模式）、最新底层网络全局 IPv6 能力。
     */
    data class State(
        val configuredMode: Ipv6Mode,
        val effectiveMode: Ipv6Mode?,
        val ipv6Available: Boolean,
    )

    sealed interface Decision {
        /** 无需自动跟随：非 AUTO / 无能力变化 / 同一变化已尝试 / 生效模式未知。 */
        data object None : Decision

        /** 观察到能力变化，去抖窗口未结束；[waitMs] 后再评估。 */
        data class Wait(val target: Ipv6Mode, val waitMs: Long) : Decision

        /** 去抖完成，网络能力确实变化：应以 [to] 重建/重载当前会话。 */
        data class Reload(val from: Ipv6Mode, val to: Ipv6Mode) : Decision
    }

    private var pendingFrom: Ipv6Mode? = null
    private var pendingTarget: Ipv6Mode? = null
    private var pendingSinceMs: Long = 0L
    private var attemptedFrom: Ipv6Mode? = null
    private var attemptedTarget: Ipv6Mode? = null

    @Synchronized
    fun evaluate(state: State): Decision {
        if (state.configuredMode != Ipv6Mode.AUTO) {
            reset()
            return Decision.None
        }
        val from = state.effectiveMode?.takeIf { it.isResolved() }
            ?: run {
                // 旧会话未记录生效模式：不猜测、不触发；保留 attempted 状态避免恢复瞬间重复触发。
                clearPending()
                return Decision.None
            }
        val target = Ipv6Mode.AUTO.effectiveIpv6(state.ipv6Available)
        if (target == from) {
            // 能力与当前会话生效模式一致（含「上次失败后网络又回到旧能力」）：清空跟随状态。
            reset()
            return Decision.None
        }
        if (attemptedFrom == from && attemptedTarget == target) {
            // 同一 (from -> to) 已派发过一次重载（成功或失败）：能力未再变化前不重复 reload。
            clearPending()
            return Decision.None
        }
        if (pendingFrom != from || pendingTarget != target) {
            pendingFrom = from
            pendingTarget = target
            pendingSinceMs = nowMs()
            return Decision.Wait(target = target, waitMs = debounceMs)
        }
        val elapsed = nowMs() - pendingSinceMs
        if (elapsed < debounceMs) {
            return Decision.Wait(target = target, waitMs = debounceMs - elapsed)
        }
        clearPending()
        attemptedFrom = from
        attemptedTarget = target
        return Decision.Reload(from = from, to = target)
    }

    /** 重载成功：会话 effective 已切到目标，清除派发标记；后续由 active meta 生效模式自行幂等。 */
    @Synchronized
    fun onReloadSucceeded() {
        reset()
    }

    /** 重载失败：保留 attempted 标记（同一能力不重复触发），旧会话继续运行。 */
    @Synchronized
    fun onReloadFailed() {
        clearPending()
    }

    /** 清空所有跟随状态（服务销毁/模式切换/能力回溯时调用）。 */
    @Synchronized
    fun reset() {
        clearPending()
        attemptedFrom = null
        attemptedTarget = null
    }

    private fun clearPending() {
        pendingFrom = null
        pendingTarget = null
        pendingSinceMs = 0L
    }

    private fun Ipv6Mode.isResolved(): Boolean = this == Ipv6Mode.ENABLED || this == Ipv6Mode.DISABLED

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 1_500L
    }
}
