package com.yuybox.app.ui.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionRefreshGateTest {
    @Test fun duplicateRefreshIsDroppedAndConnectionStateIsPreserved() = runBlocking {
        val ui = MutableStateFlow(UiState())
        var calls = 0
        ui.runSubscriptionRefresh {
            calls++
            assertTrue(ui.value.refreshingSubscriptions)
            ui.runSubscriptionRefresh { calls++ }
            ui.value = ui.value.copy(busy = true)
        }
        ui.runSubscriptionRefresh { calls++ }
        assertEquals(1, calls)
        assertTrue(ui.value.busy)
        assertFalse(ui.value.refreshingSubscriptions)
    }

    @Test fun cancellationAndFailureReleaseTheButtonsForRetry() = runBlocking {
        val ui = MutableStateFlow(UiState())
        for (cause in listOf(CancellationException(), IllegalStateException())) {
            val failure = runCatching { ui.runSubscriptionRefresh { throw cause } }.exceptionOrNull()
            assertEquals(cause, failure)
            assertFalse(ui.value.refreshingSubscriptions)
        }
        var retried = false
        ui.runSubscriptionRefresh { retried = true }
        assertTrue(retried)
    }
}
