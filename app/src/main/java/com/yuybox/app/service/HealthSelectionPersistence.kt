package com.yuybox.app.service

import com.yuybox.core.model.GroupType
import com.yuybox.core.model.ProxyGroup
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Saves the reload default together with the live selection; compensates across Room/DataStore. */
internal class HealthSelectionPersistence(
    private val setDefault: suspend (expected: ProxyGroup, memberId: String?) -> Boolean,
    private val setSelected: suspend (expected: String?, replacement: String?) -> Boolean,
) {
    data class Change(
        val previousSelected: String?,
        val candidateId: String,
        val previousGroup: ProxyGroup?,
    ) {
        val writtenGroup: ProxyGroup? get() = previousGroup?.copy(defaultMemberId = candidateId)
    }

    suspend fun save(previousSelected: String?, candidateId: String, selector: ProxyGroup?): Change {
        require(selector == null || selector.type == GroupType.SELECTOR)
        val change = Change(previousSelected, candidateId, selector)
        var restoreDefault = false
        var restoreSelected = false
        try {
            if (selector != null) {
                // Room can commit before cancellation is delivered to this caller.
                restoreDefault = true
                val saved = setDefault(selector, candidateId)
                restoreDefault = saved
                check(saved) { "选择组已变化，已放弃保存健康切换" }
            }
            restoreSelected = true
            val saved = setSelected(previousSelected, candidateId)
            restoreSelected = saved
            check(saved) { "选中节点已变化，已放弃保存健康切换" }
        } catch (failure: Throwable) {
            // A cancelled edit can have committed. Restore only values still equal to our writes.
            try {
                rollback(change, restoreSelected, restoreDefault)
            } catch (rollbackFailure: Throwable) {
                if (failure is kotlinx.coroutines.CancellationException) {
                    failure.addSuppressed(rollbackFailure)
                    throw failure
                }
                throw IllegalStateException("保存健康切换失败且恢复选中项或组默认成员失败", failure).also {
                    it.addSuppressed(rollbackFailure)
                }
            }
            throw failure
        }
        return change
    }

    suspend fun rollback(
        change: Change,
        restoreSelected: Boolean = true,
        restoreDefault: Boolean = true,
    ) = withContext(NonCancellable) {
        var failure: Throwable? = null
        try {
            if (restoreSelected) setSelected(change.candidateId, change.previousSelected)
        } catch (error: Throwable) {
            failure = error
        }
        try {
            if (restoreDefault) change.writtenGroup?.let { setDefault(it, change.previousGroup?.defaultMemberId) }
        } catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else first.addSuppressed(error)
        }
        failure?.let { throw it }
    }
}
