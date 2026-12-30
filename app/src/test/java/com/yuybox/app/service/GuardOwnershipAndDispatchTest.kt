package com.yuybox.app.service

import org.junit.Assert.*
import org.junit.Test

class GuardOwnershipAndDispatchTest {
    @Test fun lostOwnershipAfterStartCannotConfirmTakeover() {
        val gate = GuardTakeoverGate(Any(), { 4L }, { 1L },
            newOwnershipToken = { "owner" }, confirmGuardOwnership = { false })
        assertEquals(GuardTakeoverGate.Outcome.NOT_CONFIRMED, gate.takeover(4, 1,
            startGuard = { true }, rollbackGuard = { GuardTakeoverRollbackResult.FAILED }))
    }

    @Test fun revokeExemptionRequiresCurrentTokenGenerationAndAcceptedSession() {
        val attempts = GuardTakeoverAttempts()
        attempts.begin("owned", 4, 10)
        assertNotNull(attempts.ownedAttempt("owned", 4, 10))
        assertNull(attempts.ownedAttempt("foreign", 4, 10))
        assertNull(attempts.ownedAttempt(null, 4, 10))
        assertNull(attempts.ownedAttempt("owned", 5, 10))
        assertNull(attempts.ownedAttempt("owned", 4, 11))
        attempts.finish("owned")
        assertFalse(attempts.ownedAttempt("owned", 4, 10)!!.inProgress)
    }

    @Test fun overlappingTakeoversNeverClearEachOthersInProgressFlag() {
        val attempts = GuardTakeoverAttempts()
        attempts.begin("one", 4, 10)
        attempts.begin("two", 4, 10)
        attempts.finish("one")
        assertTrue(attempts.ownedAttempt("two", 4, 10)!!.inProgress)
        attempts.begin("new-session", 4, 11)
        attempts.finish("two")
        assertTrue(attempts.ownedAttempt("new-session", 4, 11)!!.inProgress)
        assertNull(attempts.ownedAttempt("two", 4, 11))
    }

    @Test fun replacementTunRequiresNewDescriptorIdentity() {
        val oldTun = Any()
        assertFalse(GuardTakeoverPolicy.replacementTunConfirmed(oldTun, oldTun))
        assertFalse(GuardTakeoverPolicy.replacementTunConfirmed(oldTun, null))
        assertTrue(GuardTakeoverPolicy.replacementTunConfirmed(oldTun, Any()))
        assertFalse(GuardTakeoverOwnershipPolicy.canStopRevokedGuard("owner", "owner", listOf("owner"), false))
        assertTrue(GuardTakeoverOwnershipPolicy.canStopRevokedGuard("owner", "owner", listOf("owner"), false, true))
        assertFalse(GuardTakeoverOwnershipPolicy.canStopRevokedGuard("owner", "foreign", listOf("owner"), false, true))
        assertFalse(GuardTakeoverOwnershipPolicy.ownsGuard("", ""))
    }

    @Test fun gateReportsKeptBlockingWithoutRetryingOrClaimingRollback() {
        var sequence = 1L
        var rollbackCalls = 0
        val attempts = GuardTakeoverAttempts()
        val gate = GuardTakeoverGate(Any(), { 4L }, { sequence }, { "owner" },
            { token, generation, seq -> attempts.begin(token, generation, seq) },
            { attempts.finish(it) })
        val result = gate.takeover(4, 1, startGuard = {
            assertTrue(attempts.ownedAttempt(it, 4, 1)!!.inProgress)
            sequence++
            true
        }, rollbackGuard = {
            rollbackCalls++
            GuardTakeoverRollbackResult.KEPT_BLOCKING
        })
        assertEquals(GuardTakeoverGate.Outcome.KEPT_BLOCKING, result)
        assertEquals(1, rollbackCalls)
        assertFalse(attempts.ownedAttempt("owner", 4, 1)!!.inProgress)
    }

    @Test fun failedDispatchRetainsRequestAndRetriesBeforeSuccess() {
        val retries = ArrayDeque<() -> Unit>()
        val delays = mutableListOf<Long>()
        var calls = 0
        var exhausted = false
        StartDispatchRetryDriver({ delay, retry -> delays += delay; retries.addLast(retry) })
            .submit({ if (++calls == 3) StartDispatchOutcome.DISPATCHED else StartDispatchOutcome.FAILED },
                { exhausted = true })
        assertEquals(1, calls)
        while (retries.isNotEmpty()) retries.removeFirst().invoke()
        assertEquals(3, calls)
        assertEquals(listOf(250L, 500L), delays)
        assertFalse(exhausted)
    }

    @Test fun staleRetryStopsWithoutReportingDispatchFailure() {
        val retries = ArrayDeque<() -> Unit>()
        var calls = 0
        var exhausted = false
        StartDispatchRetryDriver({ _, retry -> retries.addLast(retry) })
            .submit({ if (++calls == 1) StartDispatchOutcome.FAILED else StartDispatchOutcome.STALE },
                { exhausted = true })
        retries.removeFirst().invoke()
        assertEquals(2, calls)
        assertTrue(retries.isEmpty())
        assertFalse(exhausted)
    }

    @Test fun dispatchRetryExhaustionIsExplicitAndBounded() {
        val retries = ArrayDeque<() -> Unit>()
        var calls = 0
        var exhausted = 0
        StartDispatchRetryDriver({ _, retry -> retries.addLast(retry) }, maxAttempts = 3)
            .submit({ calls++; StartDispatchOutcome.FAILED }, { exhausted++ })
        while (retries.isNotEmpty()) retries.removeFirst().invoke()
        assertEquals(3, calls)
        assertEquals(1, exhausted)
    }
}
