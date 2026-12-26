package pt.sharancare.clean.domain

import kotlin.math.abs

/**
 * 3.0.11 — DIDs adotados com prova do log 2026-12-26 17:37 (autoestrada
 * ~123 km/h, quadrante média 7,0 L/100, AdBlue 7.500 km, km 181.515) e
 * candidatos novos só-log para os valores em falta. Nada promovido sem
 * raw + quadrante repetível. ECU sempre só-leitura.
 */
object FuelFlow111A {
    /** 22111A raw/100 L/h: ralenti 0,72 vs quadrante 0,7 (20/12);
     *  carga 8,7 L/h a ~123 km/h = 7,07 L/100 vs média quadrante 7,0
     *  (26/12) — validado em carga, caudal principal. */
    fun litresPerHour(raw: Long): Double? =
        (raw / 100.0).takeIf { it in 0.0..60.0 }

    /** Escolha do caudal: 111A medido manda; PID 5E medido a seguir;
     *  MAF é estimativa etiquetada ≈. Devolve (L/h, medido). */
    fun choose(rate111A: Double?, rate5E: Double?,
               mafEstimate: Double?): Pair<Double?, Boolean> = when {
        rate111A != null && rate111A in 0.0..60.0 -> rate111A to true
        rate5E != null && rate5E in 0.01..60.0 -> rate5E to true
        mafEstimate != null -> mafEstimate to false
        else -> null to false
    }
}

object Torque1047 {
    /** 221047 s16/10 Nm: 38–41 ralenti (20/12), 91–213 em carga
     *  (26/12) — candidato forte, etiquetado por fechar. PID 62
     *  NO DATA repetido: blacklist por sessão, não martelar. */
    fun nm(raw: Long): Double? {
        val s = if (raw >= 32768) raw - 65536 else raw
        return Plausibility.torqueNm(s / 10.0)
    }
}

object AshStatus {
    enum class State { SEM_LEITURA, NORMAL, VIGIAR, LIMITE }
    /** 178C 65,4 g / 1793 80 g = 82% (26/12): «vigiar», não fim de
     *  vida. Volume 1153 0,16 L à parte, sem misturar contas. */
    fun state(percent: Double?): State = when {
        percent == null -> State.SEM_LEITURA
        percent >= 100.0 -> State.LIMITE
        percent >= 75.0 -> State.VIGIAR
        else -> State.NORMAL
    }
    fun label(state: State): String = when (state) {
        State.SEM_LEITURA -> "sem leitura"
        State.NORMAL -> "normal"
        State.VIGIAR -> "vigiar"
        State.LIMITE -> "no limite — oficina"
    }
}

/** Âncora do odómetro desatualizada (26/12: estimou 181.047, real
 *  181.515 — âncora 468 km atrás). Deteta divergência face a correção
 *  manual/abastecimento e pede confirmação; nunca inventa km nem
 *  sobrescreve a correção do utilizador com a estimativa velha. */
object AnchorCheck {
    const val STALE_DIFF_KM = 50.0
    data class Result(val stale: Boolean, val diffKm: Double,
                      val estimatedKm: Double?)
    fun evaluate(anchorKm: Double?, tripKm: Double,
                 manualKm: Double?): Result {
        val est = anchorKm?.takeIf { it > 0 }
            ?.plus(tripKm.coerceAtLeast(0.0))
        if (est == null || manualKm == null || manualKm <= 0)
            return Result(false, 0.0, est)
        val diff = manualKm - est
        return Result(abs(diff) > STALE_DIFF_KM, diff, est)
    }
}

/** Divergência OBD vs GPS (26/12: 15,3 vs 4,5 km). Causa provável no
 *  código antigo: fixes a 10 s/25 m + segmentos rejeitados em silêncio
 *  (dt>120 s, d>1 km, precisão>60 m) — com fixes espaçados por
 *  throttling do Android, TODOS os segmentos caíam e o GPS ficava
 *  curto sem registo. Correção: fixes 2 s/10 m, segmento plausível
 *  por velocidade implícita (sem tetos absolutos que matam autoestrada
 *  com fixes raros) e contadores aceite/rejeitado no log do fecho.
 *  Fonte da distância continua OBD quando divergem (chooseDistance). */
object GpsDivergence {
    fun coverage(obdKm: Double, gpsKm: Double): Double? =
        if (obdKm > 0.5) gpsKm / obdKm else null
    fun divergent(obdKm: Double, gpsKm: Double, gpsFixes: Int): Boolean {
        val c = coverage(obdKm, gpsKm) ?: return false
        return gpsFixes >= 3 && (c < 0.70 || c > 1.30)
    }
}

/** Candidatos novos 3.0.11, só-log em lote lento fatiado (5/lote),
 *  blacklist por sessão/módulo, sem atrasar provados. Hipóteses
 *  etiquetadas: vizinhos de DIDs provados + espelhos F4xx (J1979-DA)
 *  + módulos vizinhos. Promoção só raw+quadrante repetível. */
object Probe311 {
    // Motor 7E0: vizinhos 100C (autonomia provada) p/ volume gasóleo;
    // vizinhos 1A6C (AdBlue L provado) e 29B1 p/ autonomia AdBlue
    // direta; espelhos F4xx de PID 5E/62/63/85 p/ cruzar caudal/
    // binário/AdBlue sem PID NO DATA repetido.
    val ENGINE_LOG_ONLY = listOf(
        0x100A, 0x1011, 0x1012,           // vizinhos autonomia/nível?
        0x1A6B, 0x1A6D, 0x1A6E, 0x1A70,   // vizinhos AdBlue litros?
        0x29B0, 0x29B2,                   // vizinhos autonomia AdBlue?
        0xF45E, 0xF462, 0xF463, 0xF485,   // espelhos PID 5E/62/63/85
        0xF42E,                           // espelho PID 2E? (evap, controlo)
    )
    // Quadrante 714: vizinhos bloco ESI/serviço + 22E0 (tentado noutro
    // PQ p/ autonomia) — só raw, 714 continua mudo até prova.
    val CLUSTER_LOG_ONLY = listOf(
        0x2245, 0x2246, 0x2247, 0x2249, 0x224C, 0x22E0, 0x22E1,
    )
    // BCM 09 (70E/778, resp=req+0x6A): odómetro pode viver lá.
    val BCM_MODULE = "70E" to "778"
    val BCM_LOG_ONLY = listOf(0xF187, 0x22B8, 0x2203, 0x108C)
}
