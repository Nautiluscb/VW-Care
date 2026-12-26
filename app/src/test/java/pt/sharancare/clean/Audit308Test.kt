package pt.sharancare.clean
import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*

class Audit308Test {
    private fun trip(id: String, start: Long, km: Double, litres: Double,
                     type: TripType = TripType.ESTRADA, calc: Int = 3) =
        TripSummary(id, start, start + 1, km, 60.0, 50.0, 90.0, 1, litres,
            type, 40.0, 40.0, 20.0, "t", calcVersion = calc)

    @Test fun segmentosDpfArredondam() {
        assertEquals(5, DpfDisplay.segments(58.6, 8)) // 59% foto 25/12
        assertEquals(4, DpfDisplay.segments(50.0, 8))
        assertEquals(0, DpfDisplay.segments(null, 8))
        assertEquals(8, DpfDisplay.segments(100.0, 8))
        assertEquals(26, DpfDisplay.segments(58.6, 45)) // 26,4 arredonda 26
    }

    @Test fun proximaRegenHipotese185() {
        // Foto 25/12: 14,07 g / 234 km -> taxa 0,060; até 18,5 = ~74 km
        val e = RegenForecast.estimate(14.07, 234.0)!!
        assertEquals(74.0, e.midKm, 3.0)
        assertEquals(18.5, e.triggerGrams, 0.001)
        assertEquals(0.0, RegenForecast.estimate(18.6, 300.0)!!.midKm, 0.001)
    }

    @Test fun adblueFontesNaoContradizem() {
        // 11,3 L provados + 62% PID85: fontes separadas, autonomia ≈
        val d = AdBlueDisplay.display(11.3, 62.0, null, 17.0)
        assertEquals(11.3, d.litres!!, 0.001)
        assertEquals(62.0, d.pctDirect!!, 0.001)
        assertEquals(7684.0, d.rangeKm!!, 1.0) // 11,3 x 680
        assertTrue(d.rangeEstimated)
        assertEquals(11.3 / 17.0, d.barFrac!!.toDouble(), 0.001)
        // Autonomia DID manda, sem estimativa.
        val d2 = AdBlueDisplay.display(11.3, 62.0, 8000.0, 17.0)
        assertEquals(8000.0, d2.rangeKm!!, 0.001); assertFalse(d2.rangeEstimated)
        // Sem litros: % direta, sem inventar autonomia.
        val d3 = AdBlueDisplay.display(null, 62.0, null, 17.0)
        assertNull(d3.rangeKm); assertEquals(0.62, d3.barFrac!!.toDouble(), 0.001)
        // Candidatos: % nunca derivada de litros/capacidade.
        val c = AdBlueCandidates.choose(11.3, null, null, null, null, null, null, 17.0)
        assertEquals(11.3, c.litres!!, 0.001); assertNull(c.levelPct)
    }

    @Test fun ecoPonderadoPorKm() {
        // Muitas curtas mas poucos km: penalização pequena.
        val trips = (1..20).map { trip("c$it", it * 1000L, 2.0, 0.2, TripType.URBANO_CURTO) } +
            trip("longa", 99_000L, 460.0, 39.0)
        val eco = EcoScore.score(trips, 8.5)!!
        assertEquals(8.0, eco.shortKmSharePct, 0.1) // 40/500 km, não 95% contagem
        assertTrue(eco.score > 70)
        assertNull(EcoScore.score(trips, null))
        // Por viagem e histórico real ordenado.
        assertTrue(EcoScore.perTrip(trip("a", 1, 100.0, 7.0))!! > 90)
        assertNull(EcoScore.perTrip(trip("b", 1, 0.0, 0.0)))
        val hist = EcoScore.history(trips, 3)
        assertEquals(3, hist.size)
        assertTrue(hist.zipWithNext().all { (a, b) -> a.first.startedAtMs < b.first.startedAtMs })
    }

    @Test fun instantaneoLimiar5ERalentiCalibrado() {
        assertEquals("L/h", InstantConsumption.display(0.75, 4.9).unit)
        assertEquals("L/100 km", InstantConsumption.display(0.75, 5.0).unit)
        // MAF 9,52@829 -> ~0,74 L/h (quadrante 0,7-0,8), não 0,92
        assertTrue(Consumption.litresPerHourFromMaf(9.52, 829.0) in 0.65..0.85)
        assertEquals(5, Consumption.CURRENT_CALC_VERSION)
    }

    @Test fun calibracaoComCoberturaSemDupla() {
        val t0 = 1_700_000_000_000L
        // 500 km de viagens, 45 L estimados; abastecimentos vão
        // 180000->180500 km, 50 L reais depois do 1.º: fator 50/45.
        val trips = listOf(trip("a", t0 + 1000, 500.0, 45.0))
        val fuel = listOf(Triple(t0, 40.0, 180000.0),
            Triple(t0 + 86_400_000L, 50.0, 180500.0))
        val cal = Consumption.calibration(fuel, trips)!!
        assertEquals(50.0 / 45.0, cal.factor, 0.001)
        assertEquals(1.0, cal.coverageKm, 0.001)
        // Média global 9,0 calibrada uma vez = 10,0 (real 50/500).
        assertEquals(10.0, Consumption.calibratedGlobalAverage(
            trips, 9.0, cal.factor)!!, 0.01)
        // Sem cobertura (viagens só 100 de 500 km): sem fator.
        assertNull(Consumption.calibration(fuel,
            listOf(trip("b", t0 + 1000, 100.0, 9.0))))
        // calcVersion>=2 na janela AFR44 nunca x2 na calibração.
        val tripsCalc = listOf(trip("c", Consumption.AFR44_START_MS + 1000,
            500.0, 45.0, calc = 4))
        val fuelCalc = listOf(
            Triple(Consumption.AFR44_START_MS, 40.0, 180000.0),
            Triple(Consumption.AFR44_START_MS + 86_400_000L, 50.0, 180500.0))
        assertEquals(50.0 / 45.0,
            Consumption.calibration(fuelCalc, tripsCalc)!!.factor, 0.001)
    }

    @Test fun odometroFracoIsoladoNaoPromove() {
        fun raw(did: String, hex: String) = "62$did$hex"
        val weak = ClusterOdometer.decode(0x2203, raw("2203", "02C116"))!!
        val weak2 = ClusterOdometer.decode("7E0", 0x10A2, raw("10A2", "0AC23DF0"))!!
        val strong = ClusterOdometer.decode(0x22B8, raw("22B8", "0AC23DF0"))!!
        assertNull(ClusterOdometer.choose(listOf(weak), 180502.0))
        assertNull(ClusterOdometer.choose(listOf(weak2), 180502.0))
        assertEquals(0x22B8, ClusterOdometer.choose(listOf(strong), 180502.0)!!.did)
        // Concordância fraco+forte promove pelo forte.
        assertEquals(0x22B8,
            ClusterOdometer.choose(listOf(weak, strong), 180502.0)!!.did)
        // Sem âncora, forte isolado também não promove.
        assertNull(ClusterOdometer.choose(listOf(strong), null))
    }

    @Test fun allowlistNovosModulosSoLeitura() {
        assertTrue(isReadOnlyCommand("ATSH712")); assertTrue(isReadOnlyCommand("ATCRA77C"))
        assertTrue(isReadOnlyCommand("ATSH773")); assertTrue(isReadOnlyCommand("ATCRA7DD"))
        assertTrue(isReadOnlyCommand("22F4A6")); assertTrue(isReadOnlyCommand("01A6"))
        assertFalse(isReadOnlyCommand("04")); assertFalse(isReadOnlyCommand("2E22B800"))
        assertFalse(isRelayCommandAllowed("22F190"))
    }
}
