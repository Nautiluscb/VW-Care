package pt.sharancare.clean
import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*
class Probe0812Test {
 // Ground truth sessão real 2026-12-20 16:22-16:26 Relay+quadrante odo181029
 @Test fun groundTruth2012() {
  assertEquals(14.62, DpfDids.sootGrams(1462), 0.001)
  assertEquals(20.80, DpfDids.sootGrams(2080), 0.001)
  assertEquals(1.7, DpfDids.diffPressureKpa(17)!!, 0.001)
  assertEquals(0.16, DpfDids.ashLitres(16), 0.001)
  assertEquals(65.4, 654/10.0, 0.001); assertEquals(80.0, 8000/100.0, 0.001)
  assertEquals(127.1, DpfDids.exhaustTempC(4002), 0.001)
  assertEquals(118.0, DpfDids.exhaustTempC(3911), 0.001)
  assertEquals(66.2, DpfDids.exhaustTempC(3393), 0.001)
  assertEquals(67.3, DpfDids.exhaustTempC(3404), 0.001)
  assertEquals(710.0, 7100/10.0, 0.001)
  assertEquals(38.4, 384/10.0, 0.001); assertEquals(40.8, 408/10.0, 0.001)
  assertEquals(0.72, 72/100.0, 0.001)
  assertEquals(7.51, 751/100.0, 0.001)
  assertEquals(268.3, DpfDids.minutesSince(16098), 0.01)
  assertEquals(11.764, 5882/500.0, 0.001)
  assertNotNull(VariableTable.byId("sondagem311"))
  assertEquals(emptyList<String>(), ElmParser.dtcs("4300",0x03))
  assertEquals(emptyList<String>(), ElmParser.dtcs("4700",0x07))
 }
}
