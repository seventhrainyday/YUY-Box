package com.yuybox.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlLatencyTest {
    private val measured = LatencyRecord("node", tcpMs = 21, urlMs = 45, testedAt = 49_000, history = listOf(21, 45))

    @Test fun failureClearsBothReadingsAndRejectsEarlierAndSameSecondSuccesses() {
        for (failure in listOf(null, 0, -1)) {
            val failed = checkNotNull(measured.withUrlSample(failure, 50_000, 20))
            assertEquals(measured.copy(tcpMs = null, urlMs = null, testedAt = 50_000, failedAt = 50_000), failed)
            assertFalse(failed.acceptsLiveDelay(50))
            assertNull(failed.withUrlSample(45, 49_999, 20))
            assertNull(failed.withUrlSample(45, 50_999, 20))
            assertTrue(failed.acceptsLiveDelay(51))
            assertEquals(
                failed.copy(urlMs = 53, testedAt = 51_000, history = listOf(45, 53)),
                failed.withUrlSample(53, 51_000, 2),
            )
        }
    }

    @Test fun sameSecondFailureAlsoWinsWhenThePositiveUrlArrivesFirst() {
        val first = checkNotNull(measured.withUrlSample(55, 50_000, 20))
        assertEquals(21, first.tcpMs)
        assertNull(first.withUrlSample(null, 49_999, 20))
        val failed = checkNotNull(first.withUrlSample(null, 50_000, 20))
        assertNull(failed.tcpMs)
        assertNull(failed.urlMs)
        assertEquals(listOf(21, 45, 55), failed.history)
        assertNull(failed.withUrlSample(55, 50_000, 20))
    }

    @Test fun tcpSuccessAcceptsUrlInTheSameSecondUnlessAFailureWasRecorded() {
        val tcpOnly = measured.copy(urlMs = null, testedAt = 50_789)
        assertFalse(tcpOnly.acceptsLiveDelay(49))
        assertTrue(tcpOnly.acceptsLiveDelay(50))
        val both = checkNotNull(tcpOnly.withUrlSample(35, 50_000, 20))
        assertEquals(21, both.tcpMs)
        assertEquals(35, both.urlMs)
        assertEquals(listOf(21, 45, 35), both.history)
        assertEquals(50_789L, both.testedAt)
        assertEquals(0L, both.failedAt)
        val failed = checkNotNull(tcpOnly.withUrlSample(null, 50_000, 20))
        assertNull(failed.tcpMs)
        assertEquals(50_789L, failed.testedAt)
        assertEquals(50_000L, failed.failedAt)
        val retried = failed.copy(tcpMs = 20, testedAt = 50_900)
        assertFalse(retried.acceptsLiveDelay(50))
        assertNull(retried.withUrlSample(35, 50_999, 20))
        assertTrue(retried.acceptsLiveDelay(51))
        assertTrue(retried.copy(testedAt = 51_321).acceptsLiveDelay(51))
    }
}
