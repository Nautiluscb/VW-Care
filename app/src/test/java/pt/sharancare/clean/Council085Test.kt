package pt.sharancare.clean
import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*
/** Council 0.8.5: TP2.0 sondagem, blacklist por módulo, sensores. */
class Council085Test {
    @Test fun tp20SetupFramesExact() {
        assertEquals("17C00010000301", Tp20.setupFrame(0x17))
        assertEquals("01C00003000301", Tp20.setupFrame(0x01, true))
        assertTrue(isReadOnlyCommand("17C00010000301"))
        assertTrue(isReadOnlyCommand(Tp20.PARAMS))
        assertTrue(isReadOnlyCommand(Tp20.DISCONNECT))
        assertFalse(isRelayCommandAllowed("17C00010000301"))
        assertFalse(isReadOnlyCommand("17C00010000302"))
        assertFalse(isReadOnlyCommand("A8FF"))
    }
    @Test fun tp20ParseChannel() {
        val ch = Tp20.parseSetup("201 00D00003400701", 0x01)!!
        assertEquals(0x300, ch.ecuTxId); assertEquals(0x740, ch.testerTxId)
        assertTrue(Tp20.parseSetup("217 00D60000000001", 0x17)!!.negative)
        assertNull(Tp20.parseSetup("NO DATA", 0x17))
        assertTrue(Tp20.parseParams("300 A10F8AFF4AFF"))
    }
    @Test fun blacklistPerModule() {
        val b = DidBlacklist()
        b.note(0x2206, null, 0x31, "714")
        assertTrue(b.blocked(0x2206, "714"))
        assertFalse(b.blocked(0x2206, "7E0")) // motor não bloqueado
    }
    @Test fun sensorCandidateOrderAndAmbient() {
        assertEquals(0x11BE, SensorCandidates.OIL[0].did) // 0.8.10 provado
        assertTrue(SensorCandidates.OIL.none { it.did == 0x11BD })
        assertEquals(0x1047, SensorCandidates.TORQUE[0].did)
        // 1000: raw 79*0,75-48 = 11,25 °C
        assertEquals(11.25, SensorCandidates.AMBIENT[0].decode(79, 1)!!, 0.001)
    }
    @Test fun fuelLitresDirectBeatsWeak1008() {
        // 2206=63 L directo; 1008 divergente não apaga litros coerentes
        val c = FuelLevel.choose(10, 63.0, null, null)
        assertEquals(63.0, c.litresDirect!!, 0.001)
    }
}
