package com.yuybox.app.sub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundWorkerOutcomePolicyTest {
    @Test fun failedUpdateStillRetriesWhenOldCacheRemainsUsableAndNoReloadIsPending() {
        assertTrue(BackgroundWorkerOutcomePolicy.shouldRetry(operationFailed = true, reloadPending = false, connected = true))
        assertTrue(BackgroundWorkerOutcomePolicy.shouldRetry(operationFailed = true, reloadPending = false, connected = false))
    }

    @Test fun successfulUnchangedDownloadRetriesPendingConnectedReload() {
        assertTrue(BackgroundWorkerOutcomePolicy.shouldRetry(operationFailed = false, reloadPending = true, connected = true))
    }

    @Test fun disconnectedSuccessfulDownloadDoesNotResurrectSessionForPendingReload() {
        assertFalse(BackgroundWorkerOutcomePolicy.shouldRetry(operationFailed = false, reloadPending = true, connected = false))
    }

    @Test fun appliedSuccessfulUpdateFinishesNormally() {
        assertFalse(BackgroundWorkerOutcomePolicy.shouldRetry(operationFailed = false, reloadPending = false, connected = true))
    }
}
