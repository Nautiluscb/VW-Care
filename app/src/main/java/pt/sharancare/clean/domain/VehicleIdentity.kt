package pt.sharancare.clean.domain

import kotlin.math.abs

/** Campo da viatura: valor + origem + quando. Correção manual nunca é
 *  sobrescrita em silêncio: divergência da ECU fica pendente para Rafael decidir. */
data class IdField(
    val value: String? = null,
    val manual: Boolean = false,
    val atMs: Long = 0L,
    val confidence: Confidence = Confidence.NENHUMA,
    val pendingEcu: String? = null,
    val sourceName: String? = null,
) {
    val sourceLabel: String get() = when {
        value == null -> "por identificar"
        manual -> "correção manual"
        else -> sourceName ?: "ECU"
    }
}

data class VehicleProfile(
    val vin: IdField = IdField(),
    val brandModel: IdField = IdField(),
    val year: IdField = IdField(),
    val engineCode: IdField = IdField(),
    val ecuPart: IdField = IdField(),
    val ecuSoftware: IdField = IdField(),
    val ecuHardware: IdField = IdField(),
    val ecuSerial: IdField = IdField(),
    val calibrationId: IdField = IdField(),
    val cvn: IdField = IdField(),
    val ecuName: IdField = IdField(),
    val odometerKm: IdField = IdField(),
    val supportedPids: Set<Int> = emptySet(),
    val lastReadMs: Long = 0L,
    val lastReadNote: String = "Por identificar — liga à ECU",
    val profileOverride: String? = null, // "SHARAN_DFLA" | "GENERICO" | null=automático
) {
    val identified: Boolean get() = vin.value != null || ecuPart.value != null
    fun field(key: String): IdField = when (key) {
        "vin" -> vin; "brandModel" -> brandModel; "year" -> year
        "engineCode" -> engineCode; "ecuPart" -> ecuPart; "ecuSoftware" -> ecuSoftware
        "ecuHardware" -> ecuHardware; "ecuSerial" -> ecuSerial
        "calibrationId" -> calibrationId; "cvn" -> cvn; "ecuName" -> ecuName
        "odometerKm" -> odometerKm; else -> IdField()
    }
    fun withField(key: String, f: IdField): VehicleProfile = when (key) {
        "vin" -> copy(vin = f); "brandModel" -> copy(brandModel = f); "year" -> copy(year = f)
        "engineCode" -> copy(engineCode = f); "ecuPart" -> copy(ecuPart = f)
        "ecuSoftware" -> copy(ecuSoftware = f); "ecuHardware" -> copy(ecuHardware = f)
        "ecuSerial" -> copy(ecuSerial = f); "calibrationId" -> copy(calibrationId = f)
        "cvn" -> copy(cvn = f); "ecuName" -> copy(ecuName = f)
        "odometerKm" -> copy(odometerKm = f); else -> this
    }
    val divergences: List<Pair<String, IdField>> get() =
        listOf("vin", "brandModel", "year", "engineCode", "odometerKm")
            .map { it to field(it) }.filter { it.second.pendingEcu != null }
}

object VehicleIdentity {
    /** Fusão ECU -> campo. Manual divergente fica pendente, nunca sobrescrito. */
    fun mergeEcu(current: IdField, ecuValue: String?, nowMs: Long,
                 confidence: Confidence = Confidence.ALTA,
                 sourceName: String? = null): IdField {
        val v = ecuValue?.let { ElmParser.cleanEcuText(it) }?.takeIf { it.isNotEmpty() }
            ?: return current
        if (current.manual && current.value != null &&
            !current.value.equals(v, ignoreCase = true)) {
            return current.copy(pendingEcu = v)
        }
        return IdField(v, manual = false, atMs = nowMs, confidence = confidence,
            sourceName = sourceName)
    }

    fun correctManually(value: String, nowMs: Long): IdField =
        IdField(value.trim(), manual = true, atMs = nowMs, confidence = Confidence.ALTA)

    fun acceptPending(current: IdField, nowMs: Long): IdField =
        current.pendingEcu?.let { IdField(it, false, nowMs, Confidence.ALTA) } ?: current

    fun keepManual(current: IdField): IdField = current.copy(pendingEcu = null)

    /** Km ECU plausível? Odómetro é monótono; saltos grandes não atualizam. */
    fun odometerPlausible(ecuKm: Double, knownKm: Double?): Boolean {
        if (ecuKm < 0 || ecuKm > 2_000_000) return false
        if (knownKm == null || knownKm <= 0) return ecuKm > 0
        return ecuKm >= knownKm - 100 && abs(ecuKm - knownKm) <= 100_000
    }

    fun maskVin(vin: String?): String {
        if (vin.isNullOrBlank()) return "—"
        val v = vin.trim().uppercase()
        return if (v.length <= 7) "•••" else "${v.take(3)}••••••${v.takeLast(4)}"
    }

    fun validVin(vin: String?): Boolean {
        val v = vin?.trim()?.uppercase() ?: return false
        return v.length == 17 && v.all { it.isLetterOrDigit() && it !in "IOQ" }
    }

    /** Inferência honesta do VIN europeu: marca pelo WMI e ano-modelo pelo
     *  código da posição 10 (ciclo 2010-2039). Modelo/motor NÃO vêm do VIN. */
    fun brandFromVin(vin: String?): String? = when (vin?.trim()?.uppercase()?.take(3)) {
        "WVW", "WV1", "WV2", "WVG" -> "Volkswagen"
        "WAU", "WA1" -> "Audi"
        "TMB" -> "Škoda"
        "VSS" -> "SEAT"
        else -> null
    }

    fun yearFromVin(vin: String?): String? {
        val code = vin?.trim()?.uppercase()?.getOrNull(9) ?: return null
        val years = "ABCDEFGHJKLMNPRSTVWXY123456789"
        val idx = years.indexOf(code)
        return if (idx < 0) null else (2010 + idx).toString()
    }

    /** Mapeamento conhecido (teste real 14/12: peça 04L906016HD, SW 4634,
     *  HW 04L907309K = DFLA confirmado). */
    fun engineFromSoftware(sw: String?, hw: String?, part: String? = null): String? {
        val s = (sw ?: "").uppercase(); val h = (hw ?: "").uppercase()
        val p = (part ?: "").uppercase()
        return if (p.contains("04L906016HD") || s.contains("04L906016HD") ||
            h.contains("04L907309K")) "DFLA" else null
    }
}

enum class VehicleProfileKind { SHARAN_DFLA, GENERICO, POR_IDENTIFICAR }

data class SelectedProfile(
    val kind: VehicleProfileKind,
    val label: String,
    val confidence: Confidence,
    val manualOverride: Boolean,
    val useVagDpfDids: Boolean,
    val fuel: String?,
    val oilSpec: String?,
    val timingBeltKm: Int?,
    val dpfCheckNote: String?,
)

/** A app adapta-se à viatura identificada e escolhe o perfil.
 *  Conhecido só com evidência ECU forte; desconhecido = só OBD standard,
 *  sem assumir DIDs VAG nem limiares DPF. Correção manual tem prioridade. */
object ProfileSelector {
    fun select(p: VehicleProfile): SelectedProfile {
        when (p.profileOverride) {
            "SHARAN_DFLA" -> return sharan(Confidence.ALTA, manual = true)
            "GENERICO" -> return generic(manual = true)
        }
        val sw = (p.ecuSoftware.value ?: "").uppercase()
        val hw = (p.ecuHardware.value ?: "").uppercase()
        val engine = (p.engineCode.value ?: "").uppercase()
        val brandModel = (p.brandModel.value ?: "").lowercase()
        val part = (p.ecuPart.value ?: "").uppercase()
        val strongEcu = part.contains("04L906016HD") || sw.contains("04L906016HD") || hw.contains("04L907309K")
        val engineDfla = engine == "DFLA" && !p.engineCode.manual || engine == "DFLA"
        val sharanName = brandModel.contains("sharan")
        return when {
            strongEcu && (engineDfla || sharanName) -> sharan(Confidence.ALTA, false)
            strongEcu -> sharan(Confidence.MEDIA, false)
            sharanName && engineDfla -> sharan(Confidence.MEDIA, false)
            !p.identified -> SelectedProfile(
                VehicleProfileKind.POR_IDENTIFICAR, "Por identificar", Confidence.NENHUMA,
                false, false, null, null, null, null)
            else -> generic(manual = false)
        }
    }
    private fun sharan(conf: Confidence, manual: Boolean) = SelectedProfile(
        VehicleProfileKind.SHARAN_DFLA,
        "Sharan 7N 2.0 TDI DFLA (EA288)", conf, manual,
        useVagDpfDids = true, fuel = "Gasóleo",
        oilSpec = "VW 507 00 · 4,7 l", timingBeltKm = 210_000,
        dpfCheckNote = "Verificação DPF aos 180/210 mil km e depois a cada 30 mil")
    private fun generic(manual: Boolean) = SelectedProfile(
        VehicleProfileKind.GENERICO, "Genérico (só OBD standard)",
        Confidence.MEDIA, manual, useVagDpfDids = false,
        fuel = null, oilSpec = null, timingBeltKm = null, dpfCheckNote = null)
}

/** Odómetro Sharan 7N (OBDb Volkswagen-Sharan, CC BY-SA, factos de protocolo):
 *  quadrante 714->77E DID 22B8 u32/1000 km (HR); motor 7E0->7E8 DID 108C
 *  u32 km e 10A2 u32/1000 km (mileage c/ ECU instalada). 2203 é candidato
 *  VW genérico (não consta no set Sharan); 2294 é autonomia, nunca odómetro.
 *  295B só log: escala ambígua. Aceitar só coerente com conhecido/concordância. */
object ClusterOdometer {
    data class Candidate(val did: Int, val km: Double, val rawBytes: List<Int>,
                         val module: String = "714", val source: String = "Quadrante ECU",
                         val priority: Int = 1)

    fun decode(did: Int, raw: String): Candidate? = decode("714", did, raw)

    fun decode(module: String, did: Int, raw: String): Candidate? {
        val b = ElmParser.udsDataBytes(raw, did) ?: return null
        fun u(from: Int, len: Int): Long? =
            if (b.size < from + len) null
            else b.subList(from, from + len).fold(0L) { a, x -> (a shl 8) or x.toLong() }
        val (km, source, pri) = when (module to did) {
            "714" to 0x22B8 -> Triple(u(0, 4)?.div(1000.0), "Quadrante ECU", 3)
            "714" to 0x2203 -> Triple(
                if (b.size == 2) u(0, 2)?.times(10.0) else u(0, 3)?.toDouble(),
                "Quadrante ECU", 1)
            "7E0" to 0x100E -> Triple(
                if (b.size >= 4) u(0, 4)?.toDouble() else u(0, 3)?.toDouble(),
                "Motor ECU", 4)
            "7E0" to 0x100D -> Triple(
                if (b.size >= 4) u(0, 4)?.toDouble() else u(0, 3)?.toDouble(),
                "Motor ECU", 1)
            "7E0" to 0x295A -> Triple(
                if (b.size >= 4) u(0, 4)?.toDouble() else u(0, 3)?.toDouble(),
                "Motor ECU", 1)
            "7E0" to 0x108C -> Triple(u(0, 4)?.toDouble(), "Motor ECU", 3)
            "7E0" to 0x10A2 -> Triple(u(0, 4)?.div(1000.0), "Motor ECU", 2)
            else -> Triple(null, "", 0)
        }
        if (km == null || km <= 0 || km > 2_000_000) return null
        return Candidate(did, km, b, module, source, pri)
    }

    /** Coerente: concordância entre módulos/DIDs, ou perto do conhecido
     *  (odómetro monótono: não recua >100 km nem salta >5000 sem prova). */
    fun choose(candidates: List<Candidate>, knownKm: Double?): Candidate? {
        if (candidates.isEmpty()) return null
        val plausible = candidates.filter {
            knownKm == null || knownKm <= 0 ||
                (it.km >= knownKm - 100 && it.km - knownKm <= 5_000)
        }
        if (plausible.isEmpty()) return null
        val agreeing = plausible.filter { c ->
            plausible.any { it !== c && abs(it.km - c.km) <= 2.0 } }
        if (agreeing.isNotEmpty())
            return agreeing.maxWithOrNull(compareBy({ it.priority }, { -abs(it.km - (knownKm ?: it.km)) }))
        // 3.0.8 auditoria: candidato fraco isolado (2203/10A2/295A)
        // nunca promove; só forte (22B8/108C, prioridade>=3) perto
        // da âncora conhecida. Sem âncora, só concordância promove.
        if (knownKm != null && knownKm > 0)
            return plausible.filter { it.priority >= 3 }
                .minWithOrNull(compareBy({ abs(it.km - knownKm) }, { -it.priority }))
        return null
    }

    /** Fallback honesto sem leitura ECU: âncora conhecida + distância da
     *  viagem (OBD/GPS). Estimado, nunca apresentado como leitura ECU. */
    fun estimatedKm(anchorKm: Double?, tripDistanceKm: Double): Double? =
        anchorKm?.takeIf { it > 0 }?.plus(tripDistanceKm.coerceAtLeast(0.0))
}

/** Guarda anti-truncagem do odómetro (16/12: âncora 18086 vs quadrante
 *  180861 — dígito perdido). Um km menor que a última muda registada é
 *  impossível; se x10 repõe coerência, é truncagem e repara-se. Queda de
 *  ordem de grandeza nunca é aceite em silêncio. */
object OdometerGuard {
    fun repair(km: Double, lastOilChangeKm: Double): Double =
        if (km > 0 && km < lastOilChangeKm && km * 10 >= lastOilChangeKm) km * 10 else km
    fun acceptable(newKm: Double, previousKm: Double): Boolean =
        previousKm <= 0 || newKm >= previousKm * 0.5
}
