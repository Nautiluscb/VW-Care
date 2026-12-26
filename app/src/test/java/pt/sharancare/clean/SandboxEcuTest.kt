package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*

/**
 * Sandbox virtual (sem emulador/KVM nesta máquina): mock ECU/ELM327 por
 * replay de respostas reais do log de Rafael + cenários sintéticos de
 * regeneração. Testa parsers, evidência, triângulo, sons (lógica) e
 * escolha de adaptador. NÃO é teste no carro real.
 */
class SandboxEcuTest {

    /** Mock ELM327: mapa comando -> resposta, como no log real. */
    private class MockElm(private val replies: Map<String, String>) {
        val sent = mutableListOf<String>()
        fun command(cmd: String): String { sent += cmd; return replies[cmd] ?: "NO DATA" }
    }

    @Test fun replayLogReal1105SemRegeneracao() {
        // Log real 14/12 11:05-11:07: ligado OBDII, pós-injeção sempre 0.
        val elm = MockElm(mapOf(
            "22114F" to "62114F0557",       // fuligem 13,67 g
            "221156" to "621156000381AE",   // 229,806 km desde última regen.
            "2214F5" to "6214F5001D",       // pressão raw 29
            "2211B2" to "6211B212BA",       // escape ~206 °C
            "221153" to "6211530010",       // cinzas raw 16
            "22163B" to "62163B0000",
            "22167D" to "62167D0000",
            "010C" to "410C0CF2",           // ~829 rpm
            "010D" to "410D00",
        ))
        val soot = DpfDids.sootGrams(ElmParser.udsValue(elm.command("22114F"), DpfDids.SOOT_CALC, setOf(2))!!)
        assertEquals(13.67, soot, 0.001)
        // Parser u32: era distM=null na versão antiga instalada.
        val distRaw = ElmParser.udsValue(elm.command("221156"), DpfDids.DIST_SINCE_REGEN, setOf(3, 4))
        assertNotNull(distRaw)
        assertEquals(229.806, DpfDids.kmSince(distRaw!!), 0.001)
        val press = DpfDids.diffPressureKpa(
            ElmParser.udsValue(elm.command("2214F5"), DpfDids.DIFF_PRESSURE, setOf(2))!!)
        assertEquals(2.9, press!!, 0.001)
        val exhaust = DpfDids.exhaustTempC(
            ElmParser.udsValue(elm.command("2211B2"), DpfDids.TEMP_IN, setOf(2))!!)
        assertEquals(206.3, exhaust, 0.2)
        val ash = DpfDids.ashLitres(
            ElmParser.udsValue(elm.command("221153"), DpfDids.ASH, setOf(2))!!)
        assertEquals(0.16, ash, 0.001)

        // Pós-injeção 0 repetida: nem confirmada nem provável, triângulo
        // NÃO vermelho neste log (escape frio também não dá provável).
        val evidence = RegenEvidence()
        var confirmed = false; var probable = false
        repeat(4) { i ->
            val p2 = ElmParser.udsValue(elm.command("22163B"), DpfDids.POST_INJ_2, setOf(1, 2, 4))
            val p3 = ElmParser.udsValue(elm.command("22167D"), DpfDids.POST_INJ_3, setOf(1, 2, 4))
            val (c, p) = evidence.update(1_000_000L + i * 6_000, listOf(p2, p3), 229.806)
            confirmed = c; probable = p
        }
        assertFalse(confirmed); assertFalse(probable)
        assertFalse(RegenCombined.probableByExhaust(exhaust, soot, 4))
        val now = 2_000_000L
        val dpf = DpfState(
            sootGrams = Reading(soot, Source.ECU_UDS, Confidence.BAIXA, now),
            kmSinceRegen = Reading(229.806, Source.ECU_UDS, Confidence.BAIXA, now),
            regenActiveConfirmed = confirmed, regenProbable = probable)
        assertEquals(TriangleColor.AZUL, triangleColor(true, dpf, now))
        assertEquals(RegenPhase.NORMAL, regenPhase(dpf))
    }

    @Test fun cenarioRegeneracaoPosInjecaoInicioEFim() {
        val evidence = RegenEvidence()
        val tracker = RegenTracker()
        val gate = RegenChimeGate()
        var t = 1_000_000L
        fun cycle(postInj: Long, kmSince: Double): List<String> {
            val (confirmed, probable) = evidence.update(t, listOf(postInj, 0L), kmSince)
            val events = tracker.update(t, confirmed, probable, rpm = 1800.0,
                speedKmh = 70.0, ecuResponding = true, dtSeconds = 6.0, evidenceFresh = true)
            t += 6_000
            return events
        }
        // 1ª leitura pós-injeção >0: provável (âmbar), sem som ainda.
        assertTrue(cycle(120, 230.0).isEmpty())
        val probableState = DpfState(
            sootGrams = Reading(18.0, Source.ECU_UDS, Confidence.BAIXA, t),
            regenProbable = true)
        assertEquals(TriangleColor.AMBAR_PROVAVEL, triangleColor(true, probableState, t))
        // 2ª sustentada: confirmada -> iniciou + chime INICIO uma vez.
        val startEvents = cycle(135, 230.1)
        assertTrue("iniciou" in startEvents)
        assertEquals(RegenChime.INICIO, gate.decide("iniciou", t, enabled = true))
        assertNull(gate.decide("iniciou", t + 1_000, enabled = true)) // debounce
        val activeState = DpfState(
            sootGrams = Reading(17.0, Source.ECU_UDS, Confidence.BAIXA, t),
            regenDurationMin = Reading(1.0, Source.ESTIMATIVA, Confidence.MEDIA, t),
            regenActiveConfirmed = true)
        assertEquals(TriangleColor.VERMELHO_PULSANTE, triangleColor(true, activeState, t))
        assertEquals(RegenPhase.ATIVA, regenPhase(activeState))
        // Continua a regenerar: sem eventos repetidos.
        assertTrue(cycle(140, 231.0).isEmpty())
        // Pós-injeção volta a 0: fim só após 25 s sustentado.
        var endEvents: List<String> = emptyList()
        repeat(6) { val e = cycle(0, 0.0); if (e.isNotEmpty()) endEvents = e }
        assertTrue("concluiu" in endEvents)
        assertEquals(RegenChime.FIM, gate.decide("concluiu", t, enabled = true))
        assertNotEquals(RegenChime.INICIO, RegenChime.FIM)
    }

    @Test fun provavelPorEscapeQuenteSemConfirmar() {
        // Sinal alternativo: escape >=520 °C sustentado + fuligem = provável
        // âmbar, nunca confirmado nem som de início.
        assertFalse(RegenCombined.probableByExhaust(560.0, 18.0, 1))
        assertTrue(RegenCombined.probableByExhaust(560.0, 18.0, 2))
        assertFalse(RegenCombined.probableByExhaust(206.0, 13.67, 9)) // log 11:05
        assertFalse(RegenCombined.probableByExhaust(560.0, 1.0, 3))   // sem fuligem
        assertFalse(RegenCombined.probableByExhaust(null, 18.0, 3))
    }

    @Test fun motorDesligadoNoDataSemFalsoFim() {
        val elm = MockElm(emptyMap()) // tudo NO DATA
        assertTrue(ElmParser.mode01Values(elm.command("010C")).isEmpty())
        assertNull(ElmParser.udsValue(elm.command("22163B"), DpfDids.POST_INJ_2, setOf(2)))
        val tracker = RegenTracker()
        // Confirmar regeneração, depois ECU cala-se: sem eventos (não é fim
        // nem interrupção confirmada).
        tracker.update(0, confirmed = true, probable = false, rpm = 1800.0,
            speedKmh = 60.0, ecuResponding = true)
        val events = tracker.update(6_000, confirmed = false, probable = false,
            rpm = null, speedKmh = null, ecuResponding = false)
        assertTrue(events.isEmpty())
        assertTrue(tracker.activeConfirmed)
        // Motor desligado confirmado com ECU a responder: interrupção.
        val off = tracker.update(12_000, confirmed = true, probable = false,
            rpm = 0.0, speedKmh = 0.0, ecuResponding = true)
        assertTrue("interrompeu_motor_desligado" in off)
    }

    @Test fun escolhaAdaptadorTodosEmparelhadosSugeridosPrimeiro() {
        val names = listOf("TCL 40", "OBD II", "K706", "ELM327 v2.1", "Auscultadores")
        val sorted = AdapterChoice.sorted(names) { it }
        assertEquals(listOf("ELM327 v2.1", "OBD II"), sorted.take(2).sorted())
        assertEquals(names.size, sorted.size) // nenhum escondido pelo filtro
        assertTrue(AdapterChoice.suggested("OBD II"))
        assertFalse(AdapterChoice.suggested("TCL 40"))
        assertEquals("···45:6A", AdapterChoice.masked("00:11:22:33:45:6A"))
    }

    @Test fun identidadeDflaReplay() {
        fun uds(did: String, text: String) = "62" + did +
            text.toByteArray().joinToString("") { "%02X".format(it) }
        assertEquals("04L906016HD",
            ElmParser.udsText(uds("F187", "04L906016HDUUUUUU"), 0xF187))
        assertEquals("04L907309K",
            ElmParser.udsText(uds("F191", "04L907309K UUUUUU"), 0xF191))
        assertEquals("ECM-EngineControl",
            ElmParser.mode09Text("490A01" + "ECM-EngineControl".toByteArray()
                .joinToString("") { "%02X".format(it) }, 0x0A))
    }
}
