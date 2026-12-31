package com.yuybox.app.service

import com.yuybox.core.model.ProxyGroup
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Compensates Room, DataStore and encrypted active files unless the candidate is confirmed running. */
internal class HealthReloadTransaction(
    private val selection: HealthSelectionPersistence,
    private val active: ActiveSessionStore,
) {
    suspend fun <T> run(
        previousSelected: String?,
        candidateId: String,
        selector: ProxyGroup?,
        previousActive: ActiveLoadResult.Ready,
        publish: () -> Unit,
        reload: suspend (ActiveLoadResult.Ready) -> T,
        applied: (T) -> Boolean,
    ): T {
        val change = selection.save(previousSelected, candidateId, selector)
        var publication: ActiveSessionStore.Publication? = null
        var committed = false
        var failure: Throwable? = null
        try {
            val published = active.publishRollbackable(previousActive, publish)
            publication = published
            val result = reload(published.published)
            committed = applied(result)
            return result
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            if (!committed) {
                val rollbackFailure = withContext(NonCancellable) {
                    var first: Throwable? = null
                    try {
                        publication?.let(active::rollback)
                    } catch (error: Throwable) {
                        first = error
                    }
                    try {
                        selection.rollback(change)
                    } catch (error: Throwable) {
                        val previous = first
                        if (previous == null) first = error else previous.addSuppressed(error)
                    }
                    first
                }
                if (rollbackFailure != null) {
                    val original = failure
                    if (original is kotlinx.coroutines.CancellationException) original.addSuppressed(rollbackFailure)
                    else throw IllegalStateException(
                        "健康切换未生效且恢复活动配置或选中项失败", original ?: rollbackFailure,
                    ).also { if (original != null) it.addSuppressed(rollbackFailure) }
                }
            }
        }
    }
}
