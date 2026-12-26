package pt.sharancare.clean

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import pt.sharancare.clean.domain.Confidence
import pt.sharancare.clean.domain.DpfState
import pt.sharancare.clean.domain.Reading
import pt.sharancare.clean.domain.RegenCombined
import pt.sharancare.clean.domain.Source
import pt.sharancare.clean.obd.CloudSyncCoalescer
import pt.sharancare.clean.obd.ConnState
import pt.sharancare.clean.obd.HotExhaustTracker
import pt.sharancare.clean.obd.LastSessionPolicy
import pt.sharancare.clean.obd.ObdState
import pt.sharancare.clean.obd.PollGeneration
import pt.sharancare.clean.obd.RelayAddressPolicy
import pt.sharancare.clean.obd.RelayAuthGuard
import pt.sharancare.clean.obd.RelayServer
import pt.sharancare.clean.service.MonitorPolicy
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Council 0.8.1 frente OBD/Relay/serviço: decisões puras + Relay real
 *  em loopback (bind explícito de teste, porta efémera). */
class Council081ObdTest {

    // ---- geração pollLoop ----
    @Test fun pollGenerationDeadLoopNeverPublishesOrHandlesError() {
        assertTrue(PollGeneration.isCurrent(3, 3))
        assertFalse(PollGeneration.isCurrent(2, 3)) // desligar/religar rápido
        assertFalse(PollGeneration.shouldPublish(2, 3))
        assertFalse(PollGeneration.shouldHandleError(2, 3, manualDisconnect = false))
        assertFalse(PollGeneration.shouldHandleError(3, 3, manualDisconnect = true))
        assertTrue(PollGeneration.shouldHandleError(3, 3, manualDisconnect = false))
        assertFalse(PollGeneration.isCurrent(0, 0))
    }

    // ---- última sessão vs tempo real ----
    @Test fun lastSessionOnlyOfflineAndClearedAtomicallyWhenLive() {
        assertTrue(LastSessionPolicy.canRefresh(ConnState.DESLIGADO))
        assertTrue(LastSessionPolicy.canRefresh(ConnState.OCUPADO_OU_INACESSIVEL))
        assertFalse(LastSessionPolicy.canRefresh(ConnState.A_LIGAR))
        assertFalse(LastSessionPolicy.canRefresh(ConnState.LIGADO))
        assertFalse(LastSessionPolicy.canRefresh(ConnState.SEM_RESPOSTA))

        val restored = ObdState(conn = ConnState.DESLIGADO,
            showingLastSession = true, lastSessionAtMs = 123L)
        val live = LastSessionPolicy.cleared(restored)
            .copy(conn = ConnState.LIGADO)
        assertFalse(live.showingLastSession)
        assertEquals(0L, live.lastSessionAtMs)

        // Amostra: resposta -> verde; silêncio curto mantém; sustentado
        // -> SEM_RESPOSTA (nunca volta a verde sem resposta).
        assertEquals(ConnState.LIGADO,
            LastSessionPolicy.connAfterSample(ConnState.A_LIGAR, true, 0))
        assertEquals(ConnState.A_LIGAR,
            LastSessionPolicy.connAfterSample(ConnState.A_LIGAR, false, 1))
        assertEquals(ConnState.LIGADO,
            LastSessionPolicy.connAfterSample(ConnState.LIGADO, false, 2))
        assertEquals(ConnState.SEM_RESPOSTA,
            LastSessionPolicy.connAfterSample(ConnState.LIGADO, false, 3))
        assertEquals(ConnState.SEM_RESPOSTA,
            LastSessionPolicy.connAfterSample(ConnState.SEM_RESPOSTA, false, 1))
        assertEquals(ConnState.LIGADO,
            LastSessionPolicy.connAfterSample(ConnState.SEM_RESPOSTA, true, 0))
    }

    // ---- escape quente par/ímpar ----
    @Test fun hotExhaustAbsenceOnOddPhaseDoesNotReset() {
        val t = HotExhaustTracker()
        val t0 = 1_000_000L
        assertEquals(1, t.update(600.0, t0))          // fase par: quente
        assertEquals(1, t.update(null, t0 + 8_000))    // fase ímpar: ausência mantém
        assertEquals(2, t.update(620.0, t0 + 16_000)) // fase par: quente outra vez
        assertTrue(RegenCombined.probableByExhaust(620.0, 10.0, t.reads))
        assertEquals(2, t.update(null, t0 + 24_000))
        // Ausência >60 s desde a última quente expira.
        assertEquals(0, t.update(null, t0 + 16_000 + 61_000))
        // Leitura fria reseta já.
        assertEquals(1, t.update(600.0, t0 + 100_000))
        assertEquals(0, t.update(300.0, t0 + 108_000))
    }

    // ---- sync coalescida ----
    @Test fun cloudSyncCoalescesRequestsDuringRun() {
        val runs = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val done = CountDownLatch(2)
        val coalescer = CloudSyncCoalescer {
            if (runs.incrementAndGet() == 1) {
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
            done.countDown()
        }
        coalescer.request()
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        coalescer.request(); coalescer.request(); coalescer.request()
        releaseFirst.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        Thread.sleep(150) // nenhuma passagem extra escondida
        assertEquals(2, runs.get())
    }

    // ---- serviço / notificação ----
    @Test fun monitorStopsAfterSemRespostaTimeoutUnlessRegenOrTrip() {
        val now = 10_000_000L
        fun st(conn: ConnState, lastLive: Long, trip: Boolean = false,
               regen: Boolean = false) = ObdState(conn = conn,
            lastLiveAtMs = lastLive, tripActive = trip,
            dpf = DpfState(regenActiveConfirmed = regen))
        assertTrue(MonitorPolicy.shouldStop(st(ConnState.DESLIGADO, now), now))
        assertTrue(MonitorPolicy.shouldStop(st(ConnState.A_LIGAR, 0L), now))
        assertFalse(MonitorPolicy.shouldStop(st(ConnState.LIGADO, now - 999_000), now))
        assertFalse(MonitorPolicy.shouldStop(
            st(ConnState.SEM_RESPOSTA, now - 60_000), now))
        assertTrue(MonitorPolicy.shouldStop(
            st(ConnState.SEM_RESPOSTA, now - 121_000), now))
        assertFalse(MonitorPolicy.shouldStop(
            st(ConnState.SEM_RESPOSTA, now - 121_000, trip = true), now))
        assertFalse(MonitorPolicy.shouldStop(
            st(ConnState.SEM_RESPOSTA, now - 121_000, regen = true), now))
    }

    @Test fun notificationOnlyFreshValues() {
        val now = 10_000_000L
        val fresh = ObdState(conn = ConnState.LIGADO, message = "ECU ligada",
            tripActive = true, tripDistanceKm = 12.34,
            dpf = DpfState(sootGrams = Reading(9.17, Source.ECU_UDS,
                Confidence.MEDIA, now - 30_000)))
        val text = MonitorPolicy.notificationText(fresh, now)
        assertTrue(text, text.contains("12,3 km") || text.contains("12.3 km"))
        assertTrue(text, text.contains("DPF"))
        val stale = fresh.copy(tripActive = false,
            dpf = DpfState(sootGrams = Reading(9.17, Source.ECU_UDS,
                Confidence.MEDIA, now - 61_000)))
        assertEquals("ECU ligada", MonitorPolicy.notificationText(stale, now))
    }

    // ---- Relay: endereços/token/guard puros ----
    @Test fun relayAddressPolicyPrivateAndTailscaleOnly() {
        fun ip(s: String) = InetAddress.getByName(s)
        assertTrue(RelayAddressPolicy.isTailscale(ip("100.64.1.2")))
        assertTrue(RelayAddressPolicy.isTailscale(ip("100.127.255.1")))
        assertFalse(RelayAddressPolicy.isTailscale(ip("100.128.0.1")))
        assertFalse(RelayAddressPolicy.isTailscale(ip("100.63.0.1")))
        for (ok in listOf("10.0.0.5", "172.16.0.5", "172.31.0.5",
                "192.168.1.5", "100.100.0.5", "fd7a:115c:a1e0::1"))
            assertTrue(ok, RelayAddressPolicy.isPrivateOrTailscale(ip(ok)))
        for (bad in listOf("8.8.8.8", "172.32.0.5", "169.254.1.1",
                "127.0.0.1", "0.0.0.0", "fe80::1", "1.1.1.1"))
            assertFalse(bad, RelayAddressPolicy.isPrivateOrTailscale(ip(bad)))
        // Escolha prefere Tailscale; sem seguro -> null (não arranca).
        assertEquals("100.64.1.2", RelayAddressPolicy.choose(
            listOf(ip("192.168.1.5"), ip("100.64.1.2")))?.hostAddress)
        assertNull(RelayAddressPolicy.choose(listOf(ip("8.8.8.8"), ip("127.0.0.1"))))
    }

    @Test fun relayTokenStrongAndGuardLockout() {
        val a = RelayServer.generateToken()
        val b = RelayServer.generateToken()
        assertTrue(a.length >= 12)
        assertTrue(a.all { it.isLetterOrDigit() })
        assertNotEquals(a, b)

        val guard = RelayAuthGuard(maxFailures = 5, windowMs = 300_000,
            lockoutMs = 300_000)
        val t0 = 1_000_000L
        repeat(4) { assertFalse(guard.recordFailure("1.2.3.4", t0 + it)) }
        assertFalse(guard.isLocked("1.2.3.4", t0 + 10))
        assertTrue(guard.recordFailure("1.2.3.4", t0 + 20)) // 5.ª -> lockout
        assertTrue(guard.isLocked("1.2.3.4", t0 + 30))
        assertFalse(guard.isLocked("5.6.7.8", t0 + 30)) // por IP
        assertFalse(guard.isLocked("1.2.3.4", t0 + 20 + 300_001))
        guard.recordFailure("9.9.9.9", t0)
        guard.recordSuccess("9.9.9.9")
        repeat(4) { assertFalse(guard.recordFailure("9.9.9.9", t0 + it)) }
    }

    // ---- Relay: socket real loopback ----
    private class Client(port: Int) {
        val socket = Socket("127.0.0.1", port).apply { soTimeout = 3000 }
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val writer = PrintWriter(socket.getOutputStream(), true)
        fun auth(token: String): String { writer.println(token); return reader.readLine() ?: "" }
        fun close() { try { socket.close() } catch (_: Exception) {} }
    }

    private fun withRelay(executor: (String) -> String, block: () -> Unit) {
        RelayServer.resetAuthGuardForTest()
        RelayServer.authFailDelayMs = 0
        val msg = RelayServer.start(executor, {},
            bindAddress = InetAddress.getByName("127.0.0.1"), port = 0)
        assertTrue(msg, RelayServer.running)
        try { block() } finally {
            RelayServer.stop {}
            RelayServer.resetAuthGuardForTest()
            RelayServer.authFailDelayMs = 250
        }
    }

    @Test fun relayRefusesPublicBind() {
        RelayServer.stop {}
        val msg = RelayServer.start({ "X" }, {},
            bindAddress = InetAddress.getByName("8.8.8.8"), port = 0)
        assertFalse(RelayServer.running)
        assertTrue(msg, msg.contains("não arrancou"))
    }

    @Test fun relayOneAuthenticatedClientAtATime() = withRelay({ "NO DATA" }) {
        val first = Client(RelayServer.boundPort)
        val second = Client(RelayServer.boundPort)
        try {
            assertTrue(first.auth(RelayServer.token).startsWith("OK"))
            assertTrue(second.auth(RelayServer.token).startsWith("BUSY"))
            first.close()
            // Espera libertação do cliente (poll curto, sem sleep longo).
            val deadline = System.currentTimeMillis() + 3000
            while (RelayServer.clientConnected &&
                System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertFalse(RelayServer.clientConnected)
            val third = Client(RelayServer.boundPort)
            try { assertTrue(third.auth(RelayServer.token).startsWith("OK")) }
            finally { third.close() }
        } finally { first.close(); second.close() }
    }

    @Test fun relayLockoutAfterFiveBadTokens() = withRelay({ "NO DATA" }) {
        repeat(5) { i ->
            val c = Client(RelayServer.boundPort)
            try {
                val resp = c.auth("token-errado-$i")
                if (i < 4) assertTrue(resp, resp.startsWith("AUTH_FAIL"))
                else assertTrue(resp, resp.startsWith("LOCKED"))
            } finally { c.close() }
        }
        // Mesmo com token certo, IP em lockout é recusado.
        val c = Client(RelayServer.boundPort)
        try { assertTrue(c.auth(RelayServer.token).startsWith("LOCKED")) }
        finally { c.close() }
    }

    @Test fun relayStopClosesClientAndRestartRejectsOldToken() {
        val executed = AtomicInteger(0)
        var oldToken = ""
        withRelay({ executed.incrementAndGet(); "62114F043D" }) {
            oldToken = RelayServer.token
            val c = Client(RelayServer.boundPort)
            try {
                assertTrue(c.auth(oldToken).startsWith("OK"))
                RelayServer.stop {}
                // Stop fecha o cliente: leitura seguinte é EOF/reset.
                val after = try { c.reader.readLine() } catch (_: Exception) { null }
                assertNull("cliente devia estar fechado", after)
                assertEquals(0, executed.get())
            } finally { c.close() }
        }
        // Restart: token antigo não entra, novo executa uma vez.
        withRelay({ executed.incrementAndGet(); "62114F043D" }) {
            assertNotEquals(oldToken, RelayServer.token)
            val bad = Client(RelayServer.boundPort)
            try { assertTrue(bad.auth(oldToken).startsWith("AUTH_FAIL")) }
            finally { bad.close() }
            val good = Client(RelayServer.boundPort)
            try {
                assertTrue(good.auth(RelayServer.token).startsWith("OK"))
                good.writer.println("22114F")
                assertEquals("62114F043D", good.reader.readLine())
                assertEquals("END", good.reader.readLine())
                assertEquals(1, executed.get())
            } finally { good.close() }
        }
    }

    @Test fun relayCommandAfterStopDoesNotExecute() {
        val executed = AtomicInteger(0)
        val entered = CountDownLatch(1)
        // Executor bloqueia: comando em curso quando stop() acontece;
        // resposta da geração morta não é entregue ao cliente.
        withRelay({
            entered.countDown()
            Thread.sleep(300)
            executed.incrementAndGet()
            "TARDE"
        }) {
            val c = Client(RelayServer.boundPort)
            try {
                assertTrue(c.auth(RelayServer.token).startsWith("OK"))
                c.writer.println("22114F")
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                RelayServer.stop {}
                val after = try { c.reader.readLine() } catch (_: Exception) { null }
                if (after != null && after.contains("TARDE"))
                    fail("resposta de geração morta entregue: $after")
            } finally { c.close() }
        }
    }
}
