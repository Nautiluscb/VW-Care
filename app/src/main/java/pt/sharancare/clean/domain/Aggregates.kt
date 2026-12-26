package pt.sharancare.clean.domain

import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.TimeZone

/**
 * Lógica pura de dados (0.8.1, council P1): agregados mensais
 * idempotentes, IDs determinísticos, decisão de escrita na nuvem,
 * data do relatório importado e poda da série de sensores.
 * Sem Android nem org.json — o Store converte JSON <-> este modelo,
 * e os testes JVM exercitam isto diretamente.
 */

/** ID de viagem determinístico: mesma origem + mesmo início = mesmo ID,
 *  em qualquer equipamento/reimportação. É isto que torna o fecho de
 *  viagem idempotente (upsert) em vez de duplicar após morte do processo. */
object TripIds {
    fun deterministic(origin: String, startedAtMs: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("sharan-care-trip|$origin|$startedAtMs".toByteArray(Charsets.UTF_8))
        return "trip-" + digest.take(16)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    internal fun hash16(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}

/**
 * Contribuição de UMA viagem para o agregado mensal.
 * Viagens "GPS resumo" contribuem 0 L / 0 km (fora da média, como antes)
 * mas contam como viagem e o ID fica registado — reimportar o detalhe
 * não volta a contar. [count] > 1 só em entradas legacy migradas.
 * [endedAtMs] desempata fusões do mesmo ID (versão mais recente vence).
 */
data class Contribution(
    val litres: Double,
    val km: Double,
    val count: Int = 1,
    val endedAtMs: Long = 0L,
)

data class MonthAggregate(
    val contributions: Map<String, Contribution> = emptyMap(),
) {
    val litres: Double get() = contributions.values.sumOf { it.litres }
    val km: Double get() = contributions.values.sumOf { it.km }
    val count: Int get() = contributions.values.sumOf { it.count }
}

/** Agregados por mês ("yyyy-MM"), com contribuições por ID de viagem. */
data class MonthlyAggregates(
    val months: Map<String, MonthAggregate> = emptyMap(),
) {
    val aggregatedIds: Set<String>
        get() = months.values.flatMap { it.contributions.keys }.toSet()
    val totalLitres: Double get() = months.values.sumOf { it.litres }
    val totalKm: Double get() = months.values.sumOf { it.km }
    val totalCount: Int get() = months.values.sumOf { it.count }
    fun isEmpty(): Boolean = months.values.all { it.contributions.isEmpty() }
}

object Aggregates {
    const val DETAIL_CAP = 300
    const val RETENTION_MS = 15L * 86_400_000

    fun monthKey(startedAtMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = startedAtMs
        return "%04d-%02d".format(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
    }

    /** Contribuição de uma viagem: litros corrigidos (janela AFR44),
     *  GPS resumo fora da média (0/0) mas contada e com ID registado. */
    fun contributionFor(trip: TripSummary): Contribution =
        if (trip.distanceSource == "GPS resumo")
            Contribution(0.0, 0.0, 1, trip.endedAtMs)
        else Contribution(
            Consumption.correctedLitres(trip.startedAtMs, trip.litresEstimated, trip.calcVersion),
            trip.distanceKm, 1, trip.endedAtMs)

    /** Conflito mesmo ID: endedAtMs mais recente vence; empate resolve
     *  deterministicamente (maior km/litros/count) para a fusão ser
     *  comutativa e idempotente em qualquer ordem. */
    private fun resolve(a: Contribution, b: Contribution): Contribution = when {
        a.endedAtMs != b.endedAtMs -> if (a.endedAtMs > b.endedAtMs) a else b
        a.km != b.km -> if (a.km > b.km) a else b
        a.litres != b.litres -> if (a.litres > b.litres) a else b
        else -> if (a.count >= b.count) a else b
    }

    /**
     * Acrescenta/atualiza a contribuição de uma viagem. O ID vive num só
     * mês: se já estava noutro mês (início corrigido), sai de lá.
     * [force] = versão autoritativa (upsert local) substitui mesmo com
     * endedAtMs igual/menor; sem force vale a regra de fusão.
     */
    fun addTrip(
        agg: MonthlyAggregates,
        trip: TripSummary,
        timeZone: TimeZone = TimeZone.getDefault(),
        force: Boolean = false,
    ): MonthlyAggregates {
        val month = monthKey(trip.startedAtMs, timeZone)
        val contribution = contributionFor(trip)
        val months = agg.months.mapValues { (k, m) ->
            if (k == month || trip.id !in m.contributions) m
            else MonthAggregate(m.contributions - trip.id)
        }.toMutableMap()
        val current = months[month] ?: MonthAggregate()
        val existing = current.contributions[trip.id]
        val winner = when {
            existing == null || force -> contribution
            else -> resolve(existing, contribution)
        }
        months[month] = MonthAggregate(current.contributions + (trip.id to winner))
        return MonthlyAggregates(months.filterValues { it.contributions.isNotEmpty() })
    }

    /** Fusão por união de IDs: conjuntos disjuntos somam, o mesmo
     *  agregado reimportado deduplica, conflitos pelo mais recente. */
    fun merge(a: MonthlyAggregates, b: MonthlyAggregates): MonthlyAggregates {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val months = a.months.toMutableMap()
        for ((month, incoming) in b.months) {
            val current = months[month]
            if (current == null) { months[month] = incoming; continue }
            val merged = current.contributions.toMutableMap()
            for ((id, contribution) in incoming.contributions) {
                val existing = merged[id]
                merged[id] = if (existing == null) contribution
                    else resolve(existing, contribution)
            }
            months[month] = MonthAggregate(merged)
        }
        return MonthlyAggregates(months.filterValues { it.contributions.isNotEmpty() })
    }

    /**
     * Migração do formato antigo [litros, km, count] sem IDs: vira uma
     * contribuição sintética com ID = hash do conteúdo (mês+valores).
     * Reimportar o mesmo agregado antigo deduplica por esse hash.
     * Limitação conhecida: os IDs das viagens originais perderam-se no
     * formato antigo, por isso (1) dois agregados antigos distintos com
     * valores exatamente iguais no mesmo mês são tratados como o mesmo,
     * e (2) detalhe pré-agregação reimportado de uma cópia antiga não é
     * reconhecido como já agregado via legacy — a proteção total só
     * existe para contribuições com ID real (formato novo).
     */
    fun legacyMonth(month: String, litres: Double, km: Double, count: Int): MonthAggregate {
        if (litres == 0.0 && km == 0.0 && count <= 0) return MonthAggregate()
        val id = "legacy-" + TripIds.hash16("legacy|$month|$litres|$km|$count")
        return MonthAggregate(mapOf(id to Contribution(litres, km, count.coerceAtLeast(0), 0L)))
    }

    fun fromLegacy(legacy: Map<String, DoubleArray>): MonthlyAggregates =
        MonthlyAggregates(legacy.mapValues { (month, a) ->
            legacyMonth(month, a.getOrElse(0) { 0.0 }, a.getOrElse(1) { 0.0 },
                a.getOrElse(2) { 0.0 }.toInt())
        }.filterValues { it.contributions.isNotEmpty() })

    /** Totais por mês no formato antigo [litros, km, count] (relatórios/UI). */
    fun totals(agg: MonthlyAggregates): Map<String, DoubleArray> =
        agg.months.mapValues { (_, m) -> doubleArrayOf(m.litres, m.km, m.count.toDouble()) }

    /** Validação estrita antes de mutar seja o que for numa importação. */
    fun validate(agg: MonthlyAggregates) {
        for ((month, m) in agg.months) {
            require(month.matches(Regex("\\d{4}-(0[1-9]|1[0-2])"))) {
                "agregado com mês inválido: $month"
            }
            for ((id, c) in m.contributions) {
                require(id.isNotBlank()) { "contribuição sem ID em $month" }
                require(c.litres.isFinite() && c.litres >= 0.0) {
                    "litros inválidos em $month/$id: ${c.litres}"
                }
                require(c.km.isFinite() && c.km >= 0.0) {
                    "km inválidos em $month/$id: ${c.km}"
                }
                require(c.count >= 0) { "contagem inválida em $month/$id: ${c.count}" }
                require(c.endedAtMs >= 0L) { "endedAtMs inválido em $month/$id" }
            }
        }
    }

    data class PruneResult(
        val aggregates: MonthlyAggregates,
        val kept: List<TripSummary>,
        val prunedCount: Int,
    )

    /**
     * Retenção 15 dias: detalhe antigo entra no agregado (por ID) e só
     * depois sai do detalhe. Idempotente: podar outra vez não muda
     * totais, e detalhe reimportado já agregado volta a sair sem somar.
     */
    fun prune(
        agg: MonthlyAggregates,
        detail: List<TripSummary>,
        cutoffMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): PruneResult {
        val old = detail.filter { it.startedAtMs < cutoffMs }
        if (old.isEmpty())
            return PruneResult(agg, detail.sortedByDescending { it.startedAtMs }, 0)
        var result = agg
        for (trip in old) result = addTrip(result, trip, timeZone)
        val kept = detail.filter { it.startedAtMs >= cutoffMs }
            .sortedByDescending { it.startedAtMs }
        return PruneResult(result, kept, old.size)
    }

    data class CapResult(
        val detail: List<TripSummary>,
        val aggregates: MonthlyAggregates,
        val evictedCount: Int,
    )

    /**
     * Teto de detalhe: duplicados por ID colapsam (mais recente vence),
     * ficam as [cap] viagens mais recentes e as expulsas são agregadas
     * por ID — nunca perdidas nem contadas duas vezes.
     */
    fun capDetail(
        detail: List<TripSummary>,
        agg: MonthlyAggregates,
        cap: Int = DETAIL_CAP,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): CapResult {
        val byId = LinkedHashMap<String, TripSummary>()
        for (trip in detail) {
            val existing = byId[trip.id]
            if (existing == null || trip.endedAtMs > existing.endedAtMs ||
                (trip.endedAtMs == existing.endedAtMs &&
                    trip.distanceKm > existing.distanceKm)
            ) byId[trip.id] = trip
        }
        val sorted = byId.values.sortedWith(
            compareByDescending<TripSummary> { it.startedAtMs }
                .thenByDescending { it.endedAtMs }.thenBy { it.id })
        if (sorted.size <= cap) return CapResult(sorted, agg, 0)
        var result = agg
        val evicted = sorted.drop(cap)
        for (trip in evicted) result = addTrip(result, trip, timeZone)
        return CapResult(sorted.take(cap), result, evicted.size)
    }

    /**
     * Upsert por ID + teto: gravar a mesma viagem outra vez (morte do
     * processo, fecho repetido, reimportação) substitui, não duplica.
     * Se a viagem já estava agregada, a contribuição é refrescada com
     * os valores novos (force) para a média não ficar com a versão velha.
     */
    fun upsertAndCap(
        detail: List<TripSummary>,
        trip: TripSummary,
        agg: MonthlyAggregates,
        cap: Int = DETAIL_CAP,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): CapResult {
        val refreshed = if (trip.id in agg.aggregatedIds)
            addTrip(agg, trip, timeZone, force = true) else agg
        return capDetail(detail.filter { it.id != trip.id } + trip, refreshed, cap, timeZone)
    }

    /**
     * Média global ponderada: agregados + detalhe ainda NÃO agregado.
     * Detalhe cujo ID já está num agregado é excluído (era a dupla
     * contagem ao reimportar detalhe podado). GPS resumo fora, como antes.
     */
    fun globalAverage(agg: MonthlyAggregates, detail: List<TripSummary>): Double? {
        val aggregated = agg.aggregatedIds
        var litres = agg.totalLitres
        var km = agg.totalKm
        for (trip in detail) {
            if (trip.id in aggregated || trip.distanceSource == "GPS resumo") continue
            litres += Consumption.correctedLitres(
                trip.startedAtMs, trip.litresEstimated, trip.calcVersion)
            km += trip.distanceKm
        }
        return if (km > 0.5) litres / km * 100.0 else null
    }
}

/** Decisão pura de escrita no ficheiro da nuvem (council P1):
 *  nunca sobrescrever novo com velho nem destruir ficheiro alheio. */
object CloudWriteDecision {
    enum class Existing { EMPTY, VALID_SHARAN, INVALID_OR_FOREIGN, UNREADABLE }
    enum class Decision { WRITE, MERGE_THEN_WRITE, DO_NOT_OVERWRITE }

    fun decide(existing: Existing): Decision = when (existing) {
        Existing.EMPTY -> Decision.WRITE
        Existing.VALID_SHARAN -> Decision.MERGE_THEN_WRITE
        Existing.INVALID_OR_FOREIGN, Existing.UNREADABLE -> Decision.DO_NOT_OVERWRITE
    }

    /** Classifica pelo conteúdo já lido; [isValidSharan] vem da
     *  validação do cabeçalho/versões feita pelo Store (org.json). */
    fun classify(text: String?, isValidSharan: Boolean): Existing = when {
        text == null -> Existing.UNREADABLE
        text.isBlank() -> Existing.EMPTY
        isValidSharan -> Existing.VALID_SHARAN
        else -> Existing.INVALID_OR_FOREIGN
    }
}

/**
 * Data do relatório CSV importado: a linha `estado_em;...` manda.
 * Um relatório antigo (ou sem data, havendo sessão local) nunca
 * substitui a última sessão mais recente.
 */
object ReportDate {
    enum class Decision { IMPORT, REJECT_NOT_NEWER, REJECT_UNKNOWN_DATE }

    fun decide(reportMs: Long?, existingAtMs: Long): Decision = when {
        reportMs == null ->
            if (existingAtMs > 0) Decision.REJECT_UNKNOWN_DATE else Decision.IMPORT
        reportMs <= existingAtMs -> Decision.REJECT_NOT_NEWER
        else -> Decision.IMPORT
    }

    /** Procura `estado_em;`/`estado_em:` e, em alternativa, a nota
     *  "ultimo estado lido em <data>" dos relatórios offline. */
    fun parseEstadoEm(
        lines: List<String>,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Long? {
        for (raw in lines) {
            val line = raw.trim()
            val value = when {
                line.startsWith("estado_em;") -> line.removePrefix("estado_em;")
                line.startsWith("estado_em:") -> line.removePrefix("estado_em:")
                else -> null
            }
            if (value != null) return parseValue(value.trim(), timeZone)
        }
        for (raw in lines) {
            val line = raw.trim()
            val marker = "ultimo estado lido em "
            val idx = line.indexOf(marker)
            if (idx >= 0) return parseValue(line.substring(idx + marker.length).trim(), timeZone)
        }
        return null
    }

    /** Formatos: epoch ms, ISO instant/offset/local, "yyyy-MM-dd HH:mm[:ss]",
     *  "dd/MM/yyyy HH:mm[:ss]" e Date.toString() ("Thu Dec 17 14:12:44 WET 2026"). */
    fun parseValue(value: String, timeZone: TimeZone = TimeZone.getDefault()): Long? {
        val v = value.substringBefore(";").trim()
        if (v.isEmpty() || v == "sem leitura") return null
        if (v.all { it.isDigit() } && v.length >= 12) return v.toLongOrNull()
        // ISO com fuso/instant
        runCatching { return Instant.parse(v).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(v).toInstant().toEpochMilli() }
        // ISO local / yyyy-MM-dd HH:mm[:ss] / dd/MM/yyyy HH:mm[:ss] (fuso local)
        val localPatterns = listOf(
            Regex("""(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})(?::(\d{2}))?"""),
            Regex("""(\d{2})/(\d{2})/(\d{4})[ ](\d{2}):(\d{2})(?::(\d{2}))?"""),
        )
        for ((index, pattern) in localPatterns.withIndex()) {
            val m = pattern.matchEntire(v) ?: continue
            val g = m.groupValues
            val (year, month, day) = if (index == 0)
                Triple(g[1].toInt(), g[2].toInt(), g[3].toInt())
            else Triple(g[3].toInt(), g[2].toInt(), g[1].toInt())
            return runCatching {
                LocalDateTime.of(year, month, day, g[4].toInt(), g[5].toInt(),
                    g[6].toIntOrNull() ?: 0)
                    .atZone(timeZone.toZoneId()).toInstant().toEpochMilli()
            }.getOrNull()
        }
        return parseJavaDateToString(v, timeZone)
    }

    private val MONTHS = mapOf(
        "Jan" to 1, "Feb" to 2, "Mar" to 3, "Apr" to 4, "May" to 5, "Jun" to 6,
        "Jul" to 7, "Aug" to 8, "Sep" to 9, "Oct" to 10, "Nov" to 11, "Dec" to 12)
    // Abreviaturas que o Date.toString() emite neste fuso e vizinhos.
    private val TZ_OFFSET_MIN = mapOf(
        "WET" to 0, "WEST" to 60, "GMT" to 0, "UTC" to 0, "BST" to 60,
        "CET" to 60, "CEST" to 120, "EET" to 120, "EEST" to 180)

    private fun parseJavaDateToString(v: String, timeZone: TimeZone): Long? {
        val m = Regex("""\w{3} (\w{3}) (\d{1,2}) (\d{2}):(\d{2}):(\d{2}) (\S+) (\d{4})""")
            .matchEntire(v) ?: return null
        val g = m.groupValues
        val month = MONTHS[g[1]] ?: return null
        val day = g[2].toInt(); val hour = g[3].toInt()
        val minute = g[4].toInt(); val second = g[5].toInt()
        val year = g[7].toInt()
        val offsetMin = TZ_OFFSET_MIN[g[6]]
        return runCatching {
            if (offsetMin != null) {
                LocalDateTime.of(year, month, day, hour, minute, second)
                    .toInstant(java.time.ZoneOffset.UTC).toEpochMilli() -
                    offsetMin * 60_000L
            } else {
                // Abreviatura desconhecida: interpretar no fuso local,
                // nunca assumir GMT (TimeZone.getTimeZone faz isso em silêncio).
                LocalDateTime.of(year, month, day, hour, minute, second)
                    .atZone(timeZone.toZoneId()).toInstant().toEpochMilli()
            }
        }.getOrNull()
    }
}

/**
 * Poda da série de sensores espaçada (council P2): verificar no máximo
 * 1x/hora em vez de reescrever ~3 MB a cada amostra acima do limite.
 * Retenção 15 dias aplicada nessa poda; teto de tamanho garantido
 * deitando fora as linhas mais antigas se a retenção não chegar.
 */
object SeriesPrunePolicy {
    const val MAX_BYTES = 3_000_000L
    const val CHECK_INTERVAL_MS = 3_600_000L // 1 hora
    const val RETENTION_MS = SensorSeries.RETENTION_MS

    fun shouldCheck(nowMs: Long, lastCheckMs: Long): Boolean =
        lastCheckMs <= 0L || nowMs < lastCheckMs ||
            nowMs - lastCheckMs >= CHECK_INTERVAL_MS

    fun needsPrune(fileBytes: Long, oldestTsMs: Long?, nowMs: Long): Boolean =
        fileBytes > MAX_BYTES ||
            (oldestTsMs != null && oldestTsMs < nowMs - RETENTION_MS)

    /** Retenção primeiro; depois teto de bytes pelo fim (mais recentes).
     *  Linhas ASCII: length+1 aproxima os bytes com o "\n". */
    fun pruneLines(lines: List<String>, nowMs: Long, maxBytes: Long = MAX_BYTES): List<String> {
        val cutoff = nowMs - RETENTION_MS
        val retained = lines.filter {
            (it.substringBefore(";").toLongOrNull() ?: 0L) >= cutoff
        }
        var bytes = retained.sumOf { it.length + 1L }
        if (bytes <= maxBytes) return retained
        var start = 0
        while (start < retained.size - 1 && bytes > maxBytes) {
            bytes -= retained[start].length + 1L
            start++
        }
        return retained.subList(start, retained.size)
    }
}
