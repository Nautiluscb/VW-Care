package pt.sharancare.clean.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import pt.sharancare.clean.data.Store
import pt.sharancare.clean.data.TripDraft
import pt.sharancare.clean.domain.*
import pt.sharancare.clean.service.TripMonitorService
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.max

enum class ConnState { DESLIGADO, A_LIGAR, LIGADO, SEM_RESPOSTA, OCUPADO_OU_INACESSIVEL }

data class ObdState(
    val conn: ConnState = ConnState.DESLIGADO,
    val adapterName: String? = null,
    val rpm: Reading = Reading.NONE,
    val speedKmh: Reading = Reading.NONE,
    val coolantC: Reading = Reading.NONE,
    val mafGs: Reading = Reading.NONE,
    val voltage: Reading = Reading.NONE,
    val fuelRateLh: Reading = Reading.NONE,
    val fuelRateMeasured: Boolean = false,
    val dpf: DpfState = DpfState(),
    val phase: RegenPhase = RegenPhase.DESCONHECIDO,
    val stoppedRegenerating: Boolean = false,
    val dtcs: List<String>? = null, // null = sem leitura (≠ sem erros)
    val supportedPids: Set<Int> = emptySet(),
    val tripDistanceKm: Double = 0.0,
    val tripLitres: Double = 0.0,
    val tripDurationMin: Double = 0.0,
    val message: String = "Sem ligação",
    val vehicle: VehicleProfile = VehicleProfile(),
    val identityReading: Boolean = false,
    val gpsState: GpsState = GpsState.DESLIGADO,
    val gpsProvider: String? = null,
    val gpsDistanceKm: Double = 0.0,
    val tripDistanceSource: String = "OBD",
    // Configuração inicial: sem adaptador memorizado ou adaptador
    // desapareceu/ocupado -> ecrã de escolha entre emparelhados.
    val sensorValues: Map<String, Reading> = emptyMap(),
    val cluster: ClusterData = ClusterData(),
    val needsAdapterSetup: Boolean = false,
    // Última sessão restaurada (sem ligação): nunca leitura atual.
    val lastSessionAtMs: Long = 0L,
    val showingLastSession: Boolean = false,
    // Serviço de monitorização (0.8.1): viagem a acumular e instante da
    // última resposta real da ECU (0 = ainda nenhuma nesta ligação).
    val tripActive: Boolean = false,
    val lastLiveAtMs: Long = 0L,
    val setupReason: String? = null,
    // Rotina OFF (0.8.2): confirmação pedida / fecho em curso.
    val anchorStaleDiffKm: Double? = null, // 3.0.11 âncora vs manual
    val closeConfirmationRequested: Boolean = false,
    val closing: Boolean = false,
    // 3.0.12: varrimento módulos integrado (Módulos 2 0.2.0), só leitura.
    val moduleScanBusy: Boolean = false,
    val moduleScanProgress: String = "",
    val moduleScanReport: ModuleScanReport? = null,
    val moduleScanAtMs: Long = 0L,
) {
    val connected get() = conn == ConnState.LIGADO
    val tripAvgL100: Double? get() = Consumption.litresPer100(tripLitres, tripDistanceKm)
}

/**
 * Geração de ligação (0.8.1, council P1), decisão pura/testável: cada
 * connect() ganha geração nova; disconnect invalida. Loop/batch de
 * geração morta nunca publica estado, nunca fecha o socket novo e
 * nunca trata o erro como se fosse da ligação atual.
 */
object PollGeneration {
    fun isCurrent(gen: Int, current: Int): Boolean = gen > 0 && gen == current
    fun shouldPublish(gen: Int, current: Int): Boolean = isCurrent(gen, current)
    fun shouldHandleError(gen: Int, current: Int, manualDisconnect: Boolean): Boolean =
        isCurrent(gen, current) && !manualDisconnect
}

/**
 * Escape quente sustentado (0.8.1 P2): a temperatura só é lida em fase
 * par do lote DPF; a ausência em fase ímpar NÃO reseta a contagem —
 * só leitura abaixo do limiar reseta, ou ausência prolongada
 * (>60 s desde a última leitura quente) expira.
 */
class HotExhaustTracker(
    private val thresholdC: Double = RegenCombined.PROBABLE_EXHAUST_C,
    private val expiryMs: Long = 60_000L,
) {
    var reads = 0; private set
    private var lastHotMs = 0L
    fun update(exhaustC: Double?, nowMs: Long): Int {
        when {
            exhaustC != null && exhaustC >= thresholdC -> { reads++; lastHotMs = nowMs }
            exhaustC != null -> { reads = 0; lastHotMs = 0L }
            lastHotMs > 0L && nowMs - lastHotMs > expiryMs -> { reads = 0; lastHotMs = 0L }
            // ausência curta (fase ímpar): mantém
        }
        return reads
    }
    fun reset() { reads = 0; lastHotMs = 0L }
}

/**
 * Sincronização nuvem coalescida (0.8.1 P1): ponto único de arranque.
 * Pedidos durante uma sincronização em curso marcam pending e geram
 * exatamente mais uma passagem no fim (com os dados mais recentes já
 * gravados localmente); nunca duas escritas em paralelo.
 */
class CloudSyncCoalescer(private val runSync: () -> Unit) {
    private val running = AtomicBoolean(false)
    private val pending = AtomicBoolean(false)
    fun request() {
        if (!running.compareAndSet(false, true)) { pending.set(true); return }
        thread(name = "cloud-sync") {
            try {
                do {
                    pending.set(false)
                    try { runSync() } catch (_: Exception) {}
                } while (pending.get())
            } finally {
                running.set(false)
                if (pending.getAndSet(false)) request()
            }
        }
    }
    internal fun isRunning(): Boolean = running.get()
}

object ObdManager {
    var state by mutableStateOf(ObdState())
        private set
    private val stateLock = Any()
    /** Geração da ligação atual; connect atribui, disconnect invalida. */
    private val connGeneration = AtomicInteger(0)
    /** Geração do fio de ligação/polling/batch em curso (ThreadLocal):
     *  updateState/command de geração morta são ignorados — loop antigo
     *  após desligar/religar rápido não publica nem envia comandos. */
    private val commandGen = ThreadLocal<Int?>()
    /** Transação ELM: batches (init/identidade/quadrante/DPF/Mode01) e
     *  comando Relay nunca se intercalam. Ordem fixa de locks:
     *  elmBatchLock -> commandLock (nunca o inverso). */
    private val elmBatchLock = Any()
    private fun isCurrent(gen: Int) = PollGeneration.isCurrent(gen, connGeneration.get())

    /** Único ponto de escrita do estado partilhado (4 fios: UI, ligação,
     *  polling, GPS). Leituras são snapshots imutáveis. Fio com geração
     *  morta (poll antigo) não publica. */
    private fun updateState(transform: (ObdState) -> ObdState) {
        val g = commandGen.get()
        if (g != null && !isCurrent(g)) return
        synchronized(stateLock) { state = transform(state) }
    }

    /** Executa um batch ELM sob elmBatchLock com a geração marcada. */
    private fun <T> withElmBatch(gen: Int, block: () -> T): T =
        synchronized(elmBatchLock) {
            val prev = commandGen.get()
            commandGen.set(gen)
            try { block() } finally {
                if (prev == null) commandGen.remove() else commandGen.set(prev)
            }
        }

    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    /** Sessão ELM da geração atual: comandos capturam esta sessão e só
     *  escrevem nela se a geração coincidir — nunca no socket novo. */
    private class ElmSession(val gen: Int, val socket: BluetoothSocket,
                             val input: InputStream, val output: OutputStream)
    @Volatile private var elmSession: ElmSession? = null
    private val socketLock = Any()
    @Volatile private var serviceActiveGen = 0
    private val connecting = AtomicBoolean(false)
    @Volatile private var running = false
    @Volatile private var manualDisconnect = false
    private var appContext: Context? = null
    private var store: Store? = null
    private val tracker = RegenTracker()
    private val chimeGate = RegenChimeGate()
    @Volatile private var lastPostInjReadMs = 0L
    private val evidence = RegenEvidence()
    private var multiPidWorks = true
    private var logFile: File? = null

    // Viagem: só resumo, nunca percurso/coordenadas persistidas.
    // tripLock protege acumuladores OBD; GpsAccumulator tem lock próprio;
    // TripFinishGate dá claim atómico de fecho (poll vs disconnect).
    private val tripLock = Any()
    private val tripGate = TripFinishGate()
    private val gpsAccumulator = GpsAccumulator()
    private var tripStartMs: Long
        get() = tripGate.activeStart()
        set(v) { if (v == 0L) tripGate.complete() else tripGate.restore(v) }
    private var tripDistKm = 0.0
    private var tripLitresRaw = 0.0
    private var tripLitresMeasuredRaw = 0.0 // parte 111A/5E (sem calibração MAF)
    private var maxSpeed = 0.0
    private var stops = 0
    private var wasStopped = true
    private var engineOnSec = 0.0
    private var urbanKm = 0.0; private var roadKm = 0.0; private var motorwayKm = 0.0
    // Base GPS restaurada do rascunho (GpsAccumulator não tem restore de
    // bandas): soma-se ao acumulador em saveDraft/finishTrip/ecrã.
    private var restoredGpsDistanceKm = 0.0
    private var restoredGpsUrbanKm = 0.0
    private var restoredGpsRoadKm = 0.0
    private var restoredGpsMotorwayKm = 0.0
    private var restoredGpsFixes = 0
    private var lastSampleMs = 0L
    private var lastEngineOnMs = 0L
    private var lastDraftSaveMs = 0L
    private var gpsListener: LocationListener? = null
    private val readBuf = ByteArray(256)
    private val pidBlacklist = PidBlacklist()
    private var lastDpfMs = 0L
    private var lastDpfSlowMs = 0L
    private var slowSliceIndex = 0
    private var lastVoltageMs = 0L
    private var cachedCalibration = 1.0
    private var calibrationAtMs = 0L
    @Volatile private var lastDtcMs = 0L
    private var lastClusterKmMs = 0L
    private var odoProbeAttempts = 0
    private var emptyCycles = 0
    private var reconnectAttempt = 0
    private val reconnecting = AtomicBoolean(false)
    private val manualCloseGate = ManualCloseGate()
    fun isClosing(): Boolean = manualCloseGate.isClosing()
    /** Ponto único de sincronização: quem chama garante última sessão/
     *  viagem já gravadas localmente ANTES de pedir (writeCloudBackup
     *  relê/funde antes de escrever — frente de dados). */
    private val cloudSync = CloudSyncCoalescer {
        val st = store ?: return@CloudSyncCoalescer
        if (st.writeCloudBackup()) log("Cópia sincronizada para a nuvem")
        else log(st.syncNote)
    }
    private fun syncCloudSoon() { if (store != null) cloudSync.request() }
    @Volatile private var quietEngineOff = false
    @Volatile private var clusterPending = false
    @Volatile private var clusterPlausible = false
    @Volatile private var identityRereadRequested = false
    @Volatile private var dpfMenuActive = false
    @Volatile private var diagMenuActive = false
    @Volatile private var diagSensorIds: List<String> = SensorCatalog.DEFAULT
    private var sensorRoundRobin = 0
    @Volatile private var lastMode01Sub: Map<String, Double> = emptyMap()
    @Volatile private var lastMode01SubAtMs = 0L
    private var lastSnapshotSaveMs = 0L
    private var lastSeriesSampleMs = 0L
    private val sensorDidMisses = mutableMapOf<Int, Int>()
    private val sensorCandIdx = mutableMapOf<String, Int>()
    private val sensorWorkingDid = mutableMapOf<String, Int>()
    private val didBlacklist = DidBlacklist() // sondagem NRC31/timeout
    private val mafSmoother = MafSmoother()
    private var multiPidFailCycle = -1000
    private var clusterSessionTried = false
    private var tp20Probed = false
    private var extraModulesProbed = false
    private var odoA6ProbedOnce = false
    private var probe089Done = false
    private var torqueRefProbed = false

    /** Diagnóstico visível: só sensores extra selecionados são lidos
     *  (devil P0: orçamento; base rpm/escape/DPF já é polling normal). */
    fun setDiagMenuActive(active: Boolean, selected: List<String>) {
        diagMenuActive = active
        diagSensorIds = SensorCatalog.sanitize(selected)
        if (active) { lastDpfMs = 0L; pidBlacklist.reset(); sensorDidMisses.clear() }
    }
    private val hotExhaust = HotExhaustTracker()
    private var lastPhaseLogged: RegenPhase? = null

    /** Menu DPF ativo: leitura DPF mais frequente e DIDs extra; fora dele, ritmo lento. */
    /** Botão Ler erros (3.0): força próxima leitura 03/07/0A só-leitura. */
    fun requestDtcRead() { lastDtcMs = 0L; log("Leitura de erros pedida (só leitura)") }

    private val moduleScanRunning = AtomicBoolean(false)
    /** Varrimento 19 módulos integrado: usa a MESMA ligação/socket provados,
     *  sob elmBatchLock (polling espera, nunca intercala). Só leitura:
     *  ModuleScanAllowlist bloqueia 14/2E/31/27/VIN/ATH1; apagar com PIN
     *  é futuro registado, NÃO implementado. No fim repõe initElm. */
    fun requestModuleScan(): Boolean {
        if (!state.connected || RelayServer.running) return false
        if (!moduleScanRunning.compareAndSet(false, true)) return false
        val gen = connGeneration.get()
        updateState { it.copy(moduleScanBusy = true,
            moduleScanProgress = "A varrer módulos (só leitura)…") }
        log("Varrimento módulos pedido (integrado, só leitura)")
        thread(name = "module-scan") {
            try {
                val report = withElmBatch(gen) {
                    val transport = object : ModuleScanTransport {
                        override fun command(cmd: String, timeoutMs: Long): String =
                            this@ObdManager.command(cmd, timeoutMs)
                    }
                    val r = ModuleScanner(transport) { progress ->
                        updateState { it.copy(moduleScanProgress = progress) }
                    }.scanAll()
                    // Repor ELM para monitorização normal (headers/ATAT2/bitmap).
                    if (isCurrent(gen)) {
                        try { initElm(gen) } catch (_: Exception) {}
                        lastSampleMs = 0L; lastDpfMs = 0L; lastDtcMs = 0L
                    }
                    r
                }
                if (isCurrent(gen)) {
                    val present = report.modules.count { it.present }
                    val dtcTotal = report.modules.sumOf { it.dtcs.size }
                    updateState { it.copy(moduleScanBusy = false,
                        moduleScanReport = report,
                        moduleScanAtMs = System.currentTimeMillis(),
                        moduleScanProgress = "Varrimento concluído: $present/${report.modules.size} responderam · $dtcTotal DTC(s) · por validar no carro") }
                    log("Varrimento módulos concluído: $present/${report.modules.size}, $dtcTotal DTC(s)")
                    // Relatório completo (raw) no log técnico partilhável.
                    report.toText().lines().forEach { log("[módulos] $it") }
                    flushLog()
                }
            } catch (e: Exception) {
                if (isCurrent(gen)) {
                    updateState { it.copy(moduleScanBusy = false,
                        moduleScanProgress = "Varrimento falhou: ${e.message}") }
                    log("Varrimento módulos falhou: ${e.message}")
                }
            } finally { moduleScanRunning.set(false) }
        }
        return true
    }

    fun setDpfMenuActive(active: Boolean) {
        if (active && !dpfMenuActive) { lastDpfMs = 0L; lastDpfSlowMs = 0L }
        dpfMenuActive = active
    }

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        store = Store.get(context.applicationContext)
        logFile = File(context.applicationContext.filesDir, "log-tecnico.txt")
        trimLog()
        updateState { it.copy(vehicle = store!!.vehicleProfile()) }
        // Última sessão: mostrar dados gravados sem ligação (etiquetados).
        store!!.lastSessionSnapshot().takeIf { it.isNotEmpty() }?.let { snap ->
            LastSessionCodec.decode(snap, state)?.let { restored ->
                updateState { restored.copy(vehicle = store!!.vehicleProfile()) }
                log("Última sessão restaurada para ecrã (sem ligação)")
            }
        }
        restoreDraft()
    }

    private fun trimLog() {
        try {
            val f = logFile ?: return
            if (f.exists() && f.length() > 200_000) {
                val lines = f.readLines().takeLast(300)
                f.writeText(lines.joinToString("\n") + "\n")
            }
        } catch (_: Exception) {}
    }

    private val logBuffer = ArrayDeque<String>()
    private var logSinceFlush = 0
    private val logTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.forLanguageTag("pt-PT"))

    fun log(text: String) {
        logBuffer.addLast("${logTimeFmt.format(Date())} $text")
        while (logBuffer.size > 400) logBuffer.removeFirst()
        if (++logSinceFlush >= 25) flushLog()
    }

    private fun flushLog() {
        try {
            val pending = logBuffer.takeLast(logSinceFlush)
            if (pending.isNotEmpty())
                logFile?.appendText(pending.joinToString("\n") + "\n")
            val f = logFile
            if (f != null && f.exists() && f.length() > 200_000)
                f.writeText(f.readLines().takeLast(300).joinToString("\n") + "\n")
        } catch (_: Exception) {}
        logSinceFlush = 0
    }

    @Volatile var diagSessionActive = false
        private set
    fun setDiagSession(active: Boolean) {
        diagSessionActive = active
        log(if (active) "=== SESSÃO DIAGNÓSTICO INICIADA (só leitura, sem VIN/localização) ==="
            else "=== SESSÃO DIAGNÓSTICO TERMINADA ===")
        if (active) { clusterPending = true; lastDpfSlowMs = 0L }
    }
    fun diagnosticReport(references: String): String = buildString {
        appendLine("Sharan Care — sessão de diagnóstico (só leitura)")
        appendLine("Referências quadrante introduzidas: $references")
        appendLine("Matriz de validação:")
        pt.sharancare.clean.domain.VariableTable.ALL.forEach {
            appendLine("- ${it.id} ${it.module} ${it.request} ${it.scale} ${it.unit} " +
                "[${it.validation}] ref: ${it.reference}")
        }
        appendLine(); append(exportLog())
    }
    fun exportLog(): String { flushLog(); return buildString {
        appendLine("Sharan Care Clean — log técnico (sem VIN, sem matrícula)")
        appendLine("Gerado: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.forLanguageTag("pt-PT")).format(Date())}")
        appendLine("Estado: ${state.conn} adaptador=${state.adapterName ?: "-"}")
        appendLine("Perfil: ${ProfileSelector.select(state.vehicle).label} " +
            "(${ProfileSelector.select(state.vehicle).confidence.name.lowercase()})")
        appendLine("PIDs suportados: ${state.supportedPids.sorted().joinToString(",") { "%02X".format(it) }}")
        synchronized(this@ObdManager) { logBuffer.forEach { appendLine(it) } }
    } }

    private fun adapter(context: Context): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    data class BondedInfo(val device: BluetoothDevice, val name: String,
                          val masked: String, val suggested: Boolean)

    /** TODOS os emparelhados (OBD/ELM sugeridos primeiro). Antes filtrava
     *  só OBD/ELM: adaptador com outro nome ficava invisível e Rafael não
     *  conseguia ligar nem escolher (14/12). */
    @SuppressLint("MissingPermission")
    fun bondedDevices(context: Context): List<BondedInfo> {
        return try {
            val all = adapter(context)?.bondedDevices.orEmpty().map {
                val name = try { it.name ?: "Sem nome" } catch (_: SecurityException) { "Sem nome" }
                BondedInfo(it, name, AdapterChoice.masked(it.address), AdapterChoice.suggested(name))
            }
            AdapterChoice.sorted(all) { it.name }
        } catch (_: SecurityException) { emptyList() }
    }
    fun bondedObdDevices(context: Context): List<Pair<BluetoothDevice, String>> =
        bondedDevices(context).map { it.device to it.masked }

    fun bluetoothReady(context: Context): Pair<Boolean, String> {
        val ad = adapter(context) ?: return false to "Bluetooth indisponível neste equipamento"
        if (!ad.isEnabled) return false to "Bluetooth desligado — liga o Bluetooth nas definições Android"
        if (android.os.Build.VERSION.SDK_INT >= 31 && ContextCompat.checkSelfPermission(
                context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            return false to "Sem permissão Bluetooth — concede a permissão à app"
        return true to "Bluetooth pronto"
    }

    fun requestAdapterSetup(reason: String) =
        updateState { it.copy(needsAdapterSetup = true, setupReason = reason) }
    fun clearAdapterSetup() =
        updateState { it.copy(needsAdapterSetup = false, setupReason = null) }

    fun connectSaved(context: Context) {
        init(context)
        val s = store!!.settings()
        val addr = s.adapterAddress ?: run {
            // Sem adaptador memorizado: configuração inicial obrigatória,
            // não uma mensagem escondida no fundo do ecrã.
            updateState { it.copy(conn = ConnState.DESLIGADO, needsAdapterSetup = true,
                setupReason = "Escolhe o adaptador OBD entre os aparelhos emparelhados",
                message = "Falta escolher o adaptador Bluetooth") }
            log("Sem adaptador memorizado: abrir configuração inicial")
            return
        }
        val (ready, why) = bluetoothReady(context)
        if (!ready) {
            updateState { it.copy(conn = ConnState.DESLIGADO, needsAdapterSetup = true,
                setupReason = why, message = why) }
            log("Ligação não tentada: $why"); return
        }
        val bonded = bondedDevices(context)
        if (bonded.isNotEmpty() && bonded.none { it.device.address == addr }) {
            updateState { it.copy(conn = ConnState.DESLIGADO, needsAdapterSetup = true,
                setupReason = "O adaptador memorizado já não está emparelhado. Escolhe outro.",
                message = "Adaptador memorizado desapareceu dos emparelhados") }
            log("Adaptador memorizado não está nos emparelhados: abrir escolha")
            return
        }
        connect(context, addr, s.adapterName)
    }

    @SuppressLint("MissingPermission")
    fun connect(context: Context, address: String, name: String?) {
        init(context)
        if (manualCloseGate.isClosing()) { log("Ligação ignorada: fecho manual em curso"); return }
        if (running) {
            // Já ligado: verde nunca com última sessão.
            updateState { LastSessionPolicy.cleared(it).copy(
                conn = ConnState.LIGADO, message = "ECU já ligada") }; return
        }
        if (!connecting.compareAndSet(false, true)) {
            // Feedback visual imediato: nunca toque sem resposta no ecrã.
            updateState { it.copy(conn = ConnState.A_LIGAR,
                message = "A ligar a ${name ?: "adaptador"}…") }
            return
        }
        manualDisconnect = false
        val gen = connGeneration.incrementAndGet()
        updateState { it.copy(conn = ConnState.A_LIGAR, adapterName = name,
            lastLiveAtMs = 0L,
            message = "A ligar a ${name ?: "adaptador"}…") }
        thread(name = "obd-connect") {
            commandGen.set(gen)
            try {
                val adapter = adapter(context) ?: throw IllegalStateException("Bluetooth indisponível")
                if (!adapter.isEnabled) throw IllegalStateException("Bluetooth desligado")
                val device = adapter.getRemoteDevice(address)
                try { adapter.cancelDiscovery() } catch (_: Exception) {}
                val sock = openSocket(device)
                // Atribuição atómica com a geração: disconnect entre o
                // connect() e aqui não deixa sessão morta instalada.
                val assigned = synchronized(socketLock) {
                    if (isCurrent(gen) && !manualDisconnect) {
                        elmSession = ElmSession(gen, sock, sock.inputStream, sock.outputStream)
                        true
                    } else false
                }
                if (!assigned) {
                    try { sock.close() } catch (_: Exception) {}
                    log("Ligação cancelada durante A ligar (botão ECU)")
                    return@thread
                }
                log("Ligado SPP a ${name ?: address.takeLast(5)}")
                withElmBatch(gen) { initElm(gen) }
                if (!isCurrent(gen) || manualDisconnect) {
                    closeSocket(gen); log("Ligação cancelada após init (botão ECU)"); return@thread
                }
                running = true
                // Odómetro sondado em CADA ligação, sem memória da anterior.
                clusterPending = true; clusterPlausible = false
                lastClusterKmMs = 0L; lastDpfSlowMs = 0L
                didBlacklist.reset(); mafSmoother.reset(); pidBlacklist.reset()
                hotExhaust.reset()
                clusterSessionTried = false; tp20Probed = false; extraModulesProbed = false; odoA6ProbedOnce = false
                probe089Done = false; torqueRefProbed = false
                sensorWorkingDid.clear(); sensorCandIdx.clear()
                multiPidWorks = true
                emptyCycles = 0
                reconnectAttempt = 0
                quietEngineOff = false
                serviceActiveGen = 0 // serviço só após 1.ª resposta Mode01
                // Sucesso de ligação limpa última sessão atomicamente.
                updateState { LastSessionPolicy.cleared(it).copy(
                    conn = ConnState.LIGADO, message = "ECU ligada",
                    needsAdapterSetup = false, setupReason = null) }
                if (RelayServer.running) {
                    // Relay a usar o ELM: identidade espera pelo polling.
                    identityRereadRequested = true
                    log("Relay ativo: identidade diferida para depois do Relay")
                } else try {
                    withElmBatch(gen) { readVehicleIdentity(gen) }
                } catch (e: Exception) {
                    if (isCurrent(gen))
                        log("Identidade viatura falhou (monitorização continua): ${e.message}")
                }
                if (isCurrent(gen)) pollLoop(gen)
            } catch (e: Exception) {
                // Falha de geração morta não publica nem fecha socket novo.
                if (!PollGeneration.shouldHandleError(gen, connGeneration.get(), manualDisconnect)) {
                    log("Falha de ligação antiga ignorada (geração $gen): ${e.message}")
                    closeSocket(gen)
                    return@thread
                }
                if (ReconnectPolicy.shouldLog(reconnectAttempt))
                    log("Falha ligação: ${e.message} (tentativa ${reconnectAttempt + 1})")
                running = false
                closeSocket(gen)
                updateState { it.copy(conn = ConnState.OCUPADO_OU_INACESSIVEL,
                    needsAdapterSetup = true, tripActive = tripGate.isAccepting(),
                    setupReason = "Não ligou (${e.message}). Adaptador ocupado por outra " +
                        "app/equipamento, desligado ou fora de alcance. Tenta outra vez ou escolhe outro.",
                    message = "ECU ocupada/inacessível: outra app/equipamento pode estar " +
                        "ligado ao ELM327 (VAG DPF lite, K706). Fecha-a e tenta outra vez.") }
                maybeReconnect(context, gen)
            } finally {
                commandGen.remove()
                // Só a geração atual liberta o connecting; a antiga não
                // pode desbloquear uma ligação nova em curso.
                if (isCurrent(gen)) connecting.set(false)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSocket(device: BluetoothDevice): BluetoothSocket {
        try {
            val s = device.createRfcommSocketToServiceRecord(SPP_UUID); s.connect(); return s
        } catch (e: Exception) {
            log("SPP UUID falhou (${e.message}); fallback canal RFCOMM 1")
            val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            val s = m.invoke(device, 1) as BluetoothSocket; s.connect(); return s
        }
    }

    /** Backoff exponencial 8s→5min, um só fio, sem spam de log.
     *  Botão ECU (desligar manual) cancela; tocar outra vez tenta já. */
    private fun maybeReconnect(context: Context, gen: Int = connGeneration.get()) {
        val s = store?.settings() ?: return
        if (!s.reconnect || s.adapterAddress == null || manualDisconnect) return
        if (!reconnecting.compareAndSet(false, true)) return
        val attempt = reconnectAttempt++
        val delay = ReconnectPolicy.delayMs(attempt)
        if (ReconnectPolicy.shouldLog(attempt))
            log("Reconexão em ${delay / 1000}s (backoff, tentativa ${attempt + 1})")
        thread(name = "obd-reconnect") {
            try {
                Thread.sleep(delay)
                if (isCurrent(gen) && !running && !manualDisconnect &&
                    state.conn == ConnState.OCUPADO_OU_INACESSIVEL)
                    connect(context, s.adapterAddress, s.adapterName)
            } finally { reconnecting.set(false) }
        }
    }

    /**
     * Após importar ficheiro offline: mostrar já, só sem tempo real.
     * SEM_RESPOSTA/A_LIGAR/LIGADO nunca recebem última sessão por cima
     * (council P1); só DESLIGADO/OCUPADO_OU_INACESSIVEL.
     */
    fun refreshLastSession() {
        if (!LastSessionPolicy.canRefresh(state.conn)) return
        val snap = store?.lastSessionSnapshot()?.takeIf { it.isNotEmpty() } ?: return
        val restored = LastSessionCodec.decode(snap, state) ?: return
        updateState { cur ->
            if (!LastSessionPolicy.canRefresh(cur.conn)) cur
            else restored.copy(conn = cur.conn, vehicle = cur.vehicle,
                supportedPids = cur.supportedPids,
                needsAdapterSetup = cur.needsAdapterSetup,
                setupReason = cur.setupReason)
        }
    }

    private fun saveLastSession() {
        val st = state
        if (st.showingLastSession) return // nunca regravar restaurado como novo
        val anyReading = listOf(st.rpm, st.speedKmh, st.coolantC, st.mafGs,
            st.voltage, st.fuelRateLh, st.dpf.sootGrams, st.dpf.kmSinceRegen,
            st.dpf.adblueLitres, st.dpf.fuelLevelLitres, st.cluster.oilTempC)
            .any { it.value != null }
        if (!anyReading) return
        // Timestamp = última leitura real, não "agora": OFF em
        // SEM_RESPOSTA/motor desligado não rejuvenesce dados velhos
        // nem ganha merges contra sessão real mais recente.
        val atMs = OffSyncPolicy.clampSessionMs(
            if (st.lastLiveAtMs > 0) st.lastLiveAtMs else System.currentTimeMillis(),
            System.currentTimeMillis())
        store?.saveLastSessionSnapshot(LastSessionCodec.encode(st, atMs))
    }

    fun disconnect() {
        manualDisconnect = true
        connGeneration.incrementAndGet() // invalida ligação/polling em curso
        connecting.set(false) // novo toque pode ligar já, sem ficar preso
        running = false
        quietEngineOff = false
        reconnectAttempt = 0
        serviceActiveGen = 0
        stopGps()
        // finishTrip grava viagem+última sessão e sincroniza (ponto único).
        val tripHandled = finishTrip()
        closeSocket() // força: fecha a sessão que estiver aberta
        appContext?.let { TripMonitorService.stop(it) }
        if (!tripHandled) {
            // Sem viagem a fechar: última sessão gravada ANTES do sync.
            saveLastSession()
            syncCloudSoon()
        }
        // Desligar mostra a última sessão etiquetada, não ecrã vazio.
        val restored = store?.lastSessionSnapshot()?.takeIf { it.isNotEmpty() }
            ?.let { LastSessionCodec.decode(it, state) }
        updateState { (restored ?: ObdState()).copy(
            message = if (restored != null) "Desligado — a mostrar a última sessão"
                      else "Desligado — toca no botão ECU para ligar",
            vehicle = state.vehicle, supportedPids = state.supportedPids,
            tripActive = false, lastLiveAtMs = 0L,
            gpsState = GpsState.DESLIGADO) }
        log("Desligado manualmente (sem reconexão até novo toque)")
    }


    fun requestCloseConfirmation() {
        if (manualCloseGate.isClosing()) return
        updateState { it.copy(closeConfirmationRequested = true) }
    }
    fun clearCloseConfirmation() =
        updateState { it.copy(closeConfirmationRequested = false) }

    data class ManualCloseResult(
        val reportLines: List<String>,
        val reportAtMs: Long,
        val wasConnected: Boolean,
        val regenActive: Boolean,
        val tripWasActive: Boolean,
    )

    /** Linhas finais do relatório a partir do estado atual; estado_em
     *  é a última leitura real (limitada a agora: relógio adiantado não
     *  bloqueia fusões futuras), nunca inventa valores. */
    fun finalReportLines(nowMs: Long = System.currentTimeMillis()): Pair<List<String>, Long> {
        val st = state
        if (st.showingLastSession) {
            val (lines, at) = store?.lastReportSnapshot() ?: (emptyList<String>() to 0L)
            return lines to OffSyncPolicy.clampSessionMs(at, nowMs)
        }
        val sessionAt = OffSyncPolicy.clampSessionMs(
            if (st.lastLiveAtMs > 0) st.lastLiveAtMs else nowMs, nowMs)
        val d = st.dpf; val c = st.cluster
        fun vv(r: Reading, u: String) = r.value?.let { "%.1f %s".format(it, u) } ?: "sem leitura"
        val lines = listOf(
            "estado_em;$sessionAt",
            "km;${st.vehicle.odometerKm.value ?: "sem leitura"};${st.vehicle.odometerKm.sourceLabel}",
            "rpm;${vv(st.rpm, "")}", "velocidade_kmh;${vv(st.speedKmh, "km/h")}",
            "liquido_c;${vv(st.coolantC, "C")}", "maf_gs;${vv(st.mafGs, "g/s")}",
            "tensao_v;${vv(st.voltage, "V")}", "caudal_lh;${vv(st.fuelRateLh, "L/h")}",
            "adblue_pct;${vv(d.adblueLevelPct, "%")}",
            "adblue_litros;${vv(d.adblueLitres, "L")}",
            "adblue_autonomia_km;${vv(d.adblueRangeKm, "km")}",
            "gasoleo_pct;${vv(d.fuelLevelPct, "%")}", "gasoleo_litros;${vv(d.fuelLevelLitres, "L")}",
            "gasoleo_nivel;— sem DID provado 20/12",
            "gasoleo_autonomia_km;${vv(d.fuelRangeKm, "km")}",
            "servico_oleo_km;${vv(c.oilServiceKm, "km")}", "servico_oleo_dias;${vv(c.oilServiceDays, "dias")}",
            "inspecao_km;${vv(c.inspectionKm, "km")}", "inspecao_dias;${vv(c.inspectionDays, "dias")}",
            "esi_km_desde_muda;${vv(c.esiKmSince, "km")}", "esi_dias_desde_muda;${vv(c.esiDaysSince, "dias")}",
            "esi_fuligem_km;${vv(c.esiSootKm, "km")}", "esi_termica_km;${vv(c.esiThermalKm, "km")}",
            "esi_max_km;${vv(c.esiMaxKm, "km")}", "esi_max_dias;${vv(c.esiMaxDays, "dias")}",
            "temp_oleo_c;${vv(c.oilTempC, "C")}",
            "fuligem_g;${vv(d.sootGrams, "g")}", "km_desde_regen;${vv(d.kmSinceRegen, "km")}",
            "pressao_diferencial_kpa;${vv(d.diffPressureKpa, "kPa")}",
            "escape_c;${vv(d.exhaustTempC, "C")}",
            "erros;${st.dtcs?.joinToString(",") ?: "sem leitura"}",
        )
        store?.saveReportSnapshot(lines, sessionAt)
        return lines to sessionAt
    }

    /**
     * Fecho manual confirmado (0.8.2): um só fecho, Relay parado,
     * polling/reconexão invalidados por geração, viagem fechada sem
     * sync async concorrente, última sessão+relatório finais gravados,
     * Bluetooth/GPS/serviço desligados. Quem chama grava o pacote
     * pendente local e sincroniza; só depois fecha a app. Se a
     * gravação local falhar, [abortManualClose] liberta o gate sem
     * sair às cegas (ECU já desligada, dados locais intactos).
     */
    fun prepareManualClose(): ManualCloseResult? {
        if (!manualCloseGate.tryBegin()) return null
        val before = state
        val regen = before.dpf.regenActiveConfirmed || before.phase == RegenPhase.ATIVA
        val tripWasActive = before.tripActive || tripGate.isAccepting()
        updateState { it.copy(closeConfirmationRequested = false, closing = true,
            message = "A fechar sessão…") }
        manualDisconnect = true
        connGeneration.incrementAndGet()
        connecting.set(false)
        running = false
        quietEngineOff = false
        reconnectAttempt = 0
        serviceActiveGen = 0
        if (RelayServer.running) {
            try { RelayServer.stop { log(it) } } catch (_: Exception) {}
            log("Relay parado pelo fecho manual")
        }
        stopGps()
        val (lines, atMs) = finalReportLines()
        val tripHandled = finishTrip(syncAfter = false)
        if (!tripHandled) saveLastSession()
        closeSocket()
        appContext?.let { TripMonitorService.stop(it) }
        flushLog()
        updateState { cur ->
            val restored = store?.lastSessionSnapshot()?.takeIf { it.isNotEmpty() }
                ?.let { LastSessionCodec.decode(it, cur) }
            (restored ?: cur).copy(
                conn = ConnState.DESLIGADO, closing = true,
                closeConfirmationRequested = false,
                message = "Sessão fechada — a atualizar o Drive…",
                vehicle = cur.vehicle, supportedPids = cur.supportedPids,
                tripActive = false, lastLiveAtMs = 0L,
                gpsState = GpsState.DESLIGADO)
        }
        log("Fecho manual confirmado (regen=$regen viagem=$tripWasActive)")
        return ManualCloseResult(lines, atMs,
            before.conn == ConnState.LIGADO || before.conn == ConnState.SEM_RESPOSTA,
            regen, tripWasActive)
    }

    fun abortManualClose(message: String) {
        manualCloseGate.finish()
        updateState { it.copy(closing = false, conn = ConnState.DESLIGADO,
            message = message) }
        log("Fecho manual abortado sem sair: $message")
    }

    /** Botão on/off do topo: ligado/a ligar desliga; desligado/ocupada tenta ligar. */
    fun toggleConnection(context: Context) {
        init(context)
        if (manualCloseGate.isClosing()) return
        when (state.conn) {
            ConnState.LIGADO, ConnState.A_LIGAR, ConnState.SEM_RESPOSTA -> {
                // OFF manual pergunta antes de fechar a app (0.8.2);
                // cancelar não desliga nada.
                requestCloseConfirmation()
            }
            ConnState.DESLIGADO, ConnState.OCUPADO_OU_INACESSIVEL -> {
                manualDisconnect = false
                reconnectAttempt = 0
                val name = store?.settings()?.adapterName
                updateState { it.copy(conn = ConnState.A_LIGAR,
                    message = "A ligar a ${name ?: "adaptador"}…") }
                connectSaved(context)
            }
        }
    }

    /** Fecha a sessão ELM; com [gen], só se for a dessa geração
     *  (loop antigo nunca fecha o socket da ligação nova). */
    private fun closeSocket(gen: Int? = null) {
        val session = synchronized(socketLock) {
            val cur = elmSession ?: return
            if (gen != null && cur.gen != gen) return
            elmSession = null
            cur
        }
        try { session.input.close() } catch (_: Exception) {}
        try { session.output.close() } catch (_: Exception) {}
        try { session.socket.close() } catch (_: Exception) {}
    }

    private val commandLock = Any()
    /** Comando Relay sob elmBatchLock: nunca cai a meio de um batch já
     *  iniciado (ordem fixa batch -> command, sem deadlock). */
    fun relayCommand(cmd: String): String = synchronized(elmBatchLock) {
        // Comando Relay em espera não executa durante/depois do OFF
        // nem cai na sessão seguinte após religar rápido.
        if (manualCloseGate.isClosing()) return@synchronized ""
        val gen = connGeneration.get()
        val prev = commandGen.get()
        commandGen.set(gen)
        try { command(cmd, 2500) } finally {
            if (prev == null) commandGen.remove() else commandGen.set(prev)
        }
    }
    private fun command(cmd: String, timeoutMs: Long = 1200, sensitive: Boolean = false, logResp: Boolean = true): String =
        synchronized(commandLock) { commandLocked(cmd, timeoutMs, sensitive, logResp) }
    private fun commandLocked(cmd: String, timeoutMs: Long, sensitive: Boolean, logResp: Boolean): String {
        // Allowlist só-leitura: AT, Mode 01/03/07, UDS 19/22/3E. Nada de escrita/apagar.
        if (!isReadOnlyCommand(cmd)) {
            log("Comando bloqueado pela allowlist só-leitura: $cmd"); return ""
        }
        // Geração morta não envia; sessão tem de ser a da geração atual.
        val gen = commandGen.get() ?: connGeneration.get()
        if (!isCurrent(gen)) return ""
        val session = elmSession?.takeIf { it.gen == gen } ?: return ""
        val out = session.output
        val inp = session.input
        val sb = StringBuilder()
        try {
            // Drenar bytes obsoletos de resposta anterior com timeout: sem isto
            // a resposta seguinte mistura-se e o parser rejeita/zero valores.
            try { while (inp.available() > 0) inp.read(readBuf) } catch (_: Exception) {}
            out.write((cmd + "\r").toByteArray()); out.flush()
            var deadline = System.currentTimeMillis() + timeoutMs
            var pendingExtensions = 0
            val buf = readBuf
            while (System.currentTimeMillis() < deadline) {
                if (!isCurrent(gen)) break // desligado a meio: não esperar nem publicar
                if (inp.available() > 0) {
                    val n = inp.read(buf)
                    if (n > 0) {
                        sb.append(String(buf, 0, n))
                        if (sb.contains('>')) {
                            // 7F..78 pending sem dados: ECU ainda a responder;
                            // esperar frame tardia (máx 2 extensões), nunca
                            // drenar p/ comando seguinte. Pending+62 = dados.
                            if (ElmParser.hasPendingOnly(sb.toString()) &&
                                pendingExtensions < 2) {
                                pendingExtensions++
                                deadline = System.currentTimeMillis() + 2500
                                val kept = sb.toString().replace(">", "")
                                sb.setLength(0); sb.append(kept)
                            } else break
                        }
                    }
                } else Thread.sleep(1)
            }
        } catch (_: Exception) {
            // Socket fechado (desligar/queda): sem resposta, sem exceção
            // a matar o polling; emptyCycles/SEM_RESPOSTA tratam do resto.
            return ""
        }
        val resp = sb.toString().replace(">", "").trim()
        if (sensitive) log("$cmd -> resposta recebida (VIN redigido, ${resp.length} chars)")
        else if (logResp) log("$cmd -> ${resp.replace("\r", " ").take(160)}")
        return resp
    }

    private fun initElm(gen: Int) {
        command("ATZ", 3000); Thread.sleep(250)
        listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP6", "ATAT2", "ATCAF1")
            .forEach { command(it, 800) }
        var supported = ElmParser.supportedPids(command("0100"), 0x00)
        if (supported.isEmpty()) {
            log("ATSP6 sem bitmap; fallback ATSP0")
            command("ATSP0", 800)
            supported = ElmParser.supportedPids(command("0100"), 0x00)
        }
        var base = 0x00
        while (ElmParser.hasNextBlock(supported, base) && base < 0xA0) {
            base += 0x20
            supported = supported + ElmParser.supportedPids(
                command("01" + "%02X".format(base)), base)
        }
        updateState { it.copy(supportedPids = supported) }
        log("PIDs suportados: ${supported.size}")
    }
    fun requestIdentityReread() {
        if (running) identityRereadRequested = true
        else updateState { it.copy(vehicle = state.vehicle.copy(
            lastReadNote = "Sem ligação — liga à ECU para ler a viatura")) }
    }

    fun correctVehicleField(key: String, value: String) {
        val st = store ?: return
        val now = System.currentTimeMillis()
        var profile = st.vehicleProfile()
            .withField(key, VehicleIdentity.correctManually(value, now))
        if (key == "vin") {
            VehicleIdentity.brandFromVin(value)?.let {
                profile = profile.copy(brandModel = VehicleIdentity.mergeEcu(
                    profile.brandModel, it, now, Confidence.MEDIA))
            }
            VehicleIdentity.yearFromVin(value)?.let {
                profile = profile.copy(year = VehicleIdentity.mergeEcu(
                    profile.year, it, now, Confidence.MEDIA))
            }
        }
        st.saveVehicleProfile(profile)
        updateState { it.copy(vehicle = profile) }
        log("Correção manual viatura: $key")
    }

    fun resolveDivergence(key: String, acceptEcu: Boolean) {
        val st = store ?: return
        val profile = st.vehicleProfile()
        val field = profile.field(key)
        val resolved = if (acceptEcu)
            VehicleIdentity.acceptPending(field, System.currentTimeMillis())
        else VehicleIdentity.keepManual(field)
        val updated = profile.withField(key, resolved)
        st.saveVehicleProfile(updated)
        updateState { it.copy(vehicle = updated) }
    }

    fun setProfileOverride(kind: String?) {
        val st = store ?: return
        val updated = st.vehicleProfile().copy(profileOverride = kind)
        st.saveVehicleProfile(updated)
        updateState { it.copy(vehicle = updated) }
        log("Perfil viatura: ${kind ?: "automático"}")
    }

    /**
     * Identificação automática ao ligar (uma vez por ligação, só leitura):
     * Mode 09 + UDS F1xx + odómetro A6 se declarado. Falhas não bloqueiam
     * a monitorização. VIN nunca entra no log (comandos sensíveis redigidos).
     */
    private fun readVehicleIdentity(gen: Int) {
        val st = store ?: return
        updateState { it.copy(identityReading = true) }
        val now = System.currentTimeMillis()
        var profile = st.vehicleProfile()
        val previousVin = profile.vin.value
        fun merge(key: String, value: String?, conf: Confidence = Confidence.ALTA) {
            profile = profile.withField(key,
                VehicleIdentity.mergeEcu(profile.field(key), value, now, conf))
        }
        try {
            val supported09 = ElmParser.mode09Supported(command("0900", 1000))
            log("Mode 09 suportados: ${supported09.sorted().joinToString(",") { "%02X".format(it) }}")
            var vin: String? = null
            if (supported09.isEmpty() || 0x02 in supported09)
                vin = ElmParser.mode09Text(command("0902", 2500, sensitive = true), 0x02)
            if (supported09.isEmpty() || 0x04 in supported09)
                merge("calibrationId", ElmParser.mode09Text(command("0904", 2000), 0x04))
            if (supported09.isEmpty() || 0x06 in supported09)
                merge("cvn", ElmParser.mode09Hex(command("0906", 2000), 0x06))
            if (supported09.isEmpty() || 0x0A in supported09)
                merge("ecuName", ElmParser.mode09Text(command("090A", 2000), 0x0A))

            command("ATSH7E0", 800); command("ATCRA7E8", 800)
            fun didText(did: Int, sensitive: Boolean = false): String? =
                ElmParser.udsText(command("22" + "%04X".format(did), 2000, sensitive), did)
            if (!VehicleIdentity.validVin(vin)) vin = didText(0xF190, sensitive = true)
            merge("ecuPart", didText(0xF187))
            merge("ecuSoftware", didText(0xF189))
            merge("ecuHardware", didText(0xF191))
            merge("ecuSerial", didText(0xF18C))
            if (profile.ecuName.value == null)
                merge("ecuName", didText(0xF197) ?: didText(0xF19E))
            command("ATSH7DF", 800)

            if (VehicleIdentity.validVin(vin)) {
                merge("vin", vin!!.uppercase())
                merge("brandModel", VehicleIdentity.brandFromVin(vin), Confidence.MEDIA)
                merge("year", VehicleIdentity.yearFromVin(vin), Confidence.MEDIA)
            }
            val engine = VehicleIdentity.engineFromSoftware(
                profile.ecuSoftware.value, profile.ecuHardware.value, profile.ecuPart.value)
            merge("engineCode", engine, Confidence.MEDIA)
            val selected = ProfileSelector.select(profile)
            if (selected.kind == VehicleProfileKind.SHARAN_DFLA &&
                (profile.brandModel.value ?: "").contains("Volkswagen"))
                merge("brandModel", "Volkswagen Sharan 7N", Confidence.MEDIA)

            // Km reais: PID A6 só se declarado; tentativa única registada se não.
            val knownKm = profile.odometerKm.value?.toDoubleOrNull()
            if (0xA6 in state.supportedPids) {
                val km = ElmParser.odometerKm(command("01A6", 1500))
                when {
                    km == null -> log("Odómetro 01A6 declarado mas sem leitura")
                    VehicleIdentity.odometerPlausible(km, knownKm) ->
                        merge("odometerKm", km.toLong().toString())
                    else -> log("Odómetro ECU implausível ignorado: $km km (conhecido $knownKm)")
                }
            } else {
                // 3.0.8 auditoria: tentar 01A6 uma vez mesmo não
                // declarado, só raw no log, sem promoção.
                if (!odoA6ProbedOnce) {
                    odoA6ProbedOnce = true
                    val rawA6 = command("01A6", 1200)
                    log("Odómetro 01A6 não declarado, sondagem 1x só-log raw=" +
                        rawA6.replace("\n", " ").take(80) +
                        " km=${ElmParser.odometerKm(rawA6)} (sem promoção)")
                }
                log("Odómetro 01A6 não declarado; quadrante 714 diferido p/ após 1ª leitura")
                clusterPending = true
            }

            val changedVehicle = previousVin != null && profile.vin.value != null &&
                !previousVin.equals(profile.vin.value, ignoreCase = true) &&
                profile.vin.pendingEcu == null
            val note = when {
                changedVehicle -> "Viatura diferente detetada — médias/registos anteriores não foram misturados; confirma em Configuração"
                profile.identified -> "Identificada pela ECU"
                else -> "ECU não expôs identidade (Mode 09/UDS sem resposta)"
            }
            profile = profile.copy(
                supportedPids = state.supportedPids,
                lastReadMs = now, lastReadNote = note)
            // Geração morta não grava perfil por cima da ligação nova.
            if (isCurrent(gen)) st.saveVehicleProfile(profile)
            log("Viatura: perfil=${ProfileSelector.select(profile).label} " +
                "confiança=${ProfileSelector.select(profile).confidence} " +
                "peça=${profile.ecuPart.value} SW=${profile.ecuSoftware.value} " +
                "HW=${profile.ecuHardware.value} motor=${profile.engineCode.value} " +
                "km=${profile.odometerKm.value} (${profile.odometerKm.sourceLabel})")
        } finally {
            updateState { it.copy(vehicle = profile, identityReading = false) }
        }
    }

    /**
     * Km reais: sondagem só-leitura orçamentada motor+quadrante.
     * OBDb Sharan: 7E0 108C u32 km, 10A2 /1000; 714 22B8 /1000 (fcm1).
     * 2203 genérico e 295B só para log. NRC -> sessão 1003 uma vez por
     * módulo, regresso 1001. Raw/NRC ficam no log (command regista).
     * Candidato coerente atualiza mesmo com correção manual próxima:
     * ficar "pendente" para sempre era o bug de não atualizar.
     */
    private fun readClusterOdometer(profileIn: VehicleProfile, now: Long, gen: Int): VehicleProfile {
        var profile = profileIn
        val knownKm = profile.odometerKm.value?.toDoubleOrNull()
            ?: store?.settings()?.odometerKm
        odoProbeAttempts++
        val candidates = mutableListOf<ClusterOdometer.Candidate>()
        fun probe(module: String, rax: String, dids: List<Int>, fcm: Boolean,
                  collect: MutableMap<Int, List<Int>>? = null,
                  useSession: Boolean = module == "7E0",
                  logOnly: Boolean = false) {
            var session = false
            try {
                command("ATSH$module", 800); command("ATCRA$rax", 800)
                // Motor: sessão 1003 provada 16/12. Quadrante: 1ª passagem
                // SEM sessão (valores medidos vivem em default; 714 deu
                // NO DATA com sessão) — sessão só fallback subset abaixo.
                if (useSession) {
                    val sess = command("1003", 1500)
                    session = sess.uppercase().replace(" ", "").contains("5003")
                    command("3E00", 800)
                }
                if (fcm) { command("ATFCSH$module", 800)
                    command("ATFCSD300000", 800); command("ATFCSM1", 800) }
                for (did in dids) {
                    if (didBlacklist.blocked(did, module)) continue
                    var raw = command("22" + "%04X".format(did),
                        PollBudget.PROBE_TIMEOUT_MS + 300)
                    if (ElmParser.negativeNrc(raw) in setOf(0x22, 0x33, 0x7E, 0x7F) && !session) {
                        session = true
                        log("Odómetro $module NRC sessão: tentar 1003")
                        command("1003", 1500); command("3E00", 800)
                        raw = command("22" + "%04X".format(did),
                            PollBudget.PROBE_TIMEOUT_MS + 300)
                    }
                    didBlacklist.note(did,
                        ElmParser.udsDataBytes(raw, did)?.size?.toLong(),
                        ElmParser.negativeNrc(raw), module)
                    ElmParser.udsDataBytes(raw, did)?.let { b ->
                        collect?.put(did, b)
                        log("Quadrante $module DID %04X raw=${b.joinToString("") { "%02X".format(it) }}"
                            .format(did))
                    }
                    ClusterOdometer.decode(module, did, raw)?.let {
                        if (!logOnly) candidates += it
                        log("Odómetro $module DID %04X candidato %.1f km (%s)"
                            .format(did, it.km, it.source))
                    } ?: log("Odómetro $module DID %04X sem leitura/coerência"
                        .format(did))
                }
            } catch (e: Exception) {
                log("Odómetro $module falhou: ${e.message}")
            } finally {
                try {
                    if (session) command("1001", 800)
                    command("ATCRA", 800); command("ATSH7DF", 800)
                    if (fcm) command("ATFCSM0", 800)
                } catch (_: Exception) {}
            }
        }
        // Motor primeiro: é o módulo que comprovadamente responde no DFLA.
        probe("7E0", "7E8", listOf(0x108C, 0x10A2), fcm = false) // 100D=marcha, 100E sem fonte: fora
        // Quadrante completo só-leitura: identidade, odómetro, espelhos
        // F4xx (rpm/velocidade/líquido/depósito/exterior/óleo) e serviço.
        // Raw no log; promoção só coerente com o mostrador (ClusterProbe).
        val clusterRaw = mutableMapOf<Int, List<Int>>()
        probe("714", "77E", ClusterProbe.DIDS, fcm = true, collect = clusterRaw)
        if (clusterRaw.isEmpty() && !clusterSessionTried) {
            // Fallback 1x/ligação: subset ESI/odómetro COM sessão 1003.
            // Depois blacklist acumula: não martelar 714 a cada 60 s.
            clusterSessionTried = true
            log("Quadrante 714 sem respostas em default; subset ESI com sessão 1003")
            val subset = listOf(0x22B8, 0x2203, 0x2232, 0x222A, 0x2243,
                0x2244, 0x2248, 0x224A, 0x224B, 0x22A0, 0x22A1)
            didBlacklist.unblock(subset, "714") // NRC31 em default pode responder em sessão
            probe("714", "77E", subset, fcm = true, collect = clusterRaw,
                useSession = true)
        }
        if (clusterRaw.isEmpty() && !tp20Probed) {
            // Quadrante UDS mudo: sondagem TP2.0 só-leitura aprovada
            // (setup+parâmetros+disconnect, raw no log, sem KWP escrita).
            tp20Probed = true
            // 3.0.10 só-log: 0x07 é o endereço TP2.0 do quadrante
            // noutros PQ (Scirocco), além do 0x17 já tentado.
            probeTp20(0x17); probeTp20(0x07); probeTp20(0x01)
        }
        if (clusterRaw.isNotEmpty()) {
            val result = ClusterProbe.decodeWithProfile(
                clusterRaw, now, profileIn = store?.clusterProfile() ?: ClusterProfile())
            if (result.changed && isCurrent(gen)) store?.saveClusterProfile(result.profile)
            val cd = result.data
            log("Quadrante 714 respostas=${clusterRaw.keys.joinToString(",") { "%04X".format(it) }} " +
                "serviçoÓleo=${cd.oilServiceKm.value}km/${cd.oilServiceDays.value}d " +
                "inspeção=${cd.inspectionKm.value}km/${cd.inspectionDays.value}d " +
                "autonomia=${cd.fuelRangeKm.value}km óleoTemp=${cd.oilTempC.value}C fonte=${cd.source} " +
                "pendentes=${result.pendingFields} ambíguos=${result.ambiguousFields} " +
                "expirados=${result.expiredFields}")
            // Campo sem leitura nova mantém anterior só se fresca; campo
            // ambíguo/expirado apaga já (nunca valor velho como atual).
            val prev = state.cluster
            fun merge(new: Reading, old: Reading, field: ClusterField): Reading =
                if (new.value != null) new
                else if (field in result.ambiguousFields || field in result.expiredFields)
                    Reading.NONE
                else old.orExpired(now, PollBudget.SLOW_EXPIRY_MS)
            val merged = cd.copy(
                oilServiceKm = merge(cd.oilServiceKm, prev.oilServiceKm, ClusterField.OIL_KM),
                oilServiceDays = merge(cd.oilServiceDays, prev.oilServiceDays, ClusterField.OIL_DAYS),
                inspectionKm = merge(cd.inspectionKm, prev.inspectionKm, ClusterField.INSPECTION_KM),
                inspectionDays = merge(cd.inspectionDays, prev.inspectionDays, ClusterField.INSPECTION_DAYS),
                fuelRangeKm = merge(cd.fuelRangeKm, prev.fuelRangeKm, ClusterField.FUEL_RANGE),
                oilTempC = merge(cd.oilTempC, prev.oilTempC, ClusterField.OIL_TEMP),
                ambientC = cd.ambientC.value?.let { cd.ambientC }
                    ?: prev.ambientC.orExpired(now, PollBudget.SLOW_EXPIRY_MS),
                fuelLitres = cd.fuelLitres.value?.let { cd.fuelLitres }
                    ?: prev.fuelLitres.orExpired(now, PollBudget.SLOW_EXPIRY_MS),
                source = if (cd.source.isNotEmpty()) cd.source else prev.source)
            updateState { st ->
                // Gasóleo do quadrante preenche quando DIDs do motor
                // não respondem (0.8.3); % derivada etiquetada estimativa.
                val fl = merged.fuelLitres.value
                val dpf2 = if (fl != null && st.dpf.fuelLevelLitres.value == null)
                    st.dpf.copy(
                        fuelLevelLitres = Reading(fl, Source.ECU_UDS,
                            Confidence.BAIXA, now),
                        fuelLevelPct = Reading(fl / FuelLevel.TANK_LITRES * 100.0,
                            Source.ESTIMATIVA, Confidence.BAIXA, now))
                else st.dpf
                st.copy(cluster = merged, dpf = dpf2)
            }
        }
        // Clone pode fingir OK a ATCRA/flow-control: se quadrante mudo,
        // segunda tentativa só ATSH714 sem filtro, para distinguir clone
        // de DID errado no log.
        if (candidates.none { it.module == "714" }) {
            try {
                command("ATSH714", 800); command("ATCRA", 800); command("ATFCSM0", 800)
                val raw = command("2222B8", 1200)
                ClusterOdometer.decode("714", 0x22B8, raw)?.let {
                    candidates += it
                    log("Odómetro 714 sem ATCRA candidato %.1f km".format(it.km))
                } ?: log("Odómetro 714 sem ATCRA também sem leitura")
            } catch (e: Exception) { log("Odómetro 714 retry falhou: ${e.message}") }
            finally { try { command("ATSH7DF", 800) } catch (_: Exception) {} }
        }
        // Fora da caixa (25/12), 1x/ligação, só log: gateway 710 e
        // ABS 713 (odómetro pode viver lá), DIDs vizinhos dos provados
        // no motor (100C autonomia; 100B/100F/1007/1009). Promoção só
        // com raw coerente repetível + quadrante; ecrã continua —.
        if (!extraModulesProbed) {
            extraModulesProbed = true
            val extra = mutableMapOf<Int, List<Int>>()
            probe("710", "77A", listOf(0xF187, 0x22B8, 0x2203, 0x108C),
                fcm = true, collect = extra, useSession = false, logOnly = true)
            probe("713", "77D", listOf(0xF187, 0x22B8, 0x2203, 0x108C),
                fcm = true, collect = extra, useSession = false, logOnly = true)
            // 3.0.8 auditoria, só-log: direção 712 e infotainment
            // 773; motor 100E/295A/295B/F4A6 (candidatos odómetro
            // rejeitados/ambíguos, nunca promovidos sem quadrante).
            probe("712", "77C", listOf(0xF187, 0x22B8, 0x2203, 0x108C),
                fcm = true, collect = extra, useSession = false, logOnly = true)
            probe("773", "7DD", listOf(0xF187, 0x22B8, 0x2203, 0x108C),
                fcm = true, collect = extra, useSession = false, logOnly = true)
            // 3.0.10 só-log: F42F = hipótese PID 2F (nível gasóleo)
            // encapsulado F4xx, como F4A6 para o odómetro.
            probe("7E0", "7E8", listOf(0x100B, 0x100F, 0x1007, 0x1009,
                0x100E, 0x295A, 0x295B, 0xF4A6, 0xF42F),
                fcm = false, collect = extra, logOnly = true)
            // 3.0.11 só-log: BCM 70E (odómetro?) 1x/ligação.
            probe(Probe311.BCM_MODULE.first, Probe311.BCM_MODULE.second,
                Probe311.BCM_LOG_ONLY, fcm = true, collect = extra,
                useSession = false, logOnly = true)
            log("Sondagem extra gateway/ABS/direção/infotainment/vizinhos respostas=" +
                extra.keys.joinToString(",") { "%04X".format(it) } +
                " (só log, sem promoção)")
        }
        val chosen = ClusterOdometer.choose(candidates, knownKm)
        if (chosen != null) {
            val kmText = chosen.km.toLong().toString()
            profile = profile.withField("odometerKm", IdField(
                kmText, manual = false, atMs = now, confidence = Confidence.MEDIA,
                sourceName = chosen.source))
            clusterPlausible = true
            log("Km reais odómetro: $kmText km via ${chosen.module} DID %04X " +
                "(conhecido $knownKm, tentativa $odoProbeAttempts)".format(chosen.did))
        } else {
            log("Odómetro sem km coerente (tentativa $odoProbeAttempts); " +
                "fallback estimado âncora+viagem, nova sondagem em 60s")
        }
        return profile
    }

    /** Sondagem TP2.0 só-leitura: abre canal, negoceia parâmetros e
     *  fecha. Nenhum serviço KWP de escrita/adaptação/apagar. Raw no
     *  log para decidir se blocos de medição valem a pena. Restaura
     *  sempre ATCAF1/ATH0/ATV0/ATSH7DF no fim. */
    private fun probeTp20(dest: Int) {
        try {
            command("ATCAF0", 800); command("ATV1", 800); command("ATH1", 800)
            command("ATAT0", 800); command("ATST96", 800)
            var channel: Tp20.Channel? = null
            for (variantB in listOf(false, true)) {
                command("ATSH200", 800)
                command("ATCRA" + "%03X".format(0x200 + dest), 800)
                val frame = Tp20.setupFrame(dest, variantB)
                val resp = command("$frame 1", 1200)
                log("TP2.0 dest=%02X setup%s %s -> %s".format(
                    dest, if (variantB) "B" else "A", frame, resp.take(80)))
                channel = Tp20.parseSetup(resp, dest)
                if (channel != null) break
            }
            val ch = channel
            if (ch == null) { log("TP2.0 dest=%02X sem resposta de canal".format(dest)); return }
            if (ch.negative) { log("TP2.0 dest=%02X canal recusado".format(dest)); return }
            log("TP2.0 dest=%02X canal aberto: ECU transmite %03X, tester %03X"
                .format(dest, ch.ecuTxId, ch.testerTxId))
            command("ATSH" + "%03X".format(ch.testerTxId), 800)
            command("ATCRA" + "%03X".format(ch.ecuTxId), 800)
            command("ATSTFF", 800)
            val params = command(Tp20.PARAMS + " 1", 1200)
            log("TP2.0 dest=%02X parâmetros -> %s (A1=%s)".format(
                dest, params.take(80), Tp20.parseParams(params)))
            val disc = command(Tp20.DISCONNECT + " 1", 800)
            log("TP2.0 dest=%02X disconnect -> %s".format(dest, disc.take(40)))
        } catch (e: Exception) {
            log("TP2.0 dest=%02X falhou: ${e.message}".format(dest))
        } finally {
            try {
                command("ATCAF1", 800); command("ATV0", 800)
                command("ATH0", 800); command("ATAT1", 800); command("ATST32", 800)
                command("ATCRA", 800)
                command("ATSH7DF", 800)
            } catch (_: Exception) {}
        }
    }

    /** Dorme em fatias, saindo cedo se a geração morrer/desligar. */
    private fun sleepWhileCurrent(gen: Int, totalMs: Long): Boolean {
        var left = totalMs
        while (left > 0) {
            if (!running || !isCurrent(gen) || manualDisconnect) return false
            val chunk = minOf(left, 250L)
            Thread.sleep(chunk)
            left -= chunk
        }
        return running && isCurrent(gen) && !manualDisconnect
    }

    /**
     * Polling da geração [gen] (0.8.1 P1): loop antigo após
     * desligar/religar rápido sai sem publicar, sem fechar o socket
     * novo e sem tratar erros. `running` é partilhado, por isso a
     * geração é verificada em cada volta e após operações longas
     * (quiet probe, identidade, quadrante, DPF). Com Relay ativo o
     * polling pausa: sem comandos ELM, sem amostras velhas como novas.
     */
    private fun pollLoop(gen: Int) {
        commandGen.set(gen)
        var cycle = 0
        var dpfPhase = 0
        var relayPauseLogged = false
        try {
            while (running && isCurrent(gen)) {
                try {
                    if (RelayServer.running) {
                        if (!relayPauseLogged) {
                            relayPauseLogged = true
                            log("Relay ativo: polling em pausa (sem comandos ELM)")
                        }
                        if (!sleepWhileCurrent(gen, 250)) break
                        continue
                    }
                    if (relayPauseLogged) {
                        relayPauseLogged = false
                        lastSampleMs = 0L // pausa não conta como dt da amostra
                        log("Relay parado: polling retomado")
                    }
                    cycle++
                    val now = System.currentTimeMillis()
                    // Motor desligado/ECU sem resposta: parar de martelar;
                    // sonda leve 010C a cada 20s, sem log.
                    if (quietEngineOff) {
                        if (!sleepWhileCurrent(gen, 20_000)) break
                        if (RelayServer.running) continue
                        val probe = withElmBatch(gen) {
                            ElmParser.mode01Values(command("010C", 1000, logResp = false))
                        }
                        if (!isCurrent(gen)) break
                        if (probe.isNotEmpty()) {
                            quietEngineOff = false; emptyCycles = 0
                            lastSampleMs = 0L
                            log("ECU voltou a responder; polling retomado")
                            val liveAt = System.currentTimeMillis()
                            updateState { LastSessionPolicy.cleared(it).copy(
                                conn = ConnState.LIGADO, message = "ECU ligada",
                                lastLiveAtMs = liveAt) }
                            if (serviceActiveGen != gen) {
                                serviceActiveGen = gen
                                appContext?.let { TripMonitorService.start(it) }
                            }
                        }
                        continue
                    }
                    if (identityRereadRequested) {
                        identityRereadRequested = false
                        try { withElmBatch(gen) { readVehicleIdentity(gen) } }
                        catch (e: Exception) {
                            if (isCurrent(gen)) log("Releitura identidade falhou: ${e.message}")
                        }
                        if (!isCurrent(gen)) break
                    }
                    if (clusterPending && cycle >= 2) {
                        clusterPending = false; lastClusterKmMs = now
                        try {
                            val updated = withElmBatch(gen) {
                                readClusterOdometer(store!!.vehicleProfile(), now, gen)
                            }
                            if (!isCurrent(gen)) break
                            store!!.saveVehicleProfile(updated)
                            updateState { it.copy(vehicle = updated) }
                        } catch (e: Exception) {
                            if (isCurrent(gen)) log("Quadrante diferido falhou: ${e.message}")
                        }
                    }
                    if (lastClusterKmMs > 0 &&
                        now - lastClusterKmMs >= (if (clusterPlausible) 300_000 else 60_000)) {
                        lastClusterKmMs = now
                        try {
                            val updated = withElmBatch(gen) {
                                readClusterOdometer(store!!.vehicleProfile(), now, gen)
                            }
                            if (!isCurrent(gen)) break
                            store!!.saveVehicleProfile(updated)
                            updateState { it.copy(vehicle = updated) }
                        } catch (e: Exception) {
                            if (isCurrent(gen)) log("Releitura km quadrante falhou: ${e.message}")
                        }
                    }
                    val values = withElmBatch(gen) { readMode01(cycle) }
                    if (!isCurrent(gen)) break
                    if (now - lastVoltageMs >= 60_000) {
                        lastVoltageMs = now
                        command("ATRV", 800).replace("V", "").trim().toDoubleOrNull()?.let { v ->
                            updateState { it.copy(voltage = Reading(v, Source.ESTIMATIVA, Confidence.MEDIA, now)) }
                        }
                    }
                    val dpfDue = now - lastDpfMs >= when {
                        state.dpf.regenActiveConfirmed || state.dpf.regenProbable -> PollBudget.DPF_REGEN_INTERVAL_MS
                        dpfMenuActive -> PollBudget.DPF_MENU_INTERVAL_MS
                        else -> PollBudget.DPF_INTERVAL_MS
                    }
                    // Nanolize: rpm/vel/MAF publicados JÁ, sem esperar lote DPF.
                    applySample(values, state.dpf, state.dtcs, gen = gen)
                    if (!isCurrent(gen)) break
                    var dtcs = state.dtcs
                    if (dpfDue) {
                        lastDpfMs = now
                        val dpf = withElmBatch(gen) { readDpf(dpfPhase++) }
                        if (!isCurrent(gen)) break
                        applySample(emptyMap(), dpf, dtcs, publishOnly = true, gen = gen)
                    }
                    if (now - lastDtcMs >= 1_200_000 || lastDtcMs == 0L) {
                        lastDtcMs = now
                        // 03 guardados + 07 pendentes + 0A permanentes,
                        // só leitura (nunca 04/apagar).
                        val (a, b, c) = withElmBatch(gen) {
                            Triple(ElmParser.dtcs(command("03"), 0x03),
                                ElmParser.dtcs(command("07"), 0x07),
                                ElmParser.dtcs(command("0A"), 0x0A))
                        }
                        if (!isCurrent(gen)) break
                        dtcs = if (a == null && b == null && c == null) null
                            else ((a ?: emptyList()) + (b ?: emptyList()) +
                                (c ?: emptyList())).distinct()
                        if (dtcs != state.dtcs) updateState { it.copy(dtcs = dtcs) }
                    }
                    if (emptyCycles >= 6 && !quietEngineOff) {
                        quietEngineOff = true
                        // Última sessão gravada antes de fechar/sincronizar;
                        // SEM_RESPOSTA não restaura última sessão por cima.
                        saveLastSession()
                        val handled = finishTrip()
                        stopGps(); expireAll(gen, saveSnapshot = false)
                        if (!handled) syncCloudSoon()
                        updateState { LastSessionPolicy.cleared(it).copy(
                            conn = ConnState.SEM_RESPOSTA, tripActive = false,
                            message = "Motor desligado / ECU sem resposta — polling parado. " +
                                "Arranca o motor ou toca no botão ECU para desligar.") }
                        log("ECU sem resposta sustentada: polling parado, sonda leve 20s")
                    }
                    val elapsed = System.currentTimeMillis() - now
                    if (!sleepWhileCurrent(gen, maxOf(PollBudget.CYCLE_SLEEP_MS,
                            PollBudget.FAST_PERIOD_MS - elapsed))) break
                } catch (e: Exception) {
                    // Erro de geração morta/manual: sair calado, sem
                    // publicar, sem fechar socket novo, sem reconectar.
                    if (!PollGeneration.shouldHandleError(
                            gen, connGeneration.get(), manualDisconnect)) break
                    log("Erro leitura: ${e.message}")
                    running = false
                    saveLastSession()
                    expireAll(gen, saveSnapshot = false)
                    closeSocket(gen)
                    serviceActiveGen = 0
                    updateState { LastSessionPolicy.cleared(it).copy(
                        conn = ConnState.OCUPADO_OU_INACESSIVEL, tripActive = tripGate.isAccepting(),
                        message = "Ligação perdida (sem som de interrupção: não é motor desligado confirmado)") }
                    syncCloudSoon()
                    appContext?.let { TripMonitorService.stop(it); maybeReconnect(it, gen) }
                    break
                }
            }
        } finally {
            commandGen.remove()
        }
    }

    /**
     * Expira leituras sem restaurar última sessão por cima (SEM_RESPOSTA
     * mantém ecrã expirado etiquetado pelo estado, não dados velhos
     * como atuais). Snapshot gravado antes, salvo se quem chama já o
     * gravou antes de sincronizar.
     */
    private fun expireAll(gen: Int, saveSnapshot: Boolean = true) {
        if (!isCurrent(gen)) return
        if (saveSnapshot) saveLastSession()
        val now = System.currentTimeMillis()
        updateState { LastSessionPolicy.cleared(it).copy(
            rpm = state.rpm.orExpired(now, 0), speedKmh = state.speedKmh.orExpired(now, 0),
            coolantC = state.coolantC.orExpired(now, 0), mafGs = state.mafGs.orExpired(now, 0),
            voltage = state.voltage.orExpired(now, 0), fuelRateLh = state.fuelRateLh.orExpired(now, 0),
            dpf = state.dpf.expired(now, 0), phase = RegenPhase.DESCONHECIDO,
            sensorValues = emptyMap(),
            stoppedRegenerating = false,
            tripActive = tripGate.isAccepting(),
        ) }
    }

    private fun readMode01(cycle: Int): Map<Int, Double> {
        // 0.8.9: PID63 referência binário Nm, 1x/ligação, só log.
        if (!torqueRefProbed) { torqueRefProbed = true
            val r63 = command("0163", 800)
            log("Binário PID63 ref raw resp=${r63.take(60)} Nm=${ElmParser.mode01Values(r63)[0x63]} (DFLA nominal 340)") }
        val supported = state.supportedPids
        fun wanted(pids: List<Int>) =
            pidBlacklist.filter(pids.filter { supported.isEmpty() || it in supported })
        val fast = wanted(buildList { addAll(listOf(0x0C, 0x0D, 0x10, 0x5E)); if (cycle % 8 == 0) { add(0x05); add(0x34) } })
        val medium = wanted(buildList { if (cycle % 12 == 0) { add(0x78); add(0x85) } })
        // Sensores escolhidos pelo utilizador tentam-se mesmo fora do bitmap
        // (binário PID 62 não declarado mas já respondeu; filtro apagava-o).
        val extra = if (diagMenuActive) pidBlacklist.filter(
            (diagSensorIds.mapNotNull { SensorCatalog.byId(it)?.mode01Pid } +
                if ("ambiente" in diagSensorIds) listOf(0x0F) else emptyList())
                .distinct()) else emptyList()
        // Extra fora do bitmap (PID62/46) NÃO entra no multi-PID: um
        // PID não suportado pode envenenar a resposta conjunta e a
        // blacklist apagava o sensor (council 0.8.5). Individual só.
        val extraUnsupported = extra.filter { supported.isNotEmpty() && it !in supported }
        val all = (fast + medium + extra.filter { it !in extraUnsupported }).distinct()
        if (all.isEmpty() && extraUnsupported.isEmpty()) return emptyMap()
        if (!multiPidWorks && cycle - multiPidFailCycle >= 50) multiPidWorks = true
        if (multiPidWorks && all.size > 1) {
            val out = mutableMapOf<Int, Double>()
            all.chunked(6).forEach { chunk ->
                val cmd = "01" + chunk.joinToString("") { "%02X".format(it) } + "1"
                val resp = command(cmd); out.putAll(ElmParser.mode01Values(resp))
                ElmParser.mode01SensorValues(resp).takeIf { it.isNotEmpty() }?.let { lastMode01Sub = lastMode01Sub + it; lastMode01SubAtMs = System.currentTimeMillis() }
            }
            if (out.isNotEmpty()) {
                // Multi-PID parcial: em falta individualmente; blacklist
                // só conta o resultado FINAL (antes contava miss mesmo
                // quando o individual a seguir respondia).
                all.filter { it !in out && pidBlacklist.missCount(it) < 2 }.forEach { pid ->
                    val resp = command("01" + "%02X".format(pid), 800)
                    if (resp.uppercase().contains("NO DATA")) pidBlacklist.noteNoData(pid)
                    out.putAll(ElmParser.mode01Values(resp))
                    ElmParser.mode01SensorValues(resp).takeIf { it.isNotEmpty() }?.let { lastMode01Sub = lastMode01Sub + it; lastMode01SubAtMs = System.currentTimeMillis() }
                }
                pidBlacklist.note(all, out.keys)
                extraUnsupported.filter { !pidBlacklist.blocked(it) }.forEach { pid ->
                    val resp = command("01" + "%02X".format(pid), 800)
                    if (resp.uppercase().contains("NO DATA")) {
                        pidBlacklist.noteNoData(pid)
                        log("PID %02X NO DATA: blacklist nesta sessão (não repetir)".format(pid))
                    }
                    out.putAll(ElmParser.mode01Values(resp))
                    ElmParser.mode01SensorValues(resp).takeIf { it.isNotEmpty() }?.let { lastMode01Sub = lastMode01Sub + it; lastMode01SubAtMs = System.currentTimeMillis() } }
                return out
            }
            multiPidWorks = false; multiPidFailCycle = cycle
            log("Multi-PID sem resposta; pedidos individuais")
        }
        val out = mutableMapOf<Int, Double>()
        (all + extraUnsupported).forEach { pid ->
            val resp = command("01" + "%02X".format(pid), 800)
            out.putAll(ElmParser.mode01Values(resp))
            ElmParser.mode01SensorValues(resp).takeIf { it.isNotEmpty() }?.let { lastMode01Sub = lastMode01Sub + it; lastMode01SubAtMs = System.currentTimeMillis() } }
        return out
    }

    private fun readDpf(phase: Int = 0): DpfState {
        if (!ProfileSelector.select(state.vehicle).useVagDpfDids) return DpfState()
        command("ATSH7E0", 800); command("ATCRA7E8", 800)
        // Relay real 16/12: sem sessão 14F5/1153/100E/1A6C = NO DATA;
        // com 1003 respondem. Abrir sessão antes de cada lote UDS motor.
        val sess = command("1003", 1500)
        var sessionTried = sess.uppercase().replace(" ", "").contains("5003")
        if (!sessionTried) log("Sessão 1003 sem confirmação: ${sess.take(60)}; lote UDS continua")
        command("3E00", 800)
        var lastKeepaliveMs = System.currentTimeMillis()
        fun did(d: Int, sizes: Set<Int>, probe: Boolean = false): Long? {
            if (probe && didBlacklist.blocked(d)) return null
            // Watchdog S3 ~5 s: lote longo (lento/sensores) mantém sessão
            // com TesterPresent antes de expirar (notas 16/12).
            if (System.currentTimeMillis() - lastKeepaliveMs >= PollBudget.SESSION_KEEPALIVE_MS) {
                command("3E00", 800); lastKeepaliveMs = System.currentTimeMillis()
            }
            val timeout = if (probe) PollBudget.PROBE_TIMEOUT_MS
                else PollBudget.ESSENTIAL_TIMEOUT_MS
            var raw = command("22" + "%04X".format(d), timeout)
            lastKeepaliveMs = System.currentTimeMillis() // qualquer pedido reinicia S3
            var v = ElmParser.udsValue(raw, d, sizes)
            val nrc = ElmParser.negativeNrc(raw)
            if (v == null && nrc != null) {
                log("DID %04X recusado NRC %02X raw=%s".format(d, nrc, raw.take(80)))
                // Só se a recusa for de sessão/condições: sessão estendida
                // 10 03 + TesterPresent, uma vez, e repetir a leitura.
                // No DFLA real 114F/1156 responderam sem sessão (14/12).
                if (nrc in setOf(0x22, 0x31, 0x33, 0x7E, 0x7F)) { // sessão pode ter caído a meio
                    sessionTried = true
                    val sess2 = command("1003", 1500)
                    log("Sessão estendida 1003 -> ${sess2.take(60)}")
                    command("3E00", 800)
                    raw = command("22" + "%04X".format(d), timeout)
                    v = ElmParser.udsValue(raw, d, sizes)
                    log("DID %04X após sessão: valor=$v NRC=${ElmParser.negativeNrc(raw)}".format(d))
                }
            }
            if (probe) didBlacklist.note(d, v, ElmParser.negativeNrc(raw))
            return v
        }
        // Rápido: fuligem, distância desde última, pós-injeção (deteção regeneração).
        // Lote partido em 2 metades alternadas (pós-injeção sempre, p/
        // deteção regeneração): metade do bloqueio do rpm por lote.
        val even = phase % 2 == 0
        val sootRaw = if (even) did(DpfDids.SOOT_CALC, setOf(2)) else null
        val distRaw = if (even) null else did(DpfDids.DIST_SINCE_REGEN, setOf(3, 4))
        val post2 = did(DpfDids.POST_INJ_2, setOf(1, 2, 4))
        val post3 = if (even) null else did(DpfDids.POST_INJ_3, setOf(1, 2, 4))
        // Menu DPF ativo: pressão/temperatura/cinzas em cada leitura.
        // Fora dele: só no ritmo lento (5 min), para o menu abrir com valores.
        val slowDue = System.currentTimeMillis() - lastDpfSlowMs >= 300_000
        // Orçamento: contínuo só fuligem/distância/pós-injeção.
        // Pressão/temp/cinzas: menu DPF (abrir força leitura) ou lento 5min
        // (1ª leitura após ligar é lenta, logo cinzas vêm logo).
        var pressRaw: Long? = null; var ashRaw: Long? = null
        var ashLimitRaw: Long? = null; var adblueLitresRaw: Long? = null
        var adblueRangeRaw: Long? = null
        var fuelPctRaw: Long? = null; var fuelLitresRaw: Double? = null
        var fuelPctChoice: Double? = null
        var fuelPctEstimated = false; var fuelLitresEstimated = false
        var fuelRangeKmChoice: Double? = null
        var ashMassRaw: Long? = null; var ashLimit1793Raw: Long? = null
        // Temperatura sempre: evidência combinada de regeneração provável
        // caso pós-injeção não seja o sinal certo neste DFLA.
        val tempRaw = if (even) did(DpfDids.TEMP_IN, setOf(2)) else null
        adblueLitresRaw = if (even) null else did(0x1A6C, setOf(2, 4))
        // 3.0.11 adotados: caudal 111A principal em todas as fases
        // (validado em carga 26/12); binário 1047 candidato forte nas
        // fases ímpares. probe=true: NO DATA/NRC entra na blacklist
        // da sessão e não atrasa os provados.
        val fuel111ARaw = did(0x111A, setOf(2), probe = true)
        val torque1047Raw = if (even) null else did(0x1047, setOf(2), probe = true)
        val fuelStale = state.dpf.fuelLevelPct.value == null ||
            !state.dpf.fuelLevelPct.fresh(System.currentTimeMillis(), 120_000)
        if ((even || slowDue) && (dpfMenuActive || diagMenuActive || slowDue || fuelStale)) {
            // 3.0.5: rodar pressão/cinzas por fase — menos DIDs por lote.
            if (even) pressRaw = did(DpfDids.DIFF_PRESSURE, setOf(2))
            if (!even || slowDue) ashRaw = did(DpfDids.ASH, setOf(2))
            // OBDb Sharan: limite cinzas 406B /128; AdBlue tanque
            // 1A6C u16/500 L, autonomia 29B1 u32/20 km. Raw no log.
            if (slowDue) { // 406B/29B1 dão timeout: só ritmo lento
                ashLimitRaw = did(0x406B, setOf(2), probe = true)
                adblueRangeRaw = did(0x29B1, setOf(2, 3, 4), probe = true)
            }
            // Candidatos Rafael 14/12 23:32: 395A L*0,01, 395B %*0,4,
            // 395C sensor mm*0,1, 395D autonomia km. Sessão só fallback
            // NRC (did() já trata). Raw sempre no log.
            // 395A-D inválidos no DFLA (Relay 16/12: NRC/NO DATA): não sondar.
            // 0.8.10 evidência 20/12: 100C raw/10 = autonomia km
            // PROVADA (7100=710km quadrante), NÃO nível. Nível sem DID
            // (1008/2206/24FC/14B4 NRC31): mostrar —, parar sondagem.
            fuelRangeKmChoice = did(0x100C, setOf(2), probe = true)
                ?.let { pt.sharancare.clean.domain.Probe0810.fuelRangeKm(it) }
                ?.takeIf { it in 0.0..2000.0 }
            log("Gasóleo autonomia100C km=$fuelRangeKmChoice nível=— sem DID provado")
            log("AdBlue/cinzas raw tanque1A6C=$adblueLitresRaw " +
                "autonomia29B1=$adblueRangeRaw limite406B=$ashLimitRaw cinzas1153=$ashRaw")
        }
        // Sensores UDS selecionados (Diagnóstico): máx. 2 sensores por
        // ciclo, mas cada sensor tenta os candidatos TODOS na primeira
        // passagem até um responder plausível (0.8.5: um candidato por
        // ciclo + round-robin fazia óleo/binário nunca chegarem ao DID
        // certo). Depois fixa no DID que funciona; 3 falhas seguidas
        // libertam para re-tentar candidatos. binario % sem PID62 lê
        // Nm internamente sem gastar cartão; ambiente lê 1000 motor.
        if (diagMenuActive && !even) {
            val wantedIds = diagSensorIds.toMutableList()
            if ("binario" in wantedIds && "binario_nm" !in wantedIds)
                wantedIds += "binario_nm"
            val udsSensors = wantedIds.mapNotNull { SensorCatalog.byId(it) }
                .filter { (it.udsDid != null || SensorCandidates.forSensor(it.id) != null) &&
                    it.id !in setOf("fuligem", "pressao_dif", "km_regen", "cinzas") }
            if (udsSensors.isNotEmpty()) {
                val nowS = System.currentTimeMillis()
                repeat(minOf(2, udsSensors.size)) {
                    val def = udsSensors[sensorRoundRobin % udsSensors.size]
                    sensorRoundRobin++
                    val cands = SensorCandidates.forSensor(def.id)
                    val ordered = when {
                        cands == null -> listOf(null)
                        sensorWorkingDid[def.id] != null ->
                            cands.filter { it.did == sensorWorkingDid[def.id] } +
                                cands.filter { it.did != sensorWorkingDid[def.id] }
                        else -> cands
                    }
                    var got: Double? = null
                    for (cand in ordered) {
                        val didId = cand?.did ?: def.udsDid ?: continue
                        if ((sensorDidMisses[didId] ?: 0) >= 6 &&
                            sensorWorkingDid[def.id] != didId) continue
                        // did() devolve só raw; tamanho real p/ decode
                        // (20A1 1 vs 2 bytes) via udsDataBytes no log.
                        val raw = did(didId, cand?.sizes
                            ?: SensorDecode.bytesFor(def.id), probe = true)
                        val size = when {
                            raw == null -> 0
                            raw > 0xFFFFFF -> 4; raw > 0xFFFF -> 3
                            raw > 0xFF -> 2; else -> 1 }
                        val value = raw?.let {
                            cand?.decode?.invoke(it, size.coerceAtLeast(
                                cand.sizes.min()))
                                ?: SensorDecode.decode(def.id, it) }
                        log("Sensor ${def.id} DID %04X raw=$raw valor=$value"
                            .format(didId))
                        if (value != null) {
                            got = value
                            sensorDidMisses.remove(didId)
                            if (cand != null) sensorWorkingDid[def.id] = didId
                            break
                        } else {
                            sensorDidMisses[didId] =
                                (sensorDidMisses[didId] ?: 0) + 1
                            if (sensorWorkingDid[def.id] == didId &&
                                (sensorDidMisses[didId] ?: 0) >= 3) {
                                sensorWorkingDid.remove(def.id)
                                log("Sensor ${def.id} DID %04X deixou de responder; re-tentar candidatos"
                                    .format(didId))
                            }
                            // DID fixo que falhou 1-2x: não rodar já,
                            // pode ser timeout transitório.
                            if (sensorWorkingDid[def.id] == didId) break
                        }
                    }
                    if (got != null) {
                        val v = got
                        updateState { st -> st.copy(sensorValues =
                            st.sensorValues + (def.id to Reading(v,
                                Source.ECU_UDS, Confidence.MEDIA, nowS))) }
                    }
                }
            }
        }
        // Variáveis alternativas estado/duração (1AD4/1AD3/1AC0): só log
        // de auditoria, nunca decidem estado sem semântica validada.
        if (slowDue) {
            val altState = did(DpfDids.LOG_STATE, setOf(1, 2, 4), probe = true)
            val altState2 = did(DpfDids.LOG_STATE_ALT, setOf(1, 2, 4), probe = true)
            val altDur = did(DpfDids.LOG_DURATION, setOf(2, 4), probe = true)
            if (altState != null || altState2 != null || altDur != null)
                log("DPF alt raw 1AD4=$altState 1AD3=$altState2 1AC0=$altDur posInj2=$post2 posInj3=$post3")
        }
        if (slowDue) {
            command("3E00", 800) // keepalive: lote lento é longo
            lastDpfSlowMs = System.currentTimeMillis()
            val slowAll = listOf<Pair<String, () -> Long?>>(
                "fuligemMedida114E" to { did(DpfDids.SOOT_MEAS, setOf(2), probe = true) },
                "tempoDesde115E" to { did(DpfDids.TIME_SINCE_REGEN, setOf(3, 4), probe = true) },
                "cinzas1153" to { ashRaw },
                "pressaoDif14F5" to { pressRaw },
                "tempEntrada11B2" to { tempRaw },
                "tempSaida10F9" to { did(DpfDids.TEMP_OUT, setOf(2), probe = true) },
                "tempSuperficie1044" to { did(0x1044, setOf(2), probe = true) },
                "cinzas178C" to { did(0x178C, setOf(2), probe = true) },
                
                "cinzasLimite1ABF" to { did(0x1ABF, setOf(2), probe = true) },
                
                "cinzasLimite1793" to { did(0x1793, setOf(2), probe = true) },
                "cinzasResiduo208A" to { did(0x208A, setOf(4), probe = true) },
                "adblueTanque1A6C" to { adblueLitresRaw },
                "adblueAutonomia29B1" to { adblueRangeRaw },
                "injecao1139" to { did(0x1139, setOf(2), probe = true) }, "oleo11BE" to { did(0x11BE, setOf(2), probe = true) }, "regenDur1347" to { did(0x1347, setOf(2,4), probe = true) }, "regen115C" to { did(0x115C, setOf(1,2), probe = true) },
                "consumo113F" to { did(0x113F, setOf(2), probe = true) }, "caudal10A0" to { did(0x10A0, setOf(2), probe = true) },
                "combDesdeRegen115A" to { did(0x115A, setOf(2), probe = true) },
                // 3.0.11 só-log fatiado: vizinhos provados + F4xx
                // (volume/autonomia AdBlue/cruzar caudal-binário).
            ) + Probe311.ENGINE_LOG_ONLY.map { d ->
                "probe311_%04X".format(d) to { did(d, setOf(1, 2, 4), probe = true) } }
            // 3.0.5: fatia de 5 DIDs por lote; resto nos lotes seguintes.
            val slice = slowAll.drop(slowSliceIndex).take(PollBudget.SLOW_SLICE_DIDS)
            val slow = slice.map { it.first to it.second() }
            slowSliceIndex += slice.size
            if (slowSliceIndex >= slowAll.size) { slowSliceIndex = 0 } else { lastDpfSlowMs = 0L }
            log("DPF lento raw " + slow.joinToString(" ") { "${it.first}=${it.second}" })
            fuel111ARaw?.let { log("Caudal111A raw=$it L/h=${it/100.0} (principal, validado carga 26/12)") }
            // 0.8.9 sondagem raw decodificada só log (sem ecrã).
            val m089 = slow.toMap()
            ashMassRaw = m089["cinzas178C"]; ashLimit1793Raw = m089["cinzasLimite1793"]
            m089["cinzas178C"]?.let { log("Sondagem089 cinzas178C prioritário raw=$it /10vs/100=${pt.sharancare.clean.domain.Probe089.ash178c(it)} 1153=$ashRaw (escala não promovida)") }
            m089["tempSuperficie1044"]?.let { log("Sondagem089 EGT superfície1044 raw=$it C=${pt.sharancare.clean.domain.Probe089.egtCold(it)} entrada11B2=$tempRaw saída10F9=${m089["tempSaida10F9"]}") }
            m089["tempoDesde115E"]?.let { log("Sondagem089 tempo115E raw=$it bytesCD/60=${pt.sharancare.clean.domain.Probe089.timeSinceRegenMin(it)} min") }
            pressRaw?.let { log("Sondagem089 dif14F5 raw=$it kPa=${DpfDids.diffPressureKpa(it)} alvo real 1,9") }
            if (!probe089Done) { probe089Done = true
                val egt = pt.sharancare.clean.domain.Probe089.EGT_COLD.map { d ->
                    "%04X=%s".format(d, did(d, setOf(2), probe = true)?.let { r ->
                        "$r/${"%.1f".format(pt.sharancare.clean.domain.Probe089.egtCold(r))}C" }) }
                log("Sondagem089 EGT frio 1x/ligação raw/C: " + egt.joinToString(" ")) }
        }
        // Regresso seguro: 1001 pode dar NO DATA (Relay 16/12); tolerar.
        if (sessionTried) command("1001", 800)
        command("ATCRA", 800); command("ATSH7DF", 800)
        // PID DEF 018B nível 0 falso no DFLA (Relay 16/12): não sondar.
        val now = System.currentTimeMillis()
        val prev = state.dpf.expired(now)
        val kmSince = distRaw?.let { DpfDids.kmSince(it) }
        if (post2 != null || post3 != null) lastPostInjReadMs = now
        val (confirmed, probablePostInj) = evidence.update(now, listOf(post2, post3), kmSince)
        val exhaustRawC = tempRaw?.let { DpfDids.exhaustTempC(it) }
        val exhaustC = Plausibility.exhaustTempC(exhaustRawC)
        if (exhaustRawC != null && exhaustC == null)
            log("Temperatura escape implausível: raw11B2=$tempRaw -> $exhaustRawC °C; sem leitura")
        // Fase ímpar sem temperatura não reseta (P2): só leitura fria
        // ou ausência >60 s desde a última quente.
        val hotReads = hotExhaust.update(exhaustC, now)
        val probable = probablePostInj || (!confirmed && RegenCombined.probableByExhaust(
            exhaustC, sootRaw?.let { DpfDids.sootGrams(it) }, hotReads))
        if (sootRaw != null || distRaw != null || ashRaw != null || post2 != null || post3 != null)
            log("DPF raw fuligem=$sootRaw distM=$distRaw cinzas1153=$ashRaw pressao14F5=$pressRaw temp11B2=$tempRaw posInj2=$post2 posInj3=$post3 confirmado=$confirmed provável=$probable")
        val adChoice = AdBlueCandidates.choose(
            adblueLitresRaw?.let { it / 500.0 }, adblueRangeRaw?.let { it / 20.0 },
            null, null, null, null, null,
            store?.settings()?.adblueTankLitres ?: 17.0)
        if (adChoice.source.isNotEmpty())
            log("AdBlue escolha fonte=${adChoice.source} L=${adChoice.litres} " +
                "%=${adChoice.levelPct} km=${adChoice.rangeKm}")
        fun reading(v: Double?, prevR: Reading): Reading =
            v?.let { Reading(it, Source.ECU_UDS, Confidence.BAIXA, now) } ?: prevR
        // Duração calculada pela app desde a deteção; 0 se pós-injeção lida a zero.
        val duration = evidence.durationMin(now)
            ?: if (post2 != null || post3 != null) 0.0 else null
        return DpfState(
            sootGrams = reading(sootRaw?.let { DpfDids.sootGrams(it) }, prev.sootGrams),
            regenDurationMin = duration?.let { Reading(it, Source.ESTIMATIVA, Confidence.MEDIA, now) }
                ?: prev.regenDurationMin,
            kmSinceRegen = reading(kmSince, prev.kmSinceRegen),
            diffPressureKpa = if (pressRaw == null) prev.diffPressureKpa else
                Plausibility.diffPressureKpa(DpfDids.diffPressureKpa(pressRaw),
                    state.mafGs.takeIf { it.fresh(now, PollBudget.FAST_EXPIRY_MS) }?.value)
                    ?.let { Reading(it, Source.ECU_UDS, Confidence.BAIXA, now) }
                    ?: Reading.NONE.also {
                        log("Pressão dif implausível p/ caudal: raw14F5=$pressRaw maf=${state.mafGs.value}; sem leitura") },
            exhaustTempC = reading(exhaustC, prev.exhaustTempC),
            ashLitres = reading(ashRaw?.let { DpfDids.ashLitres(it) }, prev.ashLitres),
            ashGrams = reading(ashMassRaw?.let { pt.sharancare.clean.domain.Probe0810.ashMassG(it) }?.takeIf { it in 0.0..200.0 }, prev.ashGrams),
            ashLimitGrams = reading(
                (ashLimit1793Raw?.let { pt.sharancare.clean.domain.Probe0810.ashLimitG(it) }
                    ?: ashLimitRaw?.let { it / 128.0 })?.takeIf { it in 40.0..200.0 },
                prev.ashLimitGrams),
            adblueRangeKm = reading(adChoice.rangeKm, prev.adblueRangeKm),
            adblueLevelPct = reading(adChoice.levelPct, prev.adblueLevelPct),
            adblueLitres = adChoice.litres?.let { Reading(it,
                if (adChoice.litresEstimated) Source.ESTIMATIVA else Source.ECU_UDS,
                Confidence.BAIXA, now) } ?: prev.adblueLitres,
            fuelLevelPct = fuelPctChoice?.let { Reading(it,
                if (fuelPctEstimated) Source.ESTIMATIVA else Source.ECU_UDS,
                Confidence.BAIXA, now) } ?: prev.fuelLevelPct,
            fuelLevelLitres = fuelLitresRaw?.let { Reading(it,
                if (fuelLitresEstimated) Source.ESTIMATIVA else Source.ECU_UDS,
                Confidence.BAIXA, now) } ?: prev.fuelLevelLitres,
            fuelRangeKm = fuelRangeKmChoice?.let { Reading(it, Source.ECU_UDS, Confidence.ALTA, now) } ?: prev.fuelRangeKm,
            fuelRate111A = reading(fuel111ARaw?.let { FuelFlow111A.litresPerHour(it) },
                prev.fuelRate111A),
            torqueNm = reading(torque1047Raw?.let { Torque1047.nm(it) }, prev.torqueNm),
            regenActiveConfirmed = confirmed,
            regenProbable = probable,
        )
    }

    private fun calibration(): Double {
        val now = System.currentTimeMillis()
        if (now - calibrationAtMs < 60_000) return cachedCalibration
        val st = store ?: return 1.0
        calibrationAtMs = now
        cachedCalibration = Consumption.calibration(
            st.fuelEntries().map { Triple(it.tsMs, it.litres, it.odometerKm) },
            st.trips(),
        )?.factor ?: 1.0
        return cachedCalibration
    }

    /** Snapshot GPS efetivo = base restaurada do rascunho + acumulador
     *  desta sessão (sem coordenadas, só distância/bandas/fixes). */
    private fun gpsSnapshotEffective(): GpsAccumulator.Snapshot =
        synchronized(tripLock) {
            val a = gpsAccumulator.snapshot()
            GpsAccumulator.Snapshot(
                distanceKm = a.distanceKm + restoredGpsDistanceKm,
                urbanKm = a.urbanKm + restoredGpsUrbanKm,
                roadKm = a.roadKm + restoredGpsRoadKm,
                motorwayKm = a.motorwayKm + restoredGpsMotorwayKm,
                fixes = a.fixes + restoredGpsFixes,
                lastFixMs = a.lastFixMs, hasLastFix = a.hasLastFix)
        }

    private fun applySample(v: Map<Int, Double>, dpfIn: DpfState, dtcs: List<String>?,
                            publishOnly: Boolean = false, gen: Int = connGeneration.get()) {
        if (!isCurrent(gen) || manualCloseGate.isClosing()) return
        // Amostra de geração morta/fecho em curso não publica nem
        // acumula; verificações repetidas nos efeitos laterais abaixo
        // (serviço/viagem/GPS/série) fecham a corrida amostra-em-voo.
        val now = System.currentTimeMillis()
        val dtSec = if (publishOnly) 0.0 else if (lastSampleMs == 0L) 1.0
            else ((now - lastSampleMs) / 1000.0).coerceIn(0.02, 12.0)
        if (!publishOnly) lastSampleMs = now
        val ecuResponding = publishOnly || v.isNotEmpty()
        // Resposta real: Mode01 não vazio, ou lote DPF com leitura fresca.
        val dpfLive = publishOnly && listOf(dpfIn.sootGrams, dpfIn.kmSinceRegen,
            dpfIn.exhaustTempC, dpfIn.adblueLitres)
            .any { it.fresh(now, 15_000) }
        val liveResponse = v.isNotEmpty() || dpfLive
        if (liveResponse) emptyCycles = 0
        else if (!publishOnly) emptyCycles += 1
        // Serviço foreground só com sessão ECU realmente ativa: 1.ª
        // resposta Mode01 não vazia desta ligação (não socket/init).
        if (!publishOnly && v.isNotEmpty() && serviceActiveGen != gen &&
            isCurrent(gen) && !manualCloseGate.isClosing()) {
            serviceActiveGen = gen
            appContext?.let { TripMonitorService.start(it) }
        }

        fun r(pid: Int, prev: Reading): Reading =
            v[pid]?.let { Reading(it, Source.ECU, Confidence.ALTA, now) }
                ?: prev.orExpired(now, PollBudget.FAST_EXPIRY_MS)
        val rpm = r(0x0C, state.rpm); val speed = r(0x0D, state.speedKmh)
        val coolant = v[0x05]?.takeIf { it in -40.0..130.0 }?.let { Reading(it, Source.ECU, Confidence.ALTA, now) }
            ?: state.coolantC.orExpired(now, PollBudget.COOLANT_EXPIRY_MS)
        val maf = r(0x10, state.mafGs)
        val settings = store?.settings()
        val cal = calibration()
        val rate5E = v[0x5E]?.takeIf { it in 0.01..60.0 }
        // 3.0.11: 111A fresco (lote DPF) é o caudal principal medido.
        val rate111A = dpfIn.fuelRate111A.takeIf {
            it.fresh(now, PollBudget.DPF_EXPIRY_MS) }?.value
            ?: state.dpf.fuelRate111A.takeIf {
                it.fresh(now, PollBudget.DPF_EXPIRY_MS) }?.value
        val measuredRate = rate111A ?: rate5E
        // Suavização outliers MAF (mediana 3) p/ ecrã E integração.
        val mafRate = if (!publishOnly && rate111A == null && rate5E == null &&
            maf.fresh(now, PollBudget.FAST_EXPIRY_MS) && (rpm.value ?: 0.0) > 300 &&
            (maf.value ?: 0.0) in 0.1..200.0)
            mafSmoother.smooth(Consumption.litresPerHourFromMafLambda(
                maf.value!!, v[0x34])
                ?: Consumption.litresPerHourFromMaf(maf.value!!, rpm.value ?: 0.0)) else null
        val (chosenRate, chosenMeasured) = FuelFlow111A.choose(
            rate111A, rate5E, mafRate?.let { it * cal })
        val fuelRate = when {
            chosenRate != null && chosenMeasured ->
                Reading(chosenRate, Source.ECU_UDS, Confidence.ALTA, now)
            chosenRate != null ->
                Reading(chosenRate, Source.ESTIMATIVA, Confidence.MEDIA, now)
            else -> state.fuelRateLh.orExpired(now, PollBudget.FAST_EXPIRY_MS)
        }

        val engineOn = rpm.fresh(now, PollBudget.FAST_EXPIRY_MS) && (rpm.value ?: 0.0) > 300
        if (engineOn && !publishOnly && isCurrent(gen) &&
            !manualCloseGate.isClosing()) {
            lastEngineOnMs = now
            synchronized(tripLock) {
                startTripIfNeeded(now)
                if (tripGate.isAccepting()) {
                    engineOnSec += dtSec
                    val spd = if (speed.fresh(now, PollBudget.FAST_EXPIRY_MS)) speed.value ?: 0.0 else 0.0
                    val dKm = spd * dtSec / 3600.0
                    tripDistKm += dKm
                    // Litros brutos; parte medida 111A/5E separada p/
                    // calibração MAF não a escalar (3.0.11).
                    val rawRate = measuredRate ?: mafRate ?: 0.0
                    tripLitresRaw += rawRate * dtSec / 3600.0
                    if (measuredRate != null)
                        tripLitresMeasuredRaw += rawRate * dtSec / 3600.0
                    maxSpeed = max(maxSpeed, spd)
                    when { spd < 35 -> urbanKm += dKm; spd < 85 -> roadKm += dKm; else -> motorwayKm += dKm }
                    val stopped = spd < 2
                    if (stopped && !wasStopped) stops++
                    wasStopped = stopped
                }
            }
            if (gpsListener == null) startGps()
            else if (now - gpsAccumulator.snapshot().lastFixMs > 90_000 &&
                    state.gpsState == GpsState.ATIVO)
                updateState { it.copy(gpsState = GpsState.SEM_SINAL) }
            if (now - lastDraftSaveMs > 10_000) { lastDraftSaveMs = now; saveDraft() }
        }

        var dpf = dpfIn.expired(now)
        // AdBlue % direto PID 85 (Car Scanner Amarok EA288 17/12:
        // 66,27%) manda sobre % derivada litros/17 (69,5% mesma noite).
        lastMode01Sub["adblue_nivel"]?.takeIf { it in 0.0..110.0 && now - lastMode01SubAtMs <= PollBudget.SENSOR_EXPIRY_MS }?.let {
            dpf = dpf.copy(adblueLevelPct = Reading(it, Source.ECU,
                Confidence.MEDIA, now)) }
        // EGT PID 78 (suportado no DFLA) só se 11B2 não deu temperatura.
        if (dpf.exhaustTempC.value == null) v[0x78]?.let {
            dpf = dpf.copy(exhaustTempC = Reading(it, Source.ECU, Confidence.MEDIA, now))
        }
        val events = tracker.update(
            nowMs = now, confirmed = dpf.regenActiveConfirmed, probable = dpf.regenProbable,
            rpm = if (rpm.fresh(now, PollBudget.FAST_EXPIRY_MS)) rpm.value else null,
            speedKmh = if (speed.fresh(now, PollBudget.FAST_EXPIRY_MS)) speed.value else null,
            ecuResponding = ecuResponding, dtSeconds = dtSec,
            evidenceFresh = now - lastPostInjReadMs <= 40_000,
        )
        if ("interrompeu_motor_desligado" in events && settings?.soundOnInterrupt == true)
            playInterruptSound()
        if ("iniciou" in events) log("Regeneração ativa confirmada (pós-injeção sustentada)")
        if ("concluiu" in events) log("Regeneração concluída")
        val effectivePhase = regenPhase(
            dpf.copy(regenActiveConfirmed = tracker.activeConfirmed || dpf.regenActiveConfirmed),
            tracker.interrupted, tracker.justCompleted)
        if (effectivePhase != lastPhaseLogged) {
            log("Fase regeneração: $lastPhaseLogged -> $effectivePhase " +
                "(confirmada=${dpf.regenActiveConfirmed} provável=${dpf.regenProbable} " +
                "escape=${dpf.exhaustTempC.value}°C fuligem=${dpf.sootGrams.value}g)")
            lastPhaseLogged = effectivePhase
        }
        // Sinais acústicos tipo VW (pedido Rafael 14/12): início/fim só em
        // transição confirmada; interrupção mantém som urgente próprio.
        for (event in events) {
            val chime = chimeGate.decide(event, now, settings?.regenChimes == true)
            if (chime != null) {
                val ctx = appContext
                if (ctx != null && RegenChimePlayer.play(ctx, chime,
                        volume = settings?.regenChimeVolume ?: 0.8f))
                    log("Sinal acústico regeneração: $chime")
                else log("Sinal acústico regeneração suprimido (silencioso/sem contexto): $chime")
            }
        }

        val gpsSnap = gpsSnapshotEffective()
        val tripDistSnap = synchronized(tripLock) { tripDistKm }
        val chosenDistance = GpsLogic.chooseDistance(tripDistSnap, gpsSnap.distanceKm,
            gpsSnap.fixes,
            state.gpsState == GpsState.ATIVO || state.gpsState == GpsState.SEM_SINAL)
        val tripLitresSnap = synchronized(tripLock) {
            tripLitresMeasuredRaw + (tripLitresRaw - tripLitresMeasuredRaw) * cal }
        val engineOnSecSnap = synchronized(tripLock) { engineOnSec }
        val conn = LastSessionPolicy.connAfterSample(state.conn, liveResponse, emptyCycles)
        updateState { cur ->
            // Tempo real limpa última sessão atomicamente (showing+atMs);
            // sem resposta mantém o que estava (nunca verde com última).
            val base = if (liveResponse) LastSessionPolicy.cleared(cur) else cur
            base.copy(
            conn = conn,
            message = when (conn) {
                ConnState.SEM_RESPOSTA -> "ECU sem resposta"
                ConnState.LIGADO -> "ECU ligada"
                else -> cur.message
            },
            rpm = rpm, speedKmh = speed, coolantC = coolant,
            mafGs = maf,
            fuelRateLh = fuelRate,
            fuelRateMeasured = chosenMeasured && chosenRate != null,
            // Confirmada fica acesa até fim/interrupção do tracker: leitura
            // UDS falhada a meio não apaga o triângulo (queixa 14/12).
            dpf = dpf.copy(regenActiveConfirmed = tracker.activeConfirmed || dpf.regenActiveConfirmed),
            phase = effectivePhase,
            stoppedRegenerating = tracker.activeConfirmed && tracker.stoppedSeconds >= 8.0,
            dtcs = dtcs,
            tripDistanceKm = chosenDistance.first,
            gpsDistanceKm = gpsSnap.distanceKm,
            tripDistanceSource = chosenDistance.second,
            sensorValues = run {
                val prev = state.sensorValues
                val out = prev.toMutableMap()
                for (id in diagSensorIds) {
                    lastMode01Sub[id]?.takeIf { now - lastMode01SubAtMs <= PollBudget.SENSOR_EXPIRY_MS }?.let { sub ->
                        out[id] = Reading(sub, Source.ECU, Confidence.ALTA, now) }
                    val pid = SensorCatalog.byId(id)?.mode01Pid ?: continue
                    v[pid]?.let { rawV ->
                        if (id == "ambiente") {
                            // Quadrante manda (mostrador); PID 46 só
                            // plausível vs admissão (0.8.3).
                            val cl = state.cluster.ambientC
                            val intake = v[0x0F] ?: out["admissao"]?.value
                            val ok = Plausibility.ambientC(rawV, intake)
                            when {
                                cl.value != null && cl.fresh(now,
                                    PollBudget.SLOW_EXPIRY_MS) ->
                                    out[id] = cl
                                ok != null -> out[id] = Reading(ok, Source.ECU,
                                    Confidence.MEDIA, now)
                                else -> log("Ambiente PID46 implausível: $rawV " +
                                    "admissão=$intake; sem leitura")
                            }
                        } else if (id == "binario" && rawV !in -30.0..110.0)
                            log("Binário PID62 implausível: $rawV%; sem leitura")
                        else out[id] = Reading(rawV, Source.ECU,
                            Confidence.ALTA, now)
                    }
                }
                // Quadrante/motor preenchem mesmo sem PID46/62
                // (0.8.5: ambiente do quadrante estava preso dentro do
                // ramo PID46 e nunca aparecia se o PID não respondesse).
                if ("ambiente" in diagSensorIds && out["ambiente"]?.value == null) {
                    val cl = state.cluster.ambientC
                    if (cl.value != null && cl.fresh(now, PollBudget.SLOW_EXPIRY_MS))
                        out["ambiente"] = cl
                }
                if ("oleo" in diagSensorIds && out["oleo"]?.value == null) {
                    val cl = state.cluster.oilTempC
                    if (cl.value != null && cl.fresh(now, PollBudget.SLOW_EXPIRY_MS))
                        out["oleo"] = cl
                }
                if ("binario_nm" in diagSensorIds && out["binario_nm"]?.value == null)
                    dpf.torqueNm.takeIf { it.fresh(now, PollBudget.SLOW_EXPIRY_MS) }
                        ?.let { out["binario_nm"] = it }
                if ("nivel_gasoleo" in diagSensorIds &&
                    dpf.fuelLevelPct.value != null)
                    out["nivel_gasoleo"] = dpf.fuelLevelPct
                if ("autonomia_gasoleo" in diagSensorIds &&
                    dpf.fuelRangeKm.value != null)
                    out["autonomia_gasoleo"] = dpf.fuelRangeKm
                // Binário % sem PID 62: derivar dos Nm UDS frescos,
                // etiquetado estimativa (referência 340 Nm DFLA).
                if ("binario" in diagSensorIds &&
                    out["binario"]?.value == null) {
                    val nm = out["binario_nm"]?.takeIf {
                        it.fresh(now, PollBudget.SENSOR_EXPIRY_MS) }?.value
                    if (nm != null) out["binario"] = Reading(
                        SensorCandidates.torquePctFromNm(nm),
                        Source.ESTIMATIVA, Confidence.BAIXA, now)
                }
                out.filterKeys { it in diagSensorIds }
                    .mapValues { (id, r) -> r.orExpired(now,
                        if (id in setOf("ambiente", "oleo"))
                            PollBudget.SLOW_EXPIRY_MS
                        else PollBudget.SENSOR_EXPIRY_MS) }
                    .filterValues { it.value != null }
            },
            tripLitres = tripLitresSnap,
            tripDurationMin = engineOnSecSnap / 60.0,
            tripActive = tripGate.isAccepting(),
            lastLiveAtMs = if (liveResponse) now else cur.lastLiveAtMs,
            ) }
        if (!isCurrent(gen) || manualCloseGate.isClosing()) return
        // Série temporal 1/s p/ exportar (outra IA) + gráfico Diagnóstico.
        if (now - lastSeriesSampleMs >= SensorSeries.SAMPLE_MS && state.rpm.value != null) {
            lastSeriesSampleMs = now
            val d0 = state.dpf
            val vals = mutableMapOf<String, Double?>(
                "rpm" to state.rpm.value, "speed_kmh" to state.speedKmh.value,
                "coolant_c" to state.coolantC.value, "maf_gs" to state.mafGs.value,
                "voltage_v" to state.voltage.value, "fuel_rate_lh" to state.fuelRateLh.value,
                "soot_g" to d0.sootGrams.value, "km_since_regen" to d0.kmSinceRegen.value,
                "exhaust_c" to d0.exhaustTempC.value, "diff_pressure_kpa" to d0.diffPressureKpa.value,
                "adblue_l" to d0.adblueLitres.value, "adblue_pct" to d0.adblueLevelPct.value,
                "fuel_pct" to d0.fuelLevelPct.value, "oil_temp_c" to state.cluster.oilTempC.value,
                "regen_active" to if (d0.regenActiveConfirmed) 1.0 else 0.0)
            state.sensorValues.forEach { (id, r) -> vals[id] = r.value }
            store?.appendSensorSample(SensorSeries.line(now, vals))
        }
        // Relatório: guardar último estado COM leitura + timestamp; exportar
        // depois de desligar não pode sair tudo "sem leitura" (16/12 14:28).
        if (now - lastSnapshotSaveMs > 20_000 && (state.dpf.kmSinceRegen.value != null ||
                state.dpf.adblueLitres.value != null || state.rpm.value != null)) {
            lastSnapshotSaveMs = now
            saveLastSession()
            val d = state.dpf; val c = state.cluster
            fun vv(r: Reading, u: String) = r.value?.let { "%.1f %s".format(it, u) } ?: "sem leitura"
            store?.saveReportSnapshot(listOf(
                "estado_em;$now",
                "km;${state.vehicle.odometerKm.value ?: "sem leitura"};${state.vehicle.odometerKm.sourceLabel}",
                "rpm;${vv(state.rpm, "")}", "liquido_c;${vv(state.coolantC, "C")}",
                "adblue_pct;${vv(d.adblueLevelPct, "%")}", "adblue_litros;${vv(d.adblueLitres, "L")}",
                "adblue_autonomia_km;${vv(d.adblueRangeKm, "km")}",
                "gasoleo_pct;${vv(d.fuelLevelPct, "%")}", "gasoleo_litros;${vv(d.fuelLevelLitres, "L")}",
                "gasoleo_nivel;— sem DID provado 20/12",
                "gasoleo_autonomia_km;${vv(d.fuelRangeKm, "km")}",
                "servico_oleo_km;${vv(c.oilServiceKm, "km")}", "servico_oleo_dias;${vv(c.oilServiceDays, "dias")}",
                "inspecao_km;${vv(c.inspectionKm, "km")}", "inspecao_dias;${vv(c.inspectionDays, "dias")}",
                "esi_km_desde_muda;${vv(c.esiKmSince, "km")}", "esi_dias_desde_muda;${vv(c.esiDaysSince, "dias")}",
                "esi_fuligem_km;${vv(c.esiSootKm, "km")}", "esi_termica_km;${vv(c.esiThermalKm, "km")}",
                "esi_max_km;${vv(c.esiMaxKm, "km")}", "esi_max_dias;${vv(c.esiMaxDays, "dias")}",
                "temp_oleo_c;${vv(c.oilTempC, "C")}",
                "fuligem_g;${vv(d.sootGrams, "g")}", "km_desde_regen;${vv(d.kmSinceRegen, "km")}",
            ), now)
        }
        // Fecha viagem: motor desligado/sem leitura sustentado >20 s.
        // Só a geração atual fecha (loop antigo não fecha viagem nova).
        if (isCurrent(gen) && !manualCloseGate.isClosing() && tripStartMs > 0 && !engineOn && lastEngineOnMs > 0 && now - lastEngineOnMs > 20_000) {
            finishTrip(); stopGps()
        }
    }

    private fun startTripIfNeeded(now: Long) {
        // Chamado sob tripLock (applySample); begin é atómico no gate.
        if (!tripGate.begin(now)) return
        tripDistKm = 0.0; tripLitresRaw = 0.0; tripLitresMeasuredRaw = 0.0; maxSpeed = 0.0
        stops = 0; engineOnSec = 0.0; urbanKm = 0.0; roadKm = 0.0; motorwayKm = 0.0
        gpsAccumulator.reset(clearLastFix = true)
        restoredGpsDistanceKm = 0.0; restoredGpsUrbanKm = 0.0
        restoredGpsRoadKm = 0.0; restoredGpsMotorwayKm = 0.0; restoredGpsFixes = 0
        wasStopped = true; mafSmoother.reset()
    }

    private fun saveDraft() {
        val draft = synchronized(tripLock) {
            val startMs = tripGate.activeStart()
            if (startMs == 0L || tripGate.isFinishing()) null
            else {
                // Snapshot GPS resumido persistido (distância/bandas/
                // fixes, SEM coordenadas); distanceKm é só OBD — a
                // escolha OBD vs GPS faz-se no fecho, sem dupla contagem.
                val gps = gpsSnapshotEffective()
                TripDraft(startedAtMs = startMs, distanceKm = tripDistKm,
                    litres = tripLitresRaw, maxSpeedKmh = maxSpeed, stops = stops,
                    urbanKm = urbanKm, roadKm = roadKm, motorwayKm = motorwayKm,
                    engineOnSec = engineOnSec,
                    gpsDistanceKm = gps.distanceKm, gpsUrbanKm = gps.urbanKm,
                    gpsRoadKm = gps.roadKm, gpsMotorwayKm = gps.motorwayKm,
                    gpsFixes = gps.fixes,
                    litresMeasured = tripLitresMeasuredRaw)
            }
        } ?: return
        store?.saveTripDraft(draft)
    }

    private fun restoreDraft() {
        val st = store ?: return
        val d = st.tripDraft() ?: return
        if (System.currentTimeMillis() - d.startedAtMs > 12 * 3600_000L) {
            // Rascunho velho fecha como viagem (não se apaga): dados do
            // rascunho + GPS persistido, ID determinístico + upsert.
            closeRestoredDraft(st, d)
            return
        }
        synchronized(tripLock) {
            tripGate.restore(d.startedAtMs)
            tripDistKm = d.distanceKm; tripLitresRaw = d.litres
            tripLitresMeasuredRaw = d.litresMeasured
            maxSpeed = d.maxSpeedKmh; stops = d.stops; urbanKm = d.urbanKm
            roadKm = d.roadKm; motorwayKm = d.motorwayKm; engineOnSec = d.engineOnSec
            restoredGpsDistanceKm = d.gpsDistanceKm
            restoredGpsUrbanKm = d.gpsUrbanKm; restoredGpsRoadKm = d.gpsRoadKm
            restoredGpsMotorwayKm = d.gpsMotorwayKm; restoredGpsFixes = d.gpsFixes
            gpsAccumulator.reset(clearLastFix = true)
        }
        lastEngineOnMs = System.currentTimeMillis()
        updateState { it.copy(tripActive = true) }
        log("Viagem em curso restaurada: ${"%.1f".format(d.distanceKm)} km OBD + " +
            "${"%.1f".format(d.gpsDistanceKm)} km GPS (${d.gpsFixes} fixes)")
    }

    /** Fecha rascunho >12 h como viagem guardada; <0,3 km só limpa.
     *  Ordem: addTrip (upsert determinístico) -> limpar rascunho logo
     *  -> odómetro fallback -> sync. Morte do processo a meio não
     *  duplica (mesmo ID) nem perde (rascunho só sai após addTrip). */
    private fun closeRestoredDraft(st: Store, d: TripDraft) {
        try {
            val (dist, distSrc) = GpsLogic.chooseDistance(d.distanceKm,
                d.gpsDistanceKm, d.gpsFixes, d.gpsFixes >= 3)
            if (dist < 0.3) {
                st.saveTripDraft(null)
                log("Rascunho >12h curto (${"%.2f".format(dist)} km): limpo sem viagem")
                syncCloudSoon()
                return
            }
            val useGps = distSrc == "GPS resumo"
            val (u, r, m) = if (useGps) TripClassifier.bandPercents(
                    d.gpsUrbanKm, d.gpsRoadKm, d.gpsMotorwayKm)
                else TripClassifier.bandPercents(d.urbanKm, d.roadKm, d.motorwayKm)
            val durMin = d.engineOnSec / 60.0
            val avg = if (durMin > 0) dist / (durMin / 60.0) else 0.0
            st.addTrip(TripSummary(
                id = TripIds.deterministic(st.origin, d.startedAtMs),
                startedAtMs = d.startedAtMs,
                // Fim real desconhecido: início + tempo de motor registado
                // (nunca "agora", 12 h depois, como se fosse o fim).
                endedAtMs = d.startedAtMs + (d.engineOnSec * 1000).toLong(),
                distanceKm = dist, durationMin = durMin, avgSpeedKmh = avg,
                maxSpeedKmh = d.maxSpeedKmh, stops = d.stops,
                litresEstimated = d.litres,
                type = TripClassifier.classify(dist, durMin, avg, d.maxSpeedKmh, u, m),
                urbanPct = u, roadPct = r, motorwayPct = m, origin = st.origin,
                distanceSource = if (useGps) "GPS resumo" else "OBD",
                calcVersion = Consumption.CURRENT_CALC_VERSION,
            ))
            st.saveTripDraft(null)
            log("Rascunho >12h fechado como viagem: ${"%.1f".format(dist)} km ($distSrc)")
            updateOdometerFallback(st, dist)
            syncCloudSoon()
        } catch (e: Exception) {
            // Rascunho fica: próxima abertura tenta outra vez, sem duplicar.
            log("Fechar rascunho >12h falhou (rascunho mantido): ${e.message}")
        }
    }

    /** Fallback odómetro: sem leitura ECU fresca, âncora + distância. */
    private fun updateOdometerFallback(st: Store, distKm: Double) {
        try {
            val prof = st.vehicleProfile()
            val anchor = prof.odometerKm.value?.toDoubleOrNull()
            val ecuFresh = prof.odometerKm.sourceName?.contains("ECU") == true &&
                System.currentTimeMillis() - prof.odometerKm.atMs < 3600_000
            val anchorCheck = AnchorCheck.evaluate(anchor, distKm,
                st.settings().odometerKm.takeIf { it > 0 })
            if (!ecuFresh && anchorCheck.stale) {
                // Correção manual/abastecimento manda: não sobrescrever
                // com estimativa velha; pedir confirmação ao utilizador.
                updateState { it.copy(anchorStaleDiffKm = anchorCheck.diffKm,
                    message = "Âncora do odómetro desatualizada " +
                        "(${"%+.0f".format(anchorCheck.diffKm)} km face ao registo manual) — " +
                        "confirma os km em Configuração") }
                log("Âncora desatualizada: âncora=$anchor +${"%.1f".format(distKm)}km " +
                    "manual=${st.settings().odometerKm} diff=${"%.0f".format(anchorCheck.diffKm)}km; " +
                    "estimativa NÃO gravada, confirmação pedida")
            } else if (!ecuFresh && anchor != null) {
                updateState { it.copy(anchorStaleDiffKm = null) }
                val est = ClusterOdometer.estimatedKm(anchor, distKm)!!
                val updated = prof.withField("odometerKm", IdField(
                    est.toLong().toString(), manual = false,
                    atMs = System.currentTimeMillis(), confidence = Confidence.BAIXA,
                    sourceName = "≈ estimado (âncora+viagem)"))
                st.saveVehicleProfile(updated)
                updateState { it.copy(vehicle = updated) }
                log("Odómetro estimado ≈ ${est.toLong()} km (âncora ${anchor.toLong()} + " +
                    "${"%.1f".format(distKm)} km viagem)")
            }
        } catch (e: Exception) { log("Odómetro estimado falhou: ${e.message}") }
    }

    /**
     * Fecho idempotente/thread-safe (0.8.1 P1): claim atómico no
     * TripFinishGate; poll e disconnect em simultâneo — só um grava.
     * Ponto único de sincronização, por esta ordem: addTrip com ID
     * determinístico (upsert) -> limpar rascunho LOGO -> odómetro
     * fallback -> saveLastSession -> syncCloudSoon. Viagem curta
     * (<0,3 km) também limpa rascunho, grava última sessão e sincroniza.
     * Devolve true se havia viagem a fechar (quem chama não repete
     * save/sync); false se não havia ou se falhou (rascunho mantido).
     */
    fun finishTrip(syncAfter: Boolean = true): Boolean {
        val st = store ?: return false
        data class Snap(val startMs: Long, val obdKm: Double, val litresRaw: Double,
                        val maxSpeedKmh: Double, val stops: Int, val engineSec: Double,
                        val urban: Double, val road: Double, val motorway: Double,
                        val gps: GpsAccumulator.Snapshot)
        val snap = synchronized(tripLock) {
            val claimed = tripGate.claim() ?: return false
            val gps = gpsSnapshotEffective()
            val captured = Snap(claimed, tripDistKm, tripLitresRaw, maxSpeed,
                stops, engineOnSec, urbanKm, roadKm, motorwayKm, gps)
            // Reset já sob lock: acumulação concorrente não entra nesta
            // viagem nem fica para a próxima; gate continua "finishing"
            // até complete(), por isso nova viagem não começa a meio.
            tripDistKm = 0.0; tripLitresRaw = 0.0; tripLitresMeasuredRaw = 0.0; maxSpeed = 0.0
            stops = 0; engineOnSec = 0.0
            urbanKm = 0.0; roadKm = 0.0; motorwayKm = 0.0
            restoredGpsDistanceKm = 0.0; restoredGpsUrbanKm = 0.0
            restoredGpsRoadKm = 0.0; restoredGpsMotorwayKm = 0.0; restoredGpsFixes = 0
            gpsAccumulator.reset(clearLastFix = false)
            captured
        }
        try {
            // GPS acumulado com fixes é resumo real mesmo se o provider
            // já caiu no fim da viagem.
            val (dist, distSrc) = GpsLogic.chooseDistance(snap.obdKm,
                snap.gps.distanceKm, snap.gps.fixes,
                state.gpsState == GpsState.ATIVO || state.gpsState == GpsState.SEM_SINAL ||
                    snap.gps.fixes >= 3)
            log("Viagem fecha: OBD=${"%.2f".format(snap.obdKm)}km " +
                "GPS=${"%.2f".format(snap.gps.distanceKm)}km fixes=${snap.gps.fixes} fonte=$distSrc " +
                "segmentos aceites=${snap.gps.acceptedSegments} rejeitados=${snap.gps.rejectedSegments}")
            if (GpsDivergence.divergent(snap.obdKm, snap.gps.distanceKm, snap.gps.fixes))
                log("GPS divergente: cobertura=${"%.2f".format(GpsDivergence.coverage(snap.obdKm, snap.gps.distanceKm) ?: 0.0)} " +
                    "— distância fica OBD; GPS só resumo, sem coordenadas")
            if (dist < 0.3) {
                st.saveTripDraft(null)
                saveLastSession()
                if (syncAfter) syncCloudSoon()
                return true
            }
            val useGps = distSrc == "GPS resumo"
            val (u, r, m) = if (useGps) TripClassifier.bandPercents(
                    snap.gps.urbanKm, snap.gps.roadKm, snap.gps.motorwayKm)
                else TripClassifier.bandPercents(snap.urban, snap.road, snap.motorway)
            val durMin = snap.engineSec / 60.0
            val avg = if (durMin > 0) dist / (durMin / 60.0) else 0.0
            st.addTrip(TripSummary(
                id = TripIds.deterministic(st.origin, snap.startMs),
                startedAtMs = snap.startMs,
                // Fim = última vez com motor ligado quando o fecho é
                // tardio (motor desligado/OFF minutos depois).
                endedAtMs = if (lastEngineOnMs > snap.startMs &&
                    System.currentTimeMillis() - lastEngineOnMs > 20_000)
                    lastEngineOnMs else System.currentTimeMillis(),
                distanceKm = dist,
                durationMin = durMin, avgSpeedKmh = avg,
                maxSpeedKmh = snap.maxSpeedKmh, stops = snap.stops,
                litresEstimated = snap.litresRaw,
                type = TripClassifier.classify(dist, durMin, avg, snap.maxSpeedKmh, u, m),
                urbanPct = u, roadPct = r, motorwayPct = m, origin = st.origin,
                distanceSource = if (useGps) "GPS resumo" else "OBD",
                calcVersion = Consumption.CURRENT_CALC_VERSION,
            ))
            st.saveTripDraft(null) // logo após addTrip, antes de tudo o resto
            log("Viagem guardada: ${"%.1f".format(dist)} km" +
                if (useGps) " (distância GPS resumo)" else "")
            updateOdometerFallback(st, dist)
            saveLastSession()
            if (syncAfter) syncCloudSoon()
            return true
        } catch (e: Exception) {
            // Sem perda: se addTrip falhou, rascunho fica para restaurar;
            // se falhou depois, ID determinístico+upsert evita duplicar.
            log("Fechar viagem falhou: ${e.message}")
            return false
        } finally {
            tripGate.complete()
            updateState { it.copy(tripActive = false) }
        }
    }

    /**
     * GPS leve só resumo: provider escolhido pela permissão real
     * (fused qualquer, GPS só fine, network coarse) — pedir só FINE e
     * depois usar GPS_PROVIDER com permissão aproximada era a falha.
     * Estado visível em Viagem; sem coordenadas guardadas nem no log.
     */
    private var gpsRetryAfterMs = 0L
    @SuppressLint("MissingPermission")
    private fun startGps() {
        val ctx = appContext ?: return
        if (System.currentTimeMillis() < gpsRetryAfterMs) return
        if (store?.settings()?.gpsSummary != true) {
            updateState { it.copy(gpsState = GpsState.DESLIGADO, gpsProvider = null) }; return
        }
        val fine = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            updateState { it.copy(gpsState = GpsState.SEM_PERMISSAO, gpsProvider = null) }
            gpsRetryAfterMs = System.currentTimeMillis() + 60_000
            log("GPS sem permissão de localização; resumo fica OBD")
            return
        }
        try {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val enabled = lm.getProviders(true).toSet()
            val provider = GpsLogic.chooseProvider(fine, coarse, enabled, android.os.Build.VERSION.SDK_INT)
            if (provider == null) {
                updateState { it.copy(gpsState = GpsState.SEM_PROVIDER, gpsProvider = null) }
                gpsRetryAfterMs = System.currentTimeMillis() + 60_000
                log("GPS sem provider utilizável (fine=$fine coarse=$coarse ativos=$enabled); resumo OBD")
                return
            }
            val listener = object : LocationListener {
                override fun onLocationChanged(loc: Location) {
                    // Acumulador thread-safe: distância/bandas/fixes/última
                    // posição num lock só. Coordenadas só em memória.
                    gpsAccumulator.recordFix(
                        lat = loc.latitude, lon = loc.longitude,
                        timeMs = loc.time,
                        speedKmh = if (loc.hasSpeed()) loc.speed * 3.6 else null,
                        accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
                        tripActive = tripGate.isAccepting())
                    updateState { it.copy(gpsState = GpsState.ATIVO, gpsProvider = provider,
                        gpsDistanceKm = gpsSnapshotEffective().distanceKm) }
                }
                @Deprecated("deprecated") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
                override fun onProviderEnabled(p: String) { gpsRetryAfterMs = 0 }
                override fun onProviderDisabled(p: String) {
                    updateState { it.copy(gpsState = GpsState.SEM_PROVIDER) }
                    log("GPS provider desligado: $p")
                }
            }
            gpsListener = listener
            updateState { it.copy(gpsState = GpsState.A_PROCURAR, gpsProvider = provider) }
            lm.requestLocationUpdates(provider, 2_000L, 10f, listener, Looper.getMainLooper()) // 3.0.11: 10s/25m perdia segmentos
            log("GPS resumo ativo provider=$provider fine=$fine coarse=$coarse (sem coordenadas)")
        } catch (e: Exception) {
            log("GPS indisponível: ${e.message}; resumo OBD")
            gpsListener = null
            gpsRetryAfterMs = System.currentTimeMillis() + 60_000
            updateState { it.copy(gpsState = GpsState.SEM_PROVIDER, gpsProvider = null) }
        }
    }

    private fun stopGps() {
        try {
            val lm = appContext?.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            gpsListener?.let { lm?.removeUpdates(it) }
        } catch (_: Exception) {}
        gpsListener = null; gpsAccumulator.clearLastFix()
        if (state.gpsState != GpsState.SEM_PERMISSAO)
            updateState { it.copy(gpsState = GpsState.DESLIGADO, gpsProvider = null) }
    }

    /** Testar início/fim separados, com volume escolhido. Devolve aviso
     *  se o telemóvel estiver em silencioso/vibração (teste toca na mesma). */
    fun testRegenChime(context: Context, chime: RegenChime, volume: Float): String? {
        appContext = context.applicationContext
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val silent = am != null && am.ringerMode != AudioManager.RINGER_MODE_NORMAL
        RegenChimePlayer.play(context, chime, ignoreSilent = true, volume = volume)
        log("Teste som $chime volume=${(volume * 100).toInt()}% silencioso=$silent")
        return if (silent) "Telemóvel em silencioso/vibração: o teste tocou, mas o alerta real fica suprimido."
               else null
    }

    private fun playInterruptSound() {
        thread {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_ALARM, 100)
                repeat(3) { tg.startTone(ToneGenerator.TONE_PROP_BEEP, 400); Thread.sleep(600) }
                tg.release()
            } catch (_: Exception) {}
        }
    }
}
