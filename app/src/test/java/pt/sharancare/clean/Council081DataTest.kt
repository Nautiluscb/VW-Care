package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.Aggregates
import pt.sharancare.clean.domain.CloudWriteDecision
import pt.sharancare.clean.domain.Contribution
import pt.sharancare.clean.domain.MonthAggregate
import pt.sharancare.clean.domain.MonthlyAggregates
import pt.sharancare.clean.domain.ReportDate
import pt.sharancare.clean.domain.SeriesPrunePolicy
import pt.sharancare.clean.domain.TripIds
import pt.sharancare.clean.domain.TripSummary
import pt.sharancare.clean.domain.TripType
import java.time.Instant
import java.util.TimeZone

/**
 * Council 0.8.1 frente DADOS: lógica pura (Aggregates/TripIds/
 * ReportDate/CloudWriteDecision/SeriesPrunePolicy). Sem Android nem
 * org.json — corre em JVM unit test.
 */
class Council081DataTest {

    private val utc: TimeZone = TimeZone.getTimeZone("UTC")
    private fun ms(iso: String): Long = Instant.parse(iso).toEpochMilli()

    private fun trip(
        id: String,
        startIso: String,
        litres: Double,
        km: Double,
        source: String = "OBD",
        endedMs: Long = ms(startIso) + 3_600_000L,
    ) = TripSummary(
        id = id, startedAtMs = ms(startIso), endedAtMs = endedMs,
        distanceKm = km, durationMin = 60.0, avgSpeedKmh = km,
        maxSpeedKmh = 90.0, stops = 0, litresEstimated = litres,
        type = TripType.ESTRADA, urbanPct = 20.0, roadPct = 80.0,
        motorwayPct = 0.0, origin = "origem-teste",
        distanceSource = source, calcVersion = 2,
    )

    // ---- TripIds ----

    @Test fun tripIdsDeterministic() {
        val a = TripIds.deterministic("origem-1", 1_700_000_000_000L)
        assertEquals(a, TripIds.deterministic("origem-1", 1_700_000_000_000L))
        assertNotEquals(a, TripIds.deterministic("origem-2", 1_700_000_000_000L))
        assertNotEquals(a, TripIds.deterministic("origem-1", 1_700_000_000_001L))
        assertTrue(a.startsWith("trip-"))
        assertEquals(5 + 32, a.length)
        assertTrue(a.drop(5).all { it in "0123456789abcdef" })
    }

    // ---- Agregados: prune idempotente / reimportação ----

    @Test fun pruneIsIdempotentAndReimportDoesNotDouble() {
        val old = trip("t-old", "2026-11-10T10:00:00Z", 8.0, 100.0)
        val recent = trip("t-new", "2026-12-16T10:00:00Z", 9.0, 100.0)
        val cutoff = ms("2026-12-02T00:00:00Z")

        val first = Aggregates.prune(MonthlyAggregates(), listOf(old, recent), cutoff, utc)
        assertEquals(1, first.prunedCount)
        assertEquals(listOf("t-new"), first.kept.map { it.id })
        assertEquals(8.0, first.aggregates.totalLitres, 1e-9)
        assertEquals(100.0, first.aggregates.totalKm, 1e-9)
        assertEquals(1, first.aggregates.totalCount)
        assertEquals(setOf("t-old"), first.aggregates.aggregatedIds)
        assertTrue(first.aggregates.months.containsKey("2026-11"))

        // Podar outra vez sobre o detalhe mantido: nada muda.
        val second = Aggregates.prune(first.aggregates, first.kept, cutoff, utc)
        assertEquals(0, second.prunedCount)
        assertEquals(first.aggregates, second.aggregates)

        // Reimportar o detalhe já podado e podar outra vez: totais iguais.
        val reimported = Aggregates.prune(
            first.aggregates, listOf(old, recent), cutoff, utc)
        assertEquals(first.aggregates, reimported.aggregates)
        assertEquals(listOf("t-new"), reimported.kept.map { it.id })

        // Média com detalhe reimportado = média sem ele (sem dupla contagem).
        val withDetail = Aggregates.globalAverage(first.aggregates, listOf(old, recent))
        val withoutDetail = Aggregates.globalAverage(first.aggregates, listOf(recent))
        assertEquals(8.5, withDetail!!, 1e-9)
        assertEquals(withoutDetail!!, withDetail, 1e-9)
    }

    @Test fun gpsTripAggregatesAsCountOnly() {
        val gps = trip("t-gps", "2026-11-10T10:00:00Z", 8.0, 100.0, source = "GPS resumo")
        val result = Aggregates.prune(
            MonthlyAggregates(), listOf(gps), ms("2026-12-02T00:00:00Z"), utc)
        assertEquals(1, result.aggregates.totalCount)
        assertEquals(0.0, result.aggregates.totalLitres, 1e-9)
        assertEquals(0.0, result.aggregates.totalKm, 1e-9)
        assertNull(Aggregates.globalAverage(result.aggregates, listOf(gps)))
    }

    // ---- Agregados: fusão ----

    @Test fun disjointMergeSumsAndSameMergeDedupes() {
        val a = Aggregates.addTrip(MonthlyAggregates(),
            trip("t1", "2026-12-05T10:00:00Z", 8.0, 100.0), utc)
        val b = Aggregates.addTrip(
            Aggregates.addTrip(MonthlyAggregates(),
                trip("t2", "2026-12-06T10:00:00Z", 9.0, 100.0), utc),
            trip("t3", "2026-11-06T10:00:00Z", 4.0, 50.0), utc)

        val merged = Aggregates.merge(a, b)
        assertEquals(21.0, merged.totalLitres, 1e-9)
        assertEquals(250.0, merged.totalKm, 1e-9)
        assertEquals(3, merged.totalCount)
        assertEquals(merged, Aggregates.merge(b, a)) // comutativa

        // O mesmo agregado reimportado deduplica por ID.
        assertEquals(merged, Aggregates.merge(merged, a))
        assertEquals(merged, Aggregates.merge(merged, merged))
    }

    @Test fun mergeConflictNewerEndedWins() {
        val older = Aggregates.addTrip(MonthlyAggregates(),
            trip("t1", "2026-12-05T10:00:00Z", 8.0, 100.0,
                endedMs = ms("2026-12-05T11:00:00Z")), utc)
        val newer = Aggregates.addTrip(MonthlyAggregates(),
            trip("t1", "2026-12-05T10:00:00Z", 8.5, 102.0,
                endedMs = ms("2026-12-05T12:00:00Z")), utc)
        val merged = Aggregates.merge(older, newer)
        assertEquals(8.5, merged.totalLitres, 1e-9)
        assertEquals(102.0, merged.totalKm, 1e-9)
        assertEquals(1, merged.totalCount)
        assertEquals(merged, Aggregates.merge(newer, older))
    }

    @Test fun addTripMovesMonthOnForceRefresh() {
        val dec = Aggregates.addTrip(MonthlyAggregates(),
            trip("t1", "2026-12-31T23:30:00Z", 8.0, 100.0), utc)
        val moved = Aggregates.addTrip(dec,
            trip("t1", "2027-01-01T00:30:00Z", 8.0, 100.0), utc, force = true)
        assertEquals(setOf("2027-01"), moved.months.keys)
        assertEquals(1, moved.totalCount)
    }

    // ---- Agregados: legacy ----

    @Test fun legacyMigrationPreservesTotalsAndDedupesByContent() {
        val legacy = Aggregates.fromLegacy(mapOf(
            "2026-11" to doubleArrayOf(17.0, 200.0, 2.0),
            "2026-10" to doubleArrayOf(8.5, 100.0, 1.0),
        ))
        assertEquals(25.5, legacy.totalLitres, 1e-9)
        assertEquals(300.0, legacy.totalKm, 1e-9)
        assertEquals(3, legacy.totalCount)
        assertTrue(legacy.aggregatedIds.all { it.startsWith("legacy-") })

        // Reimportar o mesmo agregado antigo: hash igual, deduplica.
        val same = Aggregates.fromLegacy(mapOf(
            "2026-11" to doubleArrayOf(17.0, 200.0, 2.0),
            "2026-10" to doubleArrayOf(8.5, 100.0, 1.0),
        ))
        assertEquals(legacy, Aggregates.merge(legacy, same))

        // Legacy + viagem real disjunta somam.
        val withReal = Aggregates.merge(legacy, Aggregates.addTrip(
            MonthlyAggregates(), trip("t9", "2026-12-05T10:00:00Z", 8.0, 100.0), utc))
        assertEquals(33.5, withReal.totalLitres, 1e-9)
        assertEquals(4, withReal.totalCount)

        // Totais no formato antigo para relatórios.
        val totals = Aggregates.totals(legacy)
        assertArrayEquals(doubleArrayOf(17.0, 200.0, 2.0), totals["2026-11"], 1e-9)
    }

    @Test fun validateRejectsInvalidAggregates() {
        assertThrows(IllegalArgumentException::class.java) {
            Aggregates.validate(MonthlyAggregates(mapOf(
                "2026-13" to MonthAggregate(mapOf("t1" to Contribution(1.0, 10.0))))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Aggregates.validate(MonthlyAggregates(mapOf(
                "2026-12" to MonthAggregate(mapOf("t1" to Contribution(-1.0, 10.0))))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Aggregates.validate(MonthlyAggregates(mapOf(
                "2026-12" to MonthAggregate(mapOf("t1" to Contribution(1.0, Double.NaN))))))
        }
        // Válido não lança.
        Aggregates.validate(Aggregates.fromLegacy(
            mapOf("2026-11" to doubleArrayOf(17.0, 200.0, 2.0))))
    }

    // ---- Upsert / cap ----

    @Test fun upsertReplacesSameId() {
        val v1 = trip("t1", "2026-12-05T10:00:00Z", 8.0, 100.0)
        val v2 = trip("t1", "2026-12-05T10:00:00Z", 8.4, 105.0,
            endedMs = ms("2026-12-05T12:00:00Z"))
        val result = Aggregates.upsertAndCap(listOf(v1), v2, MonthlyAggregates(), 300, utc)
        assertEquals(1, result.detail.size)
        assertEquals(105.0, result.detail[0].distanceKm, 1e-9)
        assertEquals(0, result.evictedCount)
    }

    @Test fun upsertRefreshesAggregatedContribution() {
        val v1 = trip("t1", "2026-11-05T10:00:00Z", 8.0, 100.0)
        val agg = Aggregates.addTrip(MonthlyAggregates(), v1, utc)
        val v2 = trip("t1", "2026-11-05T10:00:00Z", 9.0, 100.0,
            endedMs = ms("2026-11-05T11:00:00Z"))
        val result = Aggregates.upsertAndCap(emptyList(), v2, agg, 300, utc)
        assertEquals(9.0, result.aggregates.totalLitres, 1e-9)
        // Detalhe presente mas já agregado: média conta uma vez, valores novos.
        assertEquals(9.0, Aggregates.globalAverage(result.aggregates, result.detail)!!, 1e-9)
    }

    @Test fun capEvictsOldestIntoAggregatesNotLost() {
        val t1 = trip("t1", "2026-12-01T10:00:00Z", 8.0, 100.0)
        val t2 = trip("t2", "2026-12-02T10:00:00Z", 9.0, 100.0)
        val t3 = trip("t3", "2026-12-03T10:00:00Z", 10.0, 100.0)
        val t4 = trip("t4", "2026-12-04T10:00:00Z", 11.0, 100.0)
        val result = Aggregates.upsertAndCap(listOf(t3, t2, t1), t4, MonthlyAggregates(), 3, utc)
        assertEquals(listOf("t4", "t3", "t2"), result.detail.map { it.id })
        assertEquals(1, result.evictedCount)
        assertEquals(setOf("t1"), result.aggregates.aggregatedIds)
        // Nada perdido: média global = média das 4 viagens.
        assertEquals(9.5, Aggregates.globalAverage(result.aggregates, result.detail)!!, 1e-9)
    }

    @Test fun capCollapsesExistingDuplicates() {
        val v1 = trip("t1", "2026-12-01T10:00:00Z", 8.0, 100.0,
            endedMs = ms("2026-12-01T11:00:00Z"))
        val v2 = trip("t1", "2026-12-01T10:00:00Z", 8.4, 105.0,
            endedMs = ms("2026-12-01T12:00:00Z"))
        val t2 = trip("t2", "2026-12-02T10:00:00Z", 9.0, 100.0)
        val result = Aggregates.capDetail(listOf(v1, v2, t2), MonthlyAggregates(), 300, utc)
        assertEquals(2, result.detail.size)
        assertEquals(105.0, result.detail.first { it.id == "t1" }.distanceKm, 1e-9)
    }

    @Test fun monthKeyRespectsTimeZone() {
        val instant = ms("2026-12-31T23:30:00Z")
        assertEquals("2026-12", Aggregates.monthKey(instant, utc))
        assertEquals("2027-01",
            Aggregates.monthKey(instant, TimeZone.getTimeZone("GMT+02:00")))
    }

    // ---- Relatório: data estado_em ----

    @Test fun reportDateParsesAllFormats() {
        // Date.toString() em WET (inverno) e WEST (verão).
        assertEquals(ms("2026-12-17T14:12:44Z"),
            ReportDate.parseValue("Thu Dec 17 14:12:44 WET 2026", utc))
        assertEquals(ms("2026-07-17T13:12:44Z"),
            ReportDate.parseValue("Fri Jul 17 14:12:44 WEST 2026", utc))
        // ISO instant / offset / local.
        assertEquals(ms("2026-12-17T14:12:44Z"),
            ReportDate.parseValue("2026-12-17T14:12:44Z", utc))
        assertEquals(ms("2026-12-17T13:12:44Z"),
            ReportDate.parseValue("2026-12-17T14:12:44+01:00", utc))
        assertEquals(ms("2026-12-17T14:12:00Z"),
            ReportDate.parseValue("2026-12-17 14:12", utc))
        assertEquals(ms("2026-12-17T14:12:44Z"),
            ReportDate.parseValue("2026-12-17 14:12:44", utc))
        assertEquals(ms("2026-12-17T14:12:00Z"),
            ReportDate.parseValue("17/12/2026 14:12", utc))
        assertNull(ReportDate.parseValue("sem leitura", utc))
        assertNull(ReportDate.parseValue("lixo", utc))
    }

    @Test fun reportDateExtractsEstadoEmLine() {
        val lines = listOf(
            "versao;0.8.1",
            "estado_em;Thu Dec 17 14:12:44 WET 2026",
            "fuligem_g;9.2 g",
        )
        assertEquals(ms("2026-12-17T14:12:44Z"), ReportDate.parseEstadoEm(lines, utc))
        // Alternativa: nota dos relatórios offline.
        val offline = listOf(
            "nota;ultimo estado lido em Thu Dec 17 14:12:44 WET 2026",
            "fuligem_g;9.2 g",
        )
        assertEquals(ms("2026-12-17T14:12:44Z"), ReportDate.parseEstadoEm(offline, utc))
        assertNull(ReportDate.parseEstadoEm(listOf("fuligem_g;9.2 g"), utc))
    }

    @Test fun reportDateDecisionNeverReplacesNewer() {
        val existing = ms("2026-12-17T14:00:00Z")
        assertEquals(ReportDate.Decision.IMPORT,
            ReportDate.decide(ms("2026-12-17T15:00:00Z"), existing))
        assertEquals(ReportDate.Decision.REJECT_NOT_NEWER,
            ReportDate.decide(ms("2026-12-17T13:00:00Z"), existing))
        assertEquals(ReportDate.Decision.REJECT_NOT_NEWER,
            ReportDate.decide(existing, existing))
        assertEquals(ReportDate.Decision.REJECT_UNKNOWN_DATE,
            ReportDate.decide(null, existing))
        assertEquals(ReportDate.Decision.IMPORT, ReportDate.decide(null, 0L))
        assertEquals(ReportDate.Decision.IMPORT,
            ReportDate.decide(ms("2026-12-17T13:00:00Z"), 0L))
    }

    // ---- Nuvem: decisão de escrita ----

    @Test fun cloudWriteDecisionProtectsExistingFile() {
        assertEquals(CloudWriteDecision.Decision.WRITE,
            CloudWriteDecision.decide(CloudWriteDecision.Existing.EMPTY))
        assertEquals(CloudWriteDecision.Decision.MERGE_THEN_WRITE,
            CloudWriteDecision.decide(CloudWriteDecision.Existing.VALID_SHARAN))
        assertEquals(CloudWriteDecision.Decision.DO_NOT_OVERWRITE,
            CloudWriteDecision.decide(CloudWriteDecision.Existing.INVALID_OR_FOREIGN))
        assertEquals(CloudWriteDecision.Decision.DO_NOT_OVERWRITE,
            CloudWriteDecision.decide(CloudWriteDecision.Existing.UNREADABLE))

        assertEquals(CloudWriteDecision.Existing.EMPTY,
            CloudWriteDecision.classify("", false))
        assertEquals(CloudWriteDecision.Existing.EMPTY,
            CloudWriteDecision.classify("  \n", false))
        assertEquals(CloudWriteDecision.Existing.UNREADABLE,
            CloudWriteDecision.classify(null, false))
        assertEquals(CloudWriteDecision.Existing.VALID_SHARAN,
            CloudWriteDecision.classify("{\"app\":\"sharan-care-clean\"}", true))
        assertEquals(CloudWriteDecision.Existing.INVALID_OR_FOREIGN,
            CloudWriteDecision.classify("{\"app\":\"outra\"}", false))
    }

    // ---- Série sensores: poda espaçada ----

    @Test fun seriesPruneCheckIsSpaced() {
        val now = ms("2026-12-17T14:00:00Z")
        assertTrue(SeriesPrunePolicy.shouldCheck(now, 0L))
        assertFalse(SeriesPrunePolicy.shouldCheck(now, now - 60_000L))
        assertFalse(SeriesPrunePolicy.shouldCheck(
            now, now - SeriesPrunePolicy.CHECK_INTERVAL_MS + 1))
        assertTrue(SeriesPrunePolicy.shouldCheck(
            now, now - SeriesPrunePolicy.CHECK_INTERVAL_MS))
        assertTrue(SeriesPrunePolicy.shouldCheck(now, now + 60_000L)) // relógio atrás
    }

    @Test fun seriesPruneNeedsAndLines() {
        val now = ms("2026-12-17T14:00:00Z")
        assertTrue(SeriesPrunePolicy.needsPrune(SeriesPrunePolicy.MAX_BYTES + 1, now, now))
        assertTrue(SeriesPrunePolicy.needsPrune(100L, now - SeriesPrunePolicy.RETENTION_MS - 1, now))
        assertFalse(SeriesPrunePolicy.needsPrune(100L, now - 60_000L, now))
        assertFalse(SeriesPrunePolicy.needsPrune(100L, null, now))

        val oldLine = "${now - SeriesPrunePolicy.RETENTION_MS - 1000};1;2"
        val freshLines = (0 until 10).map { i -> "${now - (10 - i) * 1000L};" + "x".repeat(50) }
        val pruned = SeriesPrunePolicy.pruneLines(listOf(oldLine) + freshLines, now, maxBytes = 300)
        assertFalse(pruned.contains(oldLine))               // retenção 15 dias
        assertTrue(pruned.sumOf { it.length + 1L } <= 300)  // teto de bytes
        assertEquals(freshLines.last(), pruned.last())      // mais recentes ficam
        // Idempotente.
        assertEquals(pruned, SeriesPrunePolicy.pruneLines(pruned, now, maxBytes = 300))
    }
}
