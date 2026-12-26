package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.ManualCloseGate
import pt.sharancare.clean.domain.OffSyncPolicy
import pt.sharancare.clean.domain.SensorSeries

/** Rotina OFF 0.8.2: confirmação, pendente, retry e conflitos. */
class Off082Test {

    @Test fun offAsksBeforeClosingOnNeverCloses() {
        assertEquals(OffSyncPolicy.TapAction.ASK_CLOSE,
            OffSyncPolicy.tapAction("LIGADO", closing = false))
        assertEquals(OffSyncPolicy.TapAction.ASK_CLOSE,
            OffSyncPolicy.tapAction("A_LIGAR", closing = false))
        assertEquals(OffSyncPolicy.TapAction.ASK_CLOSE,
            OffSyncPolicy.tapAction("SEM_RESPOSTA", closing = false))
        // Desligado/ocupado continua ON: não fechar app quando quer ligar.
        assertEquals(OffSyncPolicy.TapAction.CONNECT,
            OffSyncPolicy.tapAction("DESLIGADO", closing = false))
        assertEquals(OffSyncPolicy.TapAction.CONNECT,
            OffSyncPolicy.tapAction("OCUPADO_OU_INACESSIVEL", closing = false))
        assertEquals(OffSyncPolicy.TapAction.IGNORE_CLOSING,
            OffSyncPolicy.tapAction("LIGADO", closing = true))
    }

    @Test fun cancelDoesNotArmCloseAndDoubleConfirmClosesOnce() {
        val gate = ManualCloseGate()
        // Cancelar = nunca chamar tryBegin: gate continua livre.
        assertFalse(gate.isClosing())
        assertTrue(gate.tryBegin())
        assertFalse(gate.tryBegin()) // segundo toque não duplica fecho
        gate.finish()
        assertTrue(gate.tryBegin()) // fecho seguinte volta a ser possível
    }

    @Test fun pendingOnlyClearsAfterSuccessOfSamePackage() {
        // Falha de sync: pendente fica.
        var pendingId: String? = "pkg-1"
        fun sync(success: Boolean, syncedId: String) {
            if (success && OffSyncPolicy.shouldClearPending(syncedId, pendingId))
                pendingId = null
        }
        sync(success = false, syncedId = "pkg-1")
        assertEquals("pkg-1", pendingId)
        // Retry antigo termina depois de novo fecho criar pkg-2:
        // não limpa o pendente novo.
        pendingId = "pkg-2"
        sync(success = true, syncedId = "pkg-1")
        assertEquals("pkg-2", pendingId)
        // Sucesso do pacote atual limpa.
        sync(success = true, syncedId = "pkg-2")
        assertNull(pendingId)
    }

    @Test fun olderPendingNeverOverwritesNewerReport() {
        assertFalse(OffSyncPolicy.shouldWriteReport(oursMs = 100, existingMs = 200))
        assertTrue(OffSyncPolicy.shouldWriteReport(oursMs = 200, existingMs = 100))
        assertTrue(OffSyncPolicy.shouldWriteReport(oursMs = 100, existingMs = null))
        assertFalse(OffSyncPolicy.shouldWriteReport(oursMs = null, existingMs = 100))
    }

    @Test fun futureClockDoesNotBlockFutureMerges() {
        assertEquals(1_000L, OffSyncPolicy.clampSessionMs(9_999_999L, 1_000L))
        assertEquals(500L, OffSyncPolicy.clampSessionMs(500L, 1_000L))
        assertEquals(1_000L, OffSyncPolicy.clampSessionMs(0L, 1_000L))
    }

    @Test fun seriesMergeTwoDevicesDedupesAndKeepsNewest() {
        val now = 1_800_000_000_000L
        val a = SensorSeries.toCsv(listOf(
            SensorSeries.line(now - 2_000, mapOf("rpm" to 800.0)),
            SensorSeries.line(now - 1_000, mapOf("rpm" to 810.0)),
        ))
        val b = SensorSeries.toCsv(listOf(
            SensorSeries.line(now - 1_000, mapOf("rpm" to 810.0, "coolant_c" to 83.0)),
            SensorSeries.line(now, mapOf("rpm" to 820.0)),
        ))
        val merged = OffSyncPolicy.mergeSeriesCsv(a, b, now)
        val rows = merged.lines().filter { it.isNotBlank() }.drop(1)
        assertEquals(3, rows.size) // sem duplicar timestamp comum
        assertTrue(rows.last().contains("820"))
        // Linha mais completa vence no timestamp comum.
        assertTrue(rows[1].contains("83"))
    }

    @Test fun seriesMergeDropsFarFutureClockSkew() {
        val now = 1_800_000_000_000L
        val future = SensorSeries.line(now + 86_400_000L, mapOf("rpm" to 900.0))
        val fresh = SensorSeries.line(now, mapOf("rpm" to 830.0))
        assertEquals(listOf(fresh),
            OffSyncPolicy.mergeSeriesLines(listOf(future, fresh), emptyList(), now))
    }

    @Test fun seriesLinesMergePrunesOldAndDedupes() {
        val now = 1_800_000_000_000L
        val old = SensorSeries.line(now - SensorSeries.RETENTION_MS - 1,
            mapOf("rpm" to 700.0))
        val fresh = SensorSeries.line(now, mapOf("rpm" to 830.0))
        val merged = OffSyncPolicy.mergeSeriesLines(
            listOf(old, fresh), listOf(fresh), now)
        assertEquals(listOf(fresh), merged)
    }
}
