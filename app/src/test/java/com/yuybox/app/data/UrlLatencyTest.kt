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
            assertEquals(measured.copy(tcpMs = null, urlMs = null, testedAt = 50_000), failed)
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

    @Test fun tcpOnlySuccessCannotReopenTheFailureWindow() {
        val tcpOnly = measured.copy(urlMs = null, testedAt = 50_789)
        assertFalse(tcpOnly.acceptsLiveDelay(50))
        assertNull(tcpOnly.withUrlSample(45, 50_000, 20))
        val failed = checkNotNull(tcpOnly.withUrlSample(null, 50_000, 20))
        assertNull(failed.tcpMs)
        assertEquals(50_789L, failed.testedAt)
        assertTrue(tcpOnly.acceptsLiveDelay(51))
    }
}
