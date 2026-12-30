package com.yuybox.app.engine.singbox

/** Controls the native stream interval, rather than merely dropping callbacks after native work. */
internal class SingBoxTelemetryPowerPolicy {
    private var appliedIntervalNanos: Long? = null

    fun intervalNanos(interactive: Boolean): Long =
        if (interactive) INTERACTIVE_INTERVAL_NANOS else SCREEN_OFF_INTERVAL_NANOS

    fun connected(intervalNanos: Long) {
        appliedIntervalNanos = intervalNanos
    }

    fun reset() {
        appliedIntervalNanos = null
    }

    /** Failed reconfiguration remains pending; the next power check retries it. */
    suspend fun refresh(
        interactive: Boolean,
        connected: Boolean,
        reconnect: suspend (Long) -> Boolean,
    ) {
        val desired = intervalNanos(interactive)
        if (connected && appliedIntervalNanos == desired) return
        if (reconnect(desired)) appliedIntervalNanos = desired
    }

    companion object {
        const val INTERACTIVE_INTERVAL_NANOS = 500_000_000L
        const val SCREEN_OFF_INTERVAL_NANOS = 10_000_000_000L
        const val POWER_CHECK_INTERVAL_MS = 5_000L
    }
}
