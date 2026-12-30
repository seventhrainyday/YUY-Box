package com.yuybox.app.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationRefreshDriverTest {
    @Test fun disconnectedStatesSuspendWithoutPollingPowerOrTraffic() = runTest {
        val status = MutableStateFlow(ConnectionStatus.STOPPED)
        val wakeups = Channel<Unit>(Channel.CONFLATED)
        var powerReads = 0
        var refreshes = 0
        val driver = NotificationRefreshDriver(NotificationRefreshPolicy({ powerReads++; true }))
        backgroundScope.launch { driver.run(status, wakeups) { refreshes++ } }
        for (state in ConnectionStatus.entries.filter { it != ConnectionStatus.STARTED }) {
            status.value = state
            runCurrent()
            wakeups.trySend(Unit)
            advanceTimeBy(60_000)
            runCurrent()
        }
        assertEquals(0, refreshes)
        assertEquals(0, powerReads)
    }

    @Test fun failureCancelsConnectedTimerAndReconnectRestartsImmediately() = runTest {
        val status = MutableStateFlow(ConnectionStatus.STARTED)
        val wakeups = Channel<Unit>(Channel.CONFLATED)
        var refreshes = 0
        val driver = NotificationRefreshDriver(NotificationRefreshPolicy({ true }))
        backgroundScope.launch { driver.run(status, wakeups) { refreshes++ } }
        runCurrent()
        assertEquals(1, refreshes)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, refreshes)
        status.value = ConnectionStatus.FAILED
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, refreshes)
        status.value = ConnectionStatus.STARTED
        runCurrent()
        assertEquals(3, refreshes)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(4, refreshes)
    }

    @Test fun screenWakeupInterruptsStandbyWaitAndRestoresScreenOnCadence() = runTest {
        val status = MutableStateFlow(ConnectionStatus.STARTED)
        val wakeups = Channel<Unit>(Channel.CONFLATED)
        var interactive = false
        var refreshes = 0
        val intervals = mutableListOf<Long>()
        val driver = NotificationRefreshDriver(NotificationRefreshPolicy({ interactive }))
        backgroundScope.launch { driver.run(status, wakeups, { intervals += it }) { refreshes++ } }
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(1, refreshes)
        interactive = true
        wakeups.trySend(Unit)
        runCurrent()
        assertEquals(2, refreshes)
        assertEquals(listOf(10_000L, 1_000L), intervals)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, refreshes)
    }

    @Test fun screenWakeupWhileFailedIsRetainedUntilConnectionResumes() = runTest {
        val status = MutableStateFlow(ConnectionStatus.FAILED)
        val wakeups = Channel<Unit>(Channel.CONFLATED)
        var interactive = false
        var refreshes = 0
        val intervals = mutableListOf<Long>()
        val driver = NotificationRefreshDriver(NotificationRefreshPolicy({ interactive }))
        backgroundScope.launch { driver.run(status, wakeups, { intervals += it }) { refreshes++ } }
        runCurrent()
        interactive = true
        wakeups.trySend(Unit)
        runCurrent()
        assertEquals(0, refreshes)
        status.value = ConnectionStatus.STARTED
        runCurrent()
        assertEquals(listOf(1_000L), intervals)
        // One initial refresh and one retained wakeup; neither requires a timer tick.
        assertEquals(2, refreshes)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, refreshes)
    }
}
