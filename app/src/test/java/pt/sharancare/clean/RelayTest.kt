package pt.sharancare.clean

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pt.sharancare.clean.obd.RelayServer
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.Socket

class RelayTest {
    @Test fun relayAuthAllowlistMockElm() {
        RelayServer.resetAuthGuardForTest()
        RelayServer.authFailDelayMs = 0
        // Teste JVM: bind loopback explícito + porta efémera. Produção
        // usa defaults (endereço privado/Tailscale, porta PORT).
        val msg = RelayServer.start(
            { cmd -> if (cmd == "22114F") "62114F043D" else "NO DATA" }, {},
            bindAddress = InetAddress.getByName("127.0.0.1"), port = 0)
        try {
            assertTrue(msg, msg.contains("Relay ativo"))
            assertEquals("127.0.0.1", RelayServer.boundAddress)
            assertTrue(RelayServer.boundPort > 0)
            assertTrue("token 12+ chars", RelayServer.token.length >= 12)
            Socket("127.0.0.1", RelayServer.boundPort).use { s ->
                s.soTimeout = 3000
                val r = BufferedReader(InputStreamReader(s.getInputStream()))
                val w = PrintWriter(s.getOutputStream(), true)
                w.println(RelayServer.token); assertTrue(r.readLine().startsWith("OK"))
                w.println("22114F"); assertEquals("62114F043D", r.readLine())
                assertEquals("END", r.readLine())
                w.println("04"); assertTrue(r.readLine().startsWith("BLOCKED"))
                assertEquals("END", r.readLine())
                w.println("22F190"); assertTrue(r.readLine().startsWith("BLOCKED"))
                assertEquals("END", r.readLine())
                w.println("22F187F190"); assertTrue(r.readLine().startsWith("BLOCKED"))
                assertEquals("END", r.readLine())
                w.println("22F190F187"); assertTrue(r.readLine().startsWith("BLOCKED"))
                assertEquals("END", r.readLine())
                w.println("0902"); assertTrue(r.readLine().startsWith("BLOCKED"))
                assertEquals("END", r.readLine())
                w.println("ATSP0"); assertEquals("NO DATA", r.readLine())
                assertEquals("END", r.readLine())
            }
        } finally {
            RelayServer.stop {}
            RelayServer.resetAuthGuardForTest()
            RelayServer.authFailDelayMs = 250
        }
    }
}
