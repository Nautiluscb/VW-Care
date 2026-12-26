package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.InstantConsumption
import pt.sharancare.clean.domain.PreventiveDiag

class Preventive306Test {
    @Test fun consumoParadoLhAndamentoL100() {
        assertEquals("L/h", InstantConsumption.display(0.8, 0.0).unit)
        assertEquals(0.8, InstantConsumption.display(0.8, 0.0).value!!, 0.001)
        val m = InstantConsumption.display(6.0, 60.0)
        assertEquals("L/100 km", m.unit); assertEquals(10.0, m.value!!, 0.001)
        assertNull(InstantConsumption.display(null, 60.0).value)
        assertTrue(InstantConsumption.format(0.8, 0.0).contains("L/h"))
        assertTrue(InstantConsumption.format(6.0, 60.0).contains("L/100"))
    }
    @Test fun rotina50km() {
        assertTrue(PreventiveDiag.due(100.0, null, neverRan = true))
        assertFalse(PreventiveDiag.due(149.9, 100.0, neverRan = false))
        assertTrue(PreventiveDiag.due(150.0, 100.0, neverRan = false))
    }
    @Test fun semLeituraSemConclusao() {
        val r = PreventiveDiag.analyze(PreventiveDiag.Input(), 1L, "pedido")
        assertTrue(r.findings.isEmpty())
    }
    @Test fun valoresNormaisSemAlerta() {
        val r = PreventiveDiag.analyze(PreventiveDiag.Input(
            rpm = 831.0, speedKmh = 0.0, coolantC = 87.0, oilC = 95.0,
            voltageV = 14.3, fuelRateLh = 0.8, sootG = 11.6,
            kmSinceRegen = 161.0, diffPressureKpa = 1.7, exhaustC = 230.0,
            ashG = 65.4, adbluePct = 64.0, railBar = 292.0,
            dtcs = emptyList()), 1L, "pedido")
        assertTrue(r.findings.toString(), r.findings.isEmpty())
    }
    @Test fun desviosAlertamComEvidencia() {
        val r = PreventiveDiag.analyze(PreventiveDiag.Input(
            rpm = 831.0, speedKmh = 0.0, coolantC = 110.0, voltageV = 12.0,
            fuelRateLh = 1.9, sootG = 22.0, kmSinceRegen = 200.0,
            adbluePct = 5.0, dtcs = listOf("P2002")), 1L, "50 km")
        assertEquals(PreventiveDiag.Severity.ALERTA, r.worst)
        assertTrue(r.findings.any { it.title.contains("Fuligem") })
        assertTrue(r.findings.any { it.title.contains("Erros") })
        assertTrue(r.summaryLines().any { it.contains("preventivo;ALERTA") })
    }
    @Test fun tendenciaRegeneracoesEncurtar() {
        val hist = mutableListOf<Pair<Long, Map<String, Double>>>()
        var ts = 0L
        // intervalos 300, 290, depois 120
        listOf(300.0, 290.0, 120.0).forEach { top ->
            var km = 0.0
            while (km <= top) { hist += ts to mapOf("km_since_regen" to km); ts += 1000; km += 5 }
        }
        hist += ts to mapOf("km_since_regen" to 0.0)
        val r = PreventiveDiag.analyze(PreventiveDiag.Input(history = hist), 1L, "pedido")
        assertTrue(r.findings.toString(),
            r.findings.any { it.title.contains("encurtar") })
    }
}

class FuelEstimate306Test {
    @Test fun estimativaIndiretaComIntervalo() {
        val e = pt.sharancare.clean.domain.FuelEstimate.fromRange(710.0, 8.5)!!
        assertEquals(60.35, e.litres, 0.01)
        assertTrue(e.low < e.litres && e.high > e.litres)
        assertNull(pt.sharancare.clean.domain.FuelEstimate.fromRange(null, 8.5))
        assertNull(pt.sharancare.clean.domain.FuelEstimate.fromRange(710.0, null))
    }
}
