package pt.sharancare.clean
import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*
class Probe0810Test {
 @Test fun proven20261220() {
  assertEquals(66.6, Probe0810.oilTempC(3397), 0.001)
  assertEquals(67.3, Probe0810.oilTempC(3404), 0.001)
  assertEquals(12.0, Probe0810.ambientC(52), 0.0)
  assertEquals(710.0, Probe0810.fuelRangeKm(7100), 0.0)
  assertEquals(0.16, Probe0810.ashVolumeL(16), 0.001)
  assertEquals(65.4, Probe0810.ashMassG(654), 0.001)
  assertEquals(80.0, Probe0810.ashLimitG(8000), 0.0)
  assertEquals(1.7, Probe0810.diffPressureKpa(17), 0.001)
  assertEquals(20.80, Probe0810.sootMeasuredG(2080), 0.001)
 }
 @Test fun rejectedOut() {
  assertTrue(Probe089.SOOT_MEAS_CAND.isEmpty())
  assertTrue(Probe089.INJECTOR_CAND.isEmpty())
  assertTrue(Probe089.DIFF_PRESS_CAND.isEmpty())
  assertEquals(listOf(0x1047), SensorCandidates.TORQUE.map{it.did})
  assertEquals(Validation.VALIDADO, VariableTable.byId("temp_oleo")!!.validation)
  assertEquals(Validation.VALIDADO, VariableTable.byId("temp_exterior")!!.validation)
  assertEquals(Validation.VALIDADO, VariableTable.byId("gasoleo_autonomia")!!.validation)
  assertFalse(VariableTable.byId("gasoleo_nivel")!!.request.contains("100C"))
  assertNotNull(SensorCatalog.byId("autonomia_gasoleo"))
 }
}
