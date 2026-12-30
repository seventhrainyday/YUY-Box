package com.yuybox.app.ui

import com.yuybox.app.service.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionActionTest {
    @Test fun stopAndRetryAreAvailableOnlyInValidStates() {
        for (busy in listOf(false, true)) {
            assertEquals(ConnectionAction.WAIT, connectionAction(ConnectionStatus.STOPPING, busy))
            assertEquals(ConnectionAction.DISCONNECT, connectionAction(ConnectionStatus.STARTED, busy))
            assertEquals(ConnectionAction.DISCONNECT, connectionAction(ConnectionStatus.STARTING, busy))
        }
        for (idle in listOf(ConnectionStatus.STOPPED, ConnectionStatus.FAILED)) {
            assertEquals(ConnectionAction.CONNECT, connectionAction(idle, false))
            assertEquals(ConnectionAction.WAIT, connectionAction(idle, true))
        }
    }
}
