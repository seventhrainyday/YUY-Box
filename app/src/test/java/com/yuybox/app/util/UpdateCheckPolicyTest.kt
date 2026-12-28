package com.yuybox.app.util

import org.junit.Assert.assertFalse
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
}
