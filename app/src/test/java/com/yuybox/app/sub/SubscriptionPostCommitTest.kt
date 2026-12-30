package com.yuybox.app.sub

import com.yuybox.core.model.Subscription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionPostCommitTest {
    private val committed = Subscription(id = "s1", name = "test", url = "https://example.com/sub", lastUpdatedAt = 123L)

    @Test fun followUpFailureRetainsCommittedMetadataAndCause() = runBlocking {
        val failure = java.io.IOException("disk unavailable")
        val result = runCatching { SubscriptionPostCommit.run(committed) { throw failure } }.exceptionOrNull()
        assertTrue(result is SubscriptionPostCommitException)
        assertEquals(committed, (result as SubscriptionPostCommitException).committedSubscription)
        assertSame(failure, result.cause)
    }

    @Test fun cancellationRetainsCoroutineSemantics() = runBlocking {
        val cancellation = CancellationException("stopped")
        val result = runCatching { SubscriptionPostCommit.run(committed) { throw cancellation } }.exceptionOrNull()
        assertSame(cancellation, result)
    }
}
