package pt.sharancare.clean
import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*
class Formulas087Test {
    @Test fun relayAllowsUdsHeadersBlocksTp20() {
        assertTrue(isRelayCommandAllowed("ATSH7E0")); assertTrue(isRelayCommandAllowed("ATCRA7E8"))
        assertTrue(isRelayCommandAllowed("ATSH714")); assertTrue(isRelayCommandAllowed("ATCRA77E"))
        assertTrue(isRelayCommandAllowed("22114F")); assertFalse(isRelayCommandAllowed("22F190"))
        assertFalse(isRelayCommandAllowed(Tp20.PARAMS)); assertFalse(isRelayCommandAllowed("A8"))
        assertFalse(isRelayCommandAllowed(Tp20.setupFrame(0x17)))
    }
    @Test fun idleConsumptionNotExcessive() {
        // Sessão 20/12: MAF 9,52@829 ralenti, quadrante 0,8 L/h
        val lh = Consumption.litresPerHourFromMaf(9.52, 829.0)
        assertTrue("lh=$lh", lh in 0.65..0.95)
        assertTrue(Consumption.litresPerHourFromMaf(7.72, 835.0) in 0.5..0.9)
    }
    @Test fun lambdaAndInjectionFormulas() {
        assertNull(Consumption.litresPerHourFromMafLambda(8.5, 3.17))
        val lh = Consumption.litresPerHourFromMafLambda(28.5, 1.99)!!
        assertEquals(4.25, lh, 0.15)
        assertEquals(0.80, Consumption.litresPerHourFromInjection(6.9, 800.0), 0.05)
        assertEquals(8.5, Consumption.instantL100(4.25, 50.0)!!, 0.01)
        assertNull(Consumption.instantL100(0.8, 0.0))
    }
    @Test fun temperatureScales() {
        assertEquals(90.0, ElmParser.mode01Values("410582") [0x05]!!, 0.01)
        assertEquals(9.0, ElmParser.mode01Values("414631")[0x46]!!, 0.01)
        assertEquals(200.0, ElmParser.mode01Values("4178010960000000000000")[0x78]!!, 0.01) // mask01 u16 2400
        assertEquals(90.0, SensorDecode.decode("oleo", 3631)!!, 0.01)
        assertEquals(0.8, ElmParser.mode01Values("415E0010")[0x5E]!!, 0.01)
    }
}
