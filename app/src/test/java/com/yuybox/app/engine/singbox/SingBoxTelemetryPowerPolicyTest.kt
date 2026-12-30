package com.yuybox.app.engine.singbox

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SingBoxTelemetryPowerPolicyTest {
    @Test
    fun powerTransitionsReconfigureNativeIntervalOnceEach() = runBlocking {
        val policy = SingBoxTelemetryPowerPolicy()
        val applied = mutableListOf<Long>()
        suspend fun refresh(interactive: Boolean) = policy.refresh(interactive, connected = true) {
            applied += it
            true
        }
        refresh(true)
        refresh(true)
        refresh(false)
        refresh(false)
        refresh(true)
        assertEquals(listOf(500_000_000L, 10_000_000_000L, 500_000_000L), applied)
    }

    @Test
    fun failedScreenOffReconfigurationRetriesWithoutClaimingApplied() = runBlocking {
        val policy = SingBoxTelemetryPowerPolicy()
        policy.connected(500_000_000L)
        var attempts = 0
        repeat(3) {
            policy.refresh(interactive = false, connected = true) {
                assertEquals(10_000_000_000L, it)
                ++attempts >= 2
            }
        }
        assertEquals(2, attempts)
    }

    @Test
    fun disconnectedStreamRetriesEvenWhenPowerDidNotChange() = runBlocking {
        val policy = SingBoxTelemetryPowerPolicy()
        policy.connected(10_000_000_000L)
        var attempts = 0
        policy.refresh(interactive = false, connected = false) { ++attempts; true }
        assertEquals(1, attempts)
    }

    @Test
    fun newSessionDoesNotReusePreviousAppliedInterval() = runBlocking {
        val policy = SingBoxTelemetryPowerPolicy()
        policy.connected(10_000_000_000L)
        policy.reset()
        var interval = 0L
        policy.refresh(interactive = false, connected = true) { interval = it; true }
        assertEquals(10_000_000_000L, interval)
    }
}
