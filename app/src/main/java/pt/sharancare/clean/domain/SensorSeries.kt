package pt.sharancare.clean.domain

/** Série temporal sensores (exportar p/ outra IA analisar): 1 amostra/s,
 *  retenção 15 dias, CSV largo com timestamp epoch ms + ISO. */
object SensorSeries {
    const val SAMPLE_MS = 1_000L
    const val RETENTION_MS = 15L * 86_400_000
    val ESSENTIAL = listOf("rpm","speed_kmh","coolant_c","maf_gs","voltage_v",
        "fuel_rate_lh","soot_g","km_since_regen","exhaust_c","diff_pressure_kpa",
        "adblue_l","adblue_pct","fuel_pct","oil_temp_c","regen_active")

    fun line(tsMs: Long, values: Map<String, Double?>): String =
        (listOf(tsMs.toString()) + ESSENTIAL.map { values[it]?.toString() ?: "" } +
            values.filterKeys { it !in ESSENTIAL }.entries.sortedBy { it.key }
                .map { "${it.key}=${it.value}" }).joinToString(";")

    fun parse(lines: List<String>): List<Pair<Long, Map<String, Double>>> =
        lines.mapNotNull { l ->
            val p = l.split(";"); val ts = p.firstOrNull()?.toLongOrNull() ?: return@mapNotNull null
            val m = mutableMapOf<String, Double>()
            ESSENTIAL.forEachIndexed { i, k -> p.getOrNull(i + 1)?.toDoubleOrNull()?.let { m[k] = it } }
            p.drop(ESSENTIAL.size + 1).forEach { kv ->
                val i = kv.indexOf('='); if (i > 0) kv.drop(i + 1).toDoubleOrNull()
                    ?.let { m[kv.take(i)] = it } }
            ts to m
        }

    fun prune(lines: List<String>, nowMs: Long): List<String> =
        lines.filter { (it.substringBefore(";").toLongOrNull() ?: 0) >= nowMs - RETENTION_MS }

    fun toCsv(lines: List<String>): String {
        val rows = parse(lines)
        val extra = rows.flatMap { it.second.keys }.distinct()
            .filter { it !in ESSENTIAL }.sorted()
        val cols = ESSENTIAL + extra
        return buildString {
            appendLine("timestamp_ms;iso;" + cols.joinToString(";"))
            rows.forEach { (ts, m) ->
                append(ts).append(';')
                    .append(java.time.Instant.ofEpochMilli(ts).toString())
                cols.forEach { append(';').append(m[it]?.toString() ?: "") }
                appendLine()
            }
        }
    }

    fun toJson(lines: List<String>): String = buildString {
        appendLine("[")
        val rows = parse(lines)
        rows.forEachIndexed { idx, (ts, m) ->
            append("{\"timestamp_ms\":").append(ts)
                .append(",\"iso\":\"").append(java.time.Instant.ofEpochMilli(ts)).append('"')
            m.entries.sortedBy { it.key }.forEach { (k, v) ->
                append(",\"").append(k).append("\":").append(v) }
            append("}").appendLine(if (idx < rows.size - 1) "," else "")
        }
        appendLine("]")
    }

    /** Pontos p/ gráfico: sensor id -> chave série. */
    fun keyFor(sensorId: String): String = when (sensorId) {
        "escape" -> "exhaust_c"; "liquido" -> "coolant_c"; "bateria" -> "voltage_v"
        "caudal" -> "fuel_rate_lh"; "velocidade" -> "speed_kmh"
        "dpf", "fuligem" -> "soot_g"; "nivel_gasoleo" -> "fuel_pct"
        "pressao_dif" -> "diff_pressure_kpa"; "km_regen" -> "km_since_regen"
        else -> sensorId
    }
}
