package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.Probe089
import pt.sharancare.clean.domain.SensorCandidates
import pt.sharancare.clean.domain.VariableTable
import pt.sharancare.clean.domain.isReadOnlyCommand

class Probe089Test {
    @Test fun torqueRef340() {
        assertEquals(340.0, SensorCandidates.TORQUE_REF_NM, 0.0)
        assertEquals(50.0, SensorCandidates.torquePctFromNm(170.0), 0.001)
        assertEquals(0.0, SensorCandidates.torquePctPid62(125), 0.0)
        assertEquals(25.0, SensorCandidates.torquePctPid62(150), 0.0)
    }
    @Test fun oil11beProven0810() {
        assertEquals(listOf(0x11BE), SensorCandidates.OIL.map { it.did })
        assertEquals(67.3, SensorCandidates.OIL.first().decode(3404, 2)!!, 0.001)
    }
    @Test fun probeDecodes() {
        assertEquals(11.98 to 11.98, Probe089.sootMeas(1198))
        assertEquals(654.0 to -1.36, Probe089.sootMeas(65400))
        assertEquals(19.0 to 1.9, Probe089.diffPress(19))
        assertEquals(1.5, Probe089.injector(150), 0.001)
        assertEquals(-1.5, Probe089.injector(65386), 0.001)
        assertEquals(10.0, Probe089.egtCold(2831), 0.01)
        assertTrue(Probe089.isColdTempRaw(2831, 10.0))
        assertFalse(Probe089.isColdTempRaw(5000, 10.0))
    }
    @Test fun probeListsLimitedReadOnly() {
        assertTrue(Probe089.EGT_COLD.size <= 16)
        (Probe089.SOOT_MEAS_CAND + Probe089.DIFF_PRESS_CAND +
            Probe089.INJECTOR_CAND + Probe089.EGT_COLD).forEach {
            assertTrue(isReadOnlyCommand("22%04X".format(it))) }
        assertTrue(isReadOnlyCommand("0163")); assertTrue(isReadOnlyCommand("22F45C"))
        assertFalse(isReadOnlyCommand("04"))
    }
    @Test fun extraCandidates089() {
        assertEquals(68.0, SensorCandidates.OIL[0].decode(3411,2)!!, 0.001) // 11BE (raw-2731)/10
        assertEquals(15.0 to 1.5, Probe089.ash178c(150))
        assertEquals(10.0, Probe089.timeSinceRegenMin(0x00010258), 0.001) // CD=600s
        assertTrue(isReadOnlyCommand("221044")); assertTrue(isReadOnlyCommand("22178C"))
        assertTrue(VariableTable.byId("cinzas")!!.request.contains("22178C"))
        assertTrue(VariableTable.byId("tempo_desde_regen") != null)
    }
    @Test fun variableTable089() {
        val t = VariableTable.ALL.joinToString { it.request + it.scale + it.reference }
        assertTrue(t.contains("340")); assertFalse(t.contains("Nm/320"))
        assertTrue(VariableTable.byId("sondagem089") != null)
        assertEquals("2211BE", VariableTable.byId("temp_oleo")!!.request)
    }
}
