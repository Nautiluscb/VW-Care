package pt.sharancare.clean.domain

/**
 * Sharan Care 4.0 (paralela) — Módulos integrado, só leitura.
 * Base: programação enviada por Rafael (SPP, ATSH/ATCRA por módulo,
 * 3E00, 22F187, 190209, decode J2012/status), adaptada e corrigida:
 * - presença estrita: só resposta do serviço pedido conta (eco/resíduo não);
 * - DTC máscara FF primeiro (arquivados/inativos, ex. P203B00);
 * - raw log completo no relatório (regressão dos varrimentos 27/12);
 * - flow-control manual só como retry se ATCAF1 falhar (clone);
 * - apagar erros (14) bloqueado. PIN futuro registado, NÃO implementado.
 */

data class ModuleScanDef(val vag: String, val name: String, val tx: Int, val rx: Int) {
    val txHex get() = "%03X".format(tx)
    val rxHex get() = "%03X".format(rx)
}

val MODULE_SCAN_MODULES = listOf(
    ModuleScanDef("01", "Motor", 0x7E0, 0x7E8),
    ModuleScanDef("03", "ABS / ESP", 0x713, 0x77D),
    ModuleScanDef("08", "Climatização", 0x746, 0x7B0),
    ModuleScanDef("09", "Central elétrica (BCM)", 0x70E, 0x778),
    ModuleScanDef("10/76", "Sensores estacionamento", 0x762, 0x7CC),
    ModuleScanDef("15", "Airbag", 0x715, 0x77F),
    ModuleScanDef("16", "Coluna de direção", 0x70C, 0x776),
    ModuleScanDef("17", "Quadrante", 0x714, 0x77E),
    ModuleScanDef("19", "CAN Gateway", 0x710, 0x77A),
    ModuleScanDef("25", "Imobilizador", 0x711, 0x77B),
    ModuleScanDef("42", "Porta condutor", 0x748, 0x7B2),
    ModuleScanDef("44", "Direção assistida", 0x712, 0x77C),
    ModuleScanDef("52", "Porta passageiro", 0x749, 0x7B3),
    ModuleScanDef("53", "Travão estacionamento", 0x717, 0x781),
    ModuleScanDef("56", "Rádio", 0x767, 0x7D1),
    ModuleScanDef("5F", "Infotainment", 0x773, 0x7DD),
    ModuleScanDef("0D", "Porta deslizante esquerda", 0x75A, 0x7C4),
    ModuleScanDef("78", "Porta deslizante direita", 0x75B, 0x7C5),
    ModuleScanDef("6D", "Portão traseiro elétrico", 0x75E, 0x7C8),
)
val KNOWN_VAG = MODULE_SCAN_MODULES.flatMap { it.vag.split("/").map { a -> a.toInt(16) } }.toSet()

object ModuleScanAllowlist {
    private val base = setOf("ATZ","ATE0","ATL0","ATS0","ATH0","ATSP6","ATSP0","ATAT1","ATAT2",
        "ATST96","ATCAF1","ATCAF0","ATRV","ATSH7DF","ATCRA","ATFCSD300000","ATFCSM1","ATFCSM0")
    private val moduleAt = MODULE_SCAN_MODULES.flatMap { listOf("ATSH${it.txHex}","ATCRA${it.rxHex}","ATFCSH${it.txHex}") }.toSet()
    fun allowed(cmd: String): Boolean {
        if (cmd in base || cmd in moduleAt) return true
        if (cmd == "1001" || cmd == "1003" || cmd == "3E00") return true
        if (Regex("^19(01|02)[0-9A-F]{2}$").matches(cmd)) return true
        if (Regex("^22[0-9A-F]{4}$").matches(cmd) && cmd != "22F190") return true
        return false // 14 apagar, 2E, 31, 27, ATH1, embutidos: fora
    }
}

object ModuleScanElm {
    /** Bytes úteis; remove eco do próprio comando e ruído ELM. */
    fun bytes(raw: String, cmd: String = ""): List<Int> {
        val hex = StringBuilder()
        for (line0 in raw.uppercase().lines()) {
            val clean = line0.trim().replace(" ", "").replace(">", "")
            when {
                clean.isEmpty() || clean == cmd.uppercase() -> Unit
                clean in setOf("OK","SEARCHING...","NODATA","CANERROR","STOPPED","BUFFERFULL","?","UNABLETOCONNECT","<TIMEOUTSEMPROMPT>") -> Unit
                clean.startsWith("ELM327") || clean.startsWith("AT") -> Unit
                Regex("^[0-9A-F]:[0-9A-F]+$").matches(clean) -> hex.append(clean.substring(2))
                Regex("^[0-9A-F]{3}$").matches(clean) -> Unit // comprimento ISO-TP
                Regex("^[0-9A-F]+$").matches(clean) && clean.length % 2 == 0 -> hex.append(clean)
                else -> Unit
            }
        }
        val s = hex.toString()
        return (0 until s.length - 1 step 2).map { s.substring(it, it + 2).toInt(16) }
    }
    fun stripPending(b: List<Int>): List<Int> {
        var x = b
        while (x.size > 3 && x[0] == 0x7F && x[2] == 0x78) x = x.drop(3)
        return x
    }
    fun isPendingOnly(raw: String, cmd: String = ""): Boolean {
        val b = bytes(raw, cmd); return b.size == 3 && b[0] == 0x7F && b[2] == 0x78
    }
    /** Resposta válida AO serviço pedido: positiva (sid+0x40) ou negativa 7F sid.
     *  Eco, resíduo de outro serviço ou bytes soltos NÃO provam presença. */
    fun answeredService(cmd: String, raw: String): Boolean {
        val sid = cmd.take(2).toIntOrNull(16) ?: return false
        val b = stripPending(bytes(raw, cmd))
        if (b.isEmpty()) return false
        if (b[0] == sid + 0x40) return true
        return b.size >= 3 && b[0] == 0x7F && b[1] == sid
    }
    fun positive(cmd: String, raw: String): Boolean {
        val sid = cmd.take(2).toIntOrNull(16) ?: return false
        val b = stripPending(bytes(raw, cmd))
        return b.isNotEmpty() && b[0] == sid + 0x40
    }
    fun nrc(cmd: String, raw: String): Int? {
        val sid = cmd.take(2).toIntOrNull(16) ?: return null
        val b = stripPending(bytes(raw, cmd))
        return if (b.size >= 3 && b[0] == 0x7F && b[1] == sid) b[2] else null
    }
}

data class ModuleScanDtc(val code: String, val ftb: Int, val status: Int) {
    val display get() = "%s-%02X".format(code, ftb)
    fun statusText(): String {
        val p = mutableListOf<String>()
        if (status and 0x01 != 0) p += "ativo agora"
        if (status and 0x08 != 0) p += "confirmado"
        if (status and 0x04 != 0) p += "pendente"
        if (status and 0x20 != 0) p += "falhou desde limpeza (arquivado)"
        if (status and 0x80 != 0) p += "luz no painel"
        if (p.isEmpty()) p += "guardado (status %02X)".format(status)
        return p.joinToString(" · ")
    }
}

object ModuleScanDtcDecoder {
    fun count(cmd: String, raw: String): Int? {
        val b = ModuleScanElm.stripPending(ModuleScanElm.bytes(raw, cmd))
        return if (b.size >= 6 && b[0] == 0x59 && b[1] == 0x01) (b[4] shl 8) or b[5] else null
    }
    fun list(cmd: String, raw: String): List<ModuleScanDtc>? {
        val b = ModuleScanElm.stripPending(ModuleScanElm.bytes(raw, cmd))
        if (b.size < 3 || b[0] != 0x59 || b[1] != 0x02) return null
        val out = mutableListOf<ModuleScanDtc>(); var i = 3
        while (i + 4 <= b.size) { out += decode(b[i], b[i+1], b[i+2], b[i+3]); i += 4 }
        return out
    }
    fun decode(b1: Int, b2: Int, ftb: Int, status: Int): ModuleScanDtc {
        val letter = when (b1 shr 6) { 0 -> 'P'; 1 -> 'C'; 2 -> 'B'; else -> 'U' }
        return ModuleScanDtc("%c%d%X%02X".format(letter, (b1 shr 4) and 3, b1 and 0xF, b2), ftb, status)
    }
}

object ModuleScanIdentity {
    fun parse(cmd: String, raw: String, did: Int): String? {
        val b = ModuleScanElm.stripPending(ModuleScanElm.bytes(raw, cmd))
        if (b.size < 3 || b[0] != 0x62 || b[1] != (did shr 8) || b[2] != (did and 0xFF)) return null
        val p = b.drop(3).dropWhile { it == 0 || it == 0x20 }.dropLastWhile { it == 0 || it == 0x20 }
        if (p.isEmpty()) return null
        return if (p.all { it in 0x20..0x7E })
            String(p.map { it.toByte() }.toByteArray(), Charsets.US_ASCII).trim().ifEmpty { null }
        else "hex:" + p.joinToString("") { "%02X".format(it) }
    }
}

data class ModuleScanResult(
    val def: ModuleScanDef, val present: Boolean, val session: Boolean = false,
    val part: String? = null, val sw: String? = null, val system: String? = null,
    val dtcCount: Int? = null, val dtcs: List<ModuleScanDtc> = emptyList(), val note: String? = null,
)
data class ModuleScanGatewayDid(val did: Int, val rawHex: String?, val note: String, val pairs: Map<Int,Int>? = null)
data class ModuleScanReport(
    val modules: List<ModuleScanResult>, val gateway: List<ModuleScanGatewayDid>,
    val log: List<String>, val filterNote: String, val skipped: List<ModuleScanDef>,
    val motorControlOk: Boolean,
) {
    fun toText(): String = buildString {
        appendLine("Sharan Care 4.0 — varrimento módulos integrado só leitura (UDS/ISO-TP via ELM327)")
        appendLine("Controlo motor 01: ${if (motorControlOk) "respondeu" else "SEM resposta — sequência/adaptador por rever, resultados fracos"}")
        appendLine("Módulos que responderam: ${modules.count { it.present }}/${modules.size} varridos")
        appendLine(filterNote)
        if (skipped.isNotEmpty()) appendLine("Não varridos por filtro gateway: " + skipped.joinToString(", ") { "[${it.vag}] ${it.name}" })
        modules.forEach { r ->
            appendLine(); appendLine("[${r.def.vag}] ${r.def.name} Tx=${r.def.txHex} Rx=${r.def.rxHex}: ${if (r.present) "RESPONDEU" else "sem resposta"}")
            if (r.present) {
                appendLine("  Sessão 1003: ${if (r.session) "aberta" else "não confirmada"}")
                r.part?.let { appendLine("  Peça (F187): $it") }
                r.sw?.let { appendLine("  Software (F189): $it") }
                r.system?.let { appendLine("  Sistema (F19E): $it") }
                appendLine("  DTCs (1901FF): ${r.dtcCount?.toString() ?: "—"}")
                if (r.dtcs.isEmpty()) appendLine("  Lista (1902): ${r.note ?: "sem DTCs na resposta"}")
                r.dtcs.forEach { appendLine("  ${it.display} — ${it.statusText()}") }
                r.note?.let { if (r.dtcs.isNotEmpty()) appendLine("  Nota: $it") }
            }
        }
        appendLine(); appendLine("Gateway installation list (candidatos, por validar):")
        gateway.forEach { appendLine("  DID %04X: ${it.rawHex ?: "sem leitura"} — ${it.note}".format(it.did)) }
        appendLine(); appendLine("=== RAW LOG COMPLETO ===")
        log.forEach { appendLine(it) }
    }
}

interface ModuleScanTransport { fun command(cmd: String, timeoutMs: Long = 1500): String }

class ModuleScanner(private val t: ModuleScanTransport, private val progress: (String) -> Unit = {}) {
    private val log = mutableListOf<String>()
    private fun cmd(c: String, timeoutMs: Long = 1500): String {
        if (!ModuleScanAllowlist.allowed(c)) { log += "$c BLOQUEADO (só-leitura)"; return "" }
        val r = t.command(c, timeoutMs)
        log += "$c -> ${r.replace("\r","\\r").replace("\n","\\n").trim().ifEmpty { "(vazio)" }}"
        return r
    }
    private fun at(c: String, timeoutMs: Long = 800): String {
        val r = cmd(c, timeoutMs)
        val clean = r.uppercase().replace(" ", "").replace(">", "")
        if (!(clean.contains("OK") || clean.startsWith("ELM327") || clean.contains("V")))
            log += "setup $c SEM confirmação"
        return r
    }
    private fun init() {
        progress("A inicializar ELM327…")
        at("ATZ", 3000)
        // Sequência Rafael, ATH0; ATAT1/ATST96 em vez de ATST19/ATAT2 agressivos.
        listOf("ATE0","ATL0","ATS0","ATH0","ATSP6","ATAT1","ATST96","ATCAF1").forEach { at(it) }
    }
    private fun headers(def: ModuleScanDef) { at("ATSH${def.txHex}"); at("ATCRA${def.rxHex}") }
    private fun restore() { at("ATFCSM0"); at("ATCRA"); at("ATSH7DF") }

    fun scanAll(): ModuleScanReport {
        init()
        val motor = scanModule(MODULE_SCAN_MODULES.first { it.vag == "01" })
        val gateway = gatewayList()
        val pairs = gateway.firstNotNullOfOrNull { it.pairs }
        val rest = MODULE_SCAN_MODULES.filter { it.vag != "01" }
        val (toScan, skipped, note) = if (pairs != null) {
            val active = rest.filter { d -> d.vag.split("/").any { it.toInt(16) in pairs } || d.vag == "19" }
            Triple(active, rest - active.toSet(), "Filtro gateway (pares fortes, por validar): ${active.size + 1}/${MODULE_SCAN_MODULES.size} varridos.")
        } else Triple(rest, emptyList(), "Installation list sem pares provados — varrimento completo.")
        log += note
        val results = (listOf(motor) + toScan.map { scanModule(it) })
            .sortedBy { MODULE_SCAN_MODULES.indexOf(it.def) }
        restore()
        return ModuleScanReport(results, gateway, log.toList(), note, skipped, motor.present)
    }

    fun scanModule(def: ModuleScanDef): ModuleScanResult {
        progress("[${def.vag}] ${def.name}…")
        var session = false
        try {
            headers(def)
            var present = ModuleScanElm.answeredService("3E00", cmd("3E00", 1200))
            if (!present) present = ModuleScanElm.answeredService("3E00", cmd("3E00", 1200)) // retry 1x
            if (!present) {
                val s = cmd("1003", 1500)
                present = ModuleScanElm.answeredService("1003", s)
                session = ModuleScanElm.positive("1003", s)
            }
            if (!present) return ModuleScanResult(def, false)
            if (!session) {
                val s = cmd("1003", 1500); session = ModuleScanElm.positive("1003", s)
            }
            cmd("3E00", 800)
            val part = ModuleScanIdentity.parse("22F187", cmd("22F187", 2000), 0xF187)
            val sw = ModuleScanIdentity.parse("22F189", cmd("22F189", 2000), 0xF189)
            val system = ModuleScanIdentity.parse("22F19E", cmd("22F19E", 2500), 0xF19E)
            var count: Int? = null
            for (m in listOf("FF","09","08")) {
                count = ModuleScanDtcDecoder.count("1901$m", cmd("1901$m", 2500)); if (count != null) break
            }
            var dtcs: List<ModuleScanDtc>? = null; var note: String? = null
            for (m in listOf("FF","09","08")) { // FF primeiro: arquivados (P203B00)
                val raw = cmd("1902$m", 3500)
                dtcs = ModuleScanDtcDecoder.list("1902$m", raw)
                if (dtcs != null) { if (m != "FF") note = "lista máscara $m (FF recusada)"; break }
                if (raw.uppercase().contains("BUFFER")) { // retry flow-control manual
                    at("ATFCSH${def.txHex}"); at("ATFCSD300000"); at("ATFCSM1")
                    val raw2 = cmd("1902$m", 3500)
                    at("ATFCSM0")
                    dtcs = ModuleScanDtcDecoder.list("1902$m", raw2)
                    if (dtcs != null) { note = "lista após retry flow-control manual"; break }
                }
                ModuleScanElm.nrc("1902$m", raw)?.let { note = "1902$m recusado NRC %02X".format(it) }
            }
            return ModuleScanResult(def, true, session, part, sw, system, count,
                dtcs ?: emptyList(), note ?: if (dtcs == null) "1902 sem resposta legível" else null)
        } finally {
            if (session) try { cmd("1001", 800) } catch (_: Exception) {}
            restore()
        }
    }

    fun gatewayList(): List<ModuleScanGatewayDid> {
        val gw = MODULE_SCAN_MODULES.first { it.vag == "19" }
        progress("[19] Gateway installation list…")
        var session = false
        try {
            headers(gw)
            val tp = cmd("3E00", 1200)
            if (!ModuleScanElm.answeredService("3E00", tp)) {
                val s = cmd("1003", 1500); session = ModuleScanElm.positive("1003", s)
                if (!ModuleScanElm.answeredService("1003", s))
                    return listOf(0x0401, 0x0405).map { ModuleScanGatewayDid(it, null, "gateway sem resposta estrita") }
            } else {
                val s = cmd("1003", 1500); session = ModuleScanElm.positive("1003", s)
            }
            cmd("3E00", 800)
            return listOf(0x0401, 0x0405).map { did ->
                val c = "22%04X".format(did); val raw = cmd(c, 2500)
                val b = ModuleScanElm.stripPending(ModuleScanElm.bytes(raw, c))
                val payload = if (b.size >= 3 && b[0] == 0x62 && b[1] == (did shr 8) && b[2] == (did and 0xFF)) b.drop(3) else null
                when {
                    payload != null -> {
                        val pairs = parsePairs(payload)
                        ModuleScanGatewayDid(did, payload.joinToString("") { "%02X".format(it) },
                            if (pairs != null) "pares: " + pairs.entries.joinToString(", ") { "%02X=%02X".format(it.key, it.value) }
                            else "raw lido; formato não provado — sem filtro", pairs)
                    }
                    ModuleScanElm.nrc(c, raw) != null -> ModuleScanGatewayDid(did, null, "recusado NRC %02X".format(ModuleScanElm.nrc(c, raw)))
                    else -> ModuleScanGatewayDid(did, null, "sem resposta")
                }
            }
        } finally {
            if (session) try { cmd("1001", 800) } catch (_: Exception) {}
            restore()
        }
    }

    private fun parsePairs(p: List<Int>): Map<Int,Int>? {
        if (p.size < 4 || p.size % 2 != 0) return null
        val out = linkedMapOf<Int,Int>()
        var i = 0
        while (i < p.size) {
            if (p[i] !in KNOWN_VAG || out.put(p[i], p[i+1]) != null) return null
            i += 2
        }
        return out
    }
}
