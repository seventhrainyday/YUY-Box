package com.yuybox.app.root

import org.junit.Assert.*
import org.junit.Test

class RootCommandGateTest {
    @Test fun automaticEditCannotStartRootWithoutExplicitOptIn() {
        val gate = RootCommandGate()
        assertFalse(gate.start(false))
        assertTrue(gate.start(true))
        assertTrue(gate.start(false))
    }
    @Test fun stopCancelsAnAlreadyDebouncedEditUntilTheNextManualStart() {
        val gate = RootCommandGate()
        gate.start(true)
        // The UI scheduled an edit; the user pressed stop before the service receives it.
        assertTrue(gate.automaticStartAllowed())
        gate.stop()
        assertFalse(gate.start(false))
        assertFalse(gate.automaticStartAllowed())
        assertTrue(gate.start(true))
        assertTrue(gate.automaticStartAllowed())
    }
    @Test fun stopAndLaterStartsInvalidateADeferredVpnDispatch() {
        val gate = RootCommandGate()
        gate.start(true)
        val captured = gate.version()
        gate.stop()
        assertNotEquals(captured, gate.version())
        val stopped = gate.version()
        gate.start(true)
        assertNotEquals(stopped, gate.version())
        assertNotEquals(captured, gate.version())
    }
    @Test fun aFreshProcessCanRestoreAfterAnUnacceptedAutomaticEdit() {
        val gate = RootCommandGate()
        assertFalse(gate.start(false))
        assertTrue(gate.start(false, automaticRestore = true))
        assertTrue(gate.automaticStartAllowed())
    }
    @Test fun aStopAcceptedAfterThePersistentMarkerReadWinsOverAutomaticRestore() {
        val gate = RootCommandGate()
        gate.start(true)
        // Boot/recovery read the disk marker before the user accepted a stop.
        gate.stop()
        assertFalse(gate.start(false, automaticRestore = true))
        assertFalse(gate.automaticStartAllowed())
        assertTrue(gate.start(true))
    }
}
