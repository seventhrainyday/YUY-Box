package com.yuybox.app.service

/**
 * 通知刷新节奏策略（纯 JVM，可单测；不依赖 Android 时钟，不持 WakeLock）：
 * - 亮屏（[isInteractive] 为 true）：每 1s 刷新一次速度/流量，保证实时速度显示；
 * - 息屏：降到每 10s 刷新一次（只做低频率慢刷新，不做 1s 级重建通知）；
 * - 状态 / 节点 / 路由模式 / 内核 / 错误变化属于「立即刷新」，与屏幕状态无关：
 *   [shouldRefreshAt] 的 immediateStateChange=true 时无论距上次多久都返回 true，
 *   [nextRefreshAtMs] 直接返回当前时刻；
 * - 亮屏后 [interactive] 代回 true，下一次 [intervalMs] 立刻回到 1s；服务层同时用
 *   ACTION_SCREEN_ON 广播立即唤醒刷新循环（不需要轮询频谱就能恢复实时速度）。
 *
 * [NotificationRefreshDriver] 仅在 STARTED 时使用周期策略；其余状态取消周期等待，
 * 由独立的状态变化收集器立即通知。是否重建通知仍由服务按 foregroundStarted/stopping 决定。
 */
class NotificationRefreshPolicy(
    private val interactive: () -> Boolean,
    private val screenOnIntervalMs: Long = DEFAULT_SCREEN_ON_INTERVAL_MS,
    private val screenOffIntervalMs: Long = DEFAULT_SCREEN_OFF_INTERVAL_MS,
) {
    init {
        require(screenOnIntervalMs > 0L) { "screenOnIntervalMs must be > 0" }
        require(screenOffIntervalMs >= screenOnIntervalMs) { "screenOffIntervalMs must be >= screenOnIntervalMs" }
    }

    fun isInteractive(): Boolean = interactive()

    /** 当前屏幕状态下周期性速度刷新的间隔。 */
    fun intervalMs(): Long = if (interactive()) screenOnIntervalMs else screenOffIntervalMs

    /** 自上次刷新以来是否已到周期；状态类变化立即刷新，与屏幕状态无关。 */
    fun shouldRefreshAt(nowMs: Long, lastRefreshAtMs: Long, immediateStateChange: Boolean = false): Boolean =
        immediateStateChange || nowMs - lastRefreshAtMs >= intervalMs()

    /** 下一次刷新应到期的时刻；状态类变化立即到期。 */
    fun nextRefreshAtMs(nowMs: Long, immediateStateChange: Boolean = false): Long =
        if (immediateStateChange) nowMs else nowMs + intervalMs()

    companion object {
        const val DEFAULT_SCREEN_ON_INTERVAL_MS = 1_000L
        const val DEFAULT_SCREEN_OFF_INTERVAL_MS = 10_000L
    }
}
