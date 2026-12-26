package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*

class Adopted311Test {
    @Test fun escalaBreakpointsELimites() {
        val phone = UiScale.compute(360f, 740f)
        assertEquals(UiScale.ScreenClass.TELEMOVEL, phone.screenClass)
        assertFalse(phone.wide)
        assertTrue(phone.factor in 0.82f..1.18f)
        val k706 = UiScale.compute(1024f, 600f)
        assertEquals(UiScale.ScreenClass.K706, k706.screenClass)
        assertTrue(k706.wide)
        assertTrue("K706 baixo encolhe p/ caber", k706.factor < 1.0f)
        val tablet = UiScale.compute(1280f, 800f)
        assertEquals(UiScale.ScreenClass.TABLET, tablet.screenClass)
        assertTrue(tablet.factor > k706.factor)
        val portrait = UiScale.compute(800f, 1280f)
        assertEquals(UiScale.ScreenClass.TABLET, portrait.screenClass)
        assertTrue("portrait não explode", portrait.factor <= 1.0f)
        // Extremos nunca truncam/esmagam: limites duros.
        assertEquals(UiScale.FACTOR_MIN, UiScale.compute(240f, 320f).factor, 0.001f)
        assertEquals(UiScale.FACTOR_MAX, UiScale.compute(2560f, 1600f).factor, 0.001f)
        assertTrue(UiScale.compute(2560f, 1600f).textFactor <= UiScale.TEXT_MAX)
        // fontScale sistema grande reduz extra de texto.
        assertTrue(UiScale.compute(1280f, 800f, 1.5f).textFactor <
            UiScale.compute(1280f, 800f, 1.0f).textFactor)
        // composeFontScale: sp total = factor*fontScale = textFactor*user.
        val sc = UiScale.compute(1024f, 600f)
        assertEquals(sc.textFactor * 1.1f,
            sc.factor * sc.composeFontScale(1f, 1.1f), 0.01f)
    }

    @Test fun caudal111AValidadoEmCargaPrincipal() {
        // Log 26/12 17:37: 8,7 L/h a ~123 km/h = 7,07 L/100 vs 7,0 quadrante.
        assertEquals(8.7, FuelFlow111A.litresPerHour(870)!!, 0.001)
        assertEquals(7.07, 8.7 / 123.0 * 100, 0.01)
        assertEquals(0.72, FuelFlow111A.litresPerHour(72)!!, 0.001)
        assertNull(FuelFlow111A.litresPerHour(99999))
        // 111A manda; MAF só fallback estimativa (medido=false -> ≈).
        assertEquals(8.7 to true, FuelFlow111A.choose(8.7, 9.0, 10.0))
        assertEquals(9.0 to true, FuelFlow111A.choose(null, 9.0, 10.0))
        assertEquals(10.0 to false, FuelFlow111A.choose(null, null, 10.0))
        assertEquals(null to false, FuelFlow111A.choose(null, null, null))
    }

    @Test fun binario1047CandidatoForte() {
        assertEquals(213.0, Torque1047.nm(2130)!!, 0.001)
        assertEquals(91.0, Torque1047.nm(910)!!, 0.001)
        assertEquals(-10.0, Torque1047.nm(65436)!!, 0.001) // s16 negativo
        assertNull(Torque1047.nm(9999))
    }

    @Test fun cinzas82VigiarNaoFimDeVida() {
        val pct = AshDisplay.percent(65.4, 80.0)!!
        assertEquals(81.75, pct, 0.01)
        assertEquals(AshStatus.State.VIGIAR, AshStatus.state(pct))
        assertEquals("vigiar", AshStatus.label(AshStatus.state(pct)))
        assertEquals(AshStatus.State.NORMAL, AshStatus.state(50.0))
        assertEquals(AshStatus.State.LIMITE, AshStatus.state(100.0))
        assertEquals(AshStatus.State.SEM_LEITURA, AshStatus.state(null))
    }

    @Test fun adblueLitrosMandamAutonomiaEstimada() {
        val d = AdBlueDisplay.display(11.25, 63.0, null, 17.0)
        assertEquals(11.25, d.litres!!, 0.001)
        assertEquals(63.0, d.pctDirect!!, 0.001) // % PID85 à parte
        assertEquals(7650.0, d.rangeKm!!, 0.1)   // ≈ vs quadrante 7500
        assertTrue(d.rangeEstimated)
    }

    @Test fun ancoraDesatualizada468PedeConfirmacao() {
        // Log 26/12: âncora 181032+15,3=181047 vs manual 181515.
        val r = AnchorCheck.evaluate(181032.0, 15.3, 181515.0)
        assertTrue(r.stale)
        assertEquals(467.7, r.diffKm, 0.1)
        assertFalse(AnchorCheck.evaluate(181500.0, 15.3, 181515.0).stale)
        assertFalse(AnchorCheck.evaluate(null, 15.3, 181515.0).stale)
        assertFalse(AnchorCheck.evaluate(181032.0, 15.3, null).stale)
    }

    @Test fun gpsSegmentosAutoestradaFixesRaros() {
        // Antigo rejeitava d>1km/dt>120: causa provável 15,3 vs 4,5.
        assertTrue(GpsLogic.segmentPlausible(3.4, 100.0, 20f))  // 122 km/h
        assertTrue(GpsLogic.segmentPlausible(6.1, 180.0, 20f))  // 122 km/h raro
        assertFalse(GpsLogic.segmentPlausible(0.1, 300.0, 5f))  // deriva
        assertFalse(GpsLogic.segmentPlausible(2.0, 10.0, 5f))   // salto 720
        assertFalse(GpsLogic.segmentPlausible(0.25, 10.0, 200f))
        // Divergência escolhe OBD, nunca GPS curto.
        assertEquals("OBD", GpsLogic.chooseDistance(15.32, 4.46, 40, true).second)
        assertTrue(GpsDivergence.divergent(15.32, 4.46, 40))
        assertFalse(GpsDivergence.divergent(15.32, 15.0, 40))
        // Acumulador conta aceites/rejeitados p/ log (sem coordenadas).
        val acc = GpsAccumulator()
        acc.recordFix(39.8, -7.5, 0L, 120.0, 10f, true)
        acc.recordFix(39.83, -7.5, 100_000L, 120.0, 10f, true)
        val snap = acc.snapshot()
        assertEquals(1, snap.acceptedSegments)
        assertTrue(snap.distanceKm > 3.0)
    }

    @Test fun pid62NoDataBlacklistSessao() {
        val b = PidBlacklist()
        b.noteNoData(0x62)
        assertTrue(b.blocked(0x62))
        assertEquals(listOf(0x0C), b.filter(listOf(0x0C, 0x62)))
        b.reset() // reset de menu não revive NO DATA
        assertTrue(b.blocked(0x62))
    }

    @Test fun sondagem311SoLogAllowlist() {
        assertTrue(Probe311.ENGINE_LOG_ONLY.isNotEmpty())
        assertTrue(Probe311.CLUSTER_LOG_ONLY.contains(0x22E0))
        // Todos os pedidos são 22xxxx só-leitura; headers BCM permitidos.
        (Probe311.ENGINE_LOG_ONLY + Probe311.CLUSTER_LOG_ONLY +
            Probe311.BCM_LOG_ONLY).forEach { did ->
            assertTrue(isReadOnlyCommand("22" + "%04X".format(did)))
        }
        assertTrue(isReadOnlyCommand("ATSH70E"))
        assertTrue(isReadOnlyCommand("ATCRA778"))
        assertFalse(isReadOnlyCommand("04"))
        assertFalse(isReadOnlyCommand("2E22B800"))
        assertEquals(5, Consumption.CURRENT_CALC_VERSION)
    }
}
