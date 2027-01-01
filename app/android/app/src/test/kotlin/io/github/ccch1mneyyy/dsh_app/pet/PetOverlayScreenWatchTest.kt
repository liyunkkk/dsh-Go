package io.github.ccch1mneyyy.dsh_app.pet

import org.junit.Assert.*
import org.junit.Test

class PetOverlayScreenWatchTest {
    @Test fun manualTuckWorksWithIdleTuckingOffAndStopsOnTouch() {
        val tuck = PetTuck(1000L)
        fun wanted(auto: Boolean) = tuck.wanted(false, false, false, true, 0L, 2000L, auto)
        assertTrue(wanted(true))
        assertFalse(wanted(false))
        tuck.putAway()
        assertTrue(wanted(false))
        tuck.letGo()
        assertFalse(wanted(false))
    }

    @Test fun receiverGateRegistersAndUnregistersIdempotently() {
        var registers = 0
        var unregisters = 0
        val gate = ReceiverRegistrationGate(
            register = { registers++ },
            unregister = { unregisters++ },
        )

        gate.setRegistered(false)
        assertFalse(gate.registered)
        assertEquals(0, registers)
        assertEquals(0, unregisters)

        gate.setRegistered(true)
        gate.setRegistered(true)
        assertTrue(gate.registered)
        assertEquals(1, registers)
        assertEquals(0, unregisters)

        gate.setRegistered(false)
        gate.setRegistered(false)
        assertFalse(gate.registered)
        assertEquals(1, registers)
        assertEquals(1, unregisters)

        gate.setRegistered(true)
        assertTrue(gate.registered)
        assertEquals(2, registers)
        assertEquals(1, unregisters)
    }
}
