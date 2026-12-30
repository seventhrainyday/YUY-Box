package com.yuybox.app.service

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** Periodic traffic work exists only while connected; other status notifications are event driven. */
internal class NotificationRefreshDriver(private val policy: NotificationRefreshPolicy) {
    suspend fun run(
        status: StateFlow<ConnectionStatus>,
        screenWakeups: ReceiveChannel<Unit>,
        onIntervalChanged: (Long) -> Unit = {},
        refresh: () -> Unit,
    ) {
        status.collectLatest { connection ->
            if (connection != ConnectionStatus.STARTED) return@collectLatest
            var lastIntervalMs = -1L
            while (currentCoroutineContext().isActive && status.value == ConnectionStatus.STARTED) {
                val intervalMs = policy.intervalMs()
                if (intervalMs != lastIntervalMs) {
                    lastIntervalMs = intervalMs
                    onIntervalChanged(intervalMs)
                }
                refresh()
                // A screen event ends the wait immediately. The next iteration re-reads power
                // state; collectLatest cancels this wait as soon as STARTED ends.
                withTimeoutOrNull(intervalMs) { screenWakeups.receive() }
            }
        }
    }
}
