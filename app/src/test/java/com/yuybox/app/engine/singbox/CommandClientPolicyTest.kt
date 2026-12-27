package com.yuybox.app.engine.singbox

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandClientPolicyTest {
    @Test
    fun staleEpochDisconnectIsIgnored() {
        assertFalse(CommandClientPolicy.shouldHandleDisconnect(1, 2, stopping = false, connected = true))
        assertFalse(CommandClientPolicy.shouldHandleDisconnect(1, 2, stopping = false, connected = false))
    }

    @Test
    fun duplicateDisconnectAfterFirstHandledIsIgnored() {
        assertTrue(CommandClientPolicy.shouldHandleDisconnect(3, 3, stopping = false, connected = true))
        assertFalse(CommandClientPolicy.shouldHandleDisconnect(3, 3, stopping = false, connected = false))
    }

    @Test
    fun stoppingDisconnectIsIgnored() {
        assertFalse(CommandClientPolicy.shouldHandleDisconnect(1, 1, stopping = true, connected = true))
    }
}
