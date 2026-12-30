package com.yuybox.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自动检查失败必须静默（只写日志）；手动检查无论成功、无更新还是失败都要展示结果。
 */
class UpdateCheckPolicyTest {
    @Test
    fun automaticFailureIsSilent() {
        assertFalse(UpdateCheckPolicy.shouldShowFailure(UpdateCheckTrigger.AUTOMATIC))
    }

    @Test
    fun manualFailureIsShown() {
        assertTrue(UpdateCheckPolicy.shouldShowFailure(UpdateCheckTrigger.MANUAL))
    }

    @Test
    fun automaticCheckOnlyShowsAvailableUpdate() {
        assertTrue(UpdateCheckPolicy.shouldShowResult(UpdateCheckTrigger.AUTOMATIC, newer = true))
        assertFalse(UpdateCheckPolicy.shouldShowResult(UpdateCheckTrigger.AUTOMATIC, newer = false))
    }

    @Test
    fun manualCheckAlwaysShowsResult() {
        assertTrue(UpdateCheckPolicy.shouldShowResult(UpdateCheckTrigger.MANUAL, newer = true))
        assertTrue(UpdateCheckPolicy.shouldShowResult(UpdateCheckTrigger.MANUAL, newer = false))
    }

    @Test fun tappingDuringStartupShowsTheSameChecksOutcomeWithoutRefetching() = runBlocking {
        val checks = UpdateCheckRequests()
        val current = UpdateInfo("1.0.18", "1.0.18", newer = false, releaseUrl = "", notes = "")
        for (failure in listOf(false, true)) {
            val resume = CompletableDeferred<Unit>()
            val request = async(start = CoroutineStart.UNDISPATCHED) {
                checks.run(manual = false) {
                    resume.await()
                    if (failure) throw UpdateCheckException("Unavailable")
                    current
                }
            }
            for (manual in listOf(true, true, false)) {
                assertNull(checks.run(manual) { throw AssertionError("Duplicate request") })
            }
            resume.complete(Unit)
            val (trigger, result) = checkNotNull(request.await())
            assertEquals(UpdateCheckTrigger.MANUAL, trigger)
            if (failure) {
                assertTrue(result.exceptionOrNull() is UpdateCheckException)
                assertTrue(UpdateCheckPolicy.shouldShowFailure(trigger))
            } else {
                assertEquals(current, result.getOrThrow())
                assertTrue(UpdateCheckPolicy.shouldShowResult(trigger, result.getOrThrow().newer))
            }
        }
        assertEquals(UpdateCheckTrigger.AUTOMATIC, checks.run(manual = false) { current }?.first)
    }

    @Test fun cancellationReleasesTheCheckAndUnknownErrorsNeverEchoPrivateDetails() = runBlocking {
        val checks = UpdateCheckRequests()
        val cancelled = CancellationException()
        assertEquals(cancelled, runCatching { checks.run(manual = true) { throw cancelled } }.exceptionOrNull())
        val error = IllegalStateException("private-endpoint")
        val (trigger, result) = checkNotNull(checks.run(manual = true) { throw error })
        assertEquals(UpdateCheckTrigger.MANUAL, trigger)
        assertEquals(error, result.exceptionOrNull())
        assertFalse(UpdateChecker.describeNetworkFailure(error).contains("private-endpoint"))
    }
}
