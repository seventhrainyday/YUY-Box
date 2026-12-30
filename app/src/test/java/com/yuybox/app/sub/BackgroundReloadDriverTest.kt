package com.yuybox.app.sub

import java.nio.file.Files
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class BackgroundReloadDriverTest {
    @Test fun dispatchWithoutAcknowledgementNeverReportsAppliedAndRetriesWithinBound() = runBlocking {
        var dispatched = 0
        val result = BackgroundReloadDriver(attempts = 2, pollsPerAttempt = 3, pause = {}).run(
            isCurrent = { true }, isApplied = { false }, dispatch = { dispatched++ })
        assertEquals(BackgroundReloadDriver.Result.FAILED, result)
        assertEquals(2, dispatched)
    }

    @Test fun failedDispatchCanRetryAndOnlyMatchingAppliedStateReportsSuccess() = runBlocking {
        var dispatched = 0
        var applied = false
        val result = BackgroundReloadDriver(attempts = 2, pollsPerAttempt = 3, pause = { applied = dispatched == 2 }).run(
            isCurrent = { true }, isApplied = { applied }, dispatch = {
                dispatched++
                if (dispatched == 1) throw IOException("dispatch rejected")
            })
        assertEquals(BackgroundReloadDriver.Result.APPLIED, result)
        assertEquals(2, dispatched)
    }

    @Test fun userStopOrNewerSettingsCancelsQueuedRetry() = runBlocking {
        var current = true
        var dispatched = 0
        val result = BackgroundReloadDriver(pollsPerAttempt = 3, pause = { current = false }).run(
            isCurrent = { current }, isApplied = { false }, dispatch = { dispatched++ })
        assertEquals(BackgroundReloadDriver.Result.CANCELLED, result)
        assertEquals(1, dispatched)
    }

    @Test fun coroutineCancellationIsNeverRetried() = runBlocking {
        var dispatched = 0
        val failure = runCatching {
            BackgroundReloadDriver(pause = {}).run(isCurrent = { true }, isApplied = { false }, dispatch = {
                dispatched++
                throw CancellationException("cancelled")
            })
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(1, dispatched)
    }

    @Test fun rapidStopStartWithSameSettingsCancelsPreviousGenerationBeforeRetry() = runBlocking {
        val expectedGeneration = 5L
        var currentGeneration = expectedGeneration
        var dispatched = 0
        val result = BackgroundReloadDriver(pollsPerAttempt = 2, pause = { currentGeneration++ }).run(
            isCurrent = { BackgroundReloadOwnershipPolicy.isCurrent(expectedGeneration, currentGeneration, userStopped = false) },
            isApplied = { false },
            dispatch = { dispatched++ },
        )
        assertEquals(BackgroundReloadDriver.Result.CANCELLED, result)
        assertEquals(1, dispatched)
    }

    @Test fun generationChangeDuringLastPollCannotAcknowledgeOrClearOldPendingRequest() = runBlocking {
        var generation = 5L
        var applied = false
        val result = BackgroundReloadDriver(attempts = 1, pollsPerAttempt = 1, pause = { generation++; applied = true }).run(
            isCurrent = { BackgroundReloadOwnershipPolicy.isCurrent(5L, generation, userStopped = false) },
            isApplied = { applied }, dispatch = {},
        )
        assertEquals(BackgroundReloadDriver.Result.CANCELLED, result)
    }

    @Test fun pendingStateSurvivesNewStoreAndClearsOnlyAfterConfirmation() {
        val root = Files.createTempDirectory("reload-pending").toFile()
        try {
            val store = PendingBackgroundReload(root)
            assertFalse(store.exists())
            store.mark()
            assertTrue(PendingBackgroundReload(root).exists())
            store.clear()
            assertFalse(PendingBackgroundReload(root).exists())
        } finally { root.deleteRecursively() }
    }
}
