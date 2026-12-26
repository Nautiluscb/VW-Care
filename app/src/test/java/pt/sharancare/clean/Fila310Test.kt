package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*
import java.util.Calendar
import java.util.TimeZone

/** 3.0.10 fila 26/12: Hoje, Drive canónico, sondagem só-log. */
class Fila310Test {
    private val tz = TimeZone.getTimeZone("Europe/Lisbon")
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0): Long {
        val c = Calendar.getInstance(tz)
        c.set(y, mo - 1, d, h, mi, 0); c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }
    private fun trip(id: String, start: Long, end: Long, km: Double,
                     min: Double, litres: Double) = TripSummary(
        id, start, end, km, min, if (min > 0) km / (min / 60) else 0.0,
        90.0, 0, litres, TripType.ESTRADA, 20.0, 60.0, 20.0, "teste",
        "OBD", 4)

    @Test fun hojeMostraViagemTerminadaHoje() {
        val now = ms(2026, 12, 26, 14, 15)
        val trips = listOf(
            trip("ontem", ms(2026, 12, 25, 10), ms(2026, 12, 25, 11), 40.0, 60.0, 3.4),
            trip("hoje", ms(2026, 12, 26, 9), ms(2026, 12, 26, 10), 25.0, 30.0, 2.0))
        val k = TripPeriod.kpis(trips, 1, now, null, tz)
        assertTrue(k.hasData)
        assertEquals(25.0, k.distanceKm, 0.001)
        assertEquals(30.0, k.durationMin, 0.001)
        assertEquals(50.0, k.avgSpeedKmh!!, 0.001)
        assertEquals(8.0, k.avgL100!!, 0.001)
        assertEquals(1, k.tripCount)
    }

    @Test fun hojeMostraViagemEmCursoSemFechar() {
        val now = ms(2026, 12, 26, 14, 15)
        val trips = listOf(
            trip("24", ms(2026, 12, 24, 10), ms(2026, 12, 24, 11), 40.0, 60.0, 3.4))
        // Bug foto 26/12: sem viagem fechada hoje, KPIs eram —.
        val sem = TripPeriod.kpis(trips, 1, now, null, tz)
        assertFalse(sem.hasData)
        val com = TripPeriod.kpis(trips, 1, now,
            TripPeriod.Current(12.0, 20.0, 1.08), tz)
        assertTrue(com.hasData); assertTrue(com.includesCurrent)
        assertEquals(12.0, com.distanceKm, 0.001)
        assertEquals(36.0, com.avgSpeedKmh!!, 0.001)
        assertEquals(9.0, com.avgL100!!, 0.001)
    }

    @Test fun hojeContaViagemQueAtravessaMeiaNoite() {
        val now = ms(2026, 12, 26, 1, 0)
        val trips = listOf(
            trip("noite", ms(2026, 12, 25, 23, 30), ms(2026, 12, 26, 0, 30),
                30.0, 60.0, 2.4))
        val k = TripPeriod.kpis(trips, 1, now, null, tz)
        assertTrue(k.hasData)
        assertEquals(30.0, k.distanceKm, 0.001)
    }

    @Test fun seteTrintaMantemSemanticaESomaAtual() {
        val now = ms(2026, 12, 26, 14, 15)
        val trips = listOf(
            trip("a", ms(2026, 12, 24, 10), ms(2026, 12, 24, 11), 40.0, 60.0, 3.2),
            trip("b", ms(2026, 12, 10, 10), ms(2026, 12, 10, 11), 40.0, 60.0, 3.2))
        assertEquals(40.0, TripPeriod.kpis(trips, 7, now, null, tz).distanceKm, 0.001)
        assertEquals(80.0, TripPeriod.kpis(trips, 30, now, null, tz).distanceKm, 0.001)
        val comAtual = TripPeriod.kpis(trips, 7, now,
            TripPeriod.Current(10.0, 15.0, 0.8), tz)
        assertEquals(50.0, comAtual.distanceKm, 0.001)
        assertEquals(8.0, comAtual.avgL100!!, 0.001)
        // Atual a zero não inventa dados.
        assertFalse(TripPeriod.kpis(emptyList(), 1, now,
            TripPeriod.Current(0.0, 0.0, 0.0), tz).hasData)
    }

    @Test fun driveCanonicoUmSoFicheiro() {
        val children = listOf(
            DriveCanonical.Child("velho", "sharan-care-3-copia.json", 100),
            DriveCanonical.Child("novo", "sharan-care-3-copia.json", 200),
            DriveCanonical.Child("rel", "sharan-care-3-relatorio.csv", 300))
        // Sem memória: mais recente; duplicado contado, não criado outro.
        assertEquals("novo", DriveCanonical.choose(
            children, "sharan-care-3-copia.json", null)?.docId)
        assertEquals(1, DriveCanonical.duplicateCount(
            children, "sharan-care-3-copia.json"))
        // Com memória: identidade memorizada manda mesmo se mais velha.
        assertEquals("velho", DriveCanonical.choose(
            children, "sharan-care-3-copia.json", "velho")?.docId)
        // Memória desapareceu: cai para o mais recente existente.
        assertEquals("novo", DriveCanonical.choose(
            children, "sharan-care-3-copia.json", "apagado")?.docId)
        // Sem nenhum: null = criar uma vez.
        assertNull(DriveCanonical.choose(
            children, "sharan-care-3-serie-sensores.csv", null))
        assertEquals(0, DriveCanonical.duplicateCount(
            children, "sharan-care-3-relatorio.csv"))
    }

    @Test fun sondagem310SoLogCandidatosNovos() {
        // 2294 autonomia / 22B0 volume quadrante entram na sondagem
        // só-log existente; nada promovido a ecrã sem raw+quadrante.
        assertTrue(0x2294 in ClusterProbe.DIDS)
        assertTrue(0x22B0 in ClusterProbe.DIDS)
        assertTrue(0x2206 in ClusterProbe.DIDS) // nível L já sondado
        assertTrue(0x229A in ClusterProbe.DIDS)
    }

    @Test fun viagemSemTituloSeletorRecolocado() {
        // Bandas fecham sem zona de título: seletor+KPIs+gaps+flexível.
        for (h in listOf(424f, 544f, 700f)) {
            val sum = TripLayout.SELECTOR_ROW_DP + TripLayout.kpiHeightDp(h) +
                3 * TripLayout.GAP_DP + TripLayout.chartHeightDp(h) +
                TripLayout.bottomHeightDp(h)
            assertEquals(h, sum, 0.5f)
        }
        // Ganho de altura vai para gráfico/inferior vs título antigo 53dp.
        assertTrue(TripLayout.flexibleDp(544f) > 544f - 53f - 72f - 20f)
    }
}
