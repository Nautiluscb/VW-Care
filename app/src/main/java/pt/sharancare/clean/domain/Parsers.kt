package pt.sharancare.clean.domain

object ElmParser {
    fun clean(raw: String): String = raw.uppercase().replace(Regex("[^0-9A-F]"), "")

    fun isError(raw: String): Boolean {
        val r = raw.uppercase()
        return listOf("NO DATA", "ERROR", "UNABLE", "STOPPED", "?", "BUS INIT", "CAN ERROR")
            .any { r.contains(it) }
    }

    /** Bitmap de PIDs suportados (resposta 41 00/20/40/60 + 4 bytes). */
    fun supportedPids(raw: String, base: Int): Set<Int> {
        val hex = isoTpHex(raw)
        val marker = "41" + "%02X".format(base)
        val idx = hex.indexOf(marker)
        if (idx < 0 || hex.length < idx + 12) return emptySet()
        val bits = hex.substring(idx + 4, idx + 12).toLongOrNull(16) ?: return emptySet()
        val out = mutableSetOf<Int>()
        for (i in 0 until 32) if (bits and (1L shl (31 - i)) != 0L) out += base + i + 1
        return out
    }

    /** O bit do PID seguinte ao bloco indica se vale pedir o bitmap seguinte. */
    fun hasNextBlock(supported: Set<Int>, base: Int): Boolean = (base + 0x20) in supported

    private val pidLengths = mapOf(
        0x04 to 1, 0x05 to 1, 0x0B to 1, 0x0C to 2, 0x0D to 1, 0x0F to 1,
        0x10 to 2, 0x11 to 1, 0x23 to 2, 0x2F to 1, 0x33 to 1, 0x42 to 2,
        0x34 to 4, 0x45 to 1, 0x46 to 1, 0x49 to 1, 0x4A to 1, 0x5E to 2, 0x62 to 1,
        0x63 to 2,
        0x67 to 3, 0x69 to 7, 0x77 to 5, 0x78 to 9, 0x83 to 9,
        0x85 to 10, 0x88 to 13, 0x8B to 7, // J1979 multi-sensor: máscara + subvalores
    )

    private fun mode01Frames(raw: String): List<Pair<Int, List<Int>>> {
        if (isError(raw)) return emptyList()
        val hex = isoTpHex(raw); val out = mutableListOf<Pair<Int, List<Int>>>()
        var i = 0
        while (i + 4 <= hex.length) {
            if (hex.substring(i, i + 2) != "41") { i += 2; continue }
            val pid = hex.substring(i + 2, i + 4).toIntOrNull(16) ?: break
            val len = pidLengths[pid]
            if (len == null) { i += 2; continue }
            val start = i + 4
            if (start + len * 2 > hex.length) break
            out += pid to (0 until len).map {
                hex.substring(start + it * 2, start + it * 2 + 2).toInt(16) }
            i = start + len * 2
        }
        return out
    }
    fun mode01Values(raw: String): Map<Int, Double> =
        mode01Frames(raw).mapNotNull { (pid, b) ->
            decodePid(pid, b)?.let { pid to it } }.toMap()

    /** Subvalores J1979 multi-sensor (relatório Car Scanner Amarok
     *  EA288 17/12: EGT1-4, CAC1-2, NOx, EGR, reagente/AdBlue).
     *  Só sensores declarados na máscara de suporte (byte A). */
    fun mode01SensorValues(raw: String): Map<String, Double> {
        val out = mutableMapOf<String, Double>()
        for ((pid, b) in mode01Frames(raw)) {
            val mask = b.firstOrNull() ?: continue
            fun bit(i: Int) = mask and (1 shl i) != 0
            fun u16(i: Int) = b[i] * 256 + b[i + 1]
            when (pid) {
                0x67 -> for (i in 0..1) if (bit(i) && b.size > i + 1)
                    out["liquido${i + 1}"] = b[i + 1] - 40.0
                0x69 -> {
                    if (bit(0) && b.size > 1) out["egr_real"] = b[1] * 100.0 / 255.0
                    if (bit(1) && b.size > 2) out["egr_pedido"] = b[2] * 100.0 / 255.0
                    if (bit(2) && b.size > 3) out["egr_erro"] = b[3] * 100.0 / 128.0 - 100.0
                }
                0x77 -> for (i in 0..3) if (bit(i) && b.size > i + 1)
                    out["cac${i + 1}"] = b[i + 1] - 40.0
                0x78 -> for (i in 0..3) if (bit(i) && b.size > i * 2 + 2) {
                    val t = u16(i * 2 + 1) / 10.0 - 40.0
                    if (t in -39.0..950.0) out["escape${i + 1}"] = t
                }
                0x83 -> for (i in 0..3) if (bit(i) && b.size > i * 2 + 2) {
                    val ppm = u16(i * 2 + 1).toDouble() // OBDb J1979: ppm direto
                    if (ppm in 0.0..3000.0) out["nox${i + 1}"] = ppm
                }
                0x85 -> {
                    if (bit(0) && b.size > 2) out["adblue_consumo"] = u16(1) / 200.0
                    if (bit(1) && b.size > 4) out["adblue_pedido"] = u16(3) / 200.0
                    if (bit(2) && b.size > 5) out["adblue_nivel"] = b[5] * 100.0 / 255.0
                }
            }
        }
        return out
    }

    fun decodePid(pid: Int, b: List<Int>): Double? = when (pid) {
        0x04 -> b[0] * 100.0 / 255.0
        0x05 -> b[0] - 40.0
        0x0B -> b[0].toDouble()
        0x0C -> (b[0] * 256 + b[1]) / 4.0
        0x0D -> b[0].toDouble()
        0x0F -> b[0] - 40.0
        0x10 -> (b[0] * 256 + b[1]) / 100.0
        0x11, 0x45, 0x49, 0x4A -> b[0] * 100.0 / 255.0
        0x23 -> (b[0] * 256 + b[1]) * 10.0
        0x2F -> b[0] * 100.0 / 255.0
        0x33 -> b[0].toDouble()
        0x42 -> (b[0] * 256 + b[1]) / 1000.0
        0x46 -> b[0] - 40.0
        0x34 -> (b[0] * 256 + b[1]) / 32768.0 // lambda wideband
        0x5E -> (b[0] * 256 + b[1]) / 20.0
        0x62 -> b[0] - 125.0
        0x63 -> (b[0] * 256 + b[1]).toDouble()
        // 77 CACT: máscara + temperaturas 1 byte -40 (não é EGT).
        0x77 -> {
            val mask = b[0]; var best: Double? = null
            for (i in 1 until b.size) {
                if (mask and (1 shl (i - 1)) == 0) continue
                val t = b[i] - 40.0
                if (best == null || t > best) best = t
            }
            best
        }
        // 78 EGT: máscara + u16/10-40; maior válida. Suportado no DFLA.
        0x78 -> {
            val mask = b[0]; var best: Double? = null
            for (i in 0 until (b.size - 1) / 2) {
                if (mask and (1 shl i) == 0) continue
                val t = (b[1 + i * 2] * 256 + b[2 + i * 2]) / 10.0 - 40.0
                if (t in -39.0..950.0 && (best == null || t > best)) best = t
            }
            best
        }
        0x67 -> (1 until b.size).filter { b[0] and (1 shl (it - 1)) != 0 }
            .map { b[it] - 40.0 }.maxOrNull()
        0x69 -> if (b[0] and 1 != 0 && b.size > 1) b[1] * 100.0 / 255.0 else null
        0x83 -> if (b[0] and 1 != 0 && b.size > 2)
            (b[1] * 256 + b[2]).toDouble().takeIf { it in 0.0..3000.0 } else null
        // 85 reagente: nível byte F *100/255 (Car Scanner 66,27% = 169).
        0x85 -> if (b[0] and 4 != 0 && b.size > 5) b[5] * 100.0 / 255.0 else null
        // 88 SCR / 8B aftertreatment: sem decode inventado, só raw/log.
        0x88, 0x8B -> null
        else -> null
    }

    /**
     * DTCs Mode 03/07, só leitura. Null = sem resposta/erro (≠ sem erros);
     * lista vazia = ECU respondeu sem códigos.
     */
    fun dtcs(raw: String, mode: Int = 0x03): List<String>? {
        if (isError(raw) || raw.isBlank()) return null
        val hex = isoTpHex(raw)
        val marker = "%02X".format(mode + 0x40)
        val idx = hex.indexOf(marker)
        if (idx < 0) return null
        var rest = hex.substring(idx + 2)
        if (rest == "00") return emptyList() // 4300: zero DTCs (auditoria 0.8.0 P2)
        if (rest.length >= 6 && rest.length % 4 == 2) rest = rest.substring(2) // contagem
        if (rest.length % 4 != 0) return null
        val out = mutableListOf<String>()
        var i = 0
        while (i + 4 <= rest.length) {
            val code = rest.substring(i, i + 4)
            if (code != "0000") out += decodeDtc(code)
            i += 4
        }
        return out.distinct()
    }

    fun decodeDtc(hex4: String): String {
        val first = hex4[0].digitToInt(16)
        val letter = when (first shr 2) { 0 -> 'P'; 1 -> 'C'; 2 -> 'B'; else -> 'U' }
        return "$letter${first and 0x3}${hex4.substring(1)}"
    }

    /**
     * UDS Mode 22 com validação: rejeita resposta negativa (7F), DID trocado
     * e comprimento fora do esperado (bytes extra só se forem padding zero).
     */

    /** Remove molduras ISO-TP do ELM327 (linhas "0:...", comprimento, SEARCHING). */
    fun isoTpHex(raw: String): String {
        val lines = raw.uppercase().lines().map { it.trim() }
            .filter { it.isNotEmpty() && !it.contains("SEARCHING") && !it.contains("NO DATA") }
            .map { line ->
                val compact = line.replace(" ", "")
                val m = Regex("^([0-9A-F]):(.*)$").find(compact)
                if (m != null) m.groupValues[2] else compact
            }
            .filter { it.length != 3 }
        return clean(lines.joinToString(""))
    }

    /** Remove padding UDS 0x55 ('U'), espaços e NUL no fim das strings ECU.
     *  Teste real 14/12: peça/HW vinham com "UUUUUU" de enchimento. */
    fun cleanEcuText(text: String): String =
        text.trim().trimEnd('\u0000', ' ')
            .replace(Regex("[\\s\\u0000]*U{2,}$"), "")
            .trim().trimEnd('\u0000', ' ')

    private fun asciiBytes(hex: String): String {
        if (hex.length % 2 != 0) return ""
        val bytes = (0 until hex.length / 2).map { hex.substring(it * 2, it * 2 + 2).toIntOrNull(16) ?: return "" }
        return cleanEcuText(bytes.filter { it in 32..126 }.map { it.toChar() }.joinToString(""))
    }

    /** Bitmap Mode 09 (4900 + 4 bytes): PIDs de informação suportados. */
    fun mode09Supported(raw: String): Set<Int> {
        val hex = isoTpHex(raw); val idx = hex.indexOf("4900")
        if (idx < 0 || hex.length < idx + 12) return emptySet()
        val bits = hex.substring(idx + 4, idx + 12).toLongOrNull(16) ?: return emptySet()
        return (0 until 32).filter { bits and (1L shl (31 - it)) != 0L }.map { it + 1 }.toSet()
    }

    /** Texto Mode 09 (VIN 02, calibração 04, nome ECU 0A); salta contagem inicial. */
    fun mode09Text(raw: String, pid: Int): String? {
        if (isError(raw)) return null
        val hex = isoTpHex(raw); val marker = "49" + "%02X".format(pid)
        val idx = hex.indexOf(marker); if (idx < 0) return null
        var rest = hex.substring(idx + 4)
        if (rest.length >= 4) {
            val count = rest.substring(0, 2).toIntOrNull(16)
            val first = rest.substring(2, 4).toIntOrNull(16)
            if (count != null && count in 1..8 && first != null && first in 32..126) rest = rest.substring(2)
        }
        return asciiBytes(rest).takeIf { it.isNotEmpty() }
    }

    /** CVN Mode 09 PID 06: mantém hexadecimal (não é texto). */
    fun mode09Hex(raw: String, pid: Int): String? {
        if (isError(raw)) return null
        val hex = isoTpHex(raw); val marker = "49" + "%02X".format(pid)
        val idx = hex.indexOf(marker); if (idx < 0) return null
        var rest = hex.substring(idx + 4)
        if (rest.length > 8) rest = rest.substring(2)
        return rest.takeIf { it.isNotEmpty() && it.any { c -> c != '0' } }
    }

    /** Texto UDS (F190 VIN, F187 peça, F189 SW, F191 HW, F18C série, F197/F19E nome). */
    fun udsText(raw: String, did: Int): String? {
        if (isError(raw) || raw.isBlank()) return null
        val hex = isoTpHex(raw)
        val marker = "62" + "%04X".format(did)
        val idx = hex.indexOf(marker); if (idx < 0) return null
        return asciiBytes(hex.substring(idx + 6)).takeIf { it.isNotEmpty() }
    }

    /** Odómetro PID 01A6: 4 bytes, 0,1 km. Null = sem leitura. */
    fun odometerKm(raw: String): Double? {
        if (isError(raw)) return null
        val hex = isoTpHex(raw); val idx = hex.indexOf("41A6")
        if (idx < 0 || hex.length < idx + 12) return null
        val rawVal = hex.substring(idx + 4, idx + 12).toLongOrNull(16) ?: return null
        return rawVal / 10.0
    }

    /** Bytes de dados UDS (depois de 62+DID), null se negativa/sem resposta. */
    fun udsDataBytes(raw: String, did: Int): List<Int>? {
        if (isError(raw) || raw.isBlank()) return null
        val hex = isoTpHex(raw)
        val marker = "62" + "%04X".format(did)
        val idx = hex.indexOf(marker); if (idx < 0) return null
        val rest = hex.substring(idx + 6)
        if (rest.length % 2 != 0 || rest.isEmpty()) return null
        return (0 until rest.length / 2).map { rest.substring(it * 2, it * 2 + 2).toIntOrNull(16) ?: return null }
    }

    /** NRC FINAL de resposta negativa UDS 7F <serviço> <NRC>.
     *  0x78 responsePending NÃO é recusa final (Gemini assert 0x31
     *  para "7F2278 621A6C1763" está errado: pending + dados =
     *  sucesso, NRC=null; pending sozinho = esperar, também null).
     *  Pending seguido de negativa final devolve essa negativa. */
    fun negativeNrc(raw: String): Int? {
        val hex = isoTpHex(raw)
        return Regex("7F(01|03|07|09|0A|10|19|22|3E)([0-9A-F]{2})")
            .findAll(hex).mapNotNull { it.groupValues[2].toIntOrNull(16) }
            .firstOrNull { it != 0x78 }
    }
    /** Há frame pending 7F..78 sem dados positivos ainda? */
    fun hasPendingOnly(raw: String): Boolean {
        val hex = isoTpHex(raw)
        return Regex("7F(01|03|07|09|0A|10|19|22|3E)78").containsMatchIn(hex) &&
            negativeNrc(raw) == null &&
            !Regex("(62|41|43|47|49|50|7E)[0-9A-F]{2}").containsMatchIn(
                hex.replace(Regex("7F(01|03|07|09|0A|10|19|22|3E)78"), ""))
    }

    fun udsValue(raw: String, did: Int, allowedBytes: Set<Int>): Long? {
        if (isError(raw) || raw.isBlank()) return null
        val hex = isoTpHex(raw)
        val marker = "62" + "%04X".format(did)
        val idx = hex.indexOf(marker)
        if (idx < 0) return null
        val rest = hex.substring(idx + 6)
        if (rest.length % 2 != 0) return null
        val bytes = (0 until rest.length / 2).map { rest.substring(it * 2, it * 2 + 2).toInt(16) }
        // Zeros à esquerda (u32 de valor u16) e padding zero no fim aceites.
        if (bytes.size < (allowedBytes.minOrNull() ?: return null)) return null
        // Devil 16/12: NUNCA cortar zeros finais (0x1200 -> 0x12 destruía
        // o valor). Só zeros à esquerda até caber num tamanho permitido.
        var trimmed = bytes
        while (trimmed.size > (allowedBytes.maxOrNull() ?: 0) && trimmed.first() == 0)
            trimmed = trimmed.drop(1)
        while (trimmed.size > (allowedBytes.maxOrNull() ?: 0) && trimmed.last() == 0)
            trimmed = trimmed.dropLast(1) // padding além do tamanho, não valor
        val size = allowedBytes.filter { it >= trimmed.size }.minOrNull()
            ?: allowedBytes.maxOrNull()?.takeIf { trimmed.size <= it } ?: return null
        if (trimmed.size > size) return null
        return trimmed.fold(0L) { acc, b -> (acc shl 8) or b.toLong() }
    }
}

/** DIDs VAG diesel EDC17+ (factos de protocolo de referências públicas; validar no carro). */
object DpfDids {
    const val SOOT_CALC = 0x114F      // u16 /100 g
    const val SOOT_MEAS = 0x114E      // u16, só log lento
    const val DIST_SINCE_REGEN = 0x1156 // metros /1000 = km; DFLA real devolve u32 (14/12: 0001498D=84,365 km), aceitar u24/u32
    const val TIME_SINCE_REGEN = 0x115E // s /60 = min DESDE a última (não duração); aceitar u24/u32
    const val ASH = 0x1153            // s16 /100 L volume cinzas (OBDb Q3/Tiguan); % exige limite 1ABF por validar
    const val DIFF_PRESSURE = 0x14F5  // u16 mbar /10 = kPa (escala por validar)
    const val TEMP_IN = 0x11B2        // (raw-2731)/10 °C
    const val TEMP_OUT = 0x10F9       // só log lento
    const val POST_INJ_2 = 0x163B     // pós-injeção: !=0 indica regeneração ativa
    const val POST_INJ_3 = 0x167D
    // Só log bruto para validação, nunca decidem estado:
    const val LOG_DURATION = 0x1AC0
    const val LOG_STATE = 0x1AD4
    const val LOG_STATE_ALT = 0x1AD3

    fun sootGrams(raw: Long): Double = raw / 100.0
    fun kmSince(raw: Long): Double = raw / 1000.0
    fun minutesSince(raw: Long): Double = raw / 60.0
    fun diffPressureKpa(raw: Long): Double? { val v = if (raw > 32767) raw - 65536 else raw; return (v / 10.0).takeIf { it in -5.0..30.0 } } // s16 hPa/10, plausibilidade
    fun exhaustTempC(raw: Long): Double = (raw - 2731) / 10.0
    fun ashLitres(raw: Long): Double = (if (raw >= 32768) raw - 65536 else raw) / 100.0
}
