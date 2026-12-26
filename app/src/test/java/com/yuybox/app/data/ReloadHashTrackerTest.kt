package com.yuybox.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第 5 项：reload hash 成功后才记录，失败清空可重试。 */
class ReloadHashTrackerTest {
    @Test
    fun skipsOnlyAfterSuccessfulApplyAndAllowsRetryAfterClear() {
        val tracker = ReloadHashTracker()
        assertFalse(tracker.shouldSkip("h1"))
        tracker.markApplied("h1")
        assertTrue(tracker.shouldSkip("h1"))
        assertFalse(tracker.shouldSkip("h2"))
        tracker.clear()
        assertFalse(tracker.shouldSkip("h1"))
        tracker.markApplied("h1")
        assertTrue(tracker.shouldSkip("h1"))
    }
}
