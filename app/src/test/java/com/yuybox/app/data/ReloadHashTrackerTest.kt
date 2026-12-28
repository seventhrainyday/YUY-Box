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

    @Test
    fun candidateIsNotAppliedUntilServiceConfirmsAndIsClearedOnFailureOrTimeout() {
        val tracker = ReloadHashTracker()
        // 发送 reload 只记候选：不得据此跳过下一次同配置 reload
        tracker.markCandidate("h2")
        assertTrue(tracker.hasPendingCandidate())
        assertFalse(tracker.shouldSkip("h2"))

        // 发送失败/超时：清候选，不记录 applied
        tracker.clearCandidate()
        assertFalse(tracker.hasPendingCandidate())
        assertFalse(tracker.shouldSkip("h2"))

        // 再次发送，服务确认 applied=h2 后才允许跳过
        tracker.markCandidate("h2")
        tracker.onServiceApplied("h2")
        assertFalse(tracker.hasPendingCandidate())
        assertTrue(tracker.shouldSkip("h2"))

        // 服务确认值与候选不一致（服务回滚旧会话）：候选清掉，applied 以服务回写的为准
        tracker.markCandidate("h3")
        tracker.onServiceApplied("h2")
        assertFalse(tracker.hasPendingCandidate())
        assertTrue(tracker.shouldSkip("h2"))
        assertFalse(tracker.shouldSkip("h3"))

        // 空值/空白视为未确认，不覆盖已应用 hash
        tracker.markCandidate("h4")
        tracker.onServiceApplied("")
        assertTrue(tracker.hasPendingCandidate())
        assertTrue(tracker.shouldSkip("h2"))

        // 失败清空后允许重试同一配置
        tracker.clear()
        assertFalse(tracker.shouldSkip("h2"))
        assertFalse(tracker.hasPendingCandidate())
    }
}
