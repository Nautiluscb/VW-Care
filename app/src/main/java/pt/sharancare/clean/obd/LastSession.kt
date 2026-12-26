package pt.sharancare.clean.obd

import pt.sharancare.clean.domain.*

/**
 * Política última sessão vs tempo real (0.8.1, council P1), pura/testável:
 * SEM_RESPOSTA ≠ DESLIGADO. A última sessão só entra em DESLIGADO ou
 * OCUPADO_OU_INACESSIVEL (importação offline); nunca por cima de
 * A_LIGAR/LIGADO/SEM_RESPOSTA. Ao voltar tempo real, showingLastSession
 * e lastSessionAtMs limpam atomicamente no mesmo estado — verde nunca
 * coexiste com última sessão.
 */
object LastSessionPolicy {
    fun canRefresh(conn: ConnState): Boolean =
        conn == ConnState.DESLIGADO || conn == ConnState.OCUPADO_OU_INACESSIVEL

    /** Estado ao vivo: sem rasto de última sessão. */
    fun cleared(s: ObdState): ObdState =
        s.copy(showingLastSession = false, lastSessionAtMs = 0L)

    /**
     * Ligação após uma amostra: resposta real -> LIGADO; silêncio
     * sustentado -> SEM_RESPOSTA; silêncio curto mantém o estado atual
     * (A_LIGAR não fica verde antes da 1.ª resposta; SEM_RESPOSTA não
     * volta a verde sem resposta).
     */
    fun connAfterSample(current: ConnState, liveResponse: Boolean,
                        emptyCycles: Int): ConnState = when {
        liveResponse -> ConnState.LIGADO
        emptyCycles >= 3 -> ConnState.SEM_RESPOSTA
        current == ConnState.LIGADO || current == ConnState.SEM_RESPOSTA -> current
        else -> current
    }
}

/** Snapshot completo da última sessão (pedido Rafael 16/12): ao abrir sem
 *  ligação/Bluetooth, mostrar os últimos dados gravados, etiquetados
 *  "última sessão + data/hora", nunca como leitura atual. Formato texto
 *  chave=valor|fonte|confiança|atMs, sem VIN/matrícula. */
object LastSessionCodec {
    private fun enc(r: Reading) = r.value?.let { "$it|${r.source}|${r.confidence}|${r.atMs}" } ?: ""
    private fun dec(s: String?): Reading {
        val p = s?.split("|") ?: return Reading.NONE
        if (p.size < 4) return Reading.NONE
        val v = p[0].toDoubleOrNull() ?: return Reading.NONE
        return Reading(v,
            runCatching { Source.valueOf(p[1]) }.getOrDefault(Source.SEM_LEITURA),
            runCatching { Confidence.valueOf(p[2]) }.getOrDefault(Confidence.NENHUMA),
            p[3].toLongOrNull() ?: 0L)
    }

    fun encode(s: ObdState, atMs: Long): String {
        val d = s.dpf; val c = s.cluster
        val m = linkedMapOf(
            "at" to atMs.toString(),
            "rpm" to enc(s.rpm), "speed" to enc(s.speedKmh), "coolant" to enc(s.coolantC),
            "maf" to enc(s.mafGs), "voltage" to enc(s.voltage), "fuelRate" to enc(s.fuelRateLh),
            "fuelMeasured" to if (s.fuelRateMeasured) "1" else "0",
            "soot" to enc(d.sootGrams), "regenDur" to enc(d.regenDurationMin),
            "kmRegen" to enc(d.kmSinceRegen), "diffP" to enc(d.diffPressureKpa),
            "exhaust" to enc(d.exhaustTempC), "ashL" to enc(d.ashLitres),
            "ashG" to enc(d.ashGrams), "ashLim" to enc(d.ashLimitGrams),
            "adblueRange" to enc(d.adblueRangeKm), "adbluePct" to enc(d.adblueLevelPct),
            "adblueL" to enc(d.adblueLitres), "fuelPct" to enc(d.fuelLevelPct),
            "fuelL" to enc(d.fuelLevelLitres),
            "svcKm" to enc(c.oilServiceKm), "svcDays" to enc(c.oilServiceDays),
            "inspKm" to enc(c.inspectionKm), "inspDays" to enc(c.inspectionDays),
            "fuelRange" to enc(c.fuelRangeKm), "oilTemp" to enc(c.oilTempC),
            "esiKm" to enc(c.esiKmSince), "esiDays" to enc(c.esiDaysSince),
            "esiSoot" to enc(c.esiSootKm), "esiTherm" to enc(c.esiThermalKm),
            "esiMaxKm" to enc(c.esiMaxKm), "esiMaxDays" to enc(c.esiMaxDays),
            "esiQuality" to enc(c.esiOilQuality),
            "dtcs" to (s.dtcs?.joinToString(",") ?: ""),
            "tripKm" to s.tripDistanceKm.toString(), "tripL" to s.tripLitres.toString(),
            "tripMin" to s.tripDurationMin.toString(),
            "odo" to (s.vehicle.odometerKm.value ?: ""),
        )
        s.sensorValues.forEach { (id, r) -> m["sensor.$id"] = enc(r) }
        return m.entries.joinToString("\n") { "${it.key}=${it.value}" }
    }

    /** Relatório CSV importado (offline): linhas chave;valor -> snapshot. */
    fun fromReportLines(lines: List<String>, atMs: Long): String? {
        val kv = lines.mapNotNull { val p = it.split(";"); if (p.size >= 2) p[0].trim() to p[1].trim() else null }.toMap()
        fun num(k: String): Double? = kv[k]?.substringBefore(" ")?.replace(",", ".")?.toDoubleOrNull()
        fun rd(k: String) = num(k)?.let { Reading(it, Source.ECU_UDS, Confidence.MEDIA, atMs) } ?: Reading.NONE
        val st = ObdState(
            coolantC = rd("liquido_c"), rpm = rd("rpm"),
            dpf = DpfState(sootGrams = rd("fuligem_g"), kmSinceRegen = rd("km_desde_regen"),
                adblueLevelPct = rd("adblue_pct"), adblueLitres = rd("adblue_litros"),
                adblueRangeKm = rd("adblue_autonomia_km"), fuelLevelPct = rd("gasoleo_pct"),
                fuelLevelLitres = rd("gasoleo_litros")),
            cluster = ClusterData(oilServiceKm = rd("servico_oleo_km"),
                oilServiceDays = rd("servico_oleo_dias"), inspectionKm = rd("inspecao_km"),
                inspectionDays = rd("inspecao_dias"), fuelRangeKm = rd("gasoleo_autonomia_km"),
                oilTempC = rd("temp_oleo_c")))
        if (st.dpf.sootGrams.value == null && st.dpf.adblueLitres.value == null &&
            st.cluster.oilServiceKm.value == null) return null
        return encode(st, atMs)
    }

    /** Estado restaurado: desligado, sem fase/regeneração (não é atual). */
    fun decode(text: String, base: ObdState): ObdState? {
        if (text.isBlank()) return null
        val m = text.lines().mapNotNull {
            val i = it.indexOf('='); if (i <= 0) null else it.take(i) to it.drop(i + 1)
        }.toMap()
        val at = m["at"]?.toLongOrNull() ?: return null
        fun r(k: String) = dec(m[k])
        val sensors = m.filterKeys { it.startsWith("sensor.") }
            .mapKeys { it.key.removePrefix("sensor.") }
            .mapValues { dec(it.value) }.filterValues { it.value != null }
        val hasAny = listOf("rpm","soot","kmRegen","adblueL","coolant").any { r(it).value != null } ||
            sensors.isNotEmpty()
        if (!hasAny) return null
        return base.copy(
            conn = ConnState.DESLIGADO,
            rpm = r("rpm"), speedKmh = r("speed"), coolantC = r("coolant"),
            mafGs = r("maf"), voltage = r("voltage"), fuelRateLh = r("fuelRate"),
            fuelRateMeasured = m["fuelMeasured"] == "1",
            dpf = DpfState(
                sootGrams = r("soot"), regenDurationMin = r("regenDur"),
                kmSinceRegen = r("kmRegen"), diffPressureKpa = r("diffP"),
                exhaustTempC = r("exhaust"), ashLitres = r("ashL"),
                ashGrams = r("ashG"), ashLimitGrams = r("ashLim"),
                adblueRangeKm = r("adblueRange"), adblueLevelPct = r("adbluePct"),
                adblueLitres = r("adblueL"), fuelLevelPct = r("fuelPct"),
                fuelLevelLitres = r("fuelL"),
                regenActiveConfirmed = false, regenProbable = false),
            phase = RegenPhase.DESCONHECIDO, stoppedRegenerating = false,
            dtcs = m["dtcs"]?.takeIf { it.isNotEmpty() }?.split(","),
            sensorValues = sensors,
            cluster = ClusterData(
                oilServiceKm = r("svcKm"), oilServiceDays = r("svcDays"),
                inspectionKm = r("inspKm"), inspectionDays = r("inspDays"),
                fuelRangeKm = r("fuelRange"), oilTempC = r("oilTemp"),
                esiKmSince = r("esiKm"), esiDaysSince = r("esiDays"),
                esiSootKm = r("esiSoot"), esiThermalKm = r("esiTherm"),
                esiMaxKm = r("esiMaxKm"), esiMaxDays = r("esiMaxDays"),
                esiOilQuality = r("esiQuality")),
            tripDistanceKm = m["tripKm"]?.toDoubleOrNull() ?: 0.0,
            tripLitres = m["tripL"]?.toDoubleOrNull() ?: 0.0,
            tripDurationMin = m["tripMin"]?.toDoubleOrNull() ?: 0.0,
            // Restaurado nunca é viagem/tempo real em curso.
            tripActive = false, lastLiveAtMs = 0L,
            lastSessionAtMs = at, showingLastSession = true,
            message = "Sem ligação — a mostrar a última sessão",
        )
    }
}
