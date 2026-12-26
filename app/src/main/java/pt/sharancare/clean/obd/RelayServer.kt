package pt.sharancare.clean.obd

import pt.sharancare.clean.domain.isRelayCommandAllowed
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Política de endereços do Relay (0.8.1, council P1): bind NUNCA em
 * 0.0.0.0/::. Só endereço de interface privado ou Tailscale:
 *  - Tailscale CGNAT 100.64.0.0/10 (preferido: é a rede do Rafael)
 *  - RFC1918 10/8, 172.16/12, 192.168/16
 *  - IPv6 ULA fc00::/7 (Tailscale também atribui fd7a:…)
 * Link-local (169.254/16, fe80::/10) e endereços públicos: recusados.
 * Loopback só por parâmetro explícito de teste (bindAddress), nunca
 * escolhido automaticamente em produção.
 */
object RelayAddressPolicy {
    fun isTailscale(addr: InetAddress): Boolean {
        val b = addr.address
        return addr is Inet4Address && b.size == 4 &&
            (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 0x40
    }

    fun isPrivateOrTailscale(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isAnyLocalAddress || addr.isMulticastAddress) return false
        val b = addr.address
        return when (addr) {
            is Inet4Address -> {
                if (b.size != 4) false
                else {
                    val a = b[0].toInt() and 0xFF
                    val c = b[1].toInt() and 0xFF
                    a == 10 || (a == 172 && c in 16..31) ||
                        (a == 192 && c == 168) || isTailscale(addr)
                }
            }
            is Inet6Address -> b.isNotEmpty() && (b[0].toInt() and 0xFE) == 0xFC // fc00::/7 ULA
            else -> false
        }
    }

    /** Escolha determinística: Tailscale primeiro, depois RFC1918/ULA. */
    fun choose(candidates: List<InetAddress>): InetAddress? {
        val safe = candidates.filter { isPrivateOrTailscale(it) }
        return safe.firstOrNull { isTailscale(it) }
            ?: safe.firstOrNull { it is Inet4Address }
            ?: safe.firstOrNull()
    }
}

/**
 * Rate-limit/lockout de autenticação por IP (puro, relógio injetado):
 * [maxFailures] falhas dentro da janela -> lockout [lockoutMs].
 * Sucesso limpa o histórico do IP.
 */
class RelayAuthGuard(
    private val maxFailures: Int = 5,
    private val windowMs: Long = 5 * 60_000L,
    private val lockoutMs: Long = 5 * 60_000L,
) {
    private data class Entry(val failures: ArrayDeque<Long> = ArrayDeque(),
                             var lockedUntilMs: Long = 0L)
    private val byIp = mutableMapOf<String, Entry>()

    @Synchronized
    fun isLocked(ip: String, nowMs: Long): Boolean {
        val e = byIp[ip] ?: return false
        if (e.lockedUntilMs > nowMs) return true
        if (e.lockedUntilMs != 0L) { e.lockedUntilMs = 0L; e.failures.clear() }
        return false
    }

    /** Regista falha; devolve true se esta falha disparou o lockout. */
    @Synchronized
    fun recordFailure(ip: String, nowMs: Long): Boolean {
        val e = byIp.getOrPut(ip) { Entry() }
        if (e.lockedUntilMs > nowMs) return true
        while (e.failures.isNotEmpty() && nowMs - e.failures.first() > windowMs)
            e.failures.removeFirst()
        e.failures.addLast(nowMs)
        if (e.failures.size >= maxFailures) {
            e.lockedUntilMs = nowMs + lockoutMs
            e.failures.clear()
            return true
        }
        return false
    }

    @Synchronized
    fun recordSuccess(ip: String) { byIp.remove(ip) }

    @Synchronized
    fun clear() = byIp.clear()
}

/**
 * Relay diagnóstico: servidor TCP local, desligado por defeito.
 * Endurecido 0.8.1 (council P1):
 *  - bind só em endereço privado/Tailscale de uma interface (nunca
 *    0.0.0.0); sem endereço seguro NÃO arranca e diz porquê.
 *  - token de sessão 16 caracteres alfanuméricos SecureRandom,
 *    mostrado no ecrã (retorno de [start] e [token]).
 *  - lockout por IP após 5 auth falhadas (5 min), atraso em falha,
 *    timeout de auth 10 s (depois 120 s), máx. 1 cliente autenticado.
 *  - [stop] fecha servidor E clientes e invalida a geração: comando
 *    lido antes do stop/restart nunca executa depois dele.
 *  - allowlist só-leitura aqui e outra vez no comando ELM; VIN
 *    bloqueado isolado e em multi-DID (0902/F190).
 * Protocolo: 1.ª linha = token; depois 1 comando/linha, resposta raw
 * terminada por linha "END".
 *
 * [bindAddress]/[port] explícitos são para teste JVM (loopback/porta
 * efémera); produção usa os defaults seguros. Endereço explícito
 * público/link-local é recusado na mesma; loopback explícito é o
 * único caso extra aceite (teste local, sem rede).
 */
object RelayServer {
    const val PORT = 19711
    const val TOKEN_LENGTH = 16
    private const val AUTH_TIMEOUT_MS = 10_000
    private const val CLIENT_TIMEOUT_MS = 120_000
    private const val MAX_PENDING = 4
    private val TOKEN_ALPHABET =
        "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghjkmnpqrstuvwxyz23456789"

    @Volatile var running = false; private set
    @Volatile var token = ""; private set
    @Volatile var boundAddress: String? = null; private set
    @Volatile var boundPort: Int = 0; private set
    @Volatile var clientConnected = false; private set

    private val generation = AtomicInteger(0)
    private val authGuard = RelayAuthGuard()
    private val authenticatedClient = AtomicBoolean(false)
    private val pendingClients = AtomicInteger(0)
    private val clientsLock = Any()
    private val clients = mutableSetOf<Socket>()
    private var server: ServerSocket? = null

    /** Atraso anti-força-bruta em auth falhada; testes baixam-no. */
    internal var authFailDelayMs: Long = 250L

    /** Só testes: lockout persiste entre restarts em produção. */
    internal fun resetAuthGuardForTest() = authGuard.clear()

    fun generateToken(random: SecureRandom = SecureRandom()): String =
        (1..TOKEN_LENGTH).map { TOKEN_ALPHABET[random.nextInt(TOKEN_ALPHABET.length)] }
            .joinToString("")

    private fun interfaceAddresses(): List<InetAddress> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
    } catch (_: Exception) { emptyList() }

    /** Endereços seguros onde o Relay pode escutar (para ecrã/log). */
    fun localAddresses(): List<String> =
        interfaceAddresses().filter { RelayAddressPolicy.isPrivateOrTailscale(it) }
            .mapNotNull { it.hostAddress }

    fun start(executor: (String) -> String, log: (String) -> Unit,
              bindAddress: InetAddress? = null, port: Int = PORT): String {
        if (running) return "Relay já ativo em $boundAddress:$boundPort token $token"
        val bind = bindAddress ?: RelayAddressPolicy.choose(interfaceAddresses())
            ?: return ("Relay não arrancou: sem endereço privado/Tailscale " +
                "(liga o Tailscale ou a uma rede Wi-Fi privada). Nada ficou a escutar.")
                .also { log(it) }
        if (!RelayAddressPolicy.isPrivateOrTailscale(bind) && !bind.isLoopbackAddress)
            return ("Relay não arrancou: endereço ${bind.hostAddress} não é " +
                "privado/Tailscale. Nada ficou a escutar.").also { log(it) }
        val gen = generation.incrementAndGet()
        val newToken = generateToken()
        val srv = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bind, port), MAX_PENDING)
            }
        } catch (e: Exception) {
            return "Relay não arrancou: bind ${bind.hostAddress}:$port falhou (${e.message})"
                .also { log(it) }
        }
        synchronized(clientsLock) { server = srv }
        token = newToken
        boundAddress = bind.hostAddress
        boundPort = srv.localPort
        running = true
        log("Relay diagnóstico ATIVO ${bind.hostAddress}:${srv.localPort} " +
            "(só este endereço privado/Tailscale, token de sessão)")
        thread(name = "relay") {
            while (running && gen == generation.get()) {
                val client = try { srv.accept() } catch (_: Exception) {
                    if (running && gen == generation.get()) log("Relay accept falhou")
                    break
                }
                if (gen != generation.get() || !running) {
                    try { client.close() } catch (_: Exception) {}
                    break
                }
                if (pendingClients.incrementAndGet() > MAX_PENDING) {
                    pendingClients.decrementAndGet()
                    try { client.close() } catch (_: Exception) {}
                    log("Relay recusou ligação: demasiadas pendentes")
                    continue
                }
                synchronized(clientsLock) { clients += client }
                thread(name = "relay-client") {
                    try { handle(client, gen, executor, log) }
                    finally {
                        pendingClients.decrementAndGet()
                        synchronized(clientsLock) { clients -= client }
                        try { client.close() } catch (_: Exception) {}
                    }
                }
            }
        }
        return "Relay ativo: ${bind.hostAddress}:${srv.localPort} token $newToken"
    }

    private fun isCurrent(gen: Int) = running && gen == generation.get()

    private fun handle(client: Socket, gen: Int,
                       executor: (String) -> String, log: (String) -> Unit) {
        val ip = client.inetAddress?.hostAddress ?: "?"
        var claimedClient = false
        try {
            client.soTimeout = AUTH_TIMEOUT_MS
            val reader = BufferedReader(InputStreamReader(client.getInputStream()))
            val writer = PrintWriter(client.getOutputStream(), true)
            if (authGuard.isLocked(ip, System.currentTimeMillis())) {
                writer.println("LOCKED demasiadas tentativas; espera 5 min")
                log("Relay auth recusada (lockout) $ip")
                return
            }
            val auth = reader.readLine()?.trim()
            if (!isCurrent(gen)) return // stop/restart durante auth: nada executa
            val expected = token
            val ok = auth != null && expected.isNotEmpty() && MessageDigest.isEqual(
                auth.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
            if (!ok) {
                val locked = authGuard.recordFailure(ip, System.currentTimeMillis())
                if (authFailDelayMs > 0) try { Thread.sleep(authFailDelayMs) }
                    catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                writer.println(if (locked) "LOCKED demasiadas tentativas; espera 5 min"
                               else "AUTH_FAIL")
                log("Relay auth recusada $ip" + if (locked) " (lockout 5 min)" else "")
                return
            }
            if (!authenticatedClient.compareAndSet(false, true)) {
                writer.println("BUSY já há um cliente Relay ligado")
                log("Relay recusou segundo cliente $ip")
                return
            }
            claimedClient = true
            clientConnected = true
            authGuard.recordSuccess(ip)
            client.soTimeout = CLIENT_TIMEOUT_MS
            writer.println("OK SharanCare relay só-leitura")
            log("Relay cliente autenticado $ip")
            while (isCurrent(gen)) {
                val line = reader.readLine()?.trim()?.uppercase() ?: break
                // Geração verificada APÓS readLine e ANTES de executar:
                // stop/restart com comando já lido nunca o executa.
                if (!isCurrent(gen)) break
                if (line.isEmpty()) continue
                if (line == "QUIT") break
                // VIN nunca pelo relay: isolado ou em multi-DID (F190).
                if (!isRelayCommandAllowed(line)) {
                    writer.println("BLOCKED allowlist só-leitura"); writer.println("END")
                    log("Relay bloqueou: $line"); continue
                }
                val resp = try { executor(line) } catch (e: Exception) { "ERROR ${e.message}" }
                if (!isCurrent(gen)) break // não entregar resposta de geração morta
                writer.println(resp.replace("\r", " ").trim()); writer.println("END")
            }
            log("Relay cliente saiu $ip")
        } catch (_: Exception) {
            // Timeout de auth/cliente ou socket fechado por stop(): saída limpa.
        } finally {
            if (claimedClient) {
                authenticatedClient.set(false)
                clientConnected = false
            }
        }
    }

    fun stop(log: (String) -> Unit) {
        generation.incrementAndGet() // invalida clientes/comandos em curso
        running = false
        token = ""
        boundAddress = null
        boundPort = 0
        clientConnected = false
        authenticatedClient.set(false)
        val srv: ServerSocket?
        val open: List<Socket>
        synchronized(clientsLock) {
            srv = server; server = null
            open = clients.toList(); clients.clear()
        }
        try { srv?.close() } catch (_: Exception) {}
        open.forEach { try { it.close() } catch (_: Exception) {} }
        log("Relay diagnóstico parado (servidor e clientes fechados)")
    }
}
