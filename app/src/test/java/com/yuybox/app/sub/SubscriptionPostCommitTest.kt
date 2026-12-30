package com.yuybox.app.sub

import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionLocalSync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionPostCommitTest {
    @Test fun oldSubscriptionPayloadDefaultsToNoOutboxAndNewPayloadRoundTrips() {
        val json = com.yuybox.core.model.AppJson
        val old = json.decodeFromString(Subscription.serializer(),
            """{"id":"s1","name":"legacy","url":"https://example.com/sub"}""")
        assertEquals(null, old.pendingLocalSync)
        val pending = old.copy(pendingLocalSync = SubscriptionLocalSync(
            "operation", "old", null, mapOf("a" to "b"), setOf("old"), listOf("review"), "original warning",
        ))
        assertEquals(pending, json.decodeFromString(Subscription.serializer(), json.encodeToString(Subscription.serializer(), pending)))
    }

    @Test fun persistedOutboxReplaysAfterPartialFailureAndPreservesConcurrentSelection() = runBlocking {
        val pending = SubscriptionLocalSync("op", "old", "new", mapOf("old" to "new"))
        val persisted = com.yuybox.core.model.AppJson.encodeToString(SubscriptionLocalSync.serializer(), pending)
        var selected = "old"
        var acknowledged = false
        var failTraffic = true
        var published = 0
        suspend fun replay(sync: SubscriptionLocalSync) = SubscriptionLocalSyncReplay.run(sync,
            migrateSelection = { before, after -> if (selected == before) selected = after.orEmpty() },
            migrateTraffic = { if (failTraffic) throw java.io.IOException("storage unavailable") },
            publishReports = { published++ }, acknowledge = { acknowledged = true })
        assertTrue(runCatching { replay(pending) }.isFailure)
        assertEquals("new", selected)
        assertTrue(!acknowledged)
        assertEquals(0, published)
        selected = "manual-selection"
        failTraffic = false
        replay(com.yuybox.core.model.AppJson.decodeFromString(SubscriptionLocalSync.serializer(), persisted))
        assertEquals("manual-selection", selected)
        assertTrue(acknowledged)
        assertEquals(1, published)
    }

    @Test fun cancellationLeavesOutboxUnacknowledged() = runBlocking {
        val cancelled = CancellationException("worker stopped")
        var acknowledged = false
        val result = runCatching {
            SubscriptionLocalSyncReplay.run(SubscriptionLocalSync("op", "old", null),
                migrateSelection = { _, _ -> throw cancelled }, migrateTraffic = {}, publishReports = {},
                acknowledge = { acknowledged = true })
        }.exceptionOrNull()
        assertSame(cancelled, result)
        assertTrue(!acknowledged)
    }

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
