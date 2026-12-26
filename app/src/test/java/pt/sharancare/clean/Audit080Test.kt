package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.data.DataHealth
import pt.sharancare.clean.domain.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Correções auditoria 0.8.0-clean vc23 (17/12/2026). */
class Audit080Test {

    @Test fun versionSingleSourceBuildConfig() {
        // Contrato: UI/relatórios/backups/migração usam BuildConfig;
        // este guard falha se Gradle e versão esperada divergirem.
        assertEquals("3.0.11", BuildConfig.VERSION_NAME)
        assertEquals(12, BuildConfig.VERSION_CODE)
        assertTrue(DataHealth.needsCheck(0, BuildConfig.VERSION_CODE, 1))
        assertFalse(DataHealth.needsCheck(BuildConfig.VERSION_CODE, BuildConfig.VERSION_CODE, 1))
    }

    @Test fun relayBlocksVinAnywhereKeepsLegit() {
        assertTrue(isRelayCommandAllowed("ATSP0"))
        assertTrue(isRelayCommandAllowed("ATSP6"))
        assertTrue(isRelayCommandAllowed("22114F"))
        assertTrue(isRelayCommandAllowed("22114F1156"))
        assertTrue(isRelayCommandAllowed("1003"))
        assertFalse(isRelayCommandAllowed("0902"))
        assertFalse(isRelayCommandAllowed("22F190"))
        assertFalse(isRelayCommandAllowed("22F187F190"))
        assertFalse(isRelayCommandAllowed("22F190F187"))
        assertFalse(isRelayCommandAllowed("22114FF1901156"))
        assertFalse(isRelayCommandAllowed("22114F\r04"))
        assertFalse(isRelayCommandAllowed("22114F\n04"))
        assertFalse(isRelayCommandAllowed("04"))
        assertFalse(isRelayCommandAllowed("2EF190"))
    }

    @Test fun gpsAccumulatorBandsAndReset() {
        val gps = GpsAccumulator()
        val t0 = 1_000_000L
        gps.recordFix(41.0, -8.0, t0, 20.0, 5f, tripActive = true)
        // ~0,56 km em 30 s a ~67 km/h => banda estrada.
        val snap = gps.recordFix(41.005, -8.0, t0 + 30_000, 67.0, 5f, tripActive = true)
        assertEquals(2, snap.fixes)
        assertTrue(snap.distanceKm in 0.5..0.62)
        assertEquals(snap.distanceKm, snap.urbanKm + snap.roadKm + snap.motorwayKm, 0.001)
        assertTrue(snap.roadKm > 0.5)
        val reset = gps.reset(clearLastFix = true)
        assertEquals(0.0, reset.distanceKm, 0.0)
        assertEquals(0, reset.fixes)
        assertFalse(reset.hasLastFix)
        // Sem última posição, primeiro fix da nova viagem não cria fantasma.
        val first = gps.recordFix(42.0, -8.0, t0 + 120_000, 50.0, 5f, tripActive = true)
        assertEquals(0.0, first.distanceKm, 0.0)
    }

    @Test fun gpsAccumulatorConcurrentFixesCountedOnce() {
        val gps = GpsAccumulator()
        val threads = 8; val perThread = 250
        val pool = Executors.newFixedThreadPool(threads)
        val done = CountDownLatch(threads)
        repeat(threads) {
            pool.execute {
                repeat(perThread) { i ->
                    gps.recordFix(41.0, -8.0, 1_000_000L + i * 1000L,
                        0.0, 5f, tripActive = true)
                }
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        val snap = gps.snapshot()
        assertEquals(threads * perThread, snap.fixes)
        assertEquals(0.0, snap.distanceKm, 0.0)
        assertEquals(snap.distanceKm,
            snap.urbanKm + snap.roadKm + snap.motorwayKm, 0.0)
    }

    @Test fun tripFinishGateClaimExactlyOnceConcurrent() {
        val gate = TripFinishGate()
        assertTrue(gate.begin(1234L))
        assertFalse(gate.begin(5678L))
        val winners = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(16)
        val done = CountDownLatch(16)
        repeat(16) {
            pool.execute {
                if (gate.claim() == 1234L) winners.incrementAndGet()
                done.countDown()
            }
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(1, winners.get())
        assertTrue(gate.isFinishing())
        assertFalse(gate.isAccepting())
        assertFalse(gate.begin(9999L)) // nova viagem só após complete
        gate.complete()
        assertNull(gate.claim())
        assertTrue(gate.begin(9999L))
        assertEquals(9999L, gate.claim())
        gate.complete()
    }

    private fun u16(v: Int) = listOf(v shr 8 and 0xFF, v and 0xFF)

    @Test fun clusterDoubleConfirmationAndPersistence() {
        val t0 = ClusterProbe.REFERENCE_AT_MS
        val raw = mapOf(0x2206 to u16(2300))
        val first = ClusterProbe.decodeWithProfile(raw, t0)
        assertNull(first.data.oilServiceKm.value)
        assertTrue(ClusterField.OIL_KM in first.pendingFields)
        // Segunda observação demasiado rápida não confirma.
        val rapid = ClusterProbe.decodeWithProfile(raw, t0 + 5_000,
            profileIn = first.profile)
        assertNull(rapid.data.oilServiceKm.value)
        val second = ClusterProbe.decodeWithProfile(raw, t0 + 61_000,
            profileIn = rapid.profile)
        assertEquals(2300.0, second.data.oilServiceKm.value!!, 0.1)
        val cand = second.profile.candidates.single { it.field == ClusterField.OIL_KM }
        assertTrue(cand.confirmed)
        assertEquals(0x2206, cand.did); assertEquals(0, cand.offset)
        assertEquals(2, cand.length); assertEquals(1.0, cand.multiplier, 0.0)
        // Codec round-trip preserva candidato confirmado.
        val restored = ClusterProfileCodec.decode(
            ClusterProfileCodec.encode(second.profile))
        assertEquals(second.profile.candidates, restored.candidates)
        // Depois da referência expirar e após serviço (valor salta),
        // candidato confirmado continua a ler sem a fotografia.
        val later = ClusterProbe.decodeWithProfile(
            mapOf(0x2206 to u16(28_000)), t0 + 40L * 86_400_000,
            profileIn = restored)
        assertEquals(28_000.0, later.data.oilServiceKm.value!!, 0.1)
    }

    @Test fun clusterPendingExpiresAndAmbiguityNeverPromotes() {
        val t0 = ClusterProbe.REFERENCE_AT_MS
        val raw = mapOf(0x2206 to u16(2300))
        val first = ClusterProbe.decodeWithProfile(raw, t0)
        val expired = ClusterProbe.decodeWithProfile(raw,
            t0 + 15L * 86_400_000, profileIn = first.profile)
        assertNull(expired.data.oilServiceKm.value)
        assertTrue(ClusterField.OIL_KM in expired.expiredFields)
        // Dois DIDs exatos = ambíguo, nem com dupla observação.
        val ambRaw = mapOf(0x2206 to u16(2300), 0x2299 to u16(2300))
        val amb1 = ClusterProbe.decodeWithProfile(ambRaw, t0)
        val amb2 = ClusterProbe.decodeWithProfile(ambRaw, t0 + 61_000,
            profileIn = amb1.profile)
        assertNull(amb2.data.oilServiceKm.value)
        assertTrue(ClusterField.OIL_KM in amb2.ambiguousFields)
    }

    @Test fun clusterConfirmedStaleExpires() {
        val t0 = ClusterProbe.REFERENCE_AT_MS
        val raw = mapOf(0x2206 to u16(2300))
        val confirmed = ClusterProbe.decodeWithProfile(raw, t0 + 61_000,
            profileIn = ClusterProbe.decodeWithProfile(raw, t0).profile)
        assertEquals(2300.0, confirmed.data.oilServiceKm.value!!, 0.1)
        val stale = ClusterProbe.decodeWithProfile(raw,
            t0 + 61_000 + ClusterProbe.CONFIRMED_STALE_MS + 1,
            profileIn = confirmed.profile)
        assertNull(stale.data.oilServiceKm.value)
        assertTrue(ClusterField.OIL_KM in stale.expiredFields)
    }

    @Test fun clusterProfileMergeKeepsConfirmed() {
        val t0 = ClusterProbe.REFERENCE_AT_MS
        val raw = mapOf(0x2206 to u16(2300))
        val pending = ClusterProbe.decodeWithProfile(raw, t0).profile
        val confirmed = ClusterProbe.decodeWithProfile(raw, t0 + 61_000,
            profileIn = pending).profile
        val merged = ClusterProfileCodec.merge(confirmed, pending)
        assertTrue(merged.candidates.single {
            it.field == ClusterField.OIL_KM }.confirmed)
    }

    @Test fun fuelDivergenceExplicitAndLabelled() {
        // raw 13 => 13% x% OBDb (~9,1 L); litros 35 L divergem forte.
        val div = FuelLevel.choose(13, 35.0, null, null)
        assertEquals(13.0, div.pct!!, 0.001)
        assertEquals(13.0, div.pct1008!!, 0.001)
        assertTrue(div.divergent)
        assertTrue(div.divergenceLitres!! > 12.0)
        assertEquals(9.1, div.litres!!, 0.01)
        assertTrue(div.litresEstimated)
        val ok = FuelLevel.choose(50, 35.0, null, null)
        assertFalse(ok.divergent)
        val def = SensorCatalog.byId("nivel_gasoleo")!!
        assertTrue(def.note.contains("sem DID provado"))
    }

    @Test fun pollBudgetNanolizeUnchanged() {
        // Benchmark 0.1.21: não regredir ritmo rápido/orçamento.
        assertEquals(90L, PollBudget.FAST_PERIOD_MS)
        assertEquals(10L, PollBudget.CYCLE_SLEEP_MS)
        assertEquals(2_000L, PollBudget.DPF_REGEN_INTERVAL_MS)
        assertEquals(4_000L, PollBudget.DPF_MENU_INTERVAL_MS)
        assertEquals(6_000L, PollBudget.DPF_INTERVAL_MS)
    }
}
