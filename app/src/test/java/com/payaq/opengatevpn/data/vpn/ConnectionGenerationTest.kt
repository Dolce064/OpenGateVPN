package com.payaq.opengatevpn.data.vpn

import de.blinkt.openvpn.core.ConnectionGeneration
import org.junit.Assert.*
import org.junit.Test

class ConnectionGenerationTest {
    @Test fun rejectsStaleEventsAfterReplacement() {
        val gate = ConnectionGeneration()
        gate.begin("old")
        assertTrue(gate.accepts("old"))
        gate.begin("new")
        assertFalse(gate.accepts("old"))
        assertTrue(gate.accepts("new"))
    }

    @Test fun rejectsLateConnectedAfterStop() {
        val gate = ConnectionGeneration()
        gate.begin("attempt")
        gate.invalidate()
        assertFalse(gate.accepts("attempt"))
        assertFalse(gate.accepts(null))
        assertNull(gate.current())
    }

    @Test fun sameServerNewAttemptHasDifferentOrigin() {
        val gate = ConnectionGeneration()
        gate.begin("profile-1")
        val queuedOrigin = gate.current()
        gate.begin("profile-2")
        assertFalse(gate.accepts(queuedOrigin))
    }
}
