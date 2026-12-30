package com.yuybox.app.engine

/**
 * 省电轮询退避策略（纯 JVM，可单测，不依赖 Android 时钟）：
 * - 基础间隔 = 引擎原本的轮询间隔（Mihomo connections 1s / proxies 2s、Xray stats 1s）；
 * - 无流量增量 / 无状态变化时逐次拉长：[onIdle] 每次加一个基础间隔，封顶 [maxIntervalMs]
 *   （默认 10s；构造时基础间隔已大于 10s 则保持基础间隔，兼容测试里的 60s 长间隔）；
 * - 检测到流量增量、连接/节点状态变化或轮询失败时调用 [onActivity]，立即回到基础间隔；
 * - [onActivity] 可由流量事件线程并发调用（@Synchronized），轮询协程用 [currentIntervalMs] 取当前间隔。
 *
 * 只决定「下一次轮询等多久」，不改变任何遥测事件内容与停止/失败处理流程。
 */
class AdaptivePollPolicy(
    private val baseIntervalMs: Long,
    maxIntervalMs: Long = baseIntervalMs.coerceAtLeast(DEFAULT_MAX_INTERVAL_MS),
    private val stepMs: Long = baseIntervalMs,
) {
    init {
        require(baseIntervalMs > 0L) { "baseIntervalMs must be > 0" }
        require(maxIntervalMs >= baseIntervalMs) { "maxIntervalMs must be >= baseIntervalMs" }
        require(stepMs > 0L) { "stepMs must be > 0" }
    }

    val maxIntervalMs: Long = maxIntervalMs

    @Volatile
    private var intervalMs: Long = baseIntervalMs

    /** 当前下一次轮询应使用的间隔。 */
    val currentIntervalMs: Long
        get() = intervalMs

    /** Screen-off traffic must not reset the actual polling delay to one second. */
    fun intervalForPower(isInteractive: Boolean): Long =
        if (isInteractive) currentIntervalMs else maxIntervalMs

    /** 有流量 / 状态变化 / 轮询失败：立即回到基础间隔，返回恢复后的间隔。 */
    @Synchronized
    fun onActivity(): Long {
        intervalMs = baseIntervalMs
        return intervalMs
    }

    /** 无流量增量、无状态变化：线性拉长间隔，封顶 [maxIntervalMs]，返回拉长后的间隔。 */
    @Synchronized
    fun onIdle(): Long {
        val next = intervalMs + stepMs
        intervalMs = when {
            next < intervalMs -> maxIntervalMs
            next > maxIntervalMs -> maxIntervalMs
            else -> next
        }
        return intervalMs
    }

    /** 新会话/重新启动遥测：回到基础间隔。 */
    @Synchronized
    fun reset() {
        intervalMs = baseIntervalMs
    }

    companion object {
        /** 无流量退避上限：5–10s 区间的上限。 */
        const val DEFAULT_MAX_INTERVAL_MS = 10_000L
    }
}
