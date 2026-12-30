package com.yuybox.app.service

import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardRevokeGateTest {
    private val gate = GuardRevokeGate()
    private val queue = ArrayDeque<Runnable>()
    private var cleanups = 0

    private fun revoke() = gate.revoke(post = {
        queue.addLast(it)
        true
    }) {
        cleanups++
        gate.clear()
    }

    @Test fun binderMarksRevocationImmediatelyButOnlyMainCanReleaseTheTunnel() {
        gate.begin()
        thread { revoke() }.join()
        assertTrue(gate.revoked)
        assertEquals(0, cleanups)
        revoke()
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(1, cleanups)
        assertFalse(gate.revoked)
    }

    @Test fun aNewTunnelCannotBeReleasedByAnOldCallbackEvenIfTheOwnerIsReused() {
        gate.begin()
        revoke()
        assertTrue(gate.revoked)
        gate.clear()
        gate.begin()
        queue.removeFirst().run()
        assertEquals(0, cleanups)
        assertFalse(gate.revoked)
        revoke()
        queue.removeFirst().run()
        assertEquals(1, cleanups)
    }

    @Test fun callbacksDuringOrAfterDestructionCannotRemoveNewMarkers() {
        gate.begin()
        revoke()
        gate.clear()
        revoke()
        assertEquals(1, queue.size)
        queue.removeFirst().run()
        assertEquals(0, cleanups)
    }

    @Test fun aRejectedPostNeverMarksTheOldTunnelUsableAgain() {
        gate.begin()
        assertFalse(gate.revoke(post = { false }) { error("Not on the main thread") })
        assertTrue(gate.revoked)
    }
}
