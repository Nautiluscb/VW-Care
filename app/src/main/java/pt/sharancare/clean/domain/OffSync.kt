package pt.sharancare.clean.domain

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rotina OFF manual (0.8.2): decisões puras/testáveis.
 *
 * Conflitos resolvidos aqui:
 * - Cancelar confirmação não desliga nada; confirmar ganha um único
 *   fecho (toques repetidos/race com disconnect não duplicam).
 * - Pendente antigo nunca é limpo por uma sincronização de outro
 *   pacote: só limpa se o ID sincronizado for o ID ainda pendente.
 * - Relatório de outro equipamento mais recente nunca é sobrescrito
 *   por pendente antigo; série funde por timestamp em vez de apagar.
 * - Relógio adiantado não cria timestamps futuros que bloqueiem
 *   fusões seguintes: estado da sessão é limitado a "agora".
 */
object OffSyncPolicy {
    enum class TapAction { CONNECT, ASK_CLOSE, IGNORE_CLOSING }

    /** Botão ECU: ligado/a ligar/sem resposta pede confirmação de
     *  fecho; desligado/ocupado continua a ser ON (não fechar app
     *  quando Rafael quer ligar). OFF sem sessão faz-se em
     *  Configuração ("Fechar sessão e sair"), também com pergunta. */
    fun tapAction(connName: String, closing: Boolean): TapAction = when {
        closing -> TapAction.IGNORE_CLOSING
        connName == "LIGADO" || connName == "A_LIGAR" ||
            connName == "SEM_RESPOSTA" -> TapAction.ASK_CLOSE
        else -> TapAction.CONNECT
    }

    fun shouldClearPending(syncedId: String, currentPendingId: String?): Boolean =
        currentPendingId != null && syncedId == currentPendingId

    /** Escrever relatório só se o nosso estado não for mais antigo que
     *  o já existente. Sem data existente, escreve; sem data nossa e
     *  com data existente, não sobrescreve às cegas. */
    fun shouldWriteReport(oursMs: Long?, existingMs: Long?): Boolean = when {
        existingMs == null || existingMs <= 0L -> true
        oursMs == null || oursMs <= 0L -> false
        else -> oursMs >= existingMs
    }

    fun clampSessionMs(sessionMs: Long, nowMs: Long): Long =
        if (sessionMs <= 0L) nowMs else minOf(sessionMs, nowMs)

    /** Fusão de séries CSV exportadas (outro equipamento/pendente):
     *  união por timestamp_ms, linha mais completa vence em empate de
     *  timestamp, ordenada e podada à retenção. Cabeçalho preservado
     *  do lado com mais colunas. */
    fun mergeSeriesCsv(a: String, b: String, nowMs: Long): String {
        fun parse(text: String): Pair<String, Map<Long, String>> {
            val lines = text.lines().filter { it.isNotBlank() }
            val header = lines.firstOrNull()?.takeIf { it.startsWith("timestamp_ms;") }
                ?: "timestamp_ms;iso"
            val rows = lines.drop(if (header == lines.firstOrNull()) 1 else 0)
                .mapNotNull { line ->
                    val ts = line.substringBefore(";").toLongOrNull() ?: return@mapNotNull null
                    ts to line
                }.toMap()
            return header to rows
        }
        val (ha, ra) = parse(a); val (hb, rb) = parse(b)
        val header = if (hb.count { it == ';' } > ha.count { it == ';' }) hb else ha
        val merged = (ra.keys + rb.keys).associateWith { ts ->
            val x = ra[ts]; val y = rb[ts]
            when {
                x == null -> y!!
                y == null -> x
                // Mais campos preenchidos = leitura mais completa
                // (linhas CSV têm sempre o mesmo nº de ';').
                y.split(";").count { it.isNotBlank() } >
                    x.split(";").count { it.isNotBlank() } -> y
                else -> x
            }
        }.filterKeys { it >= nowMs - SensorSeries.RETENTION_MS &&
                it <= nowMs + 60_000L } // relógio futuro não bloqueia poda
            .toSortedMap()
        return buildString {
            appendLine(header)
            merged.values.forEach { appendLine(it) }
        }
    }

    /** Linhas internas da série (sem cabeçalho) fundidas por timestamp. */
    fun mergeSeriesLines(a: List<String>, b: List<String>, nowMs: Long): List<String> {
        val byTs = mutableMapOf<Long, String>()
        for (line in a + b) {
            val ts = line.substringBefore(";").toLongOrNull() ?: continue
            val cur = byTs[ts]
            if (cur == null || line.split(";").count { it.isNotBlank() } >
                cur.split(";").count { it.isNotBlank() })
                byTs[ts] = line
        }
        return byTs.filterKeys { it >= nowMs - SensorSeries.RETENTION_MS &&
            it <= nowMs + 60_000L }
            .toSortedMap().values.toList()
    }
}

/** Um só fecho manual de cada vez; cancelar não arma nada. */
class ManualCloseGate {
    private val closing = AtomicBoolean(false)
    fun tryBegin(): Boolean = closing.compareAndSet(false, true)
    fun finish() { closing.set(false) }
    fun isClosing(): Boolean = closing.get()
}

/** Metadados do pacote pendente local (cópia+relatório+série). */
data class PendingSyncMeta(
    val id: String,
    val createdAtMs: Long,
    val sequence: Long,
    val appVersion: String,
    val reportAtMs: Long,
)
