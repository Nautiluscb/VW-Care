package pt.sharancare.clean.domain

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

enum class Source { ECU, ECU_UDS, ESTIMATIVA, SEM_LEITURA }
enum class Confidence { ALTA, MEDIA, BAIXA, NENHUMA }

/** Leitura com timestamp: sem resposta nova, expira e volta a "sem leitura". */
data class Reading(
    val value: Double?,
    val source: Source = Source.SEM_LEITURA,
    val confidence: Confidence = Confidence.NENHUMA,
    val atMs: Long = 0L,
) {
    fun fresh(nowMs: Long, maxAgeMs: Long): Boolean = value != null && nowMs - atMs <= maxAgeMs
    fun orExpired(nowMs: Long, maxAgeMs: Long): Reading =
        if (maxAgeMs > 0 && fresh(nowMs, maxAgeMs)) this else NONE
    companion object { val NONE = Reading(null) }
}

data class DpfState(
    val sootGrams: Reading = Reading.NONE,
    val regenDurationMin: Reading = Reading.NONE,
    val kmSinceRegen: Reading = Reading.NONE,
    val diffPressureKpa: Reading = Reading.NONE,
    val exhaustTempC: Reading = Reading.NONE,
    val ashLitres: Reading = Reading.NONE,
    val ashGrams: Reading = Reading.NONE,
    val ashLimitGrams: Reading = Reading.NONE,
    val adblueRangeKm: Reading = Reading.NONE,
    val adblueLevelPct: Reading = Reading.NONE,
    val adblueLitres: Reading = Reading.NONE,
    val fuelLevelPct: Reading = Reading.NONE,
    val fuelLevelLitres: Reading = Reading.NONE,
    val fuelRangeKm: Reading = Reading.NONE, // 100C raw/10 PROVADO 20/12
    val fuelRate111A: Reading = Reading.NONE, // 111A /100 validado carga 26/12
    val torqueNm: Reading = Reading.NONE, // 1047 s16/10 candidato forte 26/12
    val regenActiveConfirmed: Boolean = false,
    val regenProbable: Boolean = false,
) {
    fun expired(nowMs: Long, maxAgeMs: Long = PollBudget.DPF_EXPIRY_MS): DpfState {
        // Devil P0: expired(now,0) tem de apagar TUDO (desligar); campos
        // lentos só têm 300 s em expiração normal.
        // Expiração > período lento (300 s) x margem: 360 s (notas 16/12).
        val slowAge = if (maxAgeMs == 0L) 0L else PollBudget.SLOW_EXPIRY_MS
        return copy(
        sootGrams = sootGrams.orExpired(nowMs, maxAgeMs),
        regenDurationMin = regenDurationMin.orExpired(nowMs, maxAgeMs),
        kmSinceRegen = kmSinceRegen.orExpired(nowMs, maxAgeMs),
        diffPressureKpa = diffPressureKpa.orExpired(nowMs, slowAge),
        exhaustTempC = exhaustTempC.orExpired(nowMs, if (maxAgeMs == 0L) 0L else PollBudget.DPF_EXPIRY_MS),
        ashLitres = ashLitres.orExpired(nowMs, slowAge),
        ashGrams = ashGrams.orExpired(nowMs, slowAge),
        ashLimitGrams = ashLimitGrams.orExpired(nowMs, slowAge),
        adblueRangeKm = adblueRangeKm.orExpired(nowMs, slowAge),
        adblueLevelPct = adblueLevelPct.orExpired(nowMs, if (maxAgeMs == 0L) 0L else PollBudget.DPF_EXPIRY_MS),
        adblueLitres = adblueLitres.orExpired(nowMs, if (maxAgeMs == 0L) 0L else PollBudget.DPF_EXPIRY_MS),
        fuelLevelPct = fuelLevelPct.orExpired(nowMs, slowAge),
        fuelLevelLitres = fuelLevelLitres.orExpired(nowMs, slowAge),
        fuelRangeKm = fuelRangeKm.orExpired(nowMs, slowAge),
        fuelRate111A = fuelRate111A.orExpired(nowMs, if (maxAgeMs == 0L) 0L else PollBudget.DPF_EXPIRY_MS),
        torqueNm = torqueNm.orExpired(nowMs, slowAge),
        // maxAgeMs=0 (desligar) apaga TUDO incl. flags, mesmo com
        // timestamp == now (fresh(now,0) seria true: bug Gemini P0).
        regenActiveConfirmed = maxAgeMs > 0 && regenActiveConfirmed &&
            (regenDurationMin.fresh(nowMs, maxAgeMs) || sootGrams.fresh(nowMs, maxAgeMs)),
        regenProbable = maxAgeMs > 0 && regenProbable &&
            (regenDurationMin.fresh(nowMs, maxAgeMs) || sootGrams.fresh(nowMs, maxAgeMs)),
        )
    }
}

enum class RegenPhase { DESCONHECIDO, NORMAL, A_APROXIMAR, RECOMENDADO_TRAJETO_LONGO, PROVAVEL, ATIVA, CONCLUIDA, INTERROMPIDA }
enum class TriangleColor { AZUL, AMBAR_PROVAVEL, VERMELHO_PULSANTE, CINZENTO }

/** Vermelho confirmado tem prioridade; cinzento só sem leitura. */
fun triangleColor(connected: Boolean, dpf: DpfState, nowMs: Long): TriangleColor {
    val d = dpf.expired(nowMs)
    return when {
        d.regenActiveConfirmed -> TriangleColor.VERMELHO_PULSANTE
        d.regenProbable -> TriangleColor.AMBAR_PROVAVEL
        !connected -> TriangleColor.CINZENTO
        !d.sootGrams.fresh(nowMs, PollBudget.DPF_EXPIRY_MS) && !d.regenDurationMin.fresh(nowMs, PollBudget.DPF_EXPIRY_MS) &&
            !d.kmSinceRegen.fresh(nowMs, PollBudget.DPF_EXPIRY_MS) -> TriangleColor.CINZENTO
        else -> TriangleColor.AZUL
    }
}

fun regenPhase(dpf: DpfState, interrupted: Boolean = false, justCompleted: Boolean = false): RegenPhase {
    if (interrupted) return RegenPhase.INTERROMPIDA
    if (dpf.regenActiveConfirmed) return RegenPhase.ATIVA
    if (dpf.regenProbable) return RegenPhase.PROVAVEL
    if (justCompleted) return RegenPhase.CONCLUIDA
    val soot = dpf.sootGrams.value ?: return RegenPhase.DESCONHECIDO
    return when {
        soot >= 24.0 -> RegenPhase.RECOMENDADO_TRAJETO_LONGO
        soot >= 18.0 -> RegenPhase.A_APROXIMAR
        else -> RegenPhase.NORMAL
    }
}

/**
 * Evidência de regeneração por pós-injeção (DIDs 163B/167D, por validar):
 * - 1 leitura !=0 = provável; sustentada (>=2 leituras seguidas) = confirmada;
 * - fim após 25 s sem pós-injeção, ou distância desde a última voltar a 0;
 * - duração calculada pela app desde a deteção, não por DID assumido;
 * - estado bruto/duração residual nunca decidem (só log).
 */
class RegenEvidence {
    private var firstNonZeroMs: Long = -1
    private var lastNonZeroMs: Long = -1
    private var consecutive = 0
    var confirmed: Boolean = false
        private set

    fun durationMin(nowMs: Long): Double? =
        if (firstNonZeroMs < 0) null else (nowMs - firstNonZeroMs) / 60_000.0

    /** postInj: valores lidos (null = DID sem resposta). Devolve confirmado to provável. */
    fun update(nowMs: Long, postInj: List<Long?>, kmSinceRegen: Double?): Pair<Boolean, Boolean> {
        val read = postInj.filterNotNull()
        if (kmSinceRegen != null && kmSinceRegen == 0.0 && firstNonZeroMs >= 0) reset()
        if (read.any { it != 0L }) {
            if (firstNonZeroMs < 0) firstNonZeroMs = nowMs
            lastNonZeroMs = nowMs
            consecutive++
        } else if (read.isNotEmpty()) {
            consecutive = 0
            if (firstNonZeroMs >= 0 && nowMs - lastNonZeroMs > 25_000) reset()
        }
        confirmed = firstNonZeroMs >= 0 && (consecutive >= 2 || confirmed) &&
            nowMs - lastNonZeroMs <= 25_000
        val probable = !confirmed && firstNonZeroMs >= 0 && nowMs - lastNonZeroMs <= 25_000
        return confirmed to probable
    }

    fun reset() { firstNonZeroMs = -1; lastNonZeroMs = -1; consecutive = 0; confirmed = false }
}

/** Só som/interrupção com motor desligado confirmado e ECU ainda a responder. */
class RegenTracker {
    var activeConfirmed: Boolean = false
        private set
    var interrupted: Boolean = false
        private set
    var justCompleted: Boolean = false
        private set
    var stoppedSeconds: Double = 0.0
        private set
    private var stoppedNotified = false
    private var completedAtMs: Long = 0

    fun update(
        nowMs: Long,
        confirmed: Boolean,
        probable: Boolean,
        rpm: Double?,
        speedKmh: Double?,
        ecuResponding: Boolean,
        dtSeconds: Double = 1.0,
        evidenceFresh: Boolean = true,
    ): List<String> {
        val events = mutableListOf<String>()
        if (justCompleted && nowMs - completedAtMs > 10 * 60_000) justCompleted = false
        if (!ecuResponding) return events // perda de ligação nunca é "motor desligado"
        val engineOffConfirmed = rpm != null && rpm < 50
        if (confirmed && !activeConfirmed) {
            activeConfirmed = true; interrupted = false; stoppedSeconds = 0.0; stoppedNotified = false
            events += "iniciou"
        }
        if (activeConfirmed) {
            when {
                engineOffConfirmed -> {
                    activeConfirmed = false; interrupted = true; stoppedSeconds = 0.0
                    events += "interrompeu_motor_desligado"
                }
                // Fim só com evidência DPF fresca (pós-injeção zero sustentado
                // ou distância reset) e motor a trabalhar: sem leitura UDS
                // o estado fica desconhecido, nunca «concluiu».
                !confirmed && !probable && evidenceFresh && rpm != null && rpm >= 50 -> {
                    activeConfirmed = false; justCompleted = true; completedAtMs = nowMs; stoppedSeconds = 0.0
                    events += "concluiu"
                }
                confirmed -> {
                    if ((speedKmh ?: 99.0) < 2.0) {
                        stoppedSeconds += dtSeconds
                        if (stoppedSeconds >= 8.0 && !stoppedNotified) {
                            stoppedNotified = true; events += "parado_a_regenerar"
                        }
                    } else { stoppedSeconds = 0.0; stoppedNotified = false }
                }
            }
        }
        return events
    }

    fun clearInterrupted() { interrupted = false }
}

enum class RegenChime { INICIO, FIM }

/** Anti-repetição dos sinais acústicos: uma vez por transição confirmada,
 *  sem repetir se a evidência oscilar (ex.: falha UDS breve a meio).
 *  Primeira confirmação da sessão toca uma vez — Rafael pode ter aberto
 *  a app já a regenerar e fica a saber sem olhar para o ecrã. */
class RegenChimeGate {
    private var lastStartMs = -1L
    private var lastEndMs = -1L
    fun decide(event: String, nowMs: Long, enabled: Boolean): RegenChime? {
        if (!enabled) return null
        return when (event) {
            "iniciou" -> if (lastStartMs < 0 || nowMs - lastStartMs >= DEBOUNCE_MS) {
                lastStartMs = nowMs; RegenChime.INICIO
            } else null
            "concluiu" -> if (lastEndMs < 0 || nowMs - lastEndMs >= DEBOUNCE_MS) {
                lastEndMs = nowMs; RegenChime.FIM
            } else null
            else -> null // interrupção tem som próprio, mais urgente
        }
    }
    companion object { const val DEBOUNCE_MS = 180_000L }
}

/** Allowlist só-leitura ESTRITA (Gemini P0 + auditoria): AT exatos,
 *  sessões 1003/1001, Mode 01 (PIDs hex + contagem ELM opcional),
 *  03/07 exatos, 09+PID, UDS 19/22 (DIDs hex), 3E00. Prefixo não
 *  chega: "22114F\r04", "010CXYZ" ou minúsculas são rejeitados —
 *  o Relay escreve cmd+"\r" no ELM, um sufixo escondido executava. */
fun isReadOnlyCommand(cmd: String): Boolean =
    cmd in READ_ONLY_AT || cmd == "1003" || cmd == "1001" || cmd == "3E00" ||
        cmd == "03" || cmd == "07" || cmd == "0A" ||
        Regex("^01([0-9A-F]{2})+[0-9]?$").matches(cmd) ||
        Regex("^09[0-9A-F]{2}$").matches(cmd) ||
        Regex("^19[0-9A-F]{2}([0-9A-F]{2})?$").matches(cmd) ||
        Regex("^22([0-9A-F]{4})+$").matches(cmd) ||
        Tp20.isProbeCommand(cmd)
/** Relay: além da allowlist só-leitura, VIN nunca sai — nem isolado
 *  (0902/22F190) nem escondido em multi-DID (22F187F190, 22F190F187).
 *  Payloads com comandos embutidos já falham isReadOnlyCommand. */
fun isRelayCommandAllowed(cmd: String): Boolean {
    // TP2.0 raw é interno à sondagem; nunca via Relay.
    if (Tp20.isProbeCommand(cmd)) return false
    if (!isReadOnlyCommand(cmd) || cmd == "0902") return false
    if (cmd.startsWith("22")) {
        val dids = cmd.drop(2).chunked(4)
        if (dids.any { it == "F190" }) return false
    }
    return true
}
private val READ_ONLY_AT = setOf(
    "ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP6", "ATSP0", "ATAT1",
    "ATCAF1", "ATCAF0", "ATV1", "ATV0", "ATH1", "ATAT0", "ATST96", "ATSTFF", "ATST32", "ATAT2", "ATRV", "ATSH7E0", "ATSH7DF", "ATSH714", "ATCRA7E8", "ATCRA77E",
    "ATCRA", "ATFCSD300000", "ATFCSM1", "ATFCSM0",
    // 3.0.12 Módulos integrado: headers exatos dos 19 módulos (só leitura).
    "ATSH7E0", "ATCRA7E8", "ATFCSH7E0", "ATSH713", "ATCRA77D", "ATFCSH713", "ATSH746", "ATCRA7B0", "ATFCSH746", "ATSH70E", "ATCRA778", "ATFCSH70E", "ATSH762", "ATCRA7CC", "ATFCSH762", "ATSH715", "ATCRA77F", "ATFCSH715", "ATSH70C", "ATCRA776", "ATFCSH70C", "ATSH714", "ATCRA77E", "ATFCSH714", "ATSH710", "ATCRA77A", "ATFCSH710", "ATSH711", "ATCRA77B", "ATFCSH711", "ATSH748", "ATCRA7B2", "ATFCSH748", "ATSH712", "ATCRA77C", "ATFCSH712", "ATSH749", "ATCRA7B3", "ATFCSH749", "ATSH717", "ATCRA781", "ATFCSH717", "ATSH767", "ATCRA7D1", "ATFCSH767", "ATSH773", "ATCRA7DD", "ATFCSH773", "ATSH75A", "ATCRA7C4", "ATFCSH75A", "ATSH75B", "ATCRA7C5", "ATFCSH75B", "ATSH75E", "ATCRA7C8", "ATFCSH75E")

/** Reconexão com backoff exponencial e log sem spam (log real 14/12:
 *  reconexões a cada 8 s durante dezenas de minutos enchiam o log). */
object ReconnectPolicy {
    fun delayMs(attempt: Int): Long =
        minOf(8_000L shl attempt.coerceIn(0, 6), 300_000L)
    fun shouldLog(attempt: Int): Boolean = attempt <= 2 || attempt % 10 == 0
}

/** PID omitido repetidamente em multi-PID sai da rotação nesta sessão. */
class PidBlacklist(private val maxMisses: Int = 3) {
    private val misses = mutableMapOf<Int, Int>()
    // 3.0.11: NO DATA explícito (ex. PID 62 repetido 26/12) bloqueia
    // já nesta sessão/módulo; reset de menu não o revive.
    private val noData = mutableSetOf<Int>()
    fun noteNoData(pid: Int) { noData += pid }
    fun isNoData(pid: Int): Boolean = pid in noData
    fun note(wanted: List<Int>, got: Set<Int>) {
        wanted.forEach { pid ->
            if (pid in got) misses.remove(pid)
            else misses[pid] = (misses[pid] ?: 0) + 1
        }
    }
    fun blocked(pid: Int): Boolean = pid in noData || (misses[pid] ?: 0) >= maxMisses
    fun missCount(pid: Int): Int = misses[pid] ?: 0
    fun reset() = misses.clear()
    fun filter(pids: List<Int>): List<Int> = pids.filter { !blocked(it) }
}

/** Blacklist DIDs de sondagem (auditoria polling): NRC 0x31
 *  (requestOutOfRange) = DID não existe neste módulo/sessão: bloquear
 *  já nesta sessão em vez de pagar timeout em cada ciclo lento
 *  (406B/29B1/1ABF...). NO DATA/timeout: 3 strikes. DIDs essenciais
 *  DPF nunca entram aqui (quem chama decide). Reset ao religar. */
class DidBlacklist(private val maxMisses: Int = 3) {
    // Chave por módulo+DID (0.8.5 council): NRC31 no quadrante 714 não
    // pode bloquear o mesmo DID no motor 7E0 e vice-versa (F42F/2206).
    private val misses = mutableMapOf<String, Int>()
    private val nrc31 = mutableSetOf<String>()
    private fun key(module: String, did: Int) = "$module:$did"
    fun note(did: Int, value: Long?, nrc: Int?, module: String = "7E0") {
        val k = key(module, did)
        when {
            value != null -> { misses.remove(k); nrc31.remove(k) }
            nrc == 0x31 -> nrc31 += k
            else -> misses[k] = (misses[k] ?: 0) + 1
        }
    }
    fun blocked(did: Int, module: String = "7E0"): Boolean =
        key(module, did) in nrc31 || (misses[key(module, did)] ?: 0) >= maxMisses
    fun reset() { misses.clear(); nrc31.clear() }
    fun unblock(dids: Collection<Int>, module: String? = null) {
        if (module != null) dids.forEach {
            misses.remove(key(module, it)); nrc31.remove(key(module, it)) }
        else dids.forEach { did ->
            misses.keys.removeAll { it.endsWith(":$did") }
            nrc31.removeAll { it.endsWith(":$did") } } }
}

object Consumption {
    // AFR diesel varia com a carga: ralenti muito pobre (~44: MAF 7,72 g/s
    // -> 0,76 L/h vs 0,8 quadrante), em carga ~22 (viagem 100,7 km guardou
    // 8,70 L = 8,64 L/100 com AFR 22; AFR fixo 44 da 0.1.12 deu metade:
    // média 4,3 vs 8,5 a 16/12). Interpolar pelo ar por rotação (g/rev).
    /** AFR por ar/rotação (auditoria 1: ralenti muito pobre ~62 em
     *  carga mínima; ponto calibrado quadrante MAF 7,72@835rpm =
     *  0,55 g/rev -> AFR 44 -> 0,76 L/h vs 0,8 mostrador; carga
     *  >=1,0 g/rev -> 22). Curva passa pelos dois: 62 só abaixo de
     *  0,30 g/rev, senão o ralenti real dava 0,54 L/h (errado). */
    // 0.8.7 (fórmulas outras apps públicas: enviroCar/Torque/OBDb):
    // diesel AFR = 14,5*lambda, lambda ~3 ralenti, ~2 cruzeiro.
    // Curva recalibrada sessão ao vivo 20/12: MAF 9,52@829rpm ralenti
    // dava 1,13 L/h (excessivo, quadrante 0,8) com AFR 36,7 da curva
    // antiga; AFR real implícito ~51. Pontos: 0,55g/rev->52,
    // 1,0->29 (lambda2), >=1,4->22. Densidade gasóleo 832 g/L.
    fun afrFor(mafGs: Double, rpm: Double): Double {
        val perRev = if (rpm > 300) mafGs / (rpm / 60.0) else 1.0
        // 3.0.8 auditoria 25/12: patamar pobre até 0,75 g/rev.
        // MAF 9,52@829 (0,69 g/rev) -> AFR ~56 -> ~0,74 L/h,
        // quadrante 0,7-0,8 (curva antiga dava ~0,92). Em carga
        // mantém lambda~2 a 1,0 g/rev e AFR 22 >=1,4 g/rev.
        return when {
            perRev <= 0.30 -> 62.0
            perRev < 0.75 -> 62.0 - (perRev - 0.30) / 0.45 * 7.0
            perRev < 1.00 -> 55.0 - (perRev - 0.75) / 0.25 * 26.0
            perRev >= 1.40 -> 22.0
            else -> 29.0 - (perRev - 1.00) / 0.40 * 7.0
        }
    }
    fun litresPerHourFromMaf(mafGs: Double, rpm: Double = 0.0): Double {
        if (mafGs <= 0) return 0.0
        return mafGs * 3600.0 / (afrFor(mafGs, rpm) * 832.0)
    }
    /** MAF+lambda real (PID 34 wideband, gama <2: útil em carga,
     *  satura ao ralenti diesel lambda~3 — aí cai para a curva). */
    fun litresPerHourFromMafLambda(mafGs: Double, lambda: Double?): Double? {
        if (mafGs <= 0 || lambda == null || lambda !in 0.8..1.99) return null
        return mafGs * 3600.0 / (14.5 * lambda * 832.0)
    }
    /** Quantidade injetada mg/curso -> L/h (4 cil, 4 tempos). */
    fun litresPerHourFromInjection(mgPerStroke: Double, rpm: Double): Double =
        if (mgPerStroke <= 0 || rpm <= 0) 0.0
        else mgPerStroke * 4.0 * rpm / 120.0 * 3.6 / 832.0
    const val CURRENT_CALC_VERSION = 5 // 5=3.0.11 caudal 111A medido principal, MAF ≈ fallback

    fun litresPer100(litres: Double, km: Double): Double? =
        if (km > 0.5 && litres >= 0) litres / km * 100.0 else null

    fun instantL100(litresPerHour: Double, speedKmh: Double): Double? =
        if (speedKmh >= 5) litresPerHour / speedKmh * 100.0 else null

    fun averageFromFuelEntries(entries: List<Pair<Double, Double>>): Double? {
        if (entries.size < 2) return null
        val sorted = entries.sortedBy { it.second }
        val km = sorted.last().second - sorted.first().second
        val litres = sorted.drop(1).sumOf { it.first }
        return litresPer100(litres, km)
    }

    /**
     * Calibração real: litros abastecidos entre o 1.º e o último registo
     * vs litros estimados nas viagens desse período. Null = sem calibração ainda.
     * entries: (tsMs, litros); tripLitres: (startedAtMs, litros estimados brutos)
     */
    fun calibrationFactor(
        entries: List<Pair<Long, Double>>,
        tripLitres: List<Pair<Long, Double>>,
    ): Double? {
        if (entries.size < 2) return null
        val sorted = entries.sortedBy { it.first }
        val real = sorted.drop(1).sumOf { it.second }
        val estimated = tripLitres
            .filter { it.first in sorted.first().first..sorted.last().first }
            .sumOf { it.second }
        if (real < 10.0 || estimated < 5.0) return null
        return (real / estimated).coerceIn(0.4, 1.6)
    }

    /** Calibração 3.0.8 com cobertura (auditoria 25/12): fator
     *  real/estimado só com abastecimentos e viagens que cubram
     *  60-125% do vão de odómetro entre 1.º/último abastecimento,
     *  >=15 L reais e >=10 L estimados. Litros de viagem guardados
     *  são brutos (sem calibração) e correctedLitres usa calcVersion
     *  de cada viagem: aplicar o fator à média é uma só vez, sem
     *  dupla contagem. Sem cobertura = sem fator (null), nunca
     *  fator coagido a partir de dados fracos.
     *  entries: (tsMs, litros, odometerKm). */
    data class Calibration(val factor: Double, val coverageKm: Double,
                           val realLitres: Double, val estimatedLitres: Double)
    fun calibration(entries: List<Triple<Long, Double, Double>>,
                    trips: List<TripSummary>): Calibration? {
        if (entries.size < 2) return null
        val sorted = entries.sortedBy { it.first }
        val spanKm = sorted.last().third - sorted.first().third
        if (spanKm < 50.0) return null
        val real = sorted.drop(1).sumOf { it.second }
        val window = trips.filter {
            it.startedAtMs in sorted.first().first..sorted.last().first &&
                it.distanceSource != "GPS resumo" }
        val estimated = window.sumOf {
            correctedLitres(it.startedAtMs, it.litresEstimated, it.calcVersion) }
        val tripKm = window.sumOf { it.distanceKm }
        val coverage = tripKm / spanKm
        if (real < 15.0 || estimated < 10.0) return null
        if (coverage !in 0.60..1.25) return null
        val factor = real / estimated
        if (factor !in 0.5..1.5) return null
        return Calibration(factor, coverage, real, estimated)
    }

    // Causa raiz média metade (16/12): litros antigos estavam CERTOS
    // (8,70 L/100,7 km=8,64); dividir por 2 na leitura estragava-os.
    // Só viagens 0.1.12-0.1.15 (AFR fixo 44) guardaram ~metade: x2 nelas.
    const val AFR44_START_MS = 1_797_370_500_000L // 2026-12-15 21:35 UTC
    const val AFR44_END_MS = 1797431340000L // 2026-12-16 14:29 UTC (ultima viagem AFR44)
    fun correctedLitres(startedAtMs: Long, litres: Double, calcVersion: Int = 1): Double =
        // calcVersion>=2 (0.1.20: AFR por carga + suavização) já nasce
        // corrigido: nunca x2, mesmo dentro da janela histórica.
        if (calcVersion < 2 &&
            startedAtMs in AFR44_START_MS until AFR44_END_MS) litres * 2.0 else litres

    /** Média ponderada total litros/total km (nunca média de médias).
     *  Viagens <5 km ficam fora da média de período: ralenti/arranque a
     *  frio dominam e distorcem (16/12: 18,5-33,9 L/100 em 0,8-4,2 km
     *  contra 8,3/8,5 do quadrante). Se só houver curtas, usa-as todas. */
    fun weightedAverage(trips: List<TripSummary>): Double? {
        // Auditoria 1: distância "GPS resumo" fora da média (viés
        // provado 16/12); sem viagens OBD não há média, não se inventa.
        val obd = trips.filter { it.distanceSource != "GPS resumo" }
        val long = obd.filter { it.distanceKm >= 5.0 }
        val use = if (long.isNotEmpty()) long else obd
        if (use.isEmpty()) return null
        return litresPer100(
            use.sumOf { correctedLitres(it.startedAtMs, it.litresEstimated, it.calcVersion) },
            use.sumOf { it.distanceKm })
    }
    /** Topo "30d >=5km": estrito — só OBD e >=5 km; senão null (—),
     *  nunca média de curtas/GPS com rótulo >=5km (Gemini P0). */
    /** Topo com fallback equipamento novo/K706: sem viagens locais
     *  >=5km/30d usa média fundida da nuvem (agregados+detalhe
     *  importado) ou última sessão; — só sem dados nenhuns. */
    /** Média topo = média global de TODOS os registos (agregados +
     *  detalhe fundido da nuvem); sem agregados, todos os registos
     *  locais ponderados. Nunca só 30 dias. */
    fun globalTopAverage(trips: List<TripSummary>,
                         mergedGlobalAvg: Double?): Double? =
        mergedGlobalAvg?.takeIf { it in 2.0..25.0 }
            ?: weightedAverage(trips)?.takeIf { it in 2.0..25.0 }
    /** Média global retro-calibrada pelos abastecimentos (3.0.8):
     *  agregados/detalhe guardam litros estimados brutos, por isso
     *  o fator entra uma única vez aqui. Sem fator com cobertura,
     *  média estimada sem calibrar. */
    fun calibratedGlobalAverage(trips: List<TripSummary>,
                                mergedGlobalAvg: Double?,
                                calibrationFactor: Double?): Double? {
        val avg = globalTopAverage(trips, mergedGlobalAvg) ?: return null
        val f = calibrationFactor?.takeIf { it in 0.5..1.5 } ?: return avg
        return (avg * f).takeIf { it in 2.0..25.0 } ?: avg
    }
    fun topAverageWithFallback(trips: List<TripSummary>, nowMs: Long,
                               mergedGlobalAvg: Double?,
                               lastSessionAvg: Double?): Double? =
        globalTopAverage(trips, mergedGlobalAvg)
            ?: lastSessionAvg?.takeIf { it in 2.0..25.0 }
    fun topAverage30d(trips: List<TripSummary>, nowMs: Long): Double? {
        val use = trips.filter { it.startedAtMs > nowMs - 30L * 86_400_000 &&
            it.distanceKm >= 5.0 && it.distanceSource != "GPS resumo" }
        if (use.isEmpty()) return null
        return litresPer100(
            use.sumOf { correctedLitres(it.startedAtMs, it.litresEstimated, it.calcVersion) },
            use.sumOf { it.distanceKm })
    }
}

enum class TripType(val label: String) {
    URBANO_CURTO("Urbano curto"), URBANO("Urbano"), ESTRADA("Estrada"),
    AUTOESTRADA("Autoestrada"), MISTO("Misto")
}

data class TripSummary(
    val id: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val distanceKm: Double,
    val durationMin: Double,
    val avgSpeedKmh: Double,
    val maxSpeedKmh: Double,
    val stops: Int,
    val litresEstimated: Double,
    val type: TripType,
    val urbanPct: Double,
    val roadPct: Double,
    val motorwayPct: Double,
    val origin: String,
    val distanceSource: String = "OBD",
    val calcVersion: Int = 1, // 1=legado; 2=0.1.20+; 3=0.8.7; 4=3.0.8 AFR; 5=3.0.11 111A
) {
    val consumptionL100: Double? get() = Consumption.litresPer100(
        Consumption.correctedLitres(startedAtMs, litresEstimated, calcVersion), distanceKm)
}

/** Resumo das últimas viagens (3.0.7, pedido Rafael no K706):
 *  mais recentes primeiro, máx. 4. Velocidade média guardada manda;
 *  sem ela deriva distância/duração; sem dados, null (ecrã mostra —). */
object TripHistory {
    fun last(trips: List<TripSummary>, count: Int = 4): List<TripSummary> =
        trips.sortedByDescending { it.startedAtMs }.take(count.coerceAtLeast(0))

    fun avgSpeedKmh(trip: TripSummary): Double? = when {
        trip.avgSpeedKmh > 0 -> trip.avgSpeedKmh
        trip.distanceKm > 0 && trip.durationMin > 0 ->
            trip.distanceKm / (trip.durationMin / 60.0)
        else -> null
    }
}

/** Suavização outliers MAF/caudal (auditoria 1: picos 18-27 g/s a
 *  ~900-1600 rpm no log 16/12 inflacionavam litros integrados).
 *  Mediana de 3 amostras: pico isolado cai; subida sustentada passa
 *  com 1 amostra de atraso. Sem inventar: devolve valores lidos. */
class MafSmoother {
    private val window = ArrayDeque<Double>()
    fun smooth(value: Double): Double {
        window.addLast(value)
        while (window.size > 3) window.removeFirst()
        val sorted = window.sorted()
        return sorted[sorted.size / 2]
    }
    fun reset() = window.clear()
}

object TripClassifier {
    fun classify(
        distanceKm: Double, durationMin: Double, avgSpeedKmh: Double,
        maxSpeedKmh: Double, urbanPct: Double, motorwayPct: Double,
    ): TripType = when {
        distanceKm < 8 && avgSpeedKmh < 35 -> TripType.URBANO_CURTO
        motorwayPct >= 55 && maxSpeedKmh >= 95 -> TripType.AUTOESTRADA
        urbanPct >= 65 && avgSpeedKmh < 40 -> TripType.URBANO
        avgSpeedKmh >= 55 && urbanPct < 35 -> TripType.ESTRADA
        durationMin >= 25 && urbanPct in 25.0..65.0 -> TripType.MISTO
        avgSpeedKmh < 40 -> TripType.URBANO
        else -> TripType.ESTRADA
    }

    fun bandPercents(urbanKm: Double, roadKm: Double, motorwayKm: Double): Triple<Double, Double, Double> {
        val total = max(0.0001, urbanKm + roadKm + motorwayKm)
        return Triple(urbanKm / total * 100, roadKm / total * 100, motorwayKm / total * 100)
    }
}

data class Alert(val severity: Int, val title: String, val detail: String)

fun buildAlerts(
    dpf: DpfState, phase: RegenPhase, stoppedRegenerating: Boolean,
    dtcCount: Int?, coolantC: Double?, voltage: Double?, shortTripSharePct: Double?,
    connected: Boolean,
): List<Alert> {
    val out = mutableListOf<Alert>()
    if (!connected) out += Alert(1, "Sem ligação à ECU", "Verifica o adaptador OBD II e a ignição. Sem leitura, sem valores inventados.")
    if (phase == RegenPhase.ATIVA && stoppedRegenerating)
        out += Alert(2, "Parado a regenerar", "Não desligues já o motor. Se for seguro e legal, continua a conduzir de forma estável mais alguns minutos.")
    if (phase == RegenPhase.INTERROMPIDA)
        out += Alert(2, "Regeneração interrompida", "Completa-a no próximo trajeto longo e estável. Nunca com o motor a trabalhar em garagem fechada.")
    if (phase == RegenPhase.RECOMENDADO_TRAJETO_LONGO)
        out += Alert(1, "DPF a precisar de trajeto longo", "Fuligem elevada. Faz um trajeto estável mais longo para permitir a regeneração.")
    else if (phase == RegenPhase.A_APROXIMAR)
        out += Alert(1, "Regeneração a aproximar-se", "Evita desligar a meio quando começar; junta recados num trajeto só.")
    if (dtcCount != null && dtcCount > 0)
        out += Alert(1, "$dtcCount erro(s) registado(s)", "Vê o menu Diagnóstico. A app lê erros, nunca os apaga.")
    if (coolantC != null && coolantC > 108)
        out += Alert(2, "Temperatura do líquido alta", "Para em segurança e verifica o nível de líquido de refrigeração.")
    if (voltage != null && voltage in 1.0..12.0)
        out += Alert(1, "Tensão baixa", "Bateria/alternador a verificar (${"%.1f".format(voltage)} V).")
    if (shortTripSharePct != null && shortTripSharePct >= 55)
        out += Alert(1, "Muitos trajetos curtos", "Mais de metade dos trajetos são curtos: consumo e DPF sofrem. Junta recados quando puderes.")
    return out.sortedByDescending { it.severity }
}

/** Escalas provisórias do menu DPF (por validar no carro), valores sempre da ECU. */
object DpfDisplay {
    // 100% = 24 g fuligem calculada: referência de regeneração do
    // v-cu/dpf-load-monitor-wide (estimativa, não valor da ECU).
    const val SOOT_FULL_GRAMS = 24.0
    fun sootPercent(grams: Double?): Double? =
        grams?.let { (it / SOOT_FULL_GRAMS * 100).coerceIn(0.0, 100.0) }
    /** Segmentos preenchidos arredondados (auditoria 25/12:
     *  59% x 8 = 4,7 -> 5, não truncar para 4). */
    fun segments(percent: Double?, total: Int = 8): Int =
        if (percent == null || total <= 0) 0
        else kotlin.math.round(percent / 100.0 * total).toInt().coerceIn(0, total)
    // Sem % de cinzas: 1153 é volume (L); % só com massa/limite ECU
    // (1ABD/1ABF) validados — não inventar referência.
    enum class Status { SEM_LEITURA, TRANQUILO, ATENCAO, A_REGENERAR, CRITICO }
    fun status(phase: RegenPhase, sootPercent: Double?, hasReading: Boolean): Status = when {
        !hasReading -> Status.SEM_LEITURA
        phase == RegenPhase.ATIVA || phase == RegenPhase.INTERROMPIDA -> Status.A_REGENERAR
        phase == RegenPhase.RECOMENDADO_TRAJETO_LONGO || (sootPercent ?: 0.0) >= 85 -> Status.CRITICO
        phase == RegenPhase.A_APROXIMAR || phase == RegenPhase.PROVAVEL ||
            (sootPercent ?: 0.0) >= 65 -> Status.ATENCAO
        else -> Status.TRANQUILO
    }
    fun statusLabel(status: Status): String = when (status) {
        Status.SEM_LEITURA -> "Sem leitura"
        Status.TRANQUILO -> "Filtro tranquilo"
        Status.ATENCAO -> "Atenção ao filtro"
        Status.A_REGENERAR -> "A regenerar"
        Status.CRITICO -> "Filtro carregado"
    }
    fun recommendation(status: Status): String = when (status) {
        Status.SEM_LEITURA -> "Liga à ECU para ler o DPF. Sem leitura, sem valores inventados."
        Status.TRANQUILO -> "Sem ação necessária. Mantém trajetos que deixem o motor aquecer."
        Status.ATENCAO -> "Regeneração a aproximar-se: junta recados num trajeto estável e evita desligar a meio."
        Status.A_REGENERAR -> "Não desligues já o motor. Se for seguro e legal, continua a conduzir de forma estável."
        Status.CRITICO -> "Faz um trajeto longo e estável para permitir a regeneração. Nunca em garagem fechada."
    }
}

enum class GpsState { DESLIGADO, SEM_PERMISSAO, SEM_PROVIDER, A_PROCURAR, ATIVO, SEM_SINAL }

object GpsLogic {
    /** Provider leve: fused com qualquer permissão, GPS só com fine,
     *  network com coarse. Null = nenhum utilizável. */
    fun chooseProvider(fine: Boolean, coarse: Boolean, enabled: Set<String>, sdkInt: Int = 31): String? = when {
        // Fused provider só Android 12+ (API31); K706 pode ser anterior.
        "fused" in enabled && sdkInt >= 31 && (fine || coarse) -> "fused"
        "gps" in enabled && fine -> "gps"
        "network" in enabled && (fine || coarse) -> "network"
        "gps" in enabled && coarse -> null // GPS exige fine; não fingir
        else -> null
    }
    /** Fonte da distância por qualidade, não max() (viés): GPS só se
     *  ativo, com fixes suficientes e coerente com OBD. */
    fun chooseDistance(obdKm: Double, gpsKm: Double, gpsFixes: Int,
                       gpsActive: Boolean): Pair<Double, String> {
        // 16/12: GPS 2,0 vs OBD 3,76 km escolhia GPS e inflacionava a
        // média ~88%. GPS só se concordar de perto; divergência -> OBD
        // (velocidade da roda é a referência do quadrante).
        val coherent = obdKm < 0.5 || gpsKm in (obdKm * 0.85)..(obdKm * 1.15 + 0.2)
        return if (gpsActive && gpsFixes >= 3 && gpsKm > 0.5 && coherent)
            gpsKm to "GPS resumo" else obdKm to "OBD"
    }
    fun segmentPlausible(distanceKm: Double, dtSeconds: Double, accuracyM: Float?): Boolean {
        // 3.0.11 (divergência 15,3 OBD vs 4,5 GPS, 26/12): tetos
        // absolutos antigos (d>1 km, dt>120 s) rejeitavam TODOS os
        // segmentos com fixes espaçados em autoestrada. Agora manda a
        // velocidade implícita; deriva parado continua rejeitada.
        if (distanceKm < 0 || distanceKm > 15.0 || dtSeconds <= 0 || dtSeconds > 600) return false
        if (accuracyM != null && accuracyM > 100f) return false
        if (accuracyM != null && accuracyM > 60f && distanceKm < 0.2) return false
        val kmh = distanceKm / (dtSeconds / 3600.0)
        if (kmh > 220.0) return false
        if (dtSeconds > 120 && kmh < 20.0) return false // deriva/longo parado
        return true
    }
}


/** Escolha inicial do adaptador: TODOS os emparelhados, OBD/ELM sugeridos
 *  primeiro. Filtrar só OBD/ELM escondia adaptadores com outro nome e
 *  deixava Rafael sem forma de ligar (14/12). */
object AdapterChoice {
    fun suggested(name: String?): Boolean {
        val n = (name ?: "").uppercase()
        return n.contains("OBD") || n.contains("ELM") || n.contains("VAG") || n.contains("KWP")
    }
    fun <T> sorted(items: List<T>, name: (T) -> String?): List<T> =
        items.sortedWith(compareByDescending<T> { suggested(name(it)) }
            .thenBy { (name(it) ?: "").lowercase() })
    fun masked(address: String): String = "···" + address.takeLast(5)
}

/** Evidência combinada de regeneração (auditoria log 14/12 11:05: pós-injeção
 *  sempre 0 e escape 206 °C = sem regeneração, triângulo não devia estar
 *  vermelho). Confirmado só por pós-injeção sustentada (RegenEvidence).
 *  Provável (âmbar, sem som de início) por escape muito quente sustentado
 *  com fuligem presente — sinal alternativo caso 163B/167D não sejam o
 *  sinal certo neste DFLA. Temperatura sozinha nunca confirma. */
object RegenCombined {
    const val PROBABLE_EXHAUST_C = 520.0
    fun probableByExhaust(exhaustTempC: Double?, sootGrams: Double?,
                          consecutiveHotReads: Int): Boolean =
        exhaustTempC != null && exhaustTempC >= PROBABLE_EXHAUST_C &&
            (sootGrams ?: 0.0) >= 5.0 && consecutiveHotReads >= 2
}

/** Travão de plausibilidade (captura Rafael 14/12 20:33: escape 2023 °C
 *  a 2273 rpm — fisicamente impossível; raw/escala errados nunca chegam
 *  ao ecrã nem disparam provável). Fora de gama = sem leitura, raw no log. */
/** Orçamento de polling/expiração (notas técnicas 16/12): expiração
 *  sempre maior que o ritmo real do lote, senão valor válido pisca
 *  para "sem leitura" entre ciclos (líquido/binário 16/12). */
object PollBudget {
    const val FAST_EXPIRY_MS = 15_000L   // lote UDS pode demorar >6 s
    const val COOLANT_EXPIRY_MS = 30_000L
    const val DPF_EXPIRY_MS = 45_000L    // ciclo DPF 3-6 s
    const val SLOW_EXPIRY_MS = 360_000L  // ritmo lento 300 s + margem
    const val SENSOR_EXPIRY_MS = 90_000L
    const val SESSION_KEEPALIVE_MS = 4_000L // watchdog S3 ~5 s
    // Benchmark sandbox 16/12: ciclo 830ms->375ms (1,2->2,7 Hz)
    const val CYCLE_SLEEP_MS = 10L
    const val FAST_PERIOD_MS = 90L // 3.0.5: alvo rpm/vel/caudal multi-PID
    const val DPF_INTERVAL_MS = 6_000L
    const val DPF_MENU_INTERVAL_MS = 4_000L
    const val DPF_REGEN_INTERVAL_MS = 2_000L
    const val PROBE_TIMEOUT_MS = 900L    // DIDs sondagem: timeout curto
    const val ESSENTIAL_TIMEOUT_MS = 1_200L
    const val SLOW_SLICE_DIDS = 5 // sondagem lenta fatiada, fora do caminho crítico
}

object Plausibility {
    fun exhaustTempC(v: Double?): Double? = v?.takeIf { it in -40.0..950.0 }
    fun coolantC(v: Double?): Double? = v?.takeIf { it in -40.0..140.0 }
    fun oilTempC(v: Double?): Double? = v?.takeIf { it in -40.0..150.0 }
    /** Ambiente PID 46: gama física e não muito acima da admissão
     *  (admissão aquece no compartimento; ambiente > admissão+5 com
     *  motor quente = leitura errada -> sem leitura, raw no log). */
    fun ambientC(v: Double?, intakeC: Double?): Double? {
        val a = v?.takeIf { it in -40.0..60.0 } ?: return null
        if (intakeC != null && a > intakeC + 5.0) return null
        return a
    }
    fun torqueNm(v: Double?): Double? = v?.takeIf { it in -120.0..420.0 }
    fun ashGrams(v: Double?): Double? = v?.takeIf { it in 0.0..250.0 }
    fun adblueRangeKm(v: Double?): Double? = v?.takeIf { it in 0.0..30_000.0 }
    fun adblueLevelPct(v: Double?): Double? = v?.takeIf { it in 0.0..110.0 }
    /** Pressão diferencial só interpretável com caudal de escape:
     *  ralenti (MAF baixo) filtro são = poucos mbar; kPa altos sem
     *  caudal = offset/sensor/escala errada -> sem leitura, raw no log.
     *  Sem MAF conhecido, só gama física assinada. */
    fun diffPressureKpa(v: Double?, mafGs: Double?): Double? {
        val p = v?.takeIf { it in -2.0..30.0 } ?: return null
        if (mafGs == null) return p.takeIf { it <= 12.0 }
        // Teto contínuo com caudal (sem degraus/flicker): ralenti ~3 kPa.
        val ceiling = (3.0 + mafGs * 0.35).coerceAtMost(30.0)
        return p.takeIf { it <= ceiling }
    }
}

/** Cinzas DPF em gramas (pedido Rafael): massa ECU (1ABD) quando válida;
 *  senão conversão do volume 1153 (mesma cinza, outra expressão) com
 *  fator de fóruns EA288 ~430 g/L (0,06 L≈26,6 g; 0,07 L≈30,2 g),
 *  etiquetada estimativa. Limite ECU (1ABF) ou referência 80 g EA288
 *  110 kW etiquetada. Oil ash é vida do DPF, não qualidade do óleo. */
object AshDisplay {
    const val GRAMS_PER_LITRE = 430.0
    const val REFERENCE_LIMIT_G = 80.0
    fun grams(massGrams: Double?, volumeLitres: Double?): Pair<Double, Boolean>? =
        Plausibility.ashGrams(massGrams)?.let { it to false }
            ?: volumeLitres?.takeIf { it in 0.0..0.6 }?.let { it * GRAMS_PER_LITRE to true }
    fun percent(grams: Double?, limitGrams: Double?): Double? =
        grams?.let { (it / (limitGrams?.takeIf { l -> l in 40.0..200.0 }
            ?: REFERENCE_LIMIT_G) * 100).coerceIn(0.0, 100.0) }
}

/** Estimativa de distância até à próxima regeneração (Veículo).
 *  Taxa média de acumulação = fuligem/km desde a última; intervalo
 *  ±45% porque acumulação não é linear (regeneração passiva, trajetos).
 *  Sem fuligem/km suficientes = sem estimativa (—), nunca número seco. */
object RegenForecast {
    /** Hipótese 3.0.8 (auditoria 25/12): gatilho efetivo ~18,5 g,
     *  não os 24 g de referência da %. Etiquetar hipótese no ecrã;
     *  validar com a próxima regeneração real. */
    const val TRIGGER_GRAMS = 18.5
    data class Estimate(val lowKm: Double, val highKm: Double, val midKm: Double,
                        val urgency: Int, // 0 verde, 1 amarelo, 2 vermelho
                        val triggerGrams: Double = TRIGGER_GRAMS)
    fun estimate(sootGrams: Double?, kmSinceRegen: Double?,
                 activeOrProbable: Boolean = false): Estimate? {
        val soot = sootGrams ?: return null
        if (activeOrProbable || soot >= TRIGGER_GRAMS)
            return Estimate(0.0, 0.0, 0.0, 2)
        val km = kmSinceRegen ?: return null
        if (km < 20.0 || soot <= 0.5) return null
        val rate = soot / km // g/km médio deste ciclo
        if (rate <= 0.001 || rate > 1.0) return null
        val mid = (TRIGGER_GRAMS - soot) / rate
        if (mid > 3000) return null
        val urgency = when {
            soot >= 20.4 || mid < 50 -> 2
            soot >= 15.6 || mid < 150 -> 1
            else -> 0
        }
        return Estimate(mid * 0.55, mid * 1.45, mid, urgency)
    }
}

/** Próxima revisão (óleo/serviço): estimativa por km, sem leitura ECU
 *  de serviço (sem DID público no quadrante). Base registada: última
 *  muda conhecida + intervalo configurável. Nunca apresentada como ECU. */
object ServiceForecast {
    data class Estimate(val remainingKm: Double, val dueKm: Double,
                        val usedPct: Double, val urgency: Int)
    fun estimate(currentKm: Double?, lastOilKm: Double,
                 intervalKm: Double): Estimate? {
        val cur = currentKm?.takeIf { it > 0 } ?: return null
        if (lastOilKm <= 0 || intervalKm !in 5_000.0..40_000.0) return null
        if (cur < lastOilKm - 100) return null
        val due = lastOilKm + intervalKm
        val rem = due - cur
        val used = ((cur - lastOilKm) / intervalKm * 100).coerceIn(0.0, 100.0)
        val urg = when { rem <= 0 -> 2; rem < 2_000 -> 1; else -> 0 }
        return Estimate(rem, due, used, urg)
    }
}


/** Dados do quadrante (714) promovidos só quando coerentes com as
 *  referências reais do mostrador; o resto fica raw no log. */
data class ClusterData(
    val oilServiceKm: Reading = Reading.NONE,
    val oilServiceDays: Reading = Reading.NONE,
    val inspectionKm: Reading = Reading.NONE,
    val inspectionDays: Reading = Reading.NONE,
    val fuelRangeKm: Reading = Reading.NONE,
    val oilTempC: Reading = Reading.NONE,
    val ambientC: Reading = Reading.NONE,
    val fuelLitres: Reading = Reading.NONE,
    val source: String = "",
    // Contadores ESI crus do quadrante (leitura ECU, escalas VCDS PQ)
    val esiKmSince: Reading = Reading.NONE, val esiDaysSince: Reading = Reading.NONE,
    val esiSootKm: Reading = Reading.NONE, val esiThermalKm: Reading = Reading.NONE,
    val esiMaxKm: Reading = Reading.NONE, val esiMaxDays: Reading = Reading.NONE,
    val esiOilQuality: Reading = Reading.NONE,
)

/** Modelo de desgaste do óleo (reserva, estimativa etiquetada):
 *  intervalo flexível VW encurta com trajetos curtos, velocidade média
 *  baixa e arranques a frio. Calibrado 16/12/2026: quadrante 2.300 km/
 *  129 dias aos 180.869 km, última muda registada 163.000 km =>
 *  intervalo efetivo ~20.200 km (fator de desgaste ~1,49 sobre 30.000).
 *  Nunca apresentado como leitura ECU. */
object OilWearModel {
    data class Estimate(val remainingKm: Double, val remainingDays: Double?,
                        val wearFactor: Double, val effectiveIntervalKm: Double,
                        val urgency: Int)
    // Ritmo de referência longo: 2.300 km/129 dias do quadrante 16/12.
    const val REFERENCE_KM_PER_DAY = 2200.0 / 125.0
    const val ANCHOR_KM = 181029.0
    const val ANCHOR_REMAINING_KM = 2200.0
    const val ANCHOR_REMAINING_DAYS = 125.0
    const val ANCHOR_MS = 1797783720000L // 2026-12-20 16:22 WET quadrante
    const val MAX_DAYS = 400.0 // teto temporal: nunca anos de estimativa
    fun estimate(currentKm: Double?, lastOilKm: Double, intervalKm: Double,
                 shortTripSharePct: Double?, avgSpeedKmh: Double?,
                 kmPerDay: Double?, spanDays: Double? = null,
                 nowMs: Long = System.currentTimeMillis()): Estimate? {
        val cur = currentKm?.takeIf { it > 0 } ?: return null
        if (lastOilKm <= 0 || intervalKm !in 5_000.0..40_000.0) return null
        if (cur < lastOilKm - 100) return null
        // Âncora quadrante 20/12/2026: 181029 km, serviço 2200 km/125 d
        // (inspeção 22600/201). Estimativa calibrada, não leitura ECU:
        // decaimento por km percorridos e dias decorridos desde a âncora.
        if (lastOilKm == 163000.0 && intervalKm == 30000.0 && cur >= ANCHOR_KM - 2000) {
            val rem = ANCHOR_REMAINING_KM - (cur - ANCHOR_KM)
            val elapsedDays = ((nowMs - ANCHOR_MS).coerceAtLeast(0L)) / 86400000.0
            val daysByTime = ANCHOR_REMAINING_DAYS - elapsedDays
            val daysByKm = if (rem > 0) rem / REFERENCE_KM_PER_DAY else 0.0
            val days = minOf(daysByTime, daysByKm).coerceAtLeast(0.0)
            val eff = (ANCHOR_KM - lastOilKm) + ANCHOR_REMAINING_KM
            val urg = when { rem <= 0 || days <= 0 -> 2; rem < 2000 || days < 30 -> 1; else -> 0 }
            return Estimate(rem, days, intervalKm / eff, eff, urg)
        }
        val short = (shortTripSharePct ?: 60.0).coerceIn(0.0, 100.0) / 100.0
        val slow = avgSpeedKmh?.let { (1.0 - it / 60.0).coerceIn(0.0, 1.0) } ?: 0.55
        // Calibração: curto 70% + média 27 km/h (quadrante 16/12) -> ~1,49
        val wear = (1.0 + 0.55 * short + 0.20 * slow).coerceIn(1.0, 2.2)
        val eff = intervalKm / wear
        val rem = eff - (cur - lastOilKm)
        // Dias: ritmo de poucos dias deu 43 contra 129 reais (16/12).
        // Misturar observado com referência longa; peso do observado cresce com a janela retida (15d). Teto temporal MAX_DAYS.
        val observed = kmPerDay?.takeIf { it > 1.0 }?.coerceIn(3.0, 80.0)
        val frac = ((spanDays ?: 0.0) / 15.0).coerceIn(0.0, 1.0)
        val w = frac * frac // janela curta quase não manda (43 vs 129)
        val rate = if (observed == null) REFERENCE_KM_PER_DAY
            else REFERENCE_KM_PER_DAY * (1 - w) + observed * w
        val days = if (rem > 0) minOf(rem / rate, MAX_DAYS) else 0.0
        val urg = when { rem <= 0 -> 2; rem < 2_000 -> 1; else -> 0 }
        return Estimate(rem, days, wear, eff, urg)
    }
}

/** Gasóleo: DID 1008 u8 é x % direto (OBDb/CarGeek VAG, 0.8.3;
 *  hipótese raw/2 da auditoria Gemini não tem fonte e foi retirada).
 *  Depósito Sharan 70 L: %<->litros derivados etiquetados estimativa,
 *  leitura direta manda e candidatos divergentes não promovem. */
object FuelLevel {
    const val TANK_LITRES = 70.0
    data class Choice(val pct: Double?, val litres: Double?,
                      val pctEstimated: Boolean = false,
                      val litresEstimated: Boolean = false,
                      val pct1008: Double? = null,
                      val litresDirect: Double? = null,
                      val divergenceLitres: Double? = null,
                      val divergent: Boolean = false)
    fun choose(raw1008: Long?, litres100C: Double?, litres24FC: Double?,
               pctF42F: Double?): Choice {
        val pctDirect = raw1008?.toDouble()?.takeIf { it in 0.0..100.0 }
            ?: pctF42F?.takeIf { it in 0.0..100.0 }
        val litresDirect = listOfNotNull(litres100C, litres24FC)
            .firstOrNull { it in 0.0..TANK_LITRES }
        // Divergência forte % vs litros: ficar só com % (1008/F42F) e
        // assinalar explicitamente — escala 1008 x% (OBDb) POR_VALIDAR
        // até fechar no carro em dois pontos (reserva + pós-abastecimento).
        val divergence = if (pctDirect != null && litresDirect != null)
            abs(litresDirect - pctDirect / 100.0 * TANK_LITRES) else null
        val coherent = divergence == null || divergence <= 12.0
        val litres = if (coherent) litresDirect else null
        return Choice(
            pct = pctDirect ?: litres?.let { it / TANK_LITRES * 100.0 },
            litres = litres ?: pctDirect?.let { it / 100.0 * TANK_LITRES },
            pctEstimated = pctDirect == null && litres != null,
            litresEstimated = litres == null && pctDirect != null,
            pct1008 = raw1008?.toDouble()?.takeIf { it in 0.0..100.0 },
            litresDirect = litresDirect,
            divergenceLitres = divergence,
            divergent = !coherent)
    }
}

/** Candidatos AdBlue (Rafael 14/12 + OBDb Sharan): escolher só valores
 *  plausíveis e concordantes; divergentes ficam no log, não no ecrã. */
object AdBlueCandidates {
    data class Choice(val litres: Double?, val levelPct: Double?,
                      val rangeKm: Double?, val source: String,
                      val litresEstimated: Boolean = false)
    fun choose(litres1A6C: Double?, range29B1: Double?,
               litres395A: Double?, pct395B: Double?, mm395C: Double?,
               range395D: Double?, pct018B: Double?,
               tankLitres: Double): Choice {
        fun litres(v: Double?) = v?.takeIf { it in 0.0..30.0 }
        fun pct(v: Double?) = v?.takeIf { it in 0.0..110.0 }
        fun range(v: Double?) = v?.takeIf { it in 0.0..30_000.0 }
        val rA = range(range29B1); val rB = range(range395D)
        val rangeChoice = when {
            rA != null && rB != null && kotlin.math.abs(rA - rB) <= 500 -> rA
            rA != null && rB == null -> rA
            rB != null && rA == null -> rB
            else -> maxOf(rA ?: 0.0, rB ?: 0.0).takeIf { it > 0 }
        }
        // Quadrante 15/12: autonomia 8000 km, atesto máx 6 L, depósito ~17
        // => ~11 L reais. Zero litros/% com autonomia alta é discordante:
        // rejeitar, nunca mostrar nível zero falso.
        val discordantZero = (rangeChoice ?: 0.0) > 1_000.0
        fun litresOk(v: Double?) = litres(v)?.takeIf { !(discordantZero && it < 0.5) }
        fun pctOk(v: Double?) = pct(v)?.takeIf { !(discordantZero && it < 3.0) }
        val lA = litresOk(litres1A6C); val lB = litresOk(litres395A)
        var litresChoice = when {
            lA != null && lB != null && kotlin.math.abs(lA - lB) <= 2.0 -> lA
            lA != null && lB == null -> lA
            lB != null && lA == null -> lB
            lA != null && lB != null -> null // divergem: log decide
            else -> null
        }
        var estimated = false
        if (litresChoice == null && rangeChoice != null && rangeChoice > 0) {
            // Consumo SCR típico ~1,4 L/1000 km: 8000 km -> ~11,2 L.
            litresChoice = (rangeChoice * 0.0014).coerceIn(0.0, tankLitres)
            estimated = true
        }
        val pB = pctOk(pct395B); val pPid = pctOk(pct018B)
        val pctChoice = when {
            pB != null && pPid != null && kotlin.math.abs(pB - pPid) <= 15 -> pB
            pB != null && pPid == null -> pB
            pPid != null && pB == null -> pPid
            // 3.0.8: % nunca derivada de litros/capacidade nominal:
            // contradizia o % direto PID 85 (62% vs 66,5% a 11,3 L).
            else -> null
        }
        val src = listOfNotNull(
            if (lA != null) "1A6C" else null, if (lB != null) "395A" else null,
            if (pB != null) "395B" else null, if (mm395C != null) "395C" else null,
            if (rB != null) "395D" else null, if (pPid != null) "018B" else null,
            if (rA != null) "29B1" else null,
            if (estimated) "≈autonomia" else null).joinToString("/")
        return Choice(litresChoice, pctChoice, rangeChoice, src, estimated)
    }
}

/** Catálogo de sensores selecionáveis do Diagnóstico (lista Car Scanner
 *  A–P de Rafael, sem duplicados; compressão/calibrações de rail fora —
 *  oficina). Só ativáveis com fonte: Mode 01 J1979 suportados no DFLA
 *  ou DIDs já usados/validados; restantes listados por validar, sem
 *  valores inventados e sem polling. */
data class SensorDef(
    val id: String, val label: String, val unit: String, val decimals: Int,
    val mode01Pid: Int? = null, val udsDid: Int? = null,
    val validated: Boolean = true, val note: String = "",
)
object SensorCatalog {
    const val MAX_CARDS = 6
    val DEFAULT = listOf("rpm", "escape", "liquido", "bateria", "caudal", "dpf")
    val ALL: List<SensorDef> = listOf(
        SensorDef("rpm", "rpm", "", 0),
        SensorDef("escape", "temperatura de exaustão", "°C", 0),
        SensorDef("liquido", "líquido", "°C", 0),
        SensorDef("bateria", "bateria (ATRV)", "V", 1),
        SensorDef("caudal", "caudal gasóleo", "L/h", 1),
        SensorDef("dpf", "estado do DPF", "", 0),
        SensorDef("velocidade", "velocidade", "km/h", 0, mode01Pid = 0x0D),
        SensorDef("carga", "carga do motor", "%", 0, mode01Pid = 0x04),
        SensorDef("map", "pressão admissão (turbo)", "kPa", 0, mode01Pid = 0x0B),
        SensorDef("maf", "massa de ar (MAF)", "g/s", 1, mode01Pid = 0x10),
        SensorDef("admissao", "temperatura admissão", "°C", 0, mode01Pid = 0x0F),
        SensorDef("pedal", "pedal acelerador", "%", 0, mode01Pid = 0x49),
        SensorDef("borboleta", "posição borboleta/EGR", "%", 0, mode01Pid = 0x11),
        SensorDef("rail", "pressão rail (real)", "kPa", 0, mode01Pid = 0x23),
        SensorDef("baro", "pressão atmosférica", "kPa", 0, mode01Pid = 0x33),
        SensorDef("ambiente", "temperatura ambiente", "°C", 0, mode01Pid = 0x46,
            note = "PID46 byte-40 PROVADO 20/12: 12 vs quadrante 12,0 °C"),
        SensorDef("oleo", "temperatura do óleo", "°C", 0, udsDid = 0x11BE,
            note = "11BE (raw-2731)/10 PROVADO 20/12: 66,6/67,3 vs quadrante 67 °C"),
        SensorDef("nivel_gasoleo", "nível gasóleo", "%", 0, validated = false, note = "sem DID provado: — (100C é autonomia)"),
        SensorDef("autonomia_gasoleo", "autonomia gasóleo", "km", 0, udsDid = 0x100C,
            note = "100C raw/10 PROVADO 20/12: 7100=710 km quadrante"),
        SensorDef("binario", "binário do motor", "%", 0, mode01Pid = 0x62,
            note = "PID 62 (A-125)%; sem resposta ≈ Nm/340 DFLA, por validar"),
        SensorDef("fuligem", "fuligem calculada", "g", 2, udsDid = 0x114F),
        SensorDef("fuligem_medida", "fuligem medida", "g", 2, udsDid = 0x114E),
        SensorDef("pressao_dif", "pressão diferencial DPF", "kPa", 1, udsDid = 0x14F5),
        SensorDef("cinzas", "cinzas (oil ash)", "g", 0, udsDid = 0x1153),
        SensorDef("km_regen", "km desde regeneração", "km", 0, udsDid = 0x1156),
        // Por validar: na lista Car Scanner, sem DID/escala com fonte —
        // mostrados na lista, não selecionáveis nem lidos.
        SensorDef("turbo_real", "turbo real", "kPa", 0, udsDid = 0x11F0),
        SensorDef("turbo_pedido", "turbo pedido", "kPa", 0, validated = false, note = "por validar"),
        SensorDef("egr_duty", "EGR duty", "%", 0, udsDid = 0x10C2),
        SensorDef("injecao_media", "injeção média", "mg", 1, udsDid = 0x1139),
        SensorDef("marcha", "marcha engrenada", "", 0, udsDid = 0x100D),
        SensorDef("consumo_ciclo", "consumo médio do ciclo", "L/100", 1, validated = false, note = "por validar"),
        SensorDef("pedido_regen", "pedido de regeneração", "", 0, udsDid = 0x115B),
        SensorDef("comb_desde_regen", "combustível desde regeneração", "L", 1, udsDid = 0x115A),
        SensorDef("offset_pressao", "offset pressão diferencial", "hPa", 1, validated = false, note = "por validar"),
        SensorDef("egt1", "escape sensor 1", "°C", 0, udsDid = 0x10FB),
        SensorDef("egt4", "escape sensor 4", "°C", 0, udsDid = 0x166D),
        SensorDef("binario_nm", "binário do motor", "Nm", 0, udsDid = 0x1010,
            note = "DIDs 1010/1047/155A/437C por validar"),
        // J1979 multi-sensor provados no relatório Car Scanner
        // Amarok EA288 17/12 (perfil do Rafael nesta ECU).
        SensorDef("escape1", "escape sensor 1", "°C", 0, mode01Pid = 0x78),
        SensorDef("escape2", "escape sensor 2", "°C", 0, mode01Pid = 0x78),
        SensorDef("escape3", "escape sensor 3", "°C", 0, mode01Pid = 0x78),
        SensorDef("escape4", "escape sensor 4", "°C", 0, mode01Pid = 0x78),
        SensorDef("cac1", "ar sobrealimentação 1", "°C", 0, mode01Pid = 0x77),
        SensorDef("cac2", "ar sobrealimentação 2", "°C", 0, mode01Pid = 0x77),
        SensorDef("nox1", "NOx banco 1 sensor 1", "ppm", 0, mode01Pid = 0x83),
        SensorDef("egr_real", "EGR real", "%", 0, mode01Pid = 0x69),
        SensorDef("egr_pedido", "EGR pedido", "%", 0, mode01Pid = 0x69),
        SensorDef("egr_erro", "EGR erro", "%", 0, mode01Pid = 0x69),
        SensorDef("adblue_nivel", "AdBlue nível (PID 85)", "%", 1, mode01Pid = 0x85),
        SensorDef("adblue_consumo", "AdBlue consumo médio", "L/h", 2, mode01Pid = 0x85),
    )
    fun byId(id: String): SensorDef? = ALL.firstOrNull { it.id == id }
    /** Seleção sã: só ids conhecidos/validados, sem duplicados, máx. 6. */
    fun sanitize(ids: List<String>): List<String> =
        ids.filter { byId(it)?.validated == true }.distinct().take(MAX_CARDS)
            .ifEmpty { DEFAULT }
}

/** Decodificação sensores UDS (OBDb Volkswagen-Sharan, CC BY-SA; factos
 *  de protocolo, por validar no DFLA de Rafael). Raw assinado conforme. */
object SensorDecode {
    private fun s16(raw: Long): Long = if (raw >= 32768) raw - 65536 else raw
    private fun s8(raw: Long): Long = if (raw >= 128) raw - 256 else raw
    fun decode(id: String, raw: Long): Double? = when (id) {
        "turbo_real" -> raw / 128.0
        "egr_duty" -> s16(raw) / 100.0
        "injecao_media" -> s16(raw) / 100.0
        "marcha" -> s8(raw).toDouble()
        "pedido_regen" -> raw.toDouble()
        "comb_desde_regen" -> s16(raw) / 100.0
        "egt1" -> Plausibility.exhaustTempC(raw / 10.0 - 273.1)
        "egt4" -> Plausibility.exhaustTempC(raw / 10.0 - 273.1)
        "binario_nm" -> s16(raw) / 10.0
        "oleo" -> Plausibility.oilTempC(s16(raw) / 10.0 - 273.1)
        "fuligem", "fuligem_medida" -> raw / 100.0
        "pressao_dif" -> raw / 10.0
        "km_regen" -> raw / 1000.0
        else -> null
    }
    fun bytesFor(id: String): Set<Int> = when (id) {
        "marcha", "pedido_regen" -> setOf(1)
        "km_regen" -> setOf(3, 4)
        else -> setOf(2)
    }
}

/** Candidatos multi-DID (0.8.3, fontes públicas OBDb/CarGeek VAG,
 *  só-leitura, por validar no DFLA): óleo e binário podem viver em
 *  DIDs diferentes conforme ECU; tentar por ordem, um por ciclo,
 *  plausibilidade decide, raw sempre no log. */
object SensorCandidates {
    data class Cand(val did: Int, val sizes: Set<Int>,
                    val decode: (Long, Int) -> Double?)
    private fun s16(raw: Long): Long = if (raw >= 32768) raw - 65536 else raw
    // Ordem por força pública OBDb/CarGeek (0.8.5): 11BE respondido
    // Tiguan/EDC17, 179C Q3/Passat, 20A1 calculada A-40 (reserva).
    // 11BD fora: é limiar nível óleo mm, não temperatura.
    // 0.8.10: 11BE PROVADO 20/12 (66,6/67,3 vs quadrante 67 °C);
    // F45C NRC31 rejeitado, fora da cadeia.
    val OIL = listOf(
        Cand(0x11BE, setOf(2)) { raw, _ -> Plausibility.oilTempC((raw - 2731) / 10.0) },
    )
    // 1047 candidato: 38-41 Nm ralenti 20/12; 1010/2002/155A NRC31 fora.
    val TORQUE = listOf(
        Cand(0x1047, setOf(2)) { raw, _ -> Plausibility.torqueNm(s16(raw) / 10.0) },
    )
    // Ambiente motor: 1000 A*0,75-48 respondido Arteon/Jetta/Scirocco;
    // quadrante 1014/220C preferido quando 714 responder.
    val AMBIENT = listOf(
        Cand(0x1000, setOf(1)) { raw, _ ->
            Plausibility.ambientC(raw * 0.75 - 48.0, null) },
    )
    fun forSensor(id: String): List<Cand>? = when (id) {
        "oleo" -> OIL; "binario_nm" -> TORQUE; "ambiente" -> AMBIENT
        else -> null
    }
    const val TORQUE_REF_NM = 340.0 // DFLA 150cv binário nominal
    fun torquePctFromNm(nm: Double): Double = nm / TORQUE_REF_NM * 100.0
    /** PID62 J1979: percentagem = A-125 (parser já aplica). */
    fun torquePctPid62(a: Int): Double = a - 125.0
}

/** Sondagem raw 0.8.9: só log técnico, nunca ecrã. Hipóteses
 *  externas por validar no DFLA; cinzas sem escala promovida. */
object Probe089 {
    fun s16(raw: Long): Long = if (raw >= 32768) raw - 65536 else raw
    val SOOT_MEAS_CAND = emptyList<Int>() // 1150 NRC31 20/12 rejeitado
    val DIFF_PRESS_CAND = emptyList<Int>() // 114D/1151=0, 1154 NRC31 20/12
    val INJECTOR_CAND = emptyList<Int>() // 1461-64 NRC31 20/12 rejeitados
    // EGT frio: gamas 1150-1165/1620-1650 amostradas/limitadas,
    // uma vez por ligação no lote lento (não abranda polling rápido).
    val EGT_COLD = listOf(0x115A,0x115B,0x115C,0x115D,0x115F,0x1160,
        0x1162,0x1165,0x1620,0x1625,0x1630,0x1632,0x1640,0x1645,0x1650)
    fun sootMeas(raw: Long): Pair<Double,Double> =
        raw / 100.0 to s16(raw) / 100.0 // unsigned to signed g
    fun diffPress(raw: Long): Pair<Double,Double> =
        raw.toDouble() to raw / 10.0 // hPa se raw=19; kPa se raw=190/10... ver log
    fun injector(raw: Long): Double = s16(raw) / 100.0 // mg/str
    fun egtCold(raw: Long): Double = raw / 10.0 - 273.1 // ~10C => raw~2831
    fun ash178c(raw: Long): Pair<Double,Double> = s16(raw)/10.0 to s16(raw)/100.0 // /10 vs /100 por fechar
    fun timeSinceRegenMin(raw: Long): Double = (raw and 0xFFFF) / 60.0 // bytes C/D /60 min
    fun isColdTempRaw(raw: Long, ambientC: Double): Boolean =
        kotlin.math.abs(egtCold(raw) - ambientC) <= 5.0
}

/** Evidência real 20/12/2026 Relay+quadrante (odo 181029). */
object Probe0810 {
    fun oilTempC(raw: Long): Double = (raw - 2731) / 10.0 // 11BE PROVADO
    fun ambientC(byte: Long): Double = byte - 40.0 // PID46 PROVADO
    fun fuelRangeKm(raw: Long): Double = raw / 10.0 // 100C PROVADO, não nível
    fun ashVolumeL(raw: Long): Double = raw / 100.0 // 1153: 16=0,16L ~ CarScanner 0,15L
    fun ashMassG(raw: Long): Double = raw / 10.0 // 178C: 654=65,4g plausível
    fun ashLimitG(raw: Long): Double = raw / 100.0 // 1793: 8000=80g
    fun diffPressureKpa(raw: Long): Double = raw / 10.0 // 14F5: 17hPa=1,7kPa
    fun sootMeasuredG(raw: Long): Double = raw / 100.0 // 114E 20,80g
}

/** TP2.0 só-leitura (0.8.5, aprovado Rafael): sondagem de canal
 *  setup+parâmetros+disconnect, sem KWP de escrita/adaptação/apagar.
 *  Setup 0x200 dest C0 00 10 00 03 01 (jazdw/OVMS); variante gateway
 *  00 03 00 03 quando a primeira não responde. Resposta D0 atribui
 *  IDs: ECU transmite bytes2-3, tester transmite bytes4-5. */
object Tp20 {
    const val PARAMS = "A001CAFF32FF" // BS=1, T1=1000ms ELM/BT
    const val DISCONNECT = "A8"
    fun setupFrame(dest: Int, variantB: Boolean = false): String =
        "%02XC0%s000301".format(dest, if (variantB) "0003" else "0010")
    fun isProbeCommand(cmd: String): Boolean =
        cmd == PARAMS || cmd == DISCONNECT ||
        cmd == "$PARAMS 1" || cmd == "$DISCONNECT 1" ||
        setupFrame(0x01).let { cmd == "$it 1" } ||
        setupFrame(0x01, true).let { cmd == "$it 1" } ||
        setupFrame(0x17).let { cmd == "$it 1" } ||
        setupFrame(0x17, true).let { cmd == "$it 1" } ||
        cmd in setOf(setupFrame(0x01), setupFrame(0x01, true),
            setupFrame(0x17), setupFrame(0x17, true))
        // 0.8.7: ATSH/ATCRA NÃO são probe TP2.0 — são headers UDS
        // normais (allowlist exata READ_ONLY_AT). Bloqueá-los no Relay
        // impedia toda a leitura UDS ao vivo (sessão 20/12).
    data class Channel(val dest: Int, val ecuTxId: Int, val testerTxId: Int,
                       val negative: Boolean = false)
    /** Parse resposta setup com ATH1: "201 00D00003400701" ou sem header. */
    fun parseSetup(raw: String, dest: Int): Channel? {
        val hex = raw.uppercase().replace(Regex("[^0-9A-F]"), "")
        // Procurar 00D0/D6/D7/D8 + 5 bytes seguintes.
        for (op in listOf("00D0", "00D6", "00D7", "00D8")) {
            val i = hex.indexOf(op)
            if (i >= 0 && hex.length >= i + 14) {
                val b = (0 until 7).map {
                    hex.substring(i + it * 2, i + it * 2 + 2).toInt(16) }
                if (op != "00D0") return Channel(dest, 0, 0, negative = true)
                val ecuTx = b[2] or ((b[3] and 0x0F) shl 8)
                val testerTx = b[4] or ((b[5] and 0x0F) shl 8)
                if (ecuTx in 0x100..0x7FF && testerTx in 0x100..0x7FF)
                    return Channel(dest, ecuTx, testerTx)
                return null
            }
        }
        return null
    }
    fun parseParams(raw: String): Boolean =
        raw.uppercase().replace(Regex("[^0-9A-F]"), "").contains("A1")
}

/** Acumulador GPS thread-safe (0.8.0): callback de localização (main
 *  looper), polling e disconnect leem/escrevem o mesmo estado. Um único
 *  lock protege distância total/bandas, fixes, última posição (só em
 *  memória, nunca persistida nem registada) e último instante. Snapshot
 *  e reset são atómicos; @Volatile sozinho não chegava (incremento e
 *  reset podiam intercalar-se). */
class GpsAccumulator {
    data class Snapshot(
        val distanceKm: Double = 0.0,
        val urbanKm: Double = 0.0,
        val roadKm: Double = 0.0,
        val motorwayKm: Double = 0.0,
        val fixes: Int = 0,
        val lastFixMs: Long = 0L,
        val hasLastFix: Boolean = false,
        val acceptedSegments: Int = 0,
        val rejectedSegments: Int = 0,
    )
    private data class Fix(val lat: Double, val lon: Double, val timeMs: Long)
    private val lock = Any()
    private var distanceKm = 0.0
    private var urbanKm = 0.0
    private var roadKm = 0.0
    private var motorwayKm = 0.0
    private var fixes = 0
    private var acceptedSegments = 0
    private var rejectedSegments = 0
    private var lastFixMs = 0L
    private var lastFix: Fix? = null

    private fun snapshotLocked() = Snapshot(
        distanceKm, urbanKm, roadKm, motorwayKm, fixes, lastFixMs, lastFix != null,
        acceptedSegments, rejectedSegments)

    fun snapshot(): Snapshot = synchronized(lock) { snapshotLocked() }

    /** Regista um fix. Só acumula distância com viagem ativa e segmento
     *  plausível; fora de viagem atualiza apenas a última posição. */
    fun recordFix(lat: Double, lon: Double, timeMs: Long,
                  speedKmh: Double?, accuracyM: Float?,
                  tripActive: Boolean): Snapshot = synchronized(lock) {
        fixes++
        lastFixMs = timeMs
        val prev = lastFix
        if (prev != null && tripActive) {
            val dKm = haversineKm(prev.lat, prev.lon, lat, lon)
            val dtSec = (timeMs - prev.timeMs) / 1000.0
            if (GpsLogic.segmentPlausible(dKm, dtSec, accuracyM)) {
                acceptedSegments++
                val spd = speedKmh ?: if (dtSec > 0) dKm / (dtSec / 3600.0) else 0.0
                distanceKm += dKm
                when {
                    spd < 35 -> urbanKm += dKm
                    spd < 85 -> roadKm += dKm
                    else -> motorwayKm += dKm
                }
            } else rejectedSegments++
        }
        lastFix = Fix(lat, lon, timeMs)
        snapshotLocked()
    }

    /** Reset atómico dos contadores. clearLastFix evita segmento
     *  "fantasma" entre a posição anterior e a primeira da nova viagem. */
    fun reset(clearLastFix: Boolean = false): Snapshot = synchronized(lock) {
        distanceKm = 0.0; urbanKm = 0.0; roadKm = 0.0; motorwayKm = 0.0
        fixes = 0; acceptedSegments = 0; rejectedSegments = 0
        if (clearLastFix) { lastFix = null; lastFixMs = 0L }
        snapshotLocked()
    }

    fun clearLastFix() = synchronized(lock) { lastFix = null }

    companion object {
        fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6371.0088
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2) * sin(dLon / 2)
            return 2 * r * atan2(sqrt(a), sqrt(1 - a))
        }
    }
}

/** Claim atómico de fecho de viagem (0.8.0): poll e disconnect podem
 *  chamar finishTrip ao mesmo tempo; só um ganha o claim e grava. O
 *  outro devolve null e não duplica. Nova viagem só começa depois de
 *  complete() do fecho em curso. */
class TripFinishGate {
    private val lock = Any()
    private var activeStartMs = 0L
    private var finishing = false

    fun begin(startMs: Long): Boolean = synchronized(lock) {
        if (activeStartMs != 0L || finishing || startMs <= 0) false
        else { activeStartMs = startMs; true }
    }
    fun restore(startMs: Long) = synchronized(lock) {
        if (startMs > 0 && !finishing) activeStartMs = startMs
    }
    fun activeStart(): Long = synchronized(lock) { activeStartMs }
    /** Viagem a aceitar fixes/acumulação (não em fecho). */
    fun isAccepting(): Boolean = synchronized(lock) { activeStartMs != 0L && !finishing }
    fun isFinishing(): Boolean = synchronized(lock) { finishing }

    /** Ganha o direito de fechar; devolve o início ou null se já fechado/em fecho. */
    fun claim(): Long? = synchronized(lock) {
        if (activeStartMs == 0L || finishing) null
        else { finishing = true; activeStartMs }
    }
    fun complete() = synchronized(lock) { activeStartMs = 0L; finishing = false }
    fun reset() = complete()
}

enum class ClusterField { OIL_KM, OIL_DAYS, INSPECTION_KM, INSPECTION_DAYS, FUEL_RANGE, OIL_TEMP }

/** Candidato quadrante persistido: DID+offset+comprimento+escala/fórmula.
 *  Só promove a leitura após dupla confirmação coerente (>=60 s entre
 *  observações); antes disso o campo mostra ausência. */
data class ClusterCandidate(
    val field: ClusterField,
    val did: Int,
    val offset: Int,
    val length: Int,
    val multiplier: Double,
    val addend: Double,
    val formula: String,
    val confirmations: Int,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val lastValue: Double,
    val referenceValue: Double,
    val referenceAtMs: Long,
    val expiresAtMs: Long,
) {
    val confirmed: Boolean get() = confirmations >= 2
    fun identityKey(): String =
        "$field|$did|$offset|$length|$multiplier|$addend|$formula"
}

data class ClusterProfile(
    val candidates: List<ClusterCandidate> = emptyList(),
    val updatedAtMs: Long = 0L,
)

/** Codec texto simples do perfil (sem dados pessoais): v1|updated|cand;... */
object ClusterProfileCodec {
    fun encode(profile: ClusterProfile): String {
        val body = profile.candidates.joinToString(";") { c ->
            listOf(c.field.name, c.did.toString(), c.offset.toString(),
                c.length.toString(), c.multiplier.toString(), c.addend.toString(),
                c.formula, c.confirmations.toString(), c.firstSeenMs.toString(),
                c.lastSeenMs.toString(), c.lastValue.toString(),
                c.referenceValue.toString(), c.referenceAtMs.toString(),
                c.expiresAtMs.toString()).joinToString(",")
        }
        return "v1|${profile.updatedAtMs}|$body"
    }
    fun decode(text: String?): ClusterProfile {
        if (text.isNullOrBlank()) return ClusterProfile()
        return try {
            val parts = text.split("|", limit = 3)
            if (parts.size < 3 || parts[0] != "v1") return ClusterProfile()
            val updated = parts[1].toLongOrNull() ?: 0L
            val cands = parts[2].split(";").filter { it.isNotBlank() }.mapNotNull { row ->
                val f = row.split(",")
                if (f.size != 14) return@mapNotNull null
                ClusterCandidate(
                    field = ClusterField.valueOf(f[0]),
                    did = f[1].toInt(), offset = f[2].toInt(), length = f[3].toInt(),
                    multiplier = f[4].toDouble(), addend = f[5].toDouble(),
                    formula = f[6], confirmations = f[7].toInt(),
                    firstSeenMs = f[8].toLong(), lastSeenMs = f[9].toLong(),
                    lastValue = f[10].toDouble(), referenceValue = f[11].toDouble(),
                    referenceAtMs = f[12].toLong(), expiresAtMs = f[13].toLong())
            }
            ClusterProfile(cands, updated)
        } catch (_: Exception) { ClusterProfile() }
    }
    /** Fusão sem apagar: por identidade ganha mais confirmações/recente. */
    fun merge(local: ClusterProfile, incoming: ClusterProfile): ClusterProfile {
        if (incoming.candidates.isEmpty()) return local
        if (local.candidates.isEmpty()) return incoming
        val byKey = local.candidates.associateBy { it.identityKey() }.toMutableMap()
        for (inc in incoming.candidates) {
            val cur = byKey[inc.identityKey()]
            if (cur == null || inc.confirmations > cur.confirmations ||
                (inc.confirmations == cur.confirmations && inc.lastSeenMs > cur.lastSeenMs))
                byKey[inc.identityKey()] = inc
        }
        return ClusterProfile(byKey.values.toList(),
            max(local.updatedAtMs, incoming.updatedAtMs))
    }
}

/** Sondagem quadrante 714 (só-leitura) com candidatos por campo.
 *  Referências fotográficas servem só para DESCOBRIR candidatos dentro
 *  da validade; depois de dupla confirmação o candidato persistido lê
 *  sem depender da referência (serviço/abastecimento deixam de apagar
 *  leituras válidas). Ambíguo/expirado/não confirmado = ausência. */
object ClusterProbe {
    // 3.0.10 só-log: 2294 autonomia e 22B0 volume gasóleo (OBDb/CarGeek
    // quadrante VW); promoção só raw+quadrante repetível.
    val DIDS = listOf(0xF187, 0xF189, 0x2206, 0x229A, 0x2299, 0x2294, 0x22B0, 0x1014, 0x220C, 0x202F, 0x22B8, 0x2203,
        0xF40C, 0xF40D, 0xF405, 0xF42F, 0xF446, 0xF45C,
        0x2232, 0x222A, 0x2243, 0x2244, 0x2248, 0x224A, 0x224B, 0x22A0, 0x22A1,
        // 3.0.11 só-log: vizinhos ESI/serviço + autonomia 22E0/22E1
        0x2245, 0x2246, 0x2247, 0x2249, 0x224C, 0x22E0, 0x22E1)
    private val ESI_DIDS = setOf(0x2232, 0x222A, 0x2243, 0x2244, 0x2248,
        0x224A, 0x224B, 0x22A0, 0x22A1)
    const val CONFIRM_GAP_MS = 60_000L
    const val CONFIRMED_STALE_MS = 180L * 86_400_000L
    // Fotografia quadrante 16/12/2026 ~13:13 Europe/Lisbon.
    const val REFERENCE_AT_MS = 1797426780000L

    data class Refs(val oilKm: Double = 2300.0, val oilDays: Double = 129.0,
                    val inspKm: Double = 22700.0, val inspDays: Double = 205.0,
                    val fuelRangeKm: Double = 100.0, val oilTempC: Double = 50.0,
                    val capturedAtMs: Long = REFERENCE_AT_MS)

    data class DecodeResult(
        val data: ClusterData,
        val profile: ClusterProfile,
        val changed: Boolean,
        val pendingFields: Set<ClusterField> = emptySet(),
        val ambiguousFields: Set<ClusterField> = emptySet(),
        val expiredFields: Set<ClusterField> = emptySet(),
    )

    private data class FieldSpec(
        val reference: Double, val baseTol: Double, val validityMs: Long,
        val plausible: ClosedFloatingPointRange<Double>, val daysField: Boolean = false,
        val tolGrowthPerDay: Double = 0.0, val tolCap: Double = Double.MAX_VALUE,
    )
    private fun spec(field: ClusterField, refs: Refs): FieldSpec = when (field) {
        ClusterField.OIL_KM -> FieldSpec(refs.oilKm, 150.0, 14L * 86_400_000,
            0.0..60_000.0, tolGrowthPerDay = 30.0, tolCap = 600.0)
        ClusterField.OIL_DAYS -> FieldSpec(refs.oilDays, 3.0, 60L * 86_400_000,
            0.0..800.0, daysField = true)
        ClusterField.INSPECTION_KM -> FieldSpec(refs.inspKm, 300.0, 14L * 86_400_000,
            0.0..100_000.0, tolGrowthPerDay = 30.0, tolCap = 900.0)
        ClusterField.INSPECTION_DAYS -> FieldSpec(refs.inspDays, 3.0, 60L * 86_400_000,
            0.0..1_500.0, daysField = true)
        ClusterField.FUEL_RANGE -> FieldSpec(refs.fuelRangeKm, 20.0, 2L * 86_400_000,
            0.0..2_000.0)
        ClusterField.OIL_TEMP -> FieldSpec(refs.oilTempC, 5.0, 86_400_000,
            -40.0..150.0)
    }
    private fun expected(field: ClusterField, refs: Refs, nowMs: Long): Double {
        val sp = spec(field, refs)
        if (!sp.daysField) return sp.reference
        val elapsedDays = (nowMs - refs.capturedAtMs).coerceAtLeast(0) / 86_400_000.0
        return sp.reference - elapsedDays
    }
    private fun tolerance(field: ClusterField, refs: Refs, nowMs: Long): Double {
        val sp = spec(field, refs)
        val elapsedDays = (nowMs - refs.capturedAtMs).coerceAtLeast(0) / 86_400_000.0
        return minOf(sp.baseTol + elapsedDays * sp.tolGrowthPerDay, sp.tolCap)
    }
    private fun referenceValid(field: ClusterField, refs: Refs, nowMs: Long): Boolean =
        nowMs >= refs.capturedAtMs &&
            nowMs - refs.capturedAtMs <= spec(field, refs).validityMs

    /** Janelas u16/u32 com escalas usuais VAG (1, /10, x10, /1000). */
    fun windows(bytes: List<Int>): List<Double> {
        val out = mutableListOf<Double>()
        for (len in listOf(2, 3, 4)) for (i in 0..bytes.size - len) {
            val v = bytes.subList(i, i + len).fold(0L) { a, x -> (a shl 8) or x.toLong() }
            if (v == 0L) continue
            out += listOf(v.toDouble(), v / 10.0, v * 10.0, v / 1000.0)
        }
        return out
    }
    fun match(bytes: List<Int>, ref: Double, tol: Double): Boolean =
        windows(bytes).any { abs(it - ref) <= tol }

    private data class WindowHit(val did: Int, val offset: Int, val length: Int,
                                 val multiplier: Double, val addend: Double,
                                 val formula: String, val value: Double)
    private fun detailedWindows(did: Int, bytes: List<Int>): List<WindowHit> {
        val out = mutableListOf<WindowHit>()
        for (len in listOf(2, 3, 4)) for (i in 0..bytes.size - len) {
            val v = bytes.subList(i, i + len).fold(0L) { a, x -> (a shl 8) or x.toLong() }
            if (v == 0L) continue
            for (mult in listOf(1.0, 0.1, 10.0, 0.001)) {
                out += WindowHit(did, i, len, mult, 0.0,
                    "u${len * 8}*$mult+0.0", v * mult)
            }
        }
        return out
    }
    private fun u16(raw: Map<Int, List<Int>>, did: Int): Double? =
        raw[did]?.takeIf { it.size >= 2 }?.let { (it[0] shl 8 or it[1]).toDouble() }

    private fun candidateValue(c: ClusterCandidate, raw: Map<Int, List<Int>>): Double? {
        return when (c.formula) {
            "ESI_REMAINING_KM" -> {
                val maxKm = u16(raw, 0x22A0)?.times(100) ?: return null
                val done = u16(raw, 0x2243)?.times(100) ?: return null
                maxKm - done - (u16(raw, 0x224A)?.times(100) ?: 0.0) -
                    (u16(raw, 0x224B)?.times(100) ?: 0.0)
            }
            "ESI_REMAINING_DAYS" -> {
                val maxDays = u16(raw, 0x22A1) ?: return null
                val done = u16(raw, 0x2244) ?: return null
                maxDays - done
            }
            else -> {
                val bytes = raw[c.did] ?: return null
                if (c.offset < 0 || c.length <= 0 || c.offset + c.length > bytes.size) null
                else bytes.subList(c.offset, c.offset + c.length)
                    .fold(0L) { a, x -> (a shl 8) or x.toLong() } *
                    c.multiplier + c.addend
            }
        }
    }

    private fun discoveryHits(field: ClusterField, raw: Map<Int, List<Int>>,
                              refs: Refs, nowMs: Long): List<WindowHit> {
        val exp = expected(field, refs, nowMs)
        val tol = tolerance(field, refs, nowMs)
        val sp = spec(field, refs)
        val hits = mutableListOf<WindowHit>()
        // Fórmulas ESI conhecidas (contadores): candidato próprio.
        if (field == ClusterField.OIL_KM) {
            val probe = ClusterCandidate(field, 0x2243, 0, 2, 100.0, 0.0,
                "ESI_REMAINING_KM", 0, nowMs, nowMs, 0.0, exp, refs.capturedAtMs, 0)
            candidateValue(probe, raw)?.let {
                hits += WindowHit(0x2243, 0, 2, 100.0, 0.0, "ESI_REMAINING_KM", it) }
        }
        if (field == ClusterField.OIL_DAYS) {
            val probe = ClusterCandidate(field, 0x2244, 0, 2, 1.0, 0.0,
                "ESI_REMAINING_DAYS", 0, nowMs, nowMs, 0.0, exp, refs.capturedAtMs, 0)
            candidateValue(probe, raw)?.let {
                hits += WindowHit(0x2244, 0, 2, 1.0, 0.0, "ESI_REMAINING_DAYS", it) }
        }
        if (field == ClusterField.OIL_TEMP) {
            raw[0xF45C]?.firstOrNull()?.let { b ->
                hits += WindowHit(0xF45C, 0, 1, 1.0, -40.0, "u8*1.0-40.0", b - 40.0) }
        }
        for ((did, bytes) in raw) {
            if (did in ESI_DIDS || did == 0xF187 || did == 0xF189) continue
            if (field == ClusterField.OIL_TEMP && did == 0xF45C) continue
            hits += detailedWindows(did, bytes)
        }
        return hits.filter { it.value in sp.plausible && abs(it.value - exp) <= tol }
            .sortedBy { abs(it.value - exp) }
    }

    fun decode(rawByDid: Map<Int, List<Int>>, nowMs: Long,
               refs: Refs = Refs()): ClusterData =
        decodeWithProfile(rawByDid, nowMs, refs, ClusterProfile()).data

    fun decodeWithProfile(rawByDid: Map<Int, List<Int>>, nowMs: Long,
                          refs: Refs = Refs(),
                          profileIn: ClusterProfile = ClusterProfile()): DecodeResult {
        val expired = mutableSetOf<ClusterField>()
        val ambiguous = mutableSetOf<ClusterField>()
        val pending = mutableSetOf<ClusterField>()
        // Podar expirados: pendente fora da validade da referência;
        // confirmado sem observação há >180 dias deixa de promover.
        val candidates = profileIn.candidates.filter { c ->
            val dead = if (c.confirmed) nowMs - c.lastSeenMs > CONFIRMED_STALE_MS
                       else nowMs > c.expiresAtMs
            if (dead) expired += c.field
            !dead
        }.toMutableList()

        fun readingFor(field: ClusterField): Reading {
            val sp = spec(field, refs)
            val confirmed = candidates.filter { it.field == field && it.confirmed }
            if (confirmed.isNotEmpty()) {
                val values = confirmed.mapNotNull { c ->
                    candidateValue(c, rawByDid)?.takeIf { it in sp.plausible }?.let { c to it }
                }
                if (values.isEmpty()) return Reading.NONE
                val distinct = values.map { it.second }
                val tol = tolerance(field, refs, nowMs)
                if (distinct.max() - distinct.min() > max(tol, 1.0)) {
                    ambiguous += field; return Reading.NONE
                }
                val (cand, value) = values.first()
                val idx = candidates.indexOf(cand)
                if (idx >= 0) candidates[idx] = cand.copy(
                    lastSeenMs = nowMs, lastValue = value,
                    expiresAtMs = nowMs + CONFIRMED_STALE_MS)
                return Reading(value, Source.ECU_UDS, Confidence.MEDIA, nowMs)
            }
            // Sem confirmado: descobrir só dentro da validade da referência.
            if (!referenceValid(field, refs, nowMs)) {
                if (candidates.any { it.field == field }) expired += field
                candidates.removeAll { it.field == field && !it.confirmed }
                return Reading.NONE
            }
            val hits = discoveryHits(field, rawByDid, refs, nowMs)
            if (hits.isEmpty()) return Reading.NONE
            val exp = expected(field, refs, nowMs)
            val tol = tolerance(field, refs, nowMs)
            val best = hits.first()
            val bestErr = abs(best.value - exp)
            val rival = hits.drop(1).firstOrNull {
                !(it.did == best.did && it.offset == best.offset &&
                  it.length == best.length && it.multiplier == best.multiplier &&
                  it.formula == best.formula)
            }
            // Ambíguo se rival quase tão bom: não confirmar nenhum.
            if (rival != null && abs(rival.value - exp) <=
                    max(tol, bestErr + max(1.0, tol * 0.25)) &&
                abs(rival.value - exp) - bestErr <= max(1.0, tol * 0.25)) {
                ambiguous += field
                return Reading.NONE
            }
            val expires = refs.capturedAtMs + sp.validityMs
            val existing = candidates.firstOrNull {
                it.field == field && it.did == best.did && it.offset == best.offset &&
                it.length == best.length && it.multiplier == best.multiplier &&
                it.addend == best.addend && it.formula == best.formula
            }
            // Um pendente por campo: identidade diferente reinicia a prova.
            candidates.removeAll { it.field == field && !it.confirmed && it != existing }
            val updated = if (existing == null) {
                ClusterCandidate(field, best.did, best.offset, best.length,
                    best.multiplier, best.addend, best.formula,
                    confirmations = 1, firstSeenMs = nowMs, lastSeenMs = nowMs,
                    lastValue = best.value, referenceValue = exp,
                    referenceAtMs = refs.capturedAtMs, expiresAtMs = expires)
            } else if (nowMs - existing.lastSeenMs >= CONFIRM_GAP_MS) {
                existing.copy(confirmations = minOf(2, existing.confirmations + 1),
                    lastSeenMs = nowMs, lastValue = best.value,
                    referenceValue = exp, expiresAtMs =
                        if (existing.confirmations + 1 >= 2)
                            nowMs + CONFIRMED_STALE_MS else expires)
            } else existing.copy(lastValue = best.value)
            if (existing == null) candidates += updated
            else candidates[candidates.indexOf(existing)] = updated
            return if (updated.confirmed)
                Reading(best.value, Source.ECU_UDS, Confidence.MEDIA, nowMs)
            else { pending += field; Reading.NONE }
        }

        val oilKm = readingFor(ClusterField.OIL_KM)
        val oilDays = readingFor(ClusterField.OIL_DAYS)
        val inspKm = readingFor(ClusterField.INSPECTION_KM)
        val inspDays = readingFor(ClusterField.INSPECTION_DAYS)
        val range = readingFor(ClusterField.FUEL_RANGE)
        // Temp. óleo F45C é espelho conhecido do PID 5C: leitura direta
        // plausível sem depender dos 50 °C da fotografia (óleo quente lê).
        val f45c = rawByDid[0xF45C]?.firstOrNull()?.minus(40)?.toDouble()
            ?.takeIf { it in -40.0..150.0 }
        val oilTemp = if (f45c != null) {
            val existing = candidates.firstOrNull {
                it.field == ClusterField.OIL_TEMP && it.did == 0xF45C }
            val cand = ClusterCandidate(ClusterField.OIL_TEMP, 0xF45C, 0, 1,
                1.0, -40.0, "u8*1.0-40.0", confirmations = 2,
                firstSeenMs = existing?.firstSeenMs ?: nowMs,
                lastSeenMs = nowMs, lastValue = f45c,
                referenceValue = refs.oilTempC,
                referenceAtMs = refs.capturedAtMs,
                expiresAtMs = nowMs + CONFIRMED_STALE_MS)
            candidates.removeAll { it.field == ClusterField.OIL_TEMP }
            candidates += cand
            Reading(f45c, Source.ECU_UDS, Confidence.MEDIA, nowMs)
        } else readingFor(ClusterField.OIL_TEMP)

        fun rd(v: Double?) = v?.let { Reading(it, Source.ECU_UDS, Confidence.MEDIA, nowMs) }
            ?: Reading.NONE
        val esiKm = u16(rawByDid, 0x2243)?.times(100)
        val esiDays = u16(rawByDid, 0x2244)
        val esiSoot = u16(rawByDid, 0x224A)?.times(100)
        val esiTherm = u16(rawByDid, 0x224B)?.times(100)
        val esiMaxKm = u16(rawByDid, 0x22A0)?.times(100)
        val esiMaxDays = u16(rawByDid, 0x22A1)
        // Ambiente quadrante (OBDb 714): 1014/220C u8/2-50 — é o valor
        // do mostrador; PID 46 do motor pode divergir (queixa Rafael).
        val ambient = listOf(0x1014, 0x220C).firstNotNullOfOrNull { d ->
            rawByDid[d]?.firstOrNull()?.let { it / 2.0 - 50.0 }
                ?.takeIf { it in -40.0..60.0 } }
        // Gasóleo quadrante (OBDb 714): 2206 u8 litros; 229A volume
        // bytes 42-43 /10 L. Só plausível 0..70 L.
        val fuelL = rawByDid[0x2206]?.firstOrNull()?.toDouble()
            ?.takeIf { it in 0.0..70.0 }
            ?: rawByDid[0x229A]?.takeIf { it.size >= 44 }
                ?.let { (it[42] shl 8 or it[43]) / 10.0 }
                ?.takeIf { it in 0.0..70.0 }
        val promoted = listOf(oilKm, oilDays, inspKm, inspDays, range, oilTemp)
            .any { it.value != null }
        val source = when {
            promoted -> "Quadrante 714 (candidato confirmado)"
            esiKm != null || esiDays != null ->
                "Quadrante 714 (contadores ESI; serviço por confirmar)"
            else -> ""
        }
        val profileOut = ClusterProfile(candidates.toList(),
            if (candidates.toList() != profileIn.candidates) nowMs
            else profileIn.updatedAtMs)
        return DecodeResult(
            ClusterData(oilKm, oilDays, inspKm, inspDays, range, oilTemp,
                rd(ambient), rd(fuelL), source,
                rd(esiKm), rd(esiDays), rd(esiSoot), rd(esiTherm),
                rd(esiMaxKm), rd(esiMaxDays), rd(u16(rawByDid, 0x2248))),
            profileOut,
            changed = profileOut != profileIn,
            pendingFields = pending, ambiguousFields = ambiguous,
            expiredFields = expired)
    }
}

/** Interpolação só visual da agulha entre amostras reais; nunca gravada. */
object NeedleInterp { fun frac(value: Double?, max: Double): Float = value?.let { (it/max).coerceIn(0.0,1.0).toFloat() } ?: 0f }

