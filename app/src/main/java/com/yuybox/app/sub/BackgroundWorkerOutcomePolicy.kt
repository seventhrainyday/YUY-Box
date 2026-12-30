package com.yuybox.app.sub

/** Keeping valid cached data does not turn a failed update into a successful worker run. */
internal object BackgroundWorkerOutcomePolicy {
    fun shouldRetry(operationFailed: Boolean, reloadPending: Boolean, connected: Boolean): Boolean =
        operationFailed || (reloadPending && connected)
}
