package com.yuybox.app.sub

import com.yuybox.core.model.Subscription
import kotlinx.coroutines.CancellationException

/** The Room transaction is already durable; callers must never describe this as a rollback. */
internal class SubscriptionPostCommitException(
    val committedSubscription: Subscription,
    cause: Exception,
) : Exception("Subscription committed, local follow-up synchronization incomplete", cause)

internal object SubscriptionPostCommit {
    suspend fun run(committedSubscription: Subscription, action: suspend () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw SubscriptionPostCommitException(committedSubscription, failure)
        }
    }
}

/** Durable idempotent effects leave the outbox available after failure or cancellation. */
internal object SubscriptionLocalSyncReplay {
    suspend fun run(
        pending: com.yuybox.core.model.SubscriptionLocalSync,
        migrateSelection: suspend (String, String?) -> Unit,
        migrateTraffic: (com.yuybox.core.model.SubscriptionLocalSync) -> Unit,
        publishReports: (com.yuybox.core.model.SubscriptionLocalSync) -> Unit,
        acknowledge: suspend () -> Unit,
    ) {
        pending.selectedBefore?.let { migrateSelection(it, pending.selectedAfter) }
        migrateTraffic(pending)
        publishReports(pending)
        acknowledge()
    }
}
