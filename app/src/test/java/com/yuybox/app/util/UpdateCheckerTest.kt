package com.yuybox.app.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 更新检查的版本比较必须严格单调：只有远端版本 > 当前版本才提示，
 * 任何更旧的版本、相同版本、预发布标签或非法标签都不能触发更新提示。
 */
class UpdateCheckerTest {
    @Test
    fun newerVersionIsAccepted() {
        assertTrue(UpdateChecker.isStrictlyNewer("v1.0.1", "1.0.0"))
        assertTrue(UpdateChecker.isStrictlyNewer("1.1.0", "1.0.9"))
        assertTrue(UpdateChecker.isStrictlyNewer("2.0.0", "1.99.99"))
        assertTrue(UpdateChecker.isStrictlyNewer("v1.2.10", "1.2.9"))
    }

    @Test
    fun equalOrOlderVersionIsNeverOffered() {
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("v1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("0.9.9", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.0", "1.0.1"))
        assertFalse(UpdateChecker.isStrictlyNewer("v0.1.0", "1.0.0"))
    }

    @Test
    fun prereleaseOrGarbageTagsDoNotTriggerUpgrade() {
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.1-beta.1", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("nightly", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("v", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("1.2.3.4", "1.0.0"))
    }

    @Test
    fun currentVersionWithDebugSuffixIsParsedAsBaseVersion() {
        // debug 构建的 versionName 形如 1.0.0-debug：只比较数字部分，不因后缀触发更新
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.0", "1.0.0-debug"))
        assertTrue(UpdateChecker.isStrictlyNewer("1.0.2", "1.0.1-debug"))
    }
}
