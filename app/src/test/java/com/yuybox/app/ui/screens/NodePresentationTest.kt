package com.yuybox.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NodePresentationTest {
    @Test fun absentOrFailedProbesNeverProduceOnlineLatency() {
        assertNull(measuredNodeLatency(null, null, null))
        assertNull(measuredNodeLatency(-1, 0, -2))
    }

    @Test fun measuredLatencyPrefersLiveThenApplicationThenTcp() {
        assertEquals(38, measuredNodeLatency(38, 42, 50))
        assertEquals(42, measuredNodeLatency(-1, 42, 50))
        assertEquals(50, measuredNodeLatency(null, -1, 50))
    }

    @Test fun flagsComeFromImportedNameAndUnknownLocationsStayUnknown() {
        assertEquals("🇭🇰", explicitNodeFlag("Premium 🇭🇰 HK node"))
        assertEquals("◎", explicitNodeFlag("unlocated.example"))
        assertEquals("◎", explicitNodeFlag("🇭"))
    }

    @Test fun missingExpiryIsUnknownAndPartialDaysRoundUp() {
        assertNull(subscriptionRemainingDays(null, 1_000))
        assertNull(subscriptionRemainingDays(0, 1_000))
        assertEquals(0L, subscriptionRemainingDays(1, 2_000))
        assertEquals(1L, subscriptionRemainingDays(2, 1_000))
        assertEquals(2L, subscriptionRemainingDays(86_402, 1_000))
    }
}
