package com.yuybox.app.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ExitIpChecksTest {
    @Test fun newCheckReplacesPreviousResultAndIgnoresDoubleTap() = runBlocking {
        val checks = ExitIpChecks()
        checks.check { ExitIpInfo("::1") }
        assertEquals("::1", checks.state.value.info?.ip)
        val wait = CompletableDeferred<ExitIpInfo>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { checks.check { wait.await() } }
        assertTrue(checks.state.value.checking)
        assertNull(checks.state.value.info)
        checks.check { throw AssertionError("duplicate probe") }
        job.cancelAndJoin()
        assertFalse(checks.state.value.checking)
        assertNull(checks.state.value.error)
    }

    @Test fun failureOrInvalidReplyNeverLeavesOldAddressOnScreen() = runBlocking {
        val checks = ExitIpChecks()
        checks.check { ExitIpInfo("127.0.0.1") }
        checks.check { error("offline") }
        assertNull(checks.state.value.info)
        assertNotNull(checks.state.value.error)
        checks.check { ExitIpInfo("null") }
        assertNull(checks.state.value.info)
        assertNotNull(checks.state.value.error)
    }

    @Test fun lateSuccessAndFailureCannotReplaceNewEngineResult() = runBlocking {
        for (fail in listOf(false, true)) {
            val checks = ExitIpChecks()
            val wait = CompletableDeferred<Unit>()
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                checks.check { wait.await(); if (fail) error("old") else ExitIpInfo("::1") }
            }
            checks.clear()
            checks.check { ExitIpInfo("127.0.0.1") }
            wait.complete(Unit)
            job.join()
            assertEquals("127.0.0.1", checks.state.value.info?.ip)
            assertNull(checks.state.value.error)
        }
    }
}
