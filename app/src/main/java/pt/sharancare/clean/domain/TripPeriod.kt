package pt.sharancare.clean.domain

import java.util.Calendar
import java.util.TimeZone

/**
 * Viagem Hoje/7/30 (3.0.10, bug foto 26/12): os KPIs de «Hoje»
 * mostravam — porque só contavam viagens já fechadas começadas hoje;
 * a viagem em curso (ainda não guardada) e a terminada hoje mas
 * começada ontem ficavam fora. Regra nova, pura/testável:
 * - Hoje = dia civil local (meia-noite no fuso do equipamento).
 * - Conta viagens que se sobrepõem ao período (terminaram dentro
 *   dele), com distância/tempo completos da viagem.
 * - Soma a viagem em curso quando ligada (distância/litros reais
 *   acumulados), sem a guardar nem duplicar: quem chama só a passa
 *   com ligação ativa e valores > 0.
 * - Média: ponderada litros/km como sempre (curtas/GPS fora quando
 *   há viagens longas OBD); a viagem em curso entra nos totais.
 */
object TripPeriod {
    data class Current(val distanceKm: Double, val durationMin: Double,
                       val litres: Double)
    data class Kpis(val distanceKm: Double, val durationMin: Double,
                    val avgSpeedKmh: Double?, val avgL100: Double?,
                    val tripCount: Int, val includesCurrent: Boolean) {
        val hasData: Boolean get() = tripCount > 0 || includesCurrent
    }

    fun periodStartMs(periodDays: Int, nowMs: Long,
                      tz: TimeZone = TimeZone.getDefault()): Long =
        if (periodDays == 1) {
            val cal = Calendar.getInstance(tz)
            cal.timeInMillis = nowMs
            cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
            cal.timeInMillis
        } else nowMs - periodDays * 86_400_000L

    /** Viagens do período: sobreposição, não só início (viagem que
     *  atravessa a meia-noite e termina hoje conta em Hoje). */
    fun tripsInPeriod(trips: List<TripSummary>, periodDays: Int,
                      nowMs: Long, tz: TimeZone = TimeZone.getDefault()):
            List<TripSummary> {
        val start = periodStartMs(periodDays, nowMs, tz)
        return trips.filter { it.endedAtMs >= start && it.startedAtMs <= nowMs }
    }

    fun kpis(trips: List<TripSummary>, periodDays: Int, nowMs: Long,
             current: Current?, tz: TimeZone = TimeZone.getDefault()): Kpis {
        val period = tripsInPeriod(trips, periodDays, nowMs, tz)
        val cur = current?.takeIf { it.distanceKm > 0.0 || it.durationMin > 0.0 }
        val dist = period.sumOf { it.distanceKm } + (cur?.distanceKm ?: 0.0)
        val dur = period.sumOf { it.durationMin } + (cur?.durationMin ?: 0.0)
        val avgSpeed = if (dur > 0 && dist > 0) dist / (dur / 60.0) else null
        val avgL100 = if (cur == null) Consumption.weightedAverage(period)
        else {
            // Mesma seleção da média ponderada + viagem em curso.
            val obd = period.filter { it.distanceSource != "GPS resumo" }
            val long = obd.filter { it.distanceKm >= 5.0 }
            val use = if (long.isNotEmpty()) long else obd
            Consumption.litresPer100(
                use.sumOf { Consumption.correctedLitres(
                    it.startedAtMs, it.litresEstimated, it.calcVersion) } + cur.litres,
                use.sumOf { it.distanceKm } + cur.distanceKm)
        }
        return Kpis(dist, dur, avgSpeed, avgL100, period.size, cur != null)
    }
}

/**
 * Identidade canónica dos ficheiros Drive (3.0.10): com duplicados
 * do mesmo nome na pasta, escreve-se só num — o memorizado por
 * documentId se ainda existir, senão o mais recente (desempate
 * estável pelo documentId). Nunca criar outro se já existe um, e
 * nunca escrever em todos (duplicados velhos não são apagados sem
 * ordem; ficam ignorados e contados para o estado visível).
 */
object DriveCanonical {
    data class Child(val docId: String, val name: String, val modifiedMs: Long)

    fun choose(children: List<Child>, name: String, storedDocId: String?): Child? {
        val found = children.filter { it.name == name }
        if (found.isEmpty()) return null
        storedDocId?.let { id -> found.firstOrNull { it.docId == id }?.let { return it } }
        return found.sortedWith(
            compareByDescending<Child> { it.modifiedMs }.thenBy { it.docId }).first()
    }

    fun duplicateCount(children: List<Child>, name: String): Int =
        (children.count { it.name == name } - 1).coerceAtLeast(0)
}
