package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*

/** Sensores 0.8.3: óleo, ambiente, gasóleo, binário (fontes OBDb). */
class Sensors083Test {
    @Test fun oilCandidatesDecodePlausible() {
        // 179C s16/10-273,1: raw 3411 -> 68,0 °C (quadrante 15/12)
        assertEquals(68.0, SensorCandidates.OIL[0].decode(3411, 2)!!, 0.05)
        assertNull(SensorCandidates.OIL[0].decode(0, 2))
        assertNotNull(SensorCatalog.byId("oleo"))
        assertTrue(SensorCatalog.sanitize(listOf("oleo")).contains("oleo"))
    }
    @Test fun torqueCandidatesAndPctFallback() {
        assertEquals(71.7, SensorCandidates.TORQUE[0].decode(717, 2)!!, 0.001)
                assertNull(SensorCandidates.TORQUE[0].decode(9000, 2)) // 900 Nm fora
        assertEquals(50.0, SensorCandidates.torquePctFromNm(170.0), 0.001)
    }
    @Test fun ambientPlausibilityVsIntake() {
        assertEquals(11.0, Plausibility.ambientC(11.0, 18.0)!!, 0.001)
        assertNull(Plausibility.ambientC(45.0, 18.0)) // errado reportado
        assertNull(Plausibility.ambientC(80.0, null))
    }
    @Test fun clusterAmbientAndFuelDirect() {
        // 1014 raw 121 -> 10,5 °C; 2206 raw 9 -> 9 L (reserva 16/12)
        val r = ClusterProbe.decode(mapOf(
            0x1014 to listOf(121), 0x2206 to listOf(9)),
            System.currentTimeMillis())
        assertEquals(10.5, r.ambientC.value!!, 0.001)
        assertEquals(9.0, r.fuelLitres.value!!, 0.001)
        // 229A bytes 42-43 /10: 635 -> 63,5 L
        val bytes = MutableList(44) { 0 }; bytes[42] = 0x02; bytes[43] = 0x7B
        val r2 = ClusterProbe.decode(mapOf(0x229A to bytes),
            System.currentTimeMillis())
        assertEquals(63.5, r2.fuelLitres.value!!, 0.001)
        assertTrue(0x220C in ClusterProbe.DIDS && 0x229A in ClusterProbe.DIDS)
    }
    @Test fun fuel1008DirectPct() {
        val full = FuelLevel.choose(100, null, null, null)
        assertEquals(100.0, full.pct!!, 0.001)
        assertEquals(70.0, full.litres!!, 0.001)
    }
}
