package pt.sharancare.clean
import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.NeedleInterp
import pt.sharancare.clean.domain.PollBudget
class Refresh305Test {
 @Test fun fastBudget() {
  assertEquals(90L, PollBudget.FAST_PERIOD_MS)
  assertEquals(10L, PollBudget.CYCLE_SLEEP_MS)
  assertEquals(6000L, PollBudget.DPF_INTERVAL_MS)
  assertEquals(5, PollBudget.SLOW_SLICE_DIDS)
 }
 @Test fun needleOnlyVisual() {
  assertEquals(0f, NeedleInterp.frac(null, 6000.0))
  assertEquals(0.5f, NeedleInterp.frac(3000.0, 6000.0))
  assertEquals(1f, NeedleInterp.frac(9000.0, 6000.0))
 }
}
// 3.0.8: mapa removido (opção B sem mapa)
