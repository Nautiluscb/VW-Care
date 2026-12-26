package pt.sharancare.clean.domain

import kotlin.math.abs

/** Consumo instantâneo: parado L/h, em andamento L/100 km (Rafael 25/12). */
object InstantConsumption {
    const val MOVING_KMH = 5.0 // 3.0.8 auditoria: <5 km/h L/h, sem pico 3-5
    data class Display(val value: Double?, val unit: String)
    fun display(fuelRateLh: Double?, speedKmh: Double?): Display =
        if (fuelRateLh == null) Display(null, if ((speedKmh ?: 0.0) >= MOVING_KMH) "L/100 km" else "L/h")
        else if (speedKmh != null && speedKmh >= MOVING_KMH)
            Display(fuelRateLh / speedKmh * 100.0, "L/100 km")
        else Display(fuelRateLh, "L/h")
    fun format(fuelRateLh: Double?, speedKmh: Double?, approx: Boolean = false): String {
        val d = display(fuelRateLh, speedKmh)
        val v = d.value?.let { "%.1f".format(it).replace('.', ',') } ?: "—"
        return (if (approx && d.value != null) "≈ " else "") + "$v ${d.unit}"
    }
}

/** Diagnóstico preventivo (3.0.6): NÃO tempo real. Rotina a cada 50 km
 *  percorridos ou a pedido. Limiares conservadores DFLA; sem leitura =
 *  sem conclusão; alerta só com evidência. ECU só-leitura. */
object PreventiveDiag {
    const val INTERVAL_KM = 50.0
    enum class Severity { INFO, ATENCAO, ALERTA }
    data class Finding(val severity: Severity, val title: String,
                       val evidence: String, val confidence: String)
    data class Input(
        val rpm: Double? = null, val speedKmh: Double? = null,
        val coolantC: Double? = null, val oilC: Double? = null,
        val voltageV: Double? = null, val fuelRateLh: Double? = null,
        val sootG: Double? = null, val kmSinceRegen: Double? = null,
        val diffPressureKpa: Double? = null, val exhaustC: Double? = null,
        val ashG: Double? = null, val adbluePct: Double? = null,
        val adblueRangeKm: Double? = null, val railBar: Double? = null,
        val turboBar: Double? = null, val regenActive: Boolean = false,
        val dtcs: List<String>? = null,
        val tripAvgL100: Double? = null, val tripDistanceKm: Double = 0.0,
        // Histórico série 15 dias: (ts, valores) já parseado.
        val history: List<Pair<Long, Map<String, Double>>> = emptyList(),
    )
    data class Result(val atMs: Long, val findings: List<Finding>,
                      val checked: Int, val trigger: String) {
        val worst: Severity get() = findings.maxOfOrNull { it.severity } ?: Severity.INFO
        fun summaryLines(): List<String> = listOf(
            "preventivo_em;${java.util.Date(atMs)};gatilho;$trigger;verificacoes;$checked",
        ) + if (findings.isEmpty()) listOf("preventivo;sem desvios fora das faixas conservadoras")
            else findings.map { "preventivo;${it.severity};${it.title};${it.evidence};confianca ${it.confidence}" }
    }

    fun due(accumulatedKm: Double, lastRoutineKm: Double?, neverRan: Boolean): Boolean =
        neverRan || (lastRoutineKm != null && accumulatedKm - lastRoutineKm >= INTERVAL_KM)

    private fun f(v: Double, d: Int = 1) = "%.${d}f".format(v).replace('.', ',')
    private fun median(xs: List<Double>): Double? =
        xs.sorted().takeIf { it.isNotEmpty() }?.let {
            if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }

    fun analyze(input: Input, atMs: Long, trigger: String): Result {
        val out = mutableListOf<Finding>(); var checked = 0
        fun chk(cond: Boolean, sev: Severity, title: String, ev: String, conf: String = "MEDIA") {
            checked++; if (cond) out += Finding(sev, title, ev, conf)
        }
        // DTC da ECU: facto, não previsão.
        input.dtcs?.let { chk(it.isNotEmpty(), Severity.ALERTA, "Erros gravados na ECU",
            it.joinToString(", "), "ALTA") }
        input.sootG?.let { s ->
            chk(s >= 20, Severity.ALERTA, "Fuligem DPF alta", "${f(s,2)} g (referência 24 g)", "ALTA")
            if (s in 16.0..<20.0) chk(true, Severity.ATENCAO, "Fuligem DPF a subir",
                "${f(s,2)} g", "ALTA")
            input.kmSinceRegen?.takeIf { it > 80 }?.let { km ->
                val rate = s / km
                chk(rate > 0.095, Severity.ATENCAO, "Acumulação de fuligem rápida",
                    "${f(rate,3)} g/km em ${f(km,0)} km desde regeneração", "MEDIA")
            }
        }
        input.kmSinceRegen?.let { chk(it > 380, Severity.ATENCAO,
            "Muitos km sem regeneração", "${f(it,0)} km", "MEDIA") }
        input.diffPressureKpa?.let { p ->
            chk(p > 20, Severity.ALERTA, "Pressão diferencial muito alta", "${f(p)} kPa", "MEDIA")
            if (p in 10.0..20.0) chk(true, Severity.ATENCAO, "Pressão diferencial alta",
                "${f(p)} kPa", "MEDIA")
        }
        input.exhaustC?.takeIf { !input.regenActive }?.let { t ->
            chk(t > 650, Severity.ALERTA, "Escape muito quente sem regeneração", "${f(t,0)} °C", "MEDIA")
            if (t in 600.0..650.0) chk(true, Severity.ATENCAO, "Escape quente sem regeneração",
                "${f(t,0)} °C", "BAIXA")
        }
        input.coolantC?.let { t ->
            chk(t > 105, Severity.ALERTA, "Líquido de arrefecimento quente", "${f(t,0)} °C", "ALTA")
            if (t in 99.0..105.0) chk(true, Severity.ATENCAO, "Líquido acima do habitual",
                "${f(t,0)} °C", "MEDIA")
        }
        input.oilC?.let { t ->
            chk(t > 130, Severity.ALERTA, "Óleo muito quente", "${f(t,0)} °C", "MEDIA")
            if (t in 121.0..130.0) chk(true, Severity.ATENCAO, "Óleo quente", "${f(t,0)} °C", "MEDIA")
        }
        if ((input.rpm ?: 0.0) > 600) input.voltageV?.let { v ->
            chk(v < 12.4, Severity.ALERTA, "Tensão de carga baixa", "${f(v)} V com motor a trabalhar", "ALTA")
            if (v in 12.4..<13.0) chk(true, Severity.ATENCAO, "Carga do alternador fraca", "${f(v)} V", "MEDIA")
            chk(v > 15.2, Severity.ATENCAO, "Tensão de carga alta", "${f(v)} V", "MEDIA")
        }
        input.adbluePct?.let { p ->
            chk(p < 8, Severity.ALERTA, "AdBlue muito baixo", "${f(p,0)}%", "MEDIA")
            if (p in 8.0..<15.0) chk(true, Severity.ATENCAO, "AdBlue baixo", "${f(p,0)}%", "MEDIA")
        }
        input.adblueRangeKm?.let { chk(it < 1000, Severity.ATENCAO,
            "Autonomia AdBlue curta", "${f(it,0)} km", "MEDIA") }
        input.ashG?.let { g ->
            chk(g > 78, Severity.ALERTA, "Cinzas DPF perto do limite", "${f(g,0)} g (limite ≈80 g)", "MEDIA")
            if (g in 72.0..78.0) chk(true, Severity.ATENCAO, "Cinzas DPF altas", "${f(g,0)} g", "MEDIA")
        }
        // Ralenti: caudal e rail só concluem parado e quente-ish.
        val idle = (input.speedKmh ?: 99.0) < 3 && (input.rpm ?: 0.0) in 650.0..1000.0
        if (idle) {
            input.fuelRateLh?.let { r ->
                chk(r > 1.6, Severity.ALERTA, "Consumo ao ralenti muito alto",
                    "${f(r,2)} L/h (quadrante ≈0,7–0,8)", "MEDIA")
                if (r in 1.2..1.6) chk(true, Severity.ATENCAO, "Consumo ao ralenti alto",
                    "${f(r,2)} L/h", "MEDIA")
            }
            input.railBar?.let { b -> chk(b < 180 || b > 450, Severity.ATENCAO,
                "Pressão rail ao ralenti fora da faixa larga", "${f(b,0)} bar", "BAIXA") }
        }
        input.turboBar?.let { chk(it > 2.2, Severity.ALERTA, "Pressão turbo muito alta",
            "${f(it,2)} bar", "BAIXA") }
        if (input.tripDistanceKm > 20) input.tripAvgL100?.let {
            chk(it > 12, Severity.ATENCAO, "Média da viagem alta", "${f(it)} L/100 em ${f(input.tripDistanceKm,0)} km", "BAIXA") }
        // Tendências do histórico próprio.
        val h = input.history
        if (h.size > 60) {
            // Intervalos entre regenerações: queda de km_since_regen.
            val intervals = mutableListOf<Double>(); var prev: Double? = null
            h.forEach { (_, m) -> m["km_since_regen"]?.let { km ->
                prev?.let { p -> if (km < p - 20) intervals += p }; prev = km } }
            if (intervals.size >= 3) {
                val last = intervals.last(); val med = median(intervals.dropLast(1))
                if (med != null && med > 0) chk(last < 180 && last < med * 0.6,
                    Severity.ATENCAO, "Regenerações a encurtar",
                    "último intervalo ${f(last,0)} km vs mediana ${f(med,0)} km", "MEDIA")
            }
            // Pressão diferencial ao ralenti: mediana histórica.
            val idleP = h.mapNotNull { (_, m) ->
                val sp = m["speed_kmh"]; val rpm = m["rpm"]; val p = m["diff_pressure_kpa"]
                if (sp != null && rpm != null && p != null && sp < 5 && rpm in 650.0..1000.0) p else null }
            if (idleP.size >= 30) median(idleP)?.let { med ->
                chk(med > 3.5, Severity.ATENCAO, "Pressão diferencial ao ralenti a subir",
                    "mediana ${f(med)} kPa em ${idleP.size} amostras (base ≈0,5–1,9)", "MEDIA") }
            // Fuligem máxima recente repetida perto do limiar.
            val sootMax = h.mapNotNull { it.second["soot_g"] }.maxOrNull()
            if (sootMax != null) chk(sootMax >= 21, Severity.ATENCAO,
                "Fuligem já passou 21 g no histórico", "máx ${f(sootMax,2)} g em 15 dias", "MEDIA")
        }
        // Anti-ruído: ALERTA preventivo sem DTC exige extremo ou 2+ sinais.
        val hasDtc = out.any { it.title.startsWith("Erros gravados") }
        val alerts = out.count { it.severity == Severity.ALERTA }
        val final = if (!hasDtc && alerts == 1 && out.size == 1 &&
            out[0].confidence == "BAIXA")
            out.map { it.copy(severity = Severity.ATENCAO) } else out
        return Result(atMs, final.sortedByDescending { it.severity }, checked, trigger)
    }
}

/** Via indireta honesta gasóleo (fora da caixa, 25/12): autonomia
 *  provada 100C × média global => litros estimados com intervalo.
 *  Nunca leitura direta; ecrã etiqueta ≈ estimativa. */
object FuelEstimate {
    data class Estimate(val litres: Double, val low: Double, val high: Double)
    fun fromRange(rangeKm: Double?, avgL100: Double?): Estimate? {
        if (rangeKm == null || avgL100 == null || rangeKm <= 0 || avgL100 <= 0) return null
        val l = rangeKm * avgL100 / 100.0
        if (l > 90) return null
        return Estimate(l, l * 0.7, minOf(l * 1.3, 75.0))
    }
}

/** Eco condução (3.0.8, opção B sem mapa): estimativa etiquetada.
 *  Penalização de trajetos curtos ponderada por km (auditoria
 *  25/12: contagem distorcia recados curtos), não por nº de viagens. */
object EcoScore {
    data class Score(val score: Int, val grade: String, val shortKmSharePct: Double)
    private fun grade(score: Int) = when {
        score >= 85 -> "A"; score >= 70 -> "B"; score >= 55 -> "C"
        score >= 40 -> "D"; else -> "E" }
    fun score(trips: List<TripSummary>, avgL100: Double?): Score? {
        val avg = avgL100 ?: return null
        val totalKm = trips.sumOf { it.distanceKm }
        val shortKm = trips.filter { it.type == TripType.URBANO_CURTO }
            .sumOf { it.distanceKm }
        val shortShare = if (totalKm > 0) shortKm / totalKm * 100.0 else 0.0
        val s = (100 - (avg - 6.5).coerceAtLeast(0.0) * 12 - shortShare * 0.25)
            .toInt().coerceIn(0, 100)
        return Score(s, grade(s), shortShare)
    }
    /** Pontuação por viagem p/ gráfico eco: consumo estimado da
     *  viagem + penalização curta proporcional. Sem consumo, null. */
    fun perTrip(trip: TripSummary): Int? {
        val avg = trip.consumptionL100 ?: return null
        val shortPenalty = if (trip.type == TripType.URBANO_CURTO)
            ((8.0 - trip.distanceKm).coerceIn(0.0, 8.0) / 8.0) * 10.0 else 0.0
        return (100 - (avg - 6.5).coerceAtLeast(0.0) * 12 - shortPenalty)
            .toInt().coerceIn(0, 100)
    }
    /** Histórico real p/ gráfico: últimas [count] viagens com
     *  pontuação, mais antigas primeiro. */
    fun history(trips: List<TripSummary>, count: Int = 10): List<Pair<TripSummary, Int>> =
        trips.sortedBy { it.startedAtMs }
            .mapNotNull { t -> perTrip(t)?.let { t to it } }
            .takeLast(count.coerceAtLeast(0))
}

/** AdBlue apresentação (3.0.8): litros 1A6C provados mandam;
 *  % direta PID 85 é outra fonte e mostra-se etiquetada à parte,
 *  nunca como litros/capacidade. Autonomia sem DID 29B1 =
 *  estimativa etiquetada ≈ litros x 680 km/L (quadrante 8.000 km
 *  a 11,76 L). Barra pelos litros/capacidade configurada. */
object AdBlueDisplay {
    const val KM_PER_LITRE = 680.0
    data class Display(val litres: Double?, val pctDirect: Double?,
                       val rangeKm: Double?, val rangeEstimated: Boolean,
                       val barFrac: Float?)
    fun display(litres: Double?, pctDirect: Double?, rangeKm: Double?,
                tankLitres: Double): Display {
        val range = rangeKm ?: litres?.let { it * KM_PER_LITRE }
        val bar = when {
            litres != null && tankLitres > 0 ->
                (litres / tankLitres).toFloat().coerceIn(0f, 1f)
            pctDirect != null -> (pctDirect / 100.0).toFloat().coerceIn(0f, 1f)
            else -> null
        }
        return Display(litres, pctDirect, range,
            rangeEstimated = rangeKm == null && litres != null, barFrac = bar)
    }
}
