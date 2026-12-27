package pt.sharancare.clean

import android.Manifest
import android.content.Intent
import android.provider.Settings as AndroidSettings
import android.content.pm.PackageManager
import android.graphics.Paint
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import pt.sharancare.clean.data.DataHealth
import pt.sharancare.clean.data.FuelEntry
import pt.sharancare.clean.data.Settings
import pt.sharancare.clean.data.Store
import pt.sharancare.clean.domain.*
import pt.sharancare.clean.obd.ConnState
import pt.sharancare.clean.obd.ObdManager
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

// Paleta tablier Sharan 7N 2016 (council 14/12): preto mate, cinzento
// escuro, friso prateado, branco frio, azul VW contido, âmbar só ativo.
private object SharanTheme {
    val Bg = Color(0xFF020D24)
    val Card = Color(0xFF05264E)
    val Elevated = Color(0xFF031633)
    val Border = Color(0xFF1E8FE0)
    val Silver = Color(0xFF7FC8F5)
    val TextMain = Color(0xFFF5F8FB)
    val Muted = Color(0xFF9FC7E8)
    val Accent = Color(0xFF19BFFF)
    val Amber = Color(0xFFFFB340)
    val Ok = Color(0xFF2FBF71)
    val Warn = Color(0xFFFFB340)
    val Danger = Color(0xFFFF3B30)
    val NoReading = Color(0xFF7FA8C9)
}
private val Bg = SharanTheme.Bg
private val Panel = SharanTheme.Elevated
private val CardBg = SharanTheme.Card
private val BorderBlue = SharanTheme.Border
private val Accent = SharanTheme.Accent
private val Muted = SharanTheme.Muted
private val Amber = SharanTheme.Amber
private val Green = SharanTheme.Ok
private val Red = SharanTheme.Danger
private val Grey = SharanTheme.NoReading

enum class Dest(val label: String) {
    VEICULO("Veículo"), VIAGEM("Viagem"), DIAGNOSTICO("Diagnóstico"),
    DPF("DPF"), CONFIG("Configuração")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ObdManager.init(this)
        setContent { SharanCareApp() }
    }
}

private val PT_LOCALE: Locale = Locale.forLanguageTag("pt-PT")

/** Escala dinâmica 3.0.11 disponível p/ Configuração mostrar classe/fator. */
private val LocalUiScale = compositionLocalOf {
    UiScale.compute(400f, 800f) }

private fun fmt(v: Double?, digits: Int = 1): String =
    v?.let { String.format(PT_LOCALE, "%.${digits}f", it) } ?: "—"

/**
 * Threading UI (0.8.1 P1): nenhum IO/parse Store na thread principal.
 * - [store]: executor único serializado p/ arranque, merge nuvem,
 *   leituras snapshot, SAF import/export/relatórios e gravações —
 *   ordem determinística, sem threads soltas por recomposição.
 * - [io]: relay (bind) e sessão diagnóstico, fora da fila Store.
 * Singleton de processo (daemon, sem Activity capturada): sobrevive a
 * rotação sem perder gravações enfileiradas. Estado Compose só é
 * atualizado via [postMain].
 */
private object UiBackground {
    private val mainHandler = Handler(Looper.getMainLooper())
    val store: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sharancare-store").apply { isDaemon = true } }
    val io: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sharancare-io").apply { isDaemon = true } }
    fun postMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }
}

/** Snapshot cacheado das leituras Store pesadas: composição (rpm) só
 *  lê isto; refrescado em background (TTL curto + invalidação após
 *  ações/mudança de ecrã/estado), nunca parse JSON por recomposição. */
private data class StoreSnapshot(
    val trips: List<TripSummary> = emptyList(),
    val fuel: List<FuelEntry> = emptyList(),
    val globalAverageL100: Double? = null,
    val calibration: Double? = null,
    val calibrationCoverage: Double? = null,
    val dataStatus: DataHealth.Status = DataHealth.Status(),
    val startupSourceNote: String = "Fonte no arranque: dados locais",
    val cloudBackupName: String? = null,
    val cloudBackupUri: String? = null,
    val autoSync: Boolean = true,
    val syncNote: String = "Sincronização: por iniciar",
    val driveFolderName: String? = null,
    val driveFolderUri: String? = null,
    val driveFolderAuthorized: Boolean = false,
    val pendingNote: String = "Drive sincronizado",
)

/** Controlo do refresco do snapshot: TTL 2 s, um pedido em voo de cada
 *  vez; pedidos forçados durante um refresco marcam um rerun único. */
private class SnapshotGate {
    var lastRefreshMs = 0L
    var pending = false
    var rerunForced = false
}

@Composable
fun SharanCareApp() {
    val context = LocalContext.current
    val appContext = remember { context.applicationContext }
    val store = remember { Store.get(appContext) }
    // settings inicial: leitura prefs leve (cache Android), sem parse
    // JSON; o pesado (verify/prune/trips/fuel) vai p/ background.
    var settings by remember { mutableStateOf(store.settings()) }
    var dest by remember { mutableStateOf(Dest.VEICULO) }
    var chartSensor by remember { mutableStateOf("rail") }
    // Estado inicial leve (prefs): OFF não pede pasta outra vez só
    // porque o primeiro snapshot em background ainda não chegou.
    var snapshot by remember { mutableStateOf(StoreSnapshot(
        cloudBackupUri = store.cloudBackupUri,
        cloudBackupName = store.cloudBackupName,
        autoSync = store.autoSync, syncNote = store.syncNote,
        driveFolderName = store.driveFolderName,
        driveFolderUri = store.driveFolderUri,
        driveFolderAuthorized = store.hasDriveFolderPermission())) }
    var startupDone by remember { mutableStateOf(false) }
    var pendingRetryDone by remember { mutableStateOf(false) }
    var closePhase by remember { mutableStateOf<String?>(null) }
    var closeError by remember { mutableStateOf<String?>(null) }
    var closeAfterFolderPick by remember { mutableStateOf(false) }
    // Versão das alterações locais de settings: respostas background
    // antigas (arranque/merge) não sobrescrevem o que Rafael mudou.
    val settingsVersion = remember { AtomicInteger(0) }
    val snapshotGate = remember { SnapshotGate() }
    val state = ObdManager.state

    // Refresco do snapshot em background; composição só lê `snapshot`.
    fun requestSnapshotRefresh(force: Boolean = false) {
        synchronized(snapshotGate) {
            val now = System.currentTimeMillis()
            if (snapshotGate.pending) {
                if (force) snapshotGate.rerunForced = true
                return
            }
            if (!force && snapshotGate.lastRefreshMs > 0 &&
                now - snapshotGate.lastRefreshMs < 2_000) return
            snapshotGate.pending = true
        }
        UiBackground.store.execute {
            val fresh = try {
                val trips = store.trips(); val fuel = store.fuelEntries()
                StoreSnapshot(
                    trips = trips, fuel = fuel,
                    globalAverageL100 = store.globalAverageL100(),
                    calibration = Consumption.calibration(
                        fuel.map { Triple(it.tsMs, it.litres, it.odometerKm) },
                        trips)?.factor,
                    calibrationCoverage = Consumption.calibration(
                        fuel.map { Triple(it.tsMs, it.litres, it.odometerKm) },
                        trips)?.coverageKm,
                    dataStatus = store.dataStatus(),
                    startupSourceNote = store.startupSourceNote,
                    cloudBackupName = store.cloudBackupName,
                    cloudBackupUri = store.cloudBackupUri,
                    autoSync = store.autoSync,
                    syncNote = store.syncNote,
                    driveFolderName = store.driveFolderName,
                    driveFolderUri = store.driveFolderUri,
                    driveFolderAuthorized = store.hasDriveFolderPermission(),
                    pendingNote = store.pendingSyncStatus().note,
                )
            } catch (_: Exception) { null }
            var rerun = false
            synchronized(snapshotGate) {
                snapshotGate.pending = false
                if (fresh != null)
                    snapshotGate.lastRefreshMs = System.currentTimeMillis()
                rerun = snapshotGate.rerunForced
                snapshotGate.rerunForced = false
            }
            if (fresh != null) UiBackground.postMain { snapshot = fresh }
            if (rerun) requestSnapshotRefresh(force = true)
        }
    }
    // Alteração local de settings: estado imediato, gravação em
    // background serializada (pode esperar merge sem bloquear UI).
    fun applySettings(updated: Settings) {
        settingsVersion.incrementAndGet()
        settings = updated
        UiBackground.store.execute {
            try { store.saveSettings(updated) } catch (_: Exception) {}
        }
    }
    // Settings vindos de import/merge (já persistidos): só estado.
    fun adoptSettings(imported: Settings) {
        settingsVersion.incrementAndGet()
        settings = imported
    }
    fun onFuelSaved(litres: Double, km: Double) {
        settingsVersion.incrementAndGet()
        settings = settings.copy(odometerKm = km)
        UiBackground.store.execute {
            try {
                store.addFuel(litres, km)
                val cur = store.settings()
                store.saveSettings(cur.copy(odometerKm = km))
            } catch (_: Exception) {}
            UiBackground.postMain { requestSnapshotRefresh(force = true) }
        }
    }

    // Arranque: verifica/migra e poda fora da thread principal; UI
    // mostra estado inicial sem bloquear e atualiza quando terminar.
    LaunchedEffect(Unit) {
        val versionAtStart = settingsVersion.get()
        UiBackground.store.execute {
            val st = try {
                val v = store.verifyDataOnUpdate(); store.pruneOldTrips(); v
            } catch (_: Exception) { null }
            if (st != null)
                ObdManager.log("Dados: ${st.result} · esquema ${st.schemaVersion}")
            // Pendente OFF: retry automático ao abrir, sem bloquear
            // autoConnect/ECU (fio Store serializado; definições de
            // ligação preservadas na fusão do pendente).
            try { store.retryPendingSync() } catch (_: Exception) {}
            val freshSettings = try { store.settings() } catch (_: Exception) { null }
            UiBackground.postMain {
                if (freshSettings != null &&
                    settingsVersion.get() == versionAtStart)
                    settings = freshSettings
                pendingRetryDone = true
                startupDone = true
                requestSnapshotRefresh(force = true)
            }
        }
    }
    // Sem tempo real: carrega automaticamente do Drive a última sessão
    // (ficheiro escolhido uma vez neste equipamento), funde pelo mais
    // recente e mostra com interruptor vermelho. Verde substitui ao vivo.
    // SÓ offline (DESLIGADO/OCUPADO): nunca SEM_RESPOSTA/A_LIGAR/LIGADO.
    // Geração incrementada a cada mudança de estado cancela merge antigo.
    val mergeGeneration = remember { AtomicInteger(0) }
    LaunchedEffect(state.conn, startupDone, pendingRetryDone, state.closing) {
        val generation = mergeGeneration.incrementAndGet()
        if (startupDone && pendingRetryDone && !state.closing) {
            val versionAtStart = settingsVersion.get()
            UiBackground.store.execute {
                if (mergeGeneration.get() != generation) return@execute
                try {
                    store.mergeCloudBackup {
                        mergeGeneration.get() == generation &&
                            !ObdManager.state.closing
                    }
                } catch (_: Exception) {}
                if (mergeGeneration.get() != generation) return@execute
                // refreshLastSession já só atua offline (frente OBD).
                ObdManager.refreshLastSession()
                val freshSettings = try { store.settings() }
                    catch (_: Exception) { null }
                UiBackground.postMain {
                    if (mergeGeneration.get() == generation) {
                        if (freshSettings != null &&
                            settingsVersion.get() == versionAtStart)
                            settings = freshSettings
                        requestSnapshotRefresh(force = true)
                    }
                }
            }
        }
    }
    // Entrar num ecrã invalida o snapshot (background, sem bloquear);
    // recomposição por rpm não relê Store.
    LaunchedEffect(dest) { requestSnapshotRefresh(force = true) }
    LaunchedEffect(dest, settings.diagSensors, chartSensor) {
        ObdManager.setDpfMenuActive(dest == Dest.DPF)
        // Gráfico Veículo: sensor escolhido também é lido (só esse extra).
        ObdManager.setDiagMenuActive(
            dest == Dest.DIAGNOSTICO || dest == Dest.VEICULO,
            if (dest == Dest.VEICULO) (settings.diagSensors + chartSensor).distinct().take(6)
            else settings.diagSensors)
    }
    // Só Bluetooth é obrigatório para ligar; GPS/notificações são opcionais.
    val btLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && settings.autoConnect && settings.adapterAddress != null)
            ObdManager.connectSaved(context)
    }
    val optionalLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* recusar não bloqueia nada */ }
    LaunchedEffect(Unit) {
        val btNeeded = Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
        if (btNeeded) btLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        else if (settings.autoConnect && settings.adapterAddress != null && !state.connected && !state.closing)
            ObdManager.connectSaved(context)
        val optional = buildList {
            if (settings.gpsSummary) {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (optional.isNotEmpty()) optionalLauncher.launch(optional.toTypedArray())
    }


    // ---- Rotina OFF manual (0.8.2) ----
    fun executeManualClose() {
        if (closePhase != null) return
        closePhase = "A fechar sessão e gravar localmente…"
        UiBackground.store.execute {
            val result = try { ObdManager.prepareManualClose() }
                catch (e: Exception) { null }
            if (result == null) {
                ObdManager.abortManualClose("Falha ao preparar fecho; tenta outra vez.")
                UiBackground.postMain {
                    closePhase = null
                    closeError = "Falha ao preparar o fecho. A app não fechou; tenta outra vez."
                }
                return@execute
            }
            try {
                store.createPendingPackage(result.reportLines, result.reportAtMs)
            } catch (e: Exception) {
                // Gravação local falhou: NÃO sair às cegas.
                ObdManager.abortManualClose(
                    "Não consegui gravar a sessão localmente: ${e.message}")
                UiBackground.postMain {
                    closePhase = null
                    closeError = "Não consegui gravar a sessão localmente " +
                        "(${e.message}). A app não fechou; dados anteriores intactos."
                    requestSnapshotRefresh(force = true)
                }
                return@execute
            }
            UiBackground.postMain { closePhase = "A atualizar o Drive…" }
            // Timeout limitado: se o Drive pendurar, o pendente local
            // fica e a app fecha na mesma; retry ao abrir. Escrita
            // parcial é recuperada por fusão/guarda no retry.
            val syncFuture = UiBackground.io.submit<Boolean> {
                try { store.retryPendingSync() } catch (_: Exception) { false }
            }
            try {
                syncFuture.get(25, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: Exception) {
                ObdManager.log("OFF: Drive sem confirmar em 25s; pendente local fica para retry")
            }
            UiBackground.postMain {
                (context as? ComponentActivity)?.finishAndRemoveTask()
                    ?: (context as? android.app.Activity)?.finish()
            }
        }
    }
    val driveFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()) { uri ->
        val proceedClose = closeAfterFolderPick
        closeAfterFolderPick = false
        if (uri != null) {
            // 3.0.10 K706: alguns fornecedores Drive só concedem
            // leitura persistente; tentar leitura+escrita e, se
            // recusar, só leitura — a pasta fica guardada na mesma e
            // a escrita é tentada/confirmada com estado visível.
            val permissionError = try {
                try {
                    context.contentResolver.takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (_: Exception) {
                    context.contentResolver.takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                // Libertar grant antigo ao trocar de pasta (teto ~512).
                snapshot.driveFolderUri?.takeIf { it != uri.toString() }?.let { old ->
                    try { context.contentResolver.releasePersistableUriPermission(
                        android.net.Uri.parse(old),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                    catch (_: Exception) {}
                }
                null
            } catch (e: Exception) { e }
            if (permissionError != null) {
                closeError = "Não foi possível guardar a autorização da pasta: " +
                    "${permissionError.message}. O fecho fica pendente local."
                if (proceedClose) executeManualClose()
            } else {
                UiBackground.store.execute {
                    store.driveFolderUri = uri.toString()
                    store.driveFolderName = try {
                        android.provider.DocumentsContract.getTreeDocumentId(uri)
                            .substringAfterLast(':').substringAfterLast('/')
                            .ifBlank { "Sharan Care" }
                    } catch (_: Exception) { "Sharan Care" }
                    // Autorizar destrava retry de pendente antigo.
                    if (!proceedClose) try { store.retryPendingSync() }
                        catch (_: Exception) {}
                    UiBackground.postMain {
                        requestSnapshotRefresh(force = true)
                        if (proceedClose) executeManualClose()
                    }
                }
            }
        } else if (proceedClose) {
            // Cancelou a autorização: grava pendente local e fecha na
            // mesma, como combinado; retry quando autorizar/abrir.
            executeManualClose()
        }
    }

    val density = LocalDensity.current
    MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Panel, primary = Accent)) {
        BoxWithConstraints(
            Modifier.fillMaxSize().background(
                Brush.radialGradient(
                    listOf(Color(0xFF0A3468), Color(0xFF041A3A), Color(0xFF010816)),
                    center = Offset(0.5f, 0.18f), radius = 1600f))
        ) {
            // 3.0.11 escala dinâmica: fator único por largura/altura/
            // fontScale normaliza dp (cartões/mostradores/gráficos/
            // ícones) e sp (textos), com limites min/max (UiScale).
            // wide pela largura REAL; títulos de menu apagados mantêm-se.
            val uiScale = UiScale.compute(maxWidth.value, maxHeight.value,
                density.fontScale)
            val wide = uiScale.wide
            CompositionLocalProvider(
                LocalDensity provides Density(
                    density.density * uiScale.factor,
                    uiScale.composeFontScale(density.fontScale, settings.fontScale)),
                LocalUiScale provides uiScale,
            ) {
                Column(Modifier.fillMaxSize().padding(if (wide) 14.dp else 10.dp)) {
                    TopBar(snapshot.trips, snapshot.globalAverageL100, wide, snapshot.calibration,
                        onDpf = { dest = Dest.DPF }, onConfig = { dest = Dest.CONFIG })
                    Spacer(Modifier.height(if (wide) 12.dp else 8.dp))
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (dest) {
                            Dest.VEICULO -> VehicleScreen(store, settings, snapshot.trips, chartSensor, wide) { chartSensor = it }
                            Dest.VIAGEM -> TripScreen(snapshot.trips, snapshot.globalAverageL100, snapshot.calibration, snapshot.fuel.size,
                                settings.odometerKm, wide) { l, k -> onFuelSaved(l, k) }
                            Dest.DIAGNOSTICO -> DiagScreen(store, settings, wide,
                                driveAuthorized = snapshot.driveFolderAuthorized,
                                onAuthorizeDriveFolder = { driveFolderLauncher.launch(null) },
                                onDriveDone = { requestSnapshotRefresh(force = true) }
                            ) { applySettings(it) }
                            Dest.DPF -> DpfScreen(settings, wide)
                            Dest.CONFIG -> ConfigScreen(store, settings, snapshot, wide,
                                onChange = { applySettings(it) },
                                onAdoptSettings = { adoptSettings(it) },
                                onRefreshSnapshot = { requestSnapshotRefresh(force = true) },
                                onAuthorizeDriveFolder = { driveFolderLauncher.launch(null) })
                        }
                    }
                    Spacer(Modifier.height(if (wide) 12.dp else 8.dp))
                    BottomNav(dest, wide) { dest = it }
                }
                // Configuração inicial obrigatória sem adaptador memorizado;
                // também quando desapareceu/ocupado (fechável se já há um).
                if (settings.adapterAddress == null || state.needsAdapterSetup) {
                    AdapterSetupScreen(
                        settings = settings,
                        reason = state.setupReason,
                        canClose = settings.adapterAddress != null,
                        onClose = { ObdManager.clearAdapterSetup() },
                        onChosen = { addr, name ->
                            val updated = settings.copy(adapterAddress = addr, adapterName = name)
                            applySettings(updated)
                            ObdManager.clearAdapterSetup()
                            ObdManager.connect(context, addr, name)
                        },
                    )
                }

                if (state.closeConfirmationRequested && closePhase == null) {
                    val regen = state.dpf.regenActiveConfirmed ||
                        state.phase == RegenPhase.ATIVA || state.dpf.regenProbable
                    AlertDialog(
                        onDismissRequest = { ObdManager.clearCloseConfirmation() },
                        title = { Text("Fechar sessão, atualizar Drive e sair?") },
                        text = { Text(buildString {
                            append("Fecha a viagem e a sessão, grava as últimas " +
                                "leituras, atualiza cópia, relatório e série no " +
                                "Drive, desliga Bluetooth/GPS e fecha a app.")
                            if (regen) append("\n\nAtenção: regeneração ativa/provável. " +
                                "Fechar a app não desliga o motor, mas perdes a " +
                                "monitorização e o alerta de interrupção.")
                            if (state.tripActive) append("\n\nHá uma viagem ativa (" +
                                "%.1f km): fica fechada agora".format(state.tripDistanceKm) +
                                if (state.tripDistanceKm < 0.3)
                                    " (curta demais para guardar como viagem)."
                                else " e guardada.")
                            if (pt.sharancare.clean.obd.RelayServer.running)
                                append("\n\nO Relay ao vivo será parado.")
                            if (!snapshot.driveFolderAuthorized)
                                append("\n\nPrimeiro vou pedir autorização única " +
                                    "da pasta Sharan Care no Drive. Se cancelares, " +
                                    "fica gravado localmente como pendente.")
                            append("\n\nSe o Drive falhar, grava localmente e " +
                                "atualiza automaticamente ao abrir outra vez.")
                        }) },
                        confirmButton = {
                            Button(onClick = {
                                ObdManager.clearCloseConfirmation()
                                if (snapshot.driveFolderAuthorized) executeManualClose()
                                else {
                                    closeAfterFolderPick = true
                                    driveFolderLauncher.launch(null)
                                }
                            }) { Text("Fechar e sair") }
                        },
                        dismissButton = {
                            OutlinedButton(onClick = {
                                ObdManager.clearCloseConfirmation()
                            }) { Text("Cancelar") }
                        },
                    )
                }
                closePhase?.let { phase ->
                    AlertDialog(
                        onDismissRequest = {},
                        title = { Text("A fechar") },
                        text = { Text(phase) },
                        confirmButton = {},
                    )
                }
                closeError?.let { error ->
                    AlertDialog(
                        onDismissRequest = { closeError = null },
                        title = { Text("Fecho não concluído") },
                        text = { Text(error) },
                        confirmButton = {
                            Button(onClick = { closeError = null }) { Text("OK") }
                        },
                    )
                }
            }
        }
    }
}


/** Configuração inicial (14/12): escolher uma vez a fonte Bluetooth entre
 *  TODOS os aparelhos emparelhados, OBD/ELM sugeridos primeiro. */
@Composable
private fun AdapterSetupScreen(
    settings: Settings, reason: String?, canClose: Boolean,
    onClose: () -> Unit, onChosen: (String, String) -> Unit,
) {
    val context = LocalContext.current
    var refresh by remember { mutableStateOf(0) }
    var permissionTick by remember { mutableStateOf(0) }
    val btLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permissionTick++; refresh++ }
    val btGranted = Build.VERSION.SDK_INT < 31 || ContextCompat.checkSelfPermission(
        context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    val (btReady, btWhy) = remember(refresh, permissionTick) { ObdManager.bluetoothReady(context) }
    val devices = remember(refresh, permissionTick) {
        if (btGranted) ObdManager.bondedDevices(context) else emptyList()
    }
    Box(Modifier.fillMaxSize().background(Bg.copy(alpha = 0.97f)).padding(16.dp)) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Text("Configuração inicial", color = SharanTheme.TextMain,
                fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("Escolhe o adaptador OBD entre os aparelhos emparelhados. " +
                "Fica memorizado e liga automaticamente ao abrir.",
                color = Muted, modifier = Modifier.padding(top = 6.dp, bottom = 12.dp))
            if (reason != null) CardBox(alert = true) {
                Text(reason, color = Amber, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(12.dp))
            if (!btGranted) {
                CardBox {
                    Text("Falta permissão Bluetooth.", color = SharanTheme.TextMain, fontWeight = FontWeight.Bold)
                    Button(onClick = { btLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) },
                        modifier = Modifier.padding(top = 10.dp)) { Text("Conceder permissão Bluetooth") }
                }
            } else if (!btReady) {
                CardBox {
                    Text(btWhy, color = Amber, fontWeight = FontWeight.Bold)
                    Button(onClick = {
                        try { context.startActivity(Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS)) }
                        catch (_: Exception) {}
                    }, modifier = Modifier.padding(top = 10.dp)) { Text("Abrir definições Bluetooth") }
                }
            } else if (devices.isEmpty()) {
                CardBox {
                    Text("Sem aparelhos emparelhados.", color = SharanTheme.TextMain, fontWeight = FontWeight.Bold)
                    Text("1. Liga a ignição.  2. Nas definições Android, emparelha o adaptador " +
                        "(normalmente «OBD II»).  3. Volta aqui e atualiza a lista.",
                        color = Muted, modifier = Modifier.padding(top = 8.dp))
                    Button(onClick = {
                        try { context.startActivity(Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS)) }
                        catch (_: Exception) {}
                    }, modifier = Modifier.padding(top = 10.dp)) { Text("Emparelhar nas definições Android") }
                }
            } else {
                devices.forEach { info ->
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 8.dp)
                            .background(if (info.suggested) Panel else CardBg, RoundedCornerShape(12.dp))
                            .border(1.dp, if (info.suggested) SharanTheme.Silver else BorderBlue,
                                RoundedCornerShape(12.dp))
                            .clickable { onChosen(info.device.address, info.name) }
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(info.name, color = SharanTheme.TextMain, fontSize = 18.sp,
                                fontWeight = FontWeight.Bold)
                            Text(info.masked + if (info.suggested) " · sugerido (OBD/ELM)" else "",
                                color = Muted, fontSize = 13.sp)
                        }
                        Text(if (info.device.address == settings.adapterAddress) "memorizado · ligar"
                             else "escolher e ligar", color = Accent, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 12.dp)) {
                OutlinedButton(onClick = { refresh++ }) { Text("Atualizar lista") }
                if (canClose) OutlinedButton(onClick = onClose) { Text("Fechar") }
            }
            Text("Só um equipamento/app de cada vez no ELM327: fecha VAG DPF lite/K706 se estiver ocupado.",
                color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
        }
    }
}

@Composable
private fun HeaderPill(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null,
                       content: @Composable RowScope.() -> Unit) {
    Row(modifier.height(64.dp)
        .shadow(14.dp, RoundedCornerShape(32.dp), ambientColor = Accent, spotColor = Accent)
        .background(Brush.verticalGradient(listOf(Color(0xFF0A3D73), Color(0xFF05264E), Color(0xFF02142E))),
            RoundedCornerShape(32.dp))
        .border(1.2.dp, Brush.verticalGradient(listOf(Color(0xFF7FD8FF), BorderBlue, Color(0xFF0B4E8F))),
            RoundedCornerShape(32.dp))
        .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
        .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center, content = content)
}

@Composable
private fun TopBar(trips: List<TripSummary>, mergedGlobalAvg: Double? = null,
                   wide: Boolean = true, calibration: Double? = null,
                   onDpf: () -> Unit = {}, onConfig: () -> Unit = {}) {
    // Uniforme opção B (3.0.8): logo SharanCare/DIGITAL COCKPIT,
    // pills DPF/Média/ECU com estado, relógio/data à direita.
    // Sem texto VW/modelo, sem botão engrenagem duplicado.
    val context = LocalContext.current
    val state = ObdManager.state
    val mainAvg = Consumption.calibratedGlobalAverage(trips, mergedGlobalAvg, calibration)
    val tri = triangleColor(state.connected, state.dpf, System.currentTimeMillis())
    val regenerating = tri == TriangleColor.VERMELHO_PULSANTE
    val probable = tri == TriangleColor.AMBAR_PROVAVEL
    val pulse = if (regenerating || probable || state.conn == ConnState.A_LIGAR) {
        val transition = rememberInfiniteTransition(label = "pulse")
        val a by transition.animateFloat(
            1f, 0.35f, infiniteRepeatable(tween(550), RepeatMode.Reverse), label = "pulseAlpha")
        a
    } else 1f
    val dpfColor = when (tri) {
        TriangleColor.AZUL -> Green
        TriangleColor.AMBAR_PROVAVEL -> Amber
        TriangleColor.VERMELHO_PULSANTE -> Red
        TriangleColor.CINZENTO -> Grey
    }
    val dpfLabel = when {
        regenerating -> "A regenerar"
        probable -> "Provável"
        state.connected -> "OK"
        else -> "Sem ligação"
    }
    val ecuColor = when (state.conn) {
        ConnState.LIGADO -> Green
        ConnState.A_LIGAR, ConnState.OCUPADO_OU_INACESSIVEL,
        ConnState.SEM_RESPOSTA -> Amber
        ConnState.DESLIGADO -> Red
    }
    val ecuLabel = when (state.conn) {
        ConnState.LIGADO -> "Ligado"
        ConnState.A_LIGAR -> "A ligar"
        ConnState.OCUPADO_OU_INACESSIVEL -> "Ocupado"
        ConnState.SEM_RESPOSTA -> "Sem resposta"
        ConnState.DESLIGADO -> "Desligado"
    }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) { nowMs = System.currentTimeMillis()
            kotlinx.coroutines.delay(15_000) }
    }
    @Composable
    fun pillIcon(res: Int) {
        Box(Modifier.size(42.dp)
            .background(Brush.radialGradient(listOf(Color(0xFF0B4E8F), Color(0xFF02142E))),
                RoundedCornerShape(99.dp))
            .border(1.dp, BorderBlue, RoundedCornerShape(99.dp)),
            contentAlignment = Alignment.Center) { ProIcon(res, 34.dp) }
        Spacer(Modifier.width(10.dp))
    }
    @Composable
    fun RowScope.pills() {
        HeaderPill(Modifier.weight(1f), onClick = onDpf) {
            if (wide) pillIcon(R.drawable.ic_dpf_honey)
            Column(Modifier.alpha(if (regenerating || probable) pulse else 1f)) {
                Text("DPF", color = if (regenerating) Red else SharanTheme.TextMain,
                    fontSize = if (wide) 19.sp else 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text("● $dpfLabel", color = dpfColor, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        HeaderPill(Modifier.weight(1.1f)) {
            if (wide) pillIcon(R.drawable.ic_fuel)
            Column {
                Text(mainAvg?.let { "${fmt(it)} L/100" } ?: "— L/100",
                    color = SharanTheme.TextMain, fontSize = if (wide) 21.sp else 19.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        HeaderPill(Modifier.weight(1f),
            onClick = { ObdManager.toggleConnection(context) }) {
            if (wide) pillIcon(R.drawable.ic_gauge)
            Column(Modifier.alpha(if (state.conn == ConnState.A_LIGAR) pulse else 1f)) {
                Text("ECU", color = SharanTheme.TextMain,
                    fontSize = if (wide) 19.sp else 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text("● $ecuLabel", color = ecuColor, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
    @Composable
    fun logo() {
        Column {
            Row(verticalAlignment = Alignment.Bottom) {
                Text("Sharan", color = SharanTheme.TextMain,
                    fontSize = if (wide) 36.sp else 28.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Text("Care", color = Accent,
                    fontSize = if (wide) 36.sp else 28.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            Text("DIGITAL COCKPIT", color = Muted, fontSize = 12.sp,
                fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
    @Composable
    fun clock() {
        Column(horizontalAlignment = Alignment.End) {
            Text(java.text.SimpleDateFormat("HH:mm", PT_LOCALE)
                .format(java.util.Date(nowMs)), color = SharanTheme.TextMain,
                fontSize = if (wide) 34.sp else 24.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(java.text.SimpleDateFormat("EEEE, d MMM", PT_LOCALE)
                .format(java.util.Date(nowMs)), color = Muted, fontSize = 13.sp, maxLines = 1)
        }
    }
    if (wide) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            logo()
            Spacer(Modifier.width(20.dp))
            pills()
            clock()
        }
    } else {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                logo()
                Spacer(Modifier.weight(1f))
                clock()
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { pills() }
        }
    }
}

@Composable
private fun BottomNav(dest: Dest, wide: Boolean = true, onSelect: (Dest) -> Unit) {
    // Barra inferior uniforme opção B: 5 itens iguais.
    // 3.0.9: barra 60dp (imagem opção B ≈6,8% da altura; era 76dp e
    // roubava altura ao conteúdo no K706). Uniforme em todos os menus.
    Row(Modifier.fillMaxWidth().height(if (wide) 60.dp else 68.dp)
        .shadow(16.dp, RoundedCornerShape(16.dp), ambientColor = Accent, spotColor = Accent)
        .background(Brush.verticalGradient(listOf(Color(0xFF041E42), Color(0xFF020D24))),
            RoundedCornerShape(16.dp))
        .border(1.dp, BorderBlue.copy(alpha = 0.7f), RoundedCornerShape(16.dp))
        .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Dest.entries.forEach { d ->
            NavButton(d, dest == d, Modifier.weight(1f), wide) { onSelect(d) }
        }
    }
}

@Composable
private fun NavButton(dest: Dest, active: Boolean, modifier: Modifier,
                      wide: Boolean = true, onClick: () -> Unit) {
    val content: @Composable () -> Unit = {
        when (dest) {
            Dest.VEICULO -> DestIcon(dest, if (active) SharanTheme.TextMain else SharanTheme.Silver)
            Dest.VIAGEM -> ProIcon(R.drawable.ic_pin, if (wide) 34.dp else 28.dp, active)
            Dest.DIAGNOSTICO -> ProIcon(R.drawable.ic_diag, if (wide) 34.dp else 28.dp, active)
            Dest.DPF -> ProIcon(R.drawable.ic_dpf_honey, if (wide) 34.dp else 28.dp, active)
            Dest.CONFIG -> ProIcon(R.drawable.ic_gear, if (wide) 34.dp else 28.dp, active)
        }
        if (wide) Spacer(Modifier.width(10.dp))
        Text(dest.label, color = if (active) SharanTheme.TextMain else Muted,
            fontSize = if (wide) 17.sp else 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
    val base = modifier.fillMaxHeight()
        .then(if (active) Modifier.shadow(16.dp, RoundedCornerShape(14.dp),
            ambientColor = Accent, spotColor = Accent) else Modifier)
        .background(if (active) Brush.verticalGradient(
            listOf(Color(0xFF128FE0), Color(0xFF0B5FA8), Color(0xFF04315F))) else
            Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent)),
            RoundedCornerShape(14.dp))
        .then(if (active) Modifier.border(1.dp, Accent, RoundedCornerShape(14.dp)) else Modifier)
        .clickable { onClick() }.padding(vertical = 6.dp, horizontal = 4.dp)
    if (wide) Row(base, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) { content() }
    else Column(base, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) { content() }
}

/** Ícones dos menus: vetores leves redesenhados (ativos originais da biblioteca não encontrados). */
@Composable
private fun DestIcon(dest: Dest, iconColor: Color = SharanTheme.Silver) {
    // Veículo mais largo: a silhueta Sharan em perfil precisa de respiro
    // horizontal para ser legível no botão, sem esmagar o MPV num quadrado.
    Canvas(if (dest == Dest.VEICULO) Modifier.size(42.dp, 24.dp) else Modifier.size(26.dp)) {
        val w = size.width; val h = size.height
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(iconColor, Offset(x1 * w, y1 * h), Offset(x2 * w, y2 * h), strokeWidth = 2.2f, cap = StrokeCap.Round)
        when (dest) {
            Dest.VEICULO -> {
                // Silhueta Sharan 7N vetorizada da referência de Rafael
                // (perfil lateral): capot curto, para-brisas inclinado,
                // tejadilho alto com barras, vidros corridos com pilares,
                // espelho, farol/farolim e traseira quase vertical.
                val sw = w * .018f
                val body = Path().apply {
                    moveTo(.025f * w, .78f * h)
                    cubicTo(.018f * w, .66f * h, .025f * w, .56f * h, .065f * w, .485f * h)
                    cubicTo(.12f * w, .43f * h, .20f * w, .405f * h, .285f * w, .375f * h)
                    cubicTo(.36f * w, .24f * h, .43f * w, .155f * h, .545f * w, .13f * h)
                    cubicTo(.68f * w, .115f * h, .83f * w, .145f * h, .905f * w, .19f * h)
                    cubicTo(.945f * w, .205f * h, .955f * w, .225f * h, .94f * w, .285f * h)
                    cubicTo(.925f * w, .40f * h, .94f * w, .58f * h, .955f * w, .70f * h)
                    cubicTo(.965f * w, .79f * h, .925f * w, .845f * h, .875f * w, .845f * h)
                    lineTo(.865f * w, .845f * h)
                    cubicTo(.855f * w, .70f * h, .825f * w, .655f * h, .78f * w, .655f * h)
                    cubicTo(.735f * w, .655f * h, .705f * w, .70f * h, .695f * w, .845f * h)
                    lineTo(.335f * w, .845f * h)
                    cubicTo(.325f * w, .70f * h, .295f * w, .655f * h, .25f * w, .655f * h)
                    cubicTo(.205f * w, .655f * h, .175f * w, .70f * h, .165f * w, .845f * h)
                    lineTo(.105f * w, .845f * h)
                    cubicTo(.06f * w, .84f * h, .03f * w, .82f * h, .025f * w, .78f * h)
                    close()
                }
                drawPath(body, iconColor, style = Stroke(sw, cap = StrokeCap.Round))
                // Vidros corridos + pilares A/B/C.
                val glass = Path().apply {
                    moveTo(.305f * w, .405f * h)
                    cubicTo(.37f * w, .255f * h, .435f * w, .195f * h, .535f * w, .18f * h)
                    cubicTo(.67f * w, .165f * h, .80f * w, .185f * h, .855f * w, .225f * h)
                    cubicTo(.885f * w, .27f * h, .88f * w, .36f * h, .845f * w, .405f * h)
                    cubicTo(.70f * w, .435f * h, .45f * w, .44f * h, .335f * w, .435f * h)
                    cubicTo(.305f * w, .435f * h, .295f * w, .425f * h, .305f * w, .405f * h)
                    close()
                }
                drawPath(glass, iconColor, style = Stroke(sw * .8f, cap = StrokeCap.Round))
                line(.515f, .18f, .505f, .435f); line(.69f, .185f, .695f, .43f)
                line(.36f, .285f, .345f, .43f)
                // Barra de tejadilho, espelho e puxadores.
                line(.52f, .145f, .80f, .16f)
                drawRoundRect(iconColor, Offset(.335f * w, .39f * h),
                    androidx.compose.ui.geometry.Size(.05f * w, .085f * h),
                    androidx.compose.ui.geometry.CornerRadius(.018f * w, .03f * h),
                    style = Stroke(sw * .8f))
                line(.55f, .50f, .60f, .50f); line(.72f, .50f, .77f, .50f)
                // Farol e farolim da referência.
                val head = Path().apply {
                    moveTo(.045f * w, .545f * h); lineTo(.155f * w, .49f * h)
                    lineTo(.145f * w, .585f * h); lineTo(.055f * w, .61f * h); close()
                }
                drawPath(head, iconColor, style = Stroke(sw * .8f, cap = StrokeCap.Round))
                val tail = Path().apply {
                    moveTo(.885f * w, .455f * h); lineTo(.94f * w, .475f * h)
                    lineTo(.94f * w, .60f * h); lineTo(.875f * w, .59f * h); close()
                }
                drawPath(tail, iconColor, style = Stroke(sw * .8f, cap = StrokeCap.Round))
                // Rodas com aro interior, centradas nas cavas.
                drawCircle(iconColor, h * .145f, Offset(.25f * w, .81f * h), style = Stroke(sw))
                drawCircle(iconColor, h * .095f, Offset(.25f * w, .81f * h), style = Stroke(sw * .8f))
                drawCircle(iconColor, h * .145f, Offset(.78f * w, .81f * h), style = Stroke(sw))
                drawCircle(iconColor, h * .095f, Offset(.78f * w, .81f * h), style = Stroke(sw * .8f))
            }
            Dest.VIAGEM -> {
                drawCircle(iconColor, 4f, Offset(.25f * w, .8f * h), style = Stroke(2.2f))
                drawCircle(iconColor, 4f, Offset(.75f * w, .2f * h), style = Stroke(2.2f))
                line(.32f, .72f, .55f, .55f); line(.45f, .45f, .68f, .28f)
            }
            Dest.DIAGNOSTICO -> {
                drawArc(iconColor, 180f, 180f, false, Offset(.08f * w, .18f * h),
                    androidx.compose.ui.geometry.Size(.84f * w, .84f * h), style = Stroke(2.4f))
                line(.5f, .62f, .72f, .35f); line(.1f, .85f, .9f, .85f)
                drawCircle(iconColor, 3f, Offset(.5f * w, .62f * h))
            }
            Dest.DPF -> {
                // Chama/gota como na captura: contorno de gota com chama interior.
                val drop = Path().apply {
                    moveTo(.5f * w, .06f * h)
                    cubicTo(.78f * w, .38f * h, .86f * w, .55f * h, .86f * w, .68f * h)
                    cubicTo(.86f * w, .86f * h, .7f * w, .96f * h, .5f * w, .96f * h)
                    cubicTo(.3f * w, .96f * h, .14f * w, .86f * h, .14f * w, .68f * h)
                    cubicTo(.14f * w, .55f * h, .22f * w, .38f * h, .5f * w, .06f * h)
                    close()
                }
                drawPath(drop, iconColor, style = Stroke(2.4f))
                val flame = Path().apply {
                    moveTo(.5f * w, .42f * h)
                    cubicTo(.64f * w, .58f * h, .66f * w, .66f * h, .66f * w, .73f * h)
                    cubicTo(.66f * w, .83f * h, .59f * w, .88f * h, .5f * w, .88f * h)
                    cubicTo(.41f * w, .88f * h, .34f * w, .83f * h, .34f * w, .73f * h)
                    cubicTo(.34f * w, .64f * h, .42f * w, .55f * h, .5f * w, .42f * h)
                    close()
                }
                drawPath(flame, iconColor, style = Stroke(2f))
            }
            Dest.CONFIG -> {
                drawCircle(iconColor, 5f, Offset(.5f * w, .5f * h), style = Stroke(2.4f))
                for (a in 0 until 8) {
                    val ang = a * Math.PI / 4
                    line(
                        (.5f + .3f * kotlin.math.cos(ang).toFloat()),
                        (.5f + .3f * kotlin.math.sin(ang).toFloat()),
                        (.5f + .46f * kotlin.math.cos(ang).toFloat()),
                        (.5f + .46f * kotlin.math.sin(ang).toFloat()),
                    )
                }
            }
        }
    }
}

/** Cartão KPI opção B compacto (3.0.9, foto K706 26/12): ícone em
 *  círculo, rótulo+valor em duas linhas e barra fina, sem altura
 *  vazia. ~72dp no largo (era 122dp); valor continua legível. */
@Composable
private fun KpiCard(modifier: Modifier, iconRes: Int, label: String,
                    value: String, unit: String, frac: Float?,
                    compact: Boolean = false) {
    CardBox(modifier, contentPadding = PaddingValues(
        horizontal = 12.dp, vertical = if (compact) 5.dp else 7.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(if (compact) 34.dp else 40.dp)
                .background(Brush.radialGradient(listOf(Color(0xFF0B4E8F), Color(0xFF02142E))),
                    RoundedCornerShape(99.dp))
                .border(1.dp, BorderBlue, RoundedCornerShape(99.dp)),
                contentAlignment = Alignment.Center) {
                ProIcon(iconRes, if (compact) 26.dp else 32.dp) }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(label, color = Muted, fontSize = if (compact) 12.sp else 13.sp, maxLines = 1)
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(value, color = SharanTheme.TextMain,
                        fontSize = if (compact) 23.sp else 26.sp,
                        fontWeight = FontWeight.Bold, maxLines = 1)
                    if (unit.isNotEmpty()) Text(" $unit", color = Muted,
                        fontSize = 14.sp, modifier = Modifier.padding(bottom = 4.dp), maxLines = 1)
                }
            }
        }
        Spacer(Modifier.height(if (compact) 4.dp else 5.dp))
        MiniBar(frac, heightDp = if (compact) 4 else 5)
    }
}

@Composable
private fun ProIcon(res: Int, size: androidx.compose.ui.unit.Dp = 44.dp, active: Boolean = true) {
    Image(painterResource(res), contentDescription = null,
        modifier = Modifier.size(size)
            .shadow(if (active) 10.dp else 4.dp, RoundedCornerShape(12.dp),
                ambientColor = Accent, spotColor = Accent)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, if (active) Accent.copy(alpha = 0.75f) else BorderBlue.copy(alpha = 0.4f),
                RoundedCornerShape(12.dp))
            .alpha(if (active) 1f else 0.72f),
        contentScale = ContentScale.Crop)
}

@Composable
private fun CardBox(modifier: Modifier = Modifier, alert: Boolean = false,
                    contentPadding: PaddingValues = PaddingValues(16.dp),
                    content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .shadow(16.dp, RoundedCornerShape(18.dp),
                ambientColor = Color(0xFF0B6FC4), spotColor = Accent)
            .background(Brush.verticalGradient(
                listOf(Color(0xFF0A3D73), Color(0xFF05264E), Color(0xFF02142E))),
                RoundedCornerShape(18.dp))
            .border(1.2.dp,
                if (alert) Brush.verticalGradient(listOf(SharanTheme.Warn, Color(0xFF8A5A00)))
                else Brush.verticalGradient(listOf(Color(0xFF7FD8FF), BorderBlue, Color(0xFF0B4E8F))),
                RoundedCornerShape(18.dp))
            .padding(contentPadding),
        content = content,
    )
}

@Composable
private fun Label(text: String) =
    Text(text, color = SharanTheme.TextMain, fontSize = 16.sp, fontWeight = FontWeight.Bold)

@Composable
private fun LiveChip(connected: Boolean) {
    Row(Modifier.background(Color(0xFF06351F), RoundedCornerShape(99.dp))
        .border(1.dp, Green.copy(alpha = 0.6f), RoundedCornerShape(99.dp))
        .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(if (connected) Green else Grey, RoundedCornerShape(99.dp)))
        Spacer(Modifier.width(6.dp))
        Text(if (connected) "Em tempo real" else "Sem ligação",
            color = if (connected) Green else Grey, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun MiniBar(frac: Float?, color: Color = Accent, heightDp: Int = 9) {
    Box(Modifier.fillMaxWidth().height(heightDp.dp)
        .background(Color(0xFF0A2E55), RoundedCornerShape(99.dp))) {
        if (frac != null && frac > 0f) Box(Modifier.fillMaxWidth(frac.coerceIn(0f, 1f))
            .fillMaxHeight()
            .background(Brush.horizontalGradient(listOf(Accent, Color(0xFF2FE6A7))),
                RoundedCornerShape(99.dp)))
    }
}

/** 3.0.1 Digital Cockpit azul: mostrador grande c/ arco brilhante,
 *  ticks numerados e agulha, como nas imagens aprovadas 24/12. */
@Composable
private fun CockpitGauge(label: String, value: Double?, max: Double, unit: String,
                         sub: String, ticks: List<String>,
                         modifier: Modifier = Modifier, compact: Boolean = false) {
    // 3.0.5: agulha interpolada 90ms entre amostras reais; número = valor real.
    val targetFrac = pt.sharancare.clean.domain.NeedleInterp.frac(value, max)
    val animFrac by animateFloatAsState(targetFrac, tween(90), label = "needle")
    Box(modifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val cx = size.width / 2; val cy = size.height / 2
            val r = size.minDimension / 2
            // Face radial profunda + anel metálico exterior.
            drawCircle(Brush.radialGradient(
                listOf(Color(0xFF0B3468), Color(0xFF041A3A), Color(0xFF010816)),
                center = Offset(cx, cy - r * 0.25f), radius = r * 1.05f), r * 0.99f, Offset(cx, cy))
            for (i in 5 downTo 1) drawCircle(Accent.copy(alpha = 0.05f * i),
                r * (0.90f + i * 0.018f), Offset(cx, cy), style = Stroke(r * 0.030f))
            drawCircle(Brush.sweepGradient(listOf(
                Color(0xFF9FE8FF), Color(0xFF0B6FC4), Color(0xFFD9F4FF),
                Color(0xFF053B7A), Color(0xFF9FE8FF)), Offset(cx, cy)),
                r * 0.955f, Offset(cx, cy), style = Stroke(r * 0.022f))
            drawCircle(Color(0xFF031633), r * 0.73f, Offset(cx, cy))
            drawCircle(Brush.radialGradient(
                listOf(Color(0xFF0A2E55), Color.Transparent),
                center = Offset(cx, cy - r * 0.35f), radius = r * 0.75f), r * 0.73f, Offset(cx, cy))
            drawCircle(BorderBlue.copy(alpha = 0.65f), r * 0.73f, Offset(cx, cy),
                style = Stroke(1.6f))
            val stroke = r * 0.085f
            val inset = r * 0.115f
            val arcSize = androidx.compose.ui.geometry.Size(size.width - inset * 2, size.height - inset * 2)
            // Trilho com sombra interior.
            drawArc(Color(0xFF020D24), 150f, 240f, false, Offset(inset, inset + 3f), arcSize,
                style = Stroke(stroke * 1.15f, cap = StrokeCap.Round))
            drawArc(Brush.sweepGradient(listOf(Color(0xFF0E3A66), Color(0xFF155E9E), Color(0xFF0E3A66)),
                Offset(cx, cy)), 150f, 240f, false, Offset(inset, inset), arcSize,
                style = Stroke(stroke, cap = StrokeCap.Round))
            val frac = animFrac
            if (frac > 0f) {
                for (i in 3 downTo 1) drawArc(Accent.copy(alpha = 0.13f * i), 150f, 240f * frac,
                    false, Offset(inset, inset), arcSize,
                    style = Stroke(stroke * (1f + i * 0.45f), cap = StrokeCap.Round))
                drawArc(Brush.sweepGradient(listOf(Color(0xFF19BFFF), Color(0xFF2FE6FF), Color(0xFF0B6FC4)),
                    Offset(cx, cy)), 150f, 240f * frac, false, Offset(inset, inset), arcSize,
                    style = Stroke(stroke, cap = StrokeCap.Round))
                drawArc(Color.White.copy(alpha = 0.75f), 150f, 240f * frac, false,
                    Offset(inset, inset - stroke * 0.22f), arcSize,
                    style = Stroke(stroke * 0.20f, cap = StrokeCap.Round))
            }
            drawArc(Red.copy(alpha = 0.92f), 150f + 240f * 0.88f, 240f * 0.12f, false,
                Offset(inset, inset), arcSize, style = Stroke(stroke * 0.55f, cap = StrokeCap.Round))
            val paint = Paint().apply {
                isAntiAlias = true; textAlign = Paint.Align.CENTER
                color = android.graphics.Color.rgb(205, 232, 252)
                textSize = r * if (compact) 0.135f else 0.12f
                setShadowLayer(6f, 0f, 0f, android.graphics.Color.rgb(25, 191, 255))
            }
            val n = ticks.size - 1
            for (i in 0..n) {
                val ang = Math.toRadians(150.0 + 240.0 * i / n)
                val r1 = r * 0.795f; val r2 = r * 0.885f
                drawLine(if (i >= n - 1) Red else Color(0xFFD9F4FF),
                    Offset(cx + (r1 * kotlin.math.cos(ang)).toFloat(), cy + (r1 * kotlin.math.sin(ang)).toFloat()),
                    Offset(cx + (r2 * kotlin.math.cos(ang)).toFloat(), cy + (r2 * kotlin.math.sin(ang)).toFloat()),
                    strokeWidth = r * 0.020f, cap = StrokeCap.Round)
                val rt = r * 0.655f
                drawContext.canvas.nativeCanvas.drawText(ticks[i],
                    cx + (rt * kotlin.math.cos(ang)).toFloat(),
                    cy + (rt * kotlin.math.sin(ang)).toFloat() + paint.textSize * 0.35f, paint)
                if (i < n) for (k in 1..4) {
                    val a2 = Math.toRadians(150.0 + 240.0 * (i + k / 5.0) / n)
                    val len = if (k == 0) 0.885f else 0.855f
                    drawLine(Color(0xFF7FB6DE),
                        Offset(cx + (r * 0.815f * kotlin.math.cos(a2)).toFloat(), cy + (r * 0.815f * kotlin.math.sin(a2)).toFloat()),
                        Offset(cx + (r * len * kotlin.math.cos(a2)).toFloat(), cy + (r * len * kotlin.math.sin(a2)).toFloat()),
                        strokeWidth = r * 0.010f, cap = StrokeCap.Round)
                }
            }
            if (value != null) {
                val ang = Math.toRadians(150.0 + 240.0 * frac)
                val tip = Offset(cx + (r * 0.79f * kotlin.math.cos(ang)).toFloat(),
                    cy + (r * 0.79f * kotlin.math.sin(ang)).toFloat())
                val perp = ang + Math.PI / 2
                val bw = r * 0.028f
                val needle = Path().apply {
                    moveTo(tip.x, tip.y)
                    lineTo(cx + (bw * kotlin.math.cos(perp)).toFloat(), cy + (bw * kotlin.math.sin(perp)).toFloat())
                    lineTo(cx - (r * 0.16f * kotlin.math.cos(ang)).toFloat(),
                        cy - (r * 0.16f * kotlin.math.sin(ang)).toFloat())
                    lineTo(cx - (bw * kotlin.math.cos(perp)).toFloat(), cy - (bw * kotlin.math.sin(perp)).toFloat())
                    close()
                }
                drawPath(needle, Color.Black.copy(alpha = 0.45f))
                drawPath(needle, Brush.linearGradient(listOf(Color.White, Color(0xFF9FE8FF), Accent)))
                drawCircle(Brush.radialGradient(listOf(Color(0xFFD9F4FF), Color(0xFF0B6FC4), Color(0xFF02142E)),
                    center = Offset(cx - r * 0.02f, cy - r * 0.02f), radius = r * 0.075f),
                    r * 0.062f, Offset(cx, cy))
                drawCircle(Color(0xFF9FE8FF), r * 0.062f, Offset(cx, cy), style = Stroke(1.6f))
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(top = if (compact) 34.dp else 92.dp)) {
            Text(value?.let { fmt(it, 0) } ?: "—", color = SharanTheme.TextMain,
                fontSize = if (compact) 34.sp else 52.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                style = TextStyle(shadow = Shadow(Accent, Offset(0f, 0f), 18f)))
            Text(unit, color = Muted, fontSize = if (compact) 12.sp else 15.sp)
            Text(sub, color = Muted, fontSize = if (compact) 10.sp else 12.sp, maxLines = 1)
        }
    }
}

private val CHART_SENSORS = listOf(
    "rail" to "Pressão Rail (bar)", "escape" to "Temperatura escape (°C)",
    "fuligem" to "Fuligem (g)", "pressao_dif" to "Pressão diferencial (kPa)",
    "oleo" to "Temperatura óleo (°C)", "caudal" to "Consumo instantâneo (L/100 km · parado L/h)",
    "rpm" to "Rotações (rpm)", "liquido" to "Líquido (°C)")

@Composable
private fun CockpitChart(store: Store, sensorId: String, onSensor: (String) -> Unit,
                         modifier: Modifier = Modifier, wide: Boolean = true) {
    val state = ObdManager.state
    var open by remember { mutableStateOf(false) }
    val label = CHART_SENSORS.firstOrNull { it.first == sensorId }?.second ?: sensorId
    val live: Double? = when (sensorId) {
        "rail" -> state.sensorValues["rail"]?.value?.div(100.0)
        "escape" -> state.dpf.exhaustTempC.value
        "fuligem" -> state.dpf.sootGrams.value
        "pressao_dif" -> state.dpf.diffPressureKpa.value
        "oleo" -> state.sensorValues["oleo"]?.value ?: state.cluster.oilTempC.value
        "caudal" -> InstantConsumption.display(state.fuelRateLh.value, state.speedKmh.value).value
        "rpm" -> state.rpm.value
        "liquido" -> state.coolantC.value
        else -> state.sensorValues[sensorId]?.value
    }
    val key = when (sensorId) {
        "rail" -> "rail"; "oleo" -> "oleo"
        else -> SensorSeries.keyFor(sensorId)
    }
    var pts by remember(sensorId) { mutableStateOf<List<Pair<Long, Double>>>(emptyList()) }
    DisposableEffect(sensorId) {
        val cancelled = AtomicBoolean(false)
        val worker = Thread {
            while (!cancelled.get()) {
                val parsed = try {
                    SensorSeries.parse(store.sensorSeriesLines())
                        .mapNotNull { (ts, m) ->
                            val v = m[key] ?: if (sensorId == "oleo") m["oil_temp_c"] else null
                            v?.let { ts to when (sensorId) {
                                "rail" -> it / 100.0
                                "caudal" -> InstantConsumption.display(it, m["speed_kmh"]).value ?: it
                                else -> it } } }
                        .takeLast(600)
                } catch (_: Exception) { emptyList() }
                if (!cancelled.get()) UiBackground.postMain { if (!cancelled.get()) pts = parsed }
                try { Thread.sleep(1_000) } catch (_: InterruptedException) { break }
            }
        }
        worker.isDaemon = true; worker.name = "sharancare3-chart"; worker.start()
        onDispose { cancelled.set(true); worker.interrupt() }
    }
    CardBox(modifier) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(Accent, RoundedCornerShape(99.dp)))
                    Spacer(Modifier.width(8.dp))
                    Text("Sensores em direto", color = SharanTheme.TextMain,
                        fontSize = if (wide) 21.sp else 17.sp, fontWeight = FontWeight.Bold)
                }
                Text(label, color = Muted, fontSize = 12.sp, maxLines = 1)
            }
            Box {
                OutlinedButton(onClick = { open = true }) { Text("Tempo Real ▾") }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    CHART_SENSORS.forEach { (id, l) ->
                        DropdownMenuItem(text = { Text(l) },
                            onClick = { open = false; onSensor(id) })
                    }
                }
            }
        }
        if (pts.size < 2) {
            Box(Modifier.fillMaxWidth().weight(1f).padding(top = 10.dp),
                contentAlignment = Alignment.Center) {
                Text("Sem amostras ainda — liga à ECU.\nValor atual: ${live?.let { fmt(it, 1) } ?: "—"}",
                    color = Muted)
            }
        } else {
            val minV = pts.minOf { it.second }; val maxV = pts.maxOf { it.second }
            val span = (maxV - minV).takeIf { it > 0 } ?: 1.0
            Row(Modifier.fillMaxWidth().weight(1f).padding(top = 10.dp)) {
                if (!wide) Column(Modifier.width(44.dp).fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End) {
                    Text(fmt(maxV, 0), color = Muted, fontSize = 11.sp)
                    Text(fmt((maxV + minV) / 2, 0), color = Muted, fontSize = 11.sp)
                    Text(fmt(minV, 0), color = Muted, fontSize = 11.sp)
                }
                Canvas(Modifier.weight(1f).fillMaxHeight().padding(start = if (wide) 0.dp else 8.dp)) {
                    for (g in 0..4) {
                        drawLine(Color(0xFF123A5E),
                            Offset(0f, size.height * g / 4), Offset(size.width, size.height * g / 4), 1f)
                        drawLine(Color(0xFF0E2C4C),
                            Offset(size.width * g / 4, 0f), Offset(size.width * g / 4, size.height), 1f)
                    }
                    val stepX = size.width / (pts.size - 1).coerceAtLeast(1)
                    val path = Path()
                    pts.forEachIndexed { i, (_, v) ->
                        val x = i * stepX
                        val y = size.height - ((v - minV) / span).toFloat() * (size.height - 14f) - 7f
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    val fill = Path().apply {
                        addPath(path); lineTo(size.width, size.height); lineTo(0f, size.height); close()
                    }
                    drawPath(fill, Brush.verticalGradient(
                        listOf(Accent.copy(alpha = 0.45f), Color.Transparent)))
                    for (i in 3 downTo 1) drawPath(path, Accent.copy(alpha = 0.14f * i),
                        style = Stroke(3.5f + i * 3.2f, cap = StrokeCap.Round))
                    drawPath(path, Brush.horizontalGradient(listOf(Color(0xFF19BFFF), Color(0xFF2FE6FF))),
                        style = Stroke(3.5f, cap = StrokeCap.Round))
                    val lastY = size.height - ((pts.last().second - minV) / span).toFloat() * (size.height - 14f) - 7f
                    drawCircle(Accent.copy(alpha = 0.35f), 14f, Offset(size.width - 4f, lastY))
                    drawCircle(Color(0xFF9FE8FF), 6f, Offset(size.width - 4f, lastY))
                    drawCircle(Color.White, 2.6f, Offset(size.width - 4f, lastY))
                }
            }
            if (!wide) Row(Modifier.fillMaxWidth().padding(start = 52.dp, top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween) {
                Text("-60s", color = Muted, fontSize = 11.sp)
                Text("-45s", color = Muted, fontSize = 11.sp)
                Text("-30s", color = Muted, fontSize = 11.sp)
                Text("-15s", color = Muted, fontSize = 11.sp)
                Text("agora · ${live?.let { fmt(it, 1) } ?: "—"}", color = Accent,
                    fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("liquido" to "Temperatura", "pressao_dif" to "Pressão",
                "rpm" to "Rotação", "caudal" to "Consumo").forEach { (id, l) ->
                val active = sensorId == id
                Box(Modifier.weight(1f)
                    .background(if (active) Brush.verticalGradient(
                        listOf(Color(0xFF0B6FC4), Color(0xFF053B7A))) else
                        Brush.verticalGradient(listOf(Color(0xFF05264E), Color(0xFF031633))),
                        RoundedCornerShape(10.dp))
                    .border(1.dp, if (active) Accent else BorderBlue.copy(alpha = 0.6f),
                        RoundedCornerShape(10.dp))
                    .clickable { onSensor(id) }.padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center) {
                    Text(l, color = if (active) SharanTheme.TextMain else Muted,
                        fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun VehicleCard(modifier: Modifier, title: String, sub: String, value: String,
                        note: String, frac: Float?, noteColor: Color = Green, fill: Boolean = false,
                        iconRes: Int? = null, distribution: Boolean = false) {
    CardBox(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (iconRes != null) { ProIcon(iconRes, if (distribution) 42.dp else 46.dp); Spacer(Modifier.width(10.dp)) }
            Column(Modifier.weight(1f)) {
                Text(title, color = SharanTheme.TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                if (!distribution) Text(sub, color = Muted, fontSize = 12.sp, maxLines = 1)
            }
        }
        Spacer(Modifier.height(if (distribution) 6.dp else 8.dp))
        Text(value, color = SharanTheme.TextMain,
            fontSize = when { value.length > 10 -> 23.sp; value.length > 8 -> 26.sp
                distribution -> 30.sp; else -> 32.sp },
            fontWeight = FontWeight.Bold, maxLines = 1)
        if (fill) Spacer(Modifier.weight(1f))
        if (!distribution) {
            Text(note, color = noteColor, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Spacer(Modifier.height(8.dp))
        } else Spacer(Modifier.height(6.dp))
        MiniBar(frac)
    }
}

@Composable
private fun VehicleScreen(store: Store, settings: Settings, trips: List<TripSummary>,
                          chartSensor: String, wide: Boolean = true,
                          onChartSensor: (String) -> Unit) {
    val state = ObdManager.state
    val shortShare = if (trips.isEmpty()) null else
        trips.count { it.type == TripType.URBANO_CURTO } * 100.0 / trips.size
    val alerts = buildAlerts(
        state.dpf, state.phase, state.stoppedRegenerating, state.dtcs?.size,
        state.coolantC.value, state.voltage.value, shortShare, state.connected,
    )
    val dpfPct = DpfDisplay.sootPercent(state.dpf.sootGrams.value)
    val oilTemp = state.sensorValues["oleo"]?.value ?: state.cluster.oilTempC.value
    // Revisão: leitura quadrante ou estimativa calibrada etiquetada.
    val currentKm = state.vehicle.odometerKm.value?.toDoubleOrNull() ?: settings.odometerKm
    val avgSpeed = trips.takeIf { it.isNotEmpty() }?.map { it.avgSpeedKmh }?.average()
    val spanDays = trips.takeIf { it.size > 1 }?.let {
        ((it.maxOf { t -> t.startedAtMs } - it.minOf { t -> t.startedAtMs }) / 86_400_000.0)
            .coerceAtLeast(1.0) }
    val kmPerDay = spanDays?.let { d -> trips.sumOf { it.distanceKm } / d }
    val wear = OilWearModel.estimate(currentKm, settings.lastOilChangeKm,
        settings.serviceIntervalKm, shortShare, avgSpeed, kmPerDay, spanDays)
    val svcKm = state.cluster.oilServiceKm.value ?: wear?.remainingKm
    val svcDays = state.cluster.oilServiceDays.value ?: wear?.remainingDays
    val est = RegenForecast.estimate(state.dpf.sootGrams.value, state.dpf.kmSinceRegen.value,
        state.phase == RegenPhase.ATIVA || state.phase == RegenPhase.PROVAVEL)

    @Composable
    fun gaugeCard(title: String, sub: String, gauge: @Composable () -> Unit, modifier: Modifier) {
        CardBox(modifier) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, color = SharanTheme.TextMain, fontSize = if (wide) 20.sp else 15.sp,
                        fontWeight = FontWeight.Bold, maxLines = 1)
                    if (!wide) Text(sub, color = Muted, fontSize = 12.sp, maxLines = 1)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) { gauge() }
        }
    }
    @Composable
    fun cardsRow() {
        Row(Modifier.fillMaxWidth().height(122.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            VehicleCard(Modifier.weight(1f).fillMaxHeight(), "Líquido", "Arrefecimento",
                "${fmt(state.coolantC.value, 0)} °C",
                if (state.coolantC.value == null) "Sem leitura" else "Normal",
                state.coolantC.value?.let { (it / 120).toFloat() },
                if (state.coolantC.value == null) Grey else Green, iconRes = R.drawable.ic_coolant, distribution = true)
            VehicleCard(Modifier.weight(1f).fillMaxHeight(), "Óleo", "Temperatura",
                "${fmt(oilTemp, 0)} °C",
                if (oilTemp == null) "Sem leitura" else "Normal",
                oilTemp?.let { (it / 150).toFloat() },
                if (oilTemp == null) Grey else Green, iconRes = R.drawable.ic_oil, distribution = true)
            VehicleCard(Modifier.weight(1f).fillMaxHeight(), "DPF", "Filtro de partículas",
                dpfPct?.let { "${fmt(it, 0)} %" } ?: "— %",
                when { state.phase == RegenPhase.ATIVA -> "A regenerar"
                    est == null -> "Sem leitura"
                    est.midKm == 0.0 -> "Regeneração agora"
                    else -> "Próx. ≈ ${fmt(est.lowKm, 0)}–${fmt(est.highKm, 0)} km (hip. 18,5 g)" },
                dpfPct?.let { (it / 100).toFloat() },
                when { state.phase == RegenPhase.ATIVA -> Red
                    (dpfPct ?: 0.0) >= 70 -> Amber else -> Green }, iconRes = R.drawable.ic_dpf_honey, distribution = true)
            VehicleCard(Modifier.weight(1f).fillMaxHeight(), "AdBlue", "Litros ECU",
                state.dpf.adblueLitres.value?.let { "${fmt(it, 1)} L" } ?: "— L",
                state.dpf.adblueLevelPct.value?.let { "${fmt(it, 0)} % PID 85" } ?: "Sem leitura",
                AdBlueDisplay.display(state.dpf.adblueLitres.value,
                    state.dpf.adblueLevelPct.value, state.dpf.adblueRangeKm.value,
                    settings.adblueTankLitres).barFrac,
                if (state.dpf.adblueLitres.value == null) Grey else Green, iconRes = R.drawable.ic_adblue, distribution = true)
            VehicleCard(Modifier.weight(1f).fillMaxHeight(), "Revisão", "Próxima manutenção",
                svcKm?.let { "≈ ${fmt(it, 0)} km" } ?: "— km",
                svcDays?.let { "ou ≈ ${fmt(it, 0)} dias · estimativa" } ?: "Estimativa calibrada",
                svcKm?.let { (1 - it / 30000).toFloat() }, Amber, iconRes = R.drawable.ic_service, distribution = true)
            VehicleCard(Modifier.weight(1f).fillMaxHeight(), "DTC", "Códigos de erro",
                when { state.dtcs == null -> "—"; state.dtcs.isEmpty() -> "Sem erros"
                    else -> "${state.dtcs.size} erro(s)" },
                if (state.dtcs == null) "Sem leitura" else "${state.dtcs.size} códigos",
                if (state.dtcs.isNullOrEmpty()) 1f else 0.2f,
                when { state.dtcs == null -> Grey; state.dtcs.isEmpty() -> Green else -> Red }, iconRes = R.drawable.ic_dtc, distribution = true)
        }
    }

    if (wide) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                gaugeCard("Rotação do motor", "RPM", {
                    CockpitGauge("Rotações", state.rpm.value, 6000.0, "rpm",
                        InstantConsumption.format(state.fuelRateLh.value, state.speedKmh.value, approx = !state.fuelRateMeasured),
                        listOf("0","1","2","3","4","5","6"), Modifier.fillMaxHeight())
                }, Modifier.weight(1f).fillMaxHeight())
                CockpitChart(store, chartSensor, onChartSensor,
                    Modifier.weight(1.42f).fillMaxHeight(), wide = true)
                gaugeCard("Velocidade", if ((state.speedKmh.value ?: 0.0) > 0) "Em andamento" else "Veículo parado", {
                    CockpitGauge("Velocidade", state.speedKmh.value, 240.0, "km/h",
                        "Autonomia ${fmt(state.dpf.fuelRangeKm.value, 0)} km",
                        listOf("0","40","80","120","160","200","240"), Modifier.fillMaxHeight())
                }, Modifier.weight(1f).fillMaxHeight())
            }
            Spacer(Modifier.height(14.dp))
            cardsRow()
        }
    } else {
        // Telemóvel: adaptação livre, mesma identidade, sem comprimir.
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                gaugeCard("Rotação", "RPM", {
                    CockpitGauge("Rotações", state.rpm.value, 6000.0, "rpm",
                        InstantConsumption.format(state.fuelRateLh.value, state.speedKmh.value, approx = !state.fuelRateMeasured),
                        listOf("0","1","2","3","4","5","6"), Modifier.fillMaxWidth(), compact = true)
                }, Modifier.weight(1f))
                gaugeCard("Velocidade", "km/h", {
                    CockpitGauge("Velocidade", state.speedKmh.value, 240.0, "km/h",
                        "Autonomia ${fmt(state.dpf.fuelRangeKm.value, 0)} km",
                        listOf("0","40","80","120","160","200","240"), Modifier.fillMaxWidth(), compact = true)
                }, Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            CockpitChart(store, chartSensor, onChartSensor,
                Modifier.fillMaxWidth().height(300.dp), wide = false)
            Spacer(Modifier.height(10.dp))
            // Cartões 2 por linha no telemóvel.
            val cards = listOf<@Composable (Modifier) -> Unit>(
                { m -> VehicleCard(m, "Líquido", "Arrefecimento", "${fmt(state.coolantC.value, 0)} °C",
                    if (state.coolantC.value == null) "Sem leitura" else "Normal",
                    state.coolantC.value?.let { (it / 120).toFloat() }) },
                { m -> VehicleCard(m, "Óleo", "Temperatura", "${fmt(oilTemp, 0)} °C",
                    if (oilTemp == null) "Sem leitura" else "Normal",
                    oilTemp?.let { (it / 150).toFloat() }) },
                { m -> VehicleCard(m, "DPF", "Fuligem", dpfPct?.let { "${fmt(it, 0)} %" } ?: "— %",
                    est?.let { "Próx. ≈ ${fmt(it.lowKm, 0)}–${fmt(it.highKm, 0)} km" } ?: "Sem leitura",
                    dpfPct?.let { (it / 100).toFloat() }, Amber) },
                { m -> VehicleCard(m, "AdBlue", "Litros ECU",
                    state.dpf.adblueLitres.value?.let { "${fmt(it, 1)} L" } ?: "— L",
                    state.dpf.adblueLevelPct.value?.let { "${fmt(it, 0)} % PID 85" } ?: "Sem leitura",
                    AdBlueDisplay.display(state.dpf.adblueLitres.value,
                        state.dpf.adblueLevelPct.value, state.dpf.adblueRangeKm.value,
                        settings.adblueTankLitres).barFrac) },
                { m -> VehicleCard(m, "Revisão", "Manutenção", svcKm?.let { "≈ ${fmt(it, 0)} km" } ?: "— km",
                    svcDays?.let { "ou ≈ ${fmt(it, 0)} dias" } ?: "Estimativa", null, Amber) },
                { m -> VehicleCard(m, "DTC", "Erros",
                    when { state.dtcs == null -> "—"; state.dtcs.isEmpty() -> "Sem erros"
                        else -> "${state.dtcs.size} erro(s)" },
                    if (state.dtcs == null) "Sem leitura" else "${state.dtcs.size} códigos", 1f) },
            )
            cards.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { it(Modifier.weight(1f)) }
                    repeat((if (wide) 3 else 2) - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            if (alerts.isNotEmpty()) CardBox(alert = alerts.first().severity > 0) {
                Label("Alertas e anomalias")
                alerts.forEach {
                    Text(it.title, color = SharanTheme.TextMain, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 8.dp))
                    Text(it.detail, color = Muted, fontSize = 14.sp)
                }
            }
            state.anchorStaleDiffKm?.let { diff ->
                Text("Âncora do odómetro desatualizada (${fmt(diff, 0)} km face ao registo manual) — confirma os km em Configuração. Sem km inventados.",
                    color = Amber, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(top = 10.dp))
            }
            Text("Odómetro ${state.vehicle.odometerKm.value ?: "—"} km (${state.vehicle.odometerKm.sourceLabel}) · " +
                "fuligem ${fmt(state.dpf.sootGrams.value, 2)} g · ${fmt(state.dpf.kmSinceRegen.value, 1)} km desde regen.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
        }
    }
}

@Composable
private fun Stat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = SharanTheme.TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(label, color = Muted, fontSize = 12.sp)
    }
}

private fun sourceLabel(r: Reading): String = when (r.source) {
    Source.ECU -> "ECU real"; Source.ECU_UDS -> "ECU (UDS DPF)"
    Source.ESTIMATIVA -> "estimativa ≈"; Source.SEM_LEITURA -> "sem leitura"
}

@Composable
private fun TripScreen(trips: List<TripSummary>, globalAvg: Double?,
                       calibration: Double?, fuelCount: Int,
                       initialOdometerKm: Double, wide: Boolean = true,
                       onFuelSaved: (Double, Double) -> Unit) {
    // Viagem opção B sem mapa (3.0.9): KPIs baixos, gráfico eco
    // condução centro, eco/tipos + últimas 4 em baixo.
    val state = ObdManager.state
    var periodDays by remember { mutableStateOf(1) } // Hoje: viagem atual/dia
    val now = System.currentTimeMillis()
    // 3.0.10 bug Hoje: viagem em curso (ligada, ainda não fechada) e
    // terminada hoje contam nos KPIs; sem ligação, só registos do dia.
    val currentTrip = if (state.connected &&
            (state.tripDistanceKm > 0.0 || state.tripDurationMin > 0.0))
        TripPeriod.Current(state.tripDistanceKm, state.tripDurationMin,
            state.tripLitres) else null
    val period = TripPeriod.tripsInPeriod(trips, periodDays, now)
    val kpiData = TripPeriod.kpis(trips, periodDays, now, currentTrip)
    val distKm = kpiData.distanceKm
    val durationMin = kpiData.durationMin
    val avgSpeed = kpiData.avgSpeedKmh
    val periodAvg = kpiData.avgL100?.let { avg ->
        calibration?.takeIf { it in 0.5..1.5 }?.let { avg * it } ?: avg }
    val globalCal = Consumption.calibratedGlobalAverage(trips, globalAvg, calibration)
    val eco = EcoScore.score(trips, globalCal)
    val ecoHist = EcoScore.history(trips, 10)
    val typeBase = period
    val totalDist = typeBase.sumOf { it.distanceKm }.coerceAtLeast(0.001)
    val urban = typeBase.sumOf { it.distanceKm * it.urbanPct / 100 } / totalDist * 100
    val road = typeBase.sumOf { it.distanceKm * it.roadPct / 100 } / totalDist * 100
    val motorway = typeBase.sumOf { it.distanceKm * it.motorwayPct / 100 } / totalDist * 100
    var showFuel by remember { mutableStateOf(false) }
    if (showFuel) AlertDialog(onDismissRequest = { showFuel = false },
        title = { Text("Registar abastecimento") },
        text = { FuelEntryCard(fuelCount, initialOdometerKm) { l, k ->
            onFuelSaved(l, k); showFuel = false } },
        confirmButton = { TextButton(onClick = { showFuel = false }) { Text("Fechar") } })

    @Composable
    fun periodSelector() {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(1 to "Hoje", 7 to "7 dias", 30 to "30 dias").forEach { (d, label) ->
                val active = periodDays == d
                Box(Modifier.background(if (active) Brush.verticalGradient(
                        listOf(Color(0xFF128FE0), Color(0xFF04315F))) else
                        Brush.verticalGradient(listOf(Color(0xFF05264E), Color(0xFF031633))),
                        RoundedCornerShape(10.dp))
                    .border(1.dp, if (active) Accent else BorderBlue.copy(alpha = 0.6f),
                        RoundedCornerShape(10.dp))
                    .clickable { periodDays = d }
                    .padding(horizontal = 16.dp, vertical = 7.dp)) {
                    Text(label, color = if (active) SharanTheme.TextMain else Muted,
                        fontSize = 14.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
    @Composable
    fun kpis(modifier: Modifier = Modifier, compact: Boolean = false) {
        val timeText = if (!kpiData.hasData) "—"
            else "${(durationMin / 60).toInt()}h ${fmt(durationMin % 60, 0)}m"
        if (wide) Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            KpiCard(Modifier.weight(1f).fillMaxHeight(), R.drawable.ic_pin, "Distância",
                if (!kpiData.hasData) "—" else fmt(distKm, 0), "km",
                (distKm / 500).toFloat().takeIf { kpiData.hasData }, compact)
            KpiCard(Modifier.weight(1f).fillMaxHeight(), R.drawable.ic_chart, "Tempo",
                timeText, "", (durationMin / 600).toFloat().takeIf { kpiData.hasData }, compact)
            KpiCard(Modifier.weight(1f).fillMaxHeight(), R.drawable.ic_gauge, "Velocidade média",
                fmt(avgSpeed, 0), "km/h", avgSpeed?.let { (it / 120).toFloat() }, compact)
            KpiCard(Modifier.weight(1f).fillMaxHeight(), R.drawable.ic_fuel, "Consumo médio ≈",
                fmt(periodAvg), "L/100", periodAvg?.let { (it / 15).toFloat() }, compact)
        } else Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                KpiCard(Modifier.weight(1f), R.drawable.ic_pin, "Distância",
                    if (!kpiData.hasData) "—" else fmt(distKm, 0), "km",
                    (distKm / 500).toFloat().takeIf { kpiData.hasData }, compact)
                KpiCard(Modifier.weight(1f), R.drawable.ic_chart, "Tempo",
                    timeText, "", (durationMin / 600).toFloat().takeIf { kpiData.hasData }, compact)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                KpiCard(Modifier.weight(1f), R.drawable.ic_gauge, "Vel. média",
                    fmt(avgSpeed, 0), "km/h", avgSpeed?.let { (it / 120).toFloat() }, compact)
                KpiCard(Modifier.weight(1f), R.drawable.ic_fuel, "Consumo médio ≈",
                    fmt(periodAvg), "L/100", periodAvg?.let { (it / 15).toFloat() }, compact)
            }
        }
    }
    @Composable
    fun ecoChart(modifier: Modifier = Modifier, compact: Boolean = false) {
        // 3.0.9: cabeçalho de uma linha (título+legenda+pontuação) para
        // a área de plotagem ficar grande e legível no K706, como na
        // imagem opção B. Eixo 0–100 de 20 em 20, meta 70 tracejada
        // com rótulo, pontos grandes.
        CardBox(modifier.fillMaxWidth(), contentPadding = PaddingValues(
            horizontal = 14.dp, vertical = if (compact) 8.dp else 10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Eco condução", color = SharanTheme.TextMain,
                    fontSize = if (wide) 20.sp else 18.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1)
                Spacer(Modifier.width(8.dp)); ProIcon(R.drawable.ic_eco, 24.dp)
                if (wide) Text("  ·  pontuação por viagem ≈", color = Muted,
                    fontSize = 12.sp, maxLines = 1)
                Spacer(Modifier.weight(1f))
                Text("● Pontuação Eco   - - Meta 70", color = Muted,
                    fontSize = 12.sp, maxLines = 1)
                eco?.let {
                    Spacer(Modifier.width(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.background(Brush.verticalGradient(
                            listOf(Color(0xFF0B4E8F), Color(0xFF04244D))), RoundedCornerShape(10.dp))
                            .border(1.dp, Accent, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 3.dp)) {
                        Text(it.score.toString(), color = SharanTheme.TextMain,
                            fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        Text("  Eco ≈", color = Muted, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
            if (ecoHist.size < 2) {
                Box(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp),
                    contentAlignment = Alignment.Center) {
                    Text("Sem viagens suficientes para o gráfico eco.",
                        color = Muted, fontSize = 16.sp)
                }
            } else {
                Row(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp)) {
                    Column(Modifier.width(30.dp).fillMaxHeight(),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.End) {
                        listOf("100", "80", "60", "40", "20", "0").forEach {
                            Text(it, color = Muted, fontSize = 11.sp, maxLines = 1) }
                    }
                    BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()
                        .padding(start = 8.dp)) {
                        val plotH = maxHeight
                        Canvas(Modifier.fillMaxSize()) {
                            // Grelha de 20 em 20 (0–100).
                            for (g in 0..5) drawLine(Color(0xFF123A5E),
                                Offset(0f, size.height * g / 5),
                                Offset(size.width, size.height * g / 5), 1f)
                            // Meta 70 tracejada.
                            val metaY = size.height * (1f - 0.70f)
                            var x = 0f
                            while (x < size.width) {
                                drawLine(Color(0xFF2FE6A7).copy(alpha = 0.75f),
                                    Offset(x, metaY),
                                    Offset(minOf(x + 14f, size.width), metaY), 2.5f)
                                x += 24f
                            }
                            // Pontos com margem lateral: primeiro/último
                            // nunca cortados na borda do cartão.
                            val inset = 14f
                            val stepX = (size.width - 2 * inset) /
                                (ecoHist.size - 1).coerceAtLeast(1)
                            fun pt(i: Int, score: Int) = Offset(inset + i * stepX,
                                size.height - (score / 100f) * (size.height - 20f) - 10f)
                            val path = Path()
                            ecoHist.forEachIndexed { i, (_, sc) ->
                                val o = pt(i, sc)
                                if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
                            }
                            val fill = Path().apply { addPath(path)
                                lineTo(inset + (ecoHist.size - 1) * stepX, size.height)
                                lineTo(inset, size.height); close() }
                            drawPath(fill, Brush.verticalGradient(listOf(
                                Color(0xFF2FE6A7).copy(alpha = 0.38f), Color.Transparent)))
                            for (i in 3 downTo 1) drawPath(path,
                                Color(0xFF2FE6A7).copy(alpha = 0.13f * i),
                                style = Stroke(4f + i * 3.2f, cap = StrokeCap.Round))
                            drawPath(path, Brush.horizontalGradient(
                                listOf(Color(0xFF19BFFF), Color(0xFF2FE6A7))),
                                style = Stroke(4f, cap = StrokeCap.Round))
                            ecoHist.forEachIndexed { i, (_, sc) ->
                                val o = pt(i, sc)
                                drawCircle(Color(0xFF2FE6A7).copy(alpha = 0.35f), 13f, o)
                                drawCircle(Color(0xFF9FE8FF), 6f, o)
                                drawCircle(Color.White, 2.6f, o)
                            }
                        }
                        // Rótulo da meta junto à linha tracejada (70%).
                        Text("Meta 70", color = Color(0xFF2FE6A7), fontSize = 11.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1,
                            modifier = Modifier.align(Alignment.TopEnd)
                                .padding(top = (plotH * 0.30f - 18.dp)
                                    .coerceAtLeast(0.dp), end = 2.dp))
                    }
                }
                Row(Modifier.fillMaxWidth().padding(start = 38.dp, top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    ecoHist.forEach { (t, _) ->
                        Text(java.text.SimpleDateFormat("dd/MM", PT_LOCALE)
                            .format(java.util.Date(t.startedAtMs)),
                            color = Muted, fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
        }
    }
    @Composable
    fun ecoTipos(modifier: Modifier = Modifier, compact: Boolean = false) {
        // 3.0.9: medidor e tipos dimensionados para caberem na linha
        // inferior sem corte (na foto K706 só se via «Urbano»).
        CardBox(modifier.fillMaxWidth(), contentPadding = PaddingValues(
            horizontal = 14.dp, vertical = if (compact) 8.dp else 10.dp)) {
            Row(Modifier.fillMaxWidth()
                    .then(if (wide) Modifier.fillMaxHeight() else Modifier),
                verticalAlignment = Alignment.CenterVertically) {
                Box(contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(when {
                        compact -> 84.dp; wide -> 104.dp; else -> 104.dp })) {
                        drawArc(Color(0xFF0E3A66), 135f, 270f, false,
                            style = Stroke(12f, cap = StrokeCap.Round))
                        eco?.let { drawArc(Brush.sweepGradient(
                            listOf(Color(0xFF19BFFF), Color(0xFF2FE6A7))),
                            135f, 270f * it.score / 100f, false,
                            style = Stroke(12f, cap = StrokeCap.Round)) }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(eco?.score?.toString() ?: "—", color = SharanTheme.TextMain,
                            fontSize = if (compact) 30.sp else 36.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1)
                        Text("Eco ≈", color = Muted, fontSize = 12.sp, maxLines = 1)
                    }
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.dp)) {
                    listOf(Triple("Urbano", urban, Accent), Triple("Estrada", road, Color(0xFF2FE6A7)),
                        Triple("Autoestrada", motorway, Green)).forEach { (label, pct, color) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(label, color = SharanTheme.TextMain, fontSize = 14.sp,
                                modifier = Modifier.width(96.dp), maxLines = 1)
                            Box(Modifier.weight(1f)) {
                                MiniBar(if (typeBase.isEmpty()) null else (pct / 100).toFloat(),
                                    color, heightDp = 8)
                            }
                            Text(if (typeBase.isEmpty()) "—" else "${fmt(pct, 0)}%",
                                color = SharanTheme.TextMain, fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.width(50.dp).padding(start = 10.dp), maxLines = 1)
                        }
                    }
                }
            }
        }
    }
    @Composable
    fun ultimas(modifier: Modifier = Modifier, compact: Boolean = false) {
        // 3.0.9 largo: botão de abastecimento na linha do título e
        // linhas compactas, para as 4 viagens caberem sem corte
        // (na foto K706 o cartão aparecia vazio). Telemóvel mantém
        // botão largo em baixo (rolável, sem comprimir).
        val last = TripHistory.last(trips, 4)
        CardBox(modifier.fillMaxWidth(), contentPadding = PaddingValues(
            horizontal = 14.dp, vertical = if (compact) 8.dp else 10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Label("Últimas viagens")
                if (wide) {
                    Spacer(Modifier.weight(1f))
                    Button(onClick = { showFuel = true },
                        modifier = Modifier.height(if (compact) 32.dp else 38.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp)) {
                        ProIcon(R.drawable.ic_fuel, 22.dp); Spacer(Modifier.width(8.dp))
                        Text("Registar abastecimento", fontSize = 14.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            }
            if (last.isEmpty()) Text("Sem viagens registadas.", color = Muted,
                fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
            else {
                if (!compact) Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                    Text("Data", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1.1f))
                    Text("Distância", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Text("Vel. média", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    Text("Consumo ≈", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                }
                last.forEach { t ->
                    Row(Modifier.fillMaxWidth().padding(top = if (compact) 5.dp else 7.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(java.text.SimpleDateFormat("dd/MM HH:mm", PT_LOCALE)
                            .format(java.util.Date(t.startedAtMs)),
                            color = SharanTheme.TextMain,
                            fontSize = if (compact) 14.sp else 16.sp,
                            fontWeight = FontWeight.Bold, modifier = Modifier.weight(1.1f), maxLines = 1)
                        Text("${fmt(t.distanceKm)} km", color = SharanTheme.TextMain,
                            fontSize = if (compact) 14.sp else 16.sp,
                            modifier = Modifier.weight(1f), maxLines = 1)
                        Text(TripHistory.avgSpeedKmh(t)?.let { "${fmt(it, 0)} km/h" } ?: "—",
                            color = SharanTheme.TextMain,
                            fontSize = if (compact) 14.sp else 16.sp,
                            modifier = Modifier.weight(1f), maxLines = 1)
                        Text(t.consumptionL100?.let { "≈ ${fmt(it)} L/100" } ?: "—",
                            color = SharanTheme.TextMain,
                            fontSize = if (compact) 14.sp else 16.sp,
                            modifier = Modifier.weight(1f), maxLines = 1)
                    }
                }
            }
            if (!wide) {
                Spacer(Modifier.height(12.dp))
                Button(onClick = { showFuel = true },
                    modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    ProIcon(R.drawable.ic_fuel, 28.dp); Spacer(Modifier.width(10.dp))
                    Text("Registar abastecimento", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    if (wide) {
        // 3.0.9 (foto K706 + imagem opção B): KPIs baixos (72/64dp,
        // era 122), gráfico e linha inferior dividem o resto na razão
        // da imagem (1,12:1). Ecrã largo muito baixo (<400dp de menu)
        // rola com alturas fixas em vez de esmagar.
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val h = maxHeight.value
            val compact = h < TripLayout.COMPACT_BELOW_DP
            @Composable
            fun content(scroll: Boolean) {
                Column(if (scroll) Modifier.fillMaxSize()
                        .verticalScroll(rememberScrollState())
                    else Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically) {
                        periodSelector()
                    }
                    Spacer(Modifier.height(TripLayout.GAP_DP.dp))
                    kpis(Modifier.height(TripLayout.kpiHeightDp(h).dp), compact)
                    Spacer(Modifier.height(TripLayout.GAP_DP.dp))
                    if (scroll) ecoChart(Modifier.height(190.dp), compact = true)
                    else ecoChart(Modifier.weight(TripLayout.CHART_WEIGHT), compact)
                    Spacer(Modifier.height(TripLayout.GAP_DP.dp))
                    Row((if (scroll) Modifier.height(180.dp)
                         else Modifier.weight(TripLayout.BOTTOM_WEIGHT))
                        .fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ecoTipos(Modifier.weight(1f).fillMaxHeight(), compact)
                        ultimas(Modifier.weight(1.12f).fillMaxHeight(), compact)
                    }
                }
            }
            content(scroll = h < TripLayout.SCROLL_BELOW_DP)
        }
    } else {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            periodSelector()
            kpis()
            ecoChart(Modifier.height(300.dp))
            ecoTipos()
            ultimas()
        }
    }
}

@Composable
private fun DiagScreen(store: Store, settings: Settings, wide: Boolean = false,
                       driveAuthorized: Boolean = false,
                       onAuthorizeDriveFolder: () -> Unit = {},
                       onDriveDone: () -> Unit = {},
                       onSettings: (Settings) -> Unit) {
    // 3.0.10 (fotos telemóvel 26/12): sem zona de título; cartões e
    // textos menores sem truncar, sem legendas fonte/confiança (ficam
    // no log/relatório; estimativa etiquetada ≈ no valor); botões
    // compactos 2x2 no telemóvel com feedback visível imediato e
    // resultado claro mesmo sem ligação.
    val s = ObdManager.state
    val context = LocalContext.current
    var showSensors by remember { mutableStateOf(false) }
    var chartId by remember { mutableStateOf<String?>(null) }
    var diagNote by remember { mutableStateOf("") }
    var preventive by remember { mutableStateOf<List<String>>(emptyList()) }
    var preventiveBusy by remember { mutableStateOf(false) }
    var dtcPending by remember { mutableStateOf(false) }
    var driveBusy by remember { mutableStateOf(false) }
    val selected = SensorCatalog.sanitize(settings.diagSensors)
    // Diagnóstico preventivo 3.0.6: a cada 50 km ou a pedido, nunca
    // em tempo real. Distância acumulada própria (viagens+atual).
    fun runPreventive(trigger: String) {
        if (preventiveBusy) {
            diagNote = "Preventivo já a analisar…"; return
        }
        preventiveBusy = true
        diagNote = "Preventivo a analisar…"
        val st = ObdManager.state
        UiBackground.store.execute {
            val totalKm = store.trips().sumOf { it.distanceKm } + st.tripDistanceKm
            val acc = store.preventiveAccumulatedKm(totalKm)
            val history = try { SensorSeries.parse(store.sensorSeriesLines()) }
                catch (_: Exception) { emptyList() }
            val result = PreventiveDiag.analyze(PreventiveDiag.Input(
                rpm = st.rpm.value, speedKmh = st.speedKmh.value,
                coolantC = st.coolantC.value,
                oilC = st.sensorValues["oleo"]?.value ?: st.cluster.oilTempC.value,
                voltageV = st.voltage.value, fuelRateLh = st.fuelRateLh.value,
                sootG = st.dpf.sootGrams.value, kmSinceRegen = st.dpf.kmSinceRegen.value,
                diffPressureKpa = st.dpf.diffPressureKpa.value,
                exhaustC = st.dpf.exhaustTempC.value,
                ashG = AshDisplay.grams(st.dpf.ashGrams.value, st.dpf.ashLitres.value)?.first,
                adbluePct = st.dpf.adblueLevelPct.value,
                adblueRangeKm = st.dpf.adblueRangeKm.value,
                railBar = st.sensorValues["rail"]?.value?.div(100.0),
                turboBar = st.sensorValues["turbo"]?.value,
                regenActive = st.dpf.regenActiveConfirmed,
                dtcs = st.dtcs, tripAvgL100 = st.tripAvgL100,
                tripDistanceKm = st.tripDistanceKm, history = history,
            ), System.currentTimeMillis(), trigger)
            val lines = result.summaryLines()
            store.savePreventive(acc, lines)
            UiBackground.postMain {
                preventive = lines; preventiveBusy = false
                diagNote = when (result.worst) {
                    PreventiveDiag.Severity.ALERTA -> "Preventivo: ALERTA — ver abaixo."
                    PreventiveDiag.Severity.ATENCAO -> "Preventivo: atenção — ver abaixo."
                    PreventiveDiag.Severity.INFO ->
                        if (st.connected) "Preventivo: sem desvios."
                        else "Preventivo feito com últimos dados (sem ligação): sem desvios."
                }
            }
        }
    }
    LaunchedEffect(s.tripDistanceKm.toInt(), s.connected) {
        if (s.connected && preventive.isEmpty()) {
            UiBackground.store.execute {
                val totalKm = store.trips().sumOf { it.distanceKm } + s.tripDistanceKm
                val acc = store.preventiveAccumulatedKm(totalKm)
                val last = store.preventiveLastRoutineKm()
                if (PreventiveDiag.due(acc, last, neverRan = last == null))
                    UiBackground.postMain { runPreventive("50 km") }
                else {
                    val saved = store.preventiveResultLines()
                    if (saved.isNotEmpty()) UiBackground.postMain { preventive = saved }
                }
            }
        }
    }
    LaunchedEffect(s.moduleScanProgress, s.moduleScanBusy) {
        if (s.moduleScanProgress.isNotEmpty()) diagNote = s.moduleScanProgress
    }
    // Resultado da leitura de erros pedida: nota clara ao chegar.
    LaunchedEffect(s.dtcs, s.connected, dtcPending) {
        if (dtcPending) {
            when {
                !s.connected -> {
                    dtcPending = false
                    diagNote = "Sem ligação à ECU — liga primeiro no interruptor ECU. Sem leitura de erros."
                }
                s.dtcs != null -> {
                    dtcPending = false
                    diagNote = if (s.dtcs.isEmpty()) "Erros lidos: sem erros."
                        else "Erros lidos: ${s.dtcs.size} código(s) — ver caixa de erros."
                }
            }
        }
    }
    if (showSensors) {
        AlertDialog(onDismissRequest = {
                showSensors = false
                diagNote = "Sensores nos cartões: ${selected.size} de ${SensorCatalog.MAX_CARDS}."
            },
            title = { Text("Sensores nos cartões (máx. 6)") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Toca para alternar. Só os selecionados são lidos. " +
                        "«Por validar» ainda sem código/escala com fonte — não lê nem inventa.",
                        color = Muted, fontSize = 12.sp)
                    SensorCatalog.ALL.forEach { def ->
                        val on = def.id in selected
                        Row(Modifier.fillMaxWidth()
                            .clickable(enabled = def.validated) {
                                val next = when {
                                    on -> selected - def.id
                                    selected.size >= SensorCatalog.MAX_CARDS -> selected
                                    else -> selected + def.id
                                }
                                if (next.isNotEmpty() && next != selected)
                                    onSettings(settings.copy(diagSensors = next))
                                else if (!on && selected.size >= SensorCatalog.MAX_CARDS)
                                    diagNote = "Máximo de 6 sensores: desmarca um primeiro."
                            }
                            .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = on, onCheckedChange = null,
                                enabled = def.validated)
                            Text(def.label + when {
                                    !def.validated -> " · por validar"
                                    def.note.isNotEmpty() -> " · ${def.note}"
                                    else -> ""
                                },
                                color = if (def.validated) SharanTheme.TextMain else Grey,
                                fontSize = 14.sp)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = {
                showSensors = false
                diagNote = "Sensores nos cartões: ${selected.size} de ${SensorCatalog.MAX_CARDS}."
            }) { Text("Fechar") } })
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        // 6 cartões iguais 2x3 telemóvel / 3x2 largo, compactos.
        val dpf = if (s.showingLastSession) s.dpf else s.dpf.expired(System.currentTimeMillis())
        fun shortLabel(id: String, fallback: String): String = when (id) {
            "escape" -> "Temperatura escape"
            "dpf" -> "Estado do DPF"
            "binario", "binario_nm" -> "Binário"
            "adblue_nivel", "adblue_consumo" -> "AdBlue"
            "carga" -> "Carga do motor"
            "bateria" -> "Bateria"
            "liquido" -> "Líquido"
            "oleo" -> "Temperatura óleo"
            "caudal" -> "Caudal gasóleo"
            "nivel_gasoleo" -> "Nível gasóleo"
            "autonomia_gasoleo" -> "Autonomia gasóleo"
            "pressao_dif" -> "Pressão diferencial"
            "km_regen" -> "Km desde regeneração"
            "fuligem" -> "Fuligem calculada"
            "fuligem_medida" -> "Fuligem medida"
            "cinzas" -> "Cinzas DPF"
            "rail" -> "Pressão rail"
            "ambiente" -> "Temperatura ambiente"
            "admissao" -> "Temperatura admissão"
            else -> fallback.replaceFirstChar { it.uppercase() }
        }
        fun card(id: String): Triple<String, String, Reading> {
            val def = SensorCatalog.byId(id)!!
            val label = shortLabel(id, def.label)
            return when (id) {
                "rpm" -> Triple(fmt(s.rpm.value, 0), label, s.rpm)
                "escape" -> Triple("${fmt(dpf.exhaustTempC.value, 0)} °C", label, dpf.exhaustTempC)
                "liquido" -> Triple("${fmt(s.coolantC.value, 0)} °C", label, s.coolantC)
                "bateria" -> Triple("${fmt(s.voltage.value, 1)} V", label, s.voltage)
                "caudal" -> Triple(InstantConsumption.format(s.fuelRateLh.value, s.speedKmh.value, approx = !s.fuelRateMeasured),
                    label, s.fuelRateLh)
                "velocidade" -> Triple("${fmt(s.speedKmh.value, 0)} km/h", label, s.speedKmh)
                "dpf" -> {
                    val pct = DpfDisplay.sootPercent(dpf.sootGrams.value)
                    Triple("${pct?.let { fmt(it, 0) + "%" } ?: "—%"} · ${fmt(dpf.kmSinceRegen.value, 1)} km",
                        label, dpf.sootGrams)
                }
                "nivel_gasoleo" -> {
                    val est = if (dpf.fuelLevelLitres.value == null)
                        FuelEstimate.fromRange(dpf.fuelRangeKm.value, s.tripAvgL100) else null
                    if (est != null) Triple("≈ ${fmt(est.litres, 0)} L",
                        label, dpf.fuelRangeKm)
                    else Triple("${fmt(dpf.fuelLevelPct.value, 0)} %",
                        label, dpf.fuelLevelPct)
                }
                "fuligem" -> Triple("${fmt(dpf.sootGrams.value, 2)} g", label, dpf.sootGrams)
                "pressao_dif" -> Triple("${fmt(dpf.diffPressureKpa.value, 1)} kPa", label, dpf.diffPressureKpa)
                "km_regen" -> Triple("${fmt(dpf.kmSinceRegen.value, 1)} km", label, dpf.kmSinceRegen)
                "cinzas" -> {
                    val g = AshDisplay.grams(dpf.ashGrams.value, dpf.ashLitres.value)
                    Triple("${if (g?.second == true) "≈ " else ""}${fmt(g?.first, 0)} g",
                        label, dpf.ashGrams)
                }
                else -> {
                    val r = s.sensorValues[id] ?: Reading.NONE
                    Triple("${fmt(r.value, def.decimals)} ${def.unit}".trim(), label, r)
                }
            }
        }
        selected.chunked(if (wide) 3 else 2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(bottom = 10.dp)
                    .height(IntrinsicSize.Max)) {
                row.forEach { id ->
                    val (rawValue, label, reading) = card(id)
                    // Estimativa etiquetada no valor (sem legenda inferior).
                    val value = if (reading.source == Source.ESTIMATIVA &&
                            reading.value != null && !rawValue.startsWith("≈"))
                        "≈ $rawValue" else rawValue
                    CardBox(Modifier.weight(1f).fillMaxHeight()
                        .clickable(enabled = wide) { chartId = if (chartId == id) null else id },
                        contentPadding = PaddingValues(
                            horizontal = 12.dp, vertical = 10.dp)) {
                        Row(Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically) {
                            ProIcon(when (id) {
                                "liquido", "escape" -> R.drawable.ic_coolant
                                "oleo" -> R.drawable.ic_oil
                                "dpf", "fuligem", "cinzas", "km_regen" -> R.drawable.ic_dpf_honey
                                "pressao_dif" -> R.drawable.ic_turbo
                                "rail" -> R.drawable.ic_injector
                                "egr" -> R.drawable.ic_egr
                                "caudal", "nivel_gasoleo" -> R.drawable.ic_fuel
                                "rpm", "velocidade" -> R.drawable.ic_gauge
                                else -> R.drawable.ic_chart
                            }, if (wide) 34.dp else 30.dp)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(label, color = SharanTheme.TextMain,
                                    fontSize = if (wide) 15.sp else 14.sp,
                                    fontWeight = FontWeight.Bold, maxLines = 2,
                                    lineHeight = 17.sp)
                                Text(if (reading.value == null) "● Sem leitura" else "● Normal",
                                    color = if (reading.value == null) Grey else Green,
                                    fontSize = 11.sp, fontWeight = FontWeight.Bold,
                                    maxLines = 1)
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(value, color = SharanTheme.TextMain,
                            fontSize = if (wide) 32.sp else 25.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1)
                        Spacer(Modifier.height(8.dp))
                        MiniBar(if (reading.value == null) null else 0.65f,
                            heightDp = 6)
                    }
                }
                repeat((if (wide) 3 else 2) - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
        // Gráfico só tablet/K706 ecrã largo; telemóvel só cartões.
        chartId?.takeIf { wide }?.let { id ->
            val key = SensorSeries.keyFor(id)
            var pts by remember(id) {
                mutableStateOf<List<Pair<Long, Double>>>(emptyList()) }
            DisposableEffect(id) {
                val cancelled = AtomicBoolean(false)
                val worker = Thread {
                    while (!cancelled.get()) {
                        val parsed = try {
                            SensorSeries.parse(store.sensorSeriesLines())
                                .mapNotNull { (ts, m) -> m[key]?.let { ts to it } }
                                .takeLast(1800)
                        } catch (_: Exception) { emptyList() }
                        if (!cancelled.get())
                            UiBackground.postMain {
                                if (!cancelled.get()) pts = parsed }
                        try { Thread.sleep(1_000) }
                        catch (_: InterruptedException) { break }
                    }
                }
                worker.isDaemon = true
                worker.name = "sharancare-chart"
                worker.start()
                onDispose { cancelled.set(true); worker.interrupt() }
            }
            CardBox {
                Label("Gráfico · ${SensorCatalog.byId(id)?.label ?: id}")
                if (pts.size < 2) Text("Sem amostras ainda — liga à ECU.",
                    color = Muted, modifier = Modifier.padding(top = 8.dp))
                else {
                    val minV = pts.minOf { it.second }; val maxV = pts.maxOf { it.second }
                    val span = (maxV - minV).takeIf { it > 0 } ?: 1.0
                    Canvas(Modifier.fillMaxWidth().height(140.dp).padding(top = 8.dp)) {
                        val stepX = size.width / (pts.size - 1).coerceAtLeast(1)
                        var prev: Offset? = null
                        pts.forEachIndexed { i, (_, v) ->
                            val pt = Offset(i * stepX,
                                size.height - ((v - minV) / span).toFloat() * (size.height - 8f) - 4f)
                            prev?.let { drawLine(Green, it, pt, strokeWidth = 3f) }
                            prev = pt
                        }
                    }
                    Text("min ${fmt(minV)} · máx ${fmt(maxV)} · ${pts.size} amostras (1/s, 15 dias)",
                        color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        // Estado/feedback sempre visível junto aos botões.
        Row(Modifier.fillMaxWidth()
            .background(Color(0xFF04244D), RoundedCornerShape(12.dp))
            .border(1.dp, BorderBlue, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            LiveChip(s.connected)
            Spacer(Modifier.width(10.dp))
            Text(diagNote.ifEmpty { "Toca numa ação abaixo." },
                color = SharanTheme.TextMain, fontSize = 14.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        @Composable
        fun actionBtn(title: String, sub: String, modifier: Modifier,
                      active: Boolean = false, onClick: () -> Unit) {
            Column(modifier.height(62.dp)
                .background(Brush.verticalGradient(
                    if (active) listOf(Color(0xFF128FE0), Color(0xFF0B4E8F))
                    else listOf(Color(0xFF0B4E8F), Color(0xFF04244D))),
                    RoundedCornerShape(14.dp))
                .border(1.dp, if (active) Accent else BorderBlue,
                    RoundedCornerShape(14.dp))
                .clickable { onClick() }
                .padding(horizontal = 14.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.Center) {
                Text(title, color = SharanTheme.TextMain, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1)
                Text(sub, color = Muted, fontSize = 11.sp, maxLines = 1)
            }
        }
        val actions = listOf<@Composable (Modifier) -> Unit>(
            { m -> actionBtn("Sensores", "Escolher sensores", m, showSensors) {
                diagNote = "Escolhe os sensores dos cartões (máx. 6)."
                showSensors = true } },
            { m -> actionBtn("Ler erros",
                if (dtcPending) "A ler…" else "Códigos de falha", m, dtcPending) {
                if (!s.connected) {
                    diagNote = "Sem ligação à ECU — liga primeiro no interruptor ECU. Sem leitura de erros."
                } else {
                    dtcPending = true
                    diagNote = "A ler erros (só leitura)…"
                    ObdManager.requestDtcRead()
                } } },
            { m -> actionBtn("Módulos",
                when {
                    s.moduleScanBusy -> "A varrer…"
                    !s.connected -> "Liga à ECU primeiro"
                    else -> "19 módulos · só leitura"
                }, m, s.moduleScanBusy) {
                if (!s.connected) {
                    diagNote = "Sem ligação à ECU — liga primeiro no interruptor ECU. Sem varrimento."
                } else if (s.moduleScanBusy) {
                    diagNote = s.moduleScanProgress.ifEmpty { "Varrimento já em curso…" }
                } else if (ObdManager.requestModuleScan()) {
                    diagNote = "A varrer módulos (só leitura, apagar bloqueado)…"
                } else {
                    diagNote = "Varrimento não arrancou (Relay ativo ou já em curso)."
                } } },
            { m -> actionBtn("Preventivo",
                if (preventiveBusy) "A analisar…" else "50 km ou agora", m,
                preventiveBusy) { runPreventive("pedido") } },
            { m -> actionBtn("Atualizar no Drive",
                when {
                    driveBusy -> "A guardar…"
                    !driveAuthorized -> "Autorizar pasta (1 vez)"
                    else -> "Guardar relatório"
                }, m, driveBusy) {
                if (driveBusy) {
                    diagNote = "Drive já a guardar…"
                } else if (!driveAuthorized) {
                    diagNote = "Autoriza a pasta Drive (1 vez) para guardar cópia, relatório e série."
                    onAuthorizeDriveFolder()
                } else {
                    driveBusy = true
                    diagNote = "A guardar no Drive…"
                    UiBackground.store.execute {
                        val ok = try {
                            store.createPendingPackage(reportSnapshot(store),
                                System.currentTimeMillis())
                            store.retryPendingSync()
                        } catch (_: Exception) { false }
                        val note = store.syncNote
                        UiBackground.postMain {
                            driveBusy = false
                            diagNote = if (ok) "Guardado no Drive. $note"
                                else "Não guardado no Drive — pendente local, tenta outra vez ao abrir. $note"
                            onDriveDone()
                        }
                    }
                } } },
        )
        if (wide) {
            Row(Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                actions.forEach { it(Modifier.weight(1f)) }
            }
        } else {
            actions.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { it(Modifier.weight(1f)) }
                }
            }
        }
        if (wide) Spacer(Modifier.height(10.dp))
        // Caixa de erros legível, largura total.
        CardBox(Modifier.fillMaxWidth(), alert = !s.dtcs.isNullOrEmpty(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
            Text(when {
                !s.connected || s.dtcs == null -> "Sem leitura de erros"
                s.dtcs.isEmpty() -> "✓ Sem erros"
                else -> s.dtcs.joinToString("\n") { DtcCatalog.describe(it) } },
                color = if (s.dtcs.isNullOrEmpty() && s.connected) Green
                    else SharanTheme.TextMain,
                fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(if (s.dtcs == null) "Liga à ECU e toca em Ler erros."
                    else "${s.dtcs.size} códigos · só leitura, nunca apagar",
                color = Muted, fontSize = 12.sp,
                modifier = Modifier.padding(top = 3.dp))
        }
        // 3.0.12: resultado módulos integrado (por validar no carro).
        s.moduleScanReport?.let { report ->
            Spacer(Modifier.height(10.dp))
            val present = report.modules.filter { it.present }
            CardBox(Modifier.fillMaxWidth(), alert = present.any { it.dtcs.isNotEmpty() },
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                Text("Módulos: ${present.size}/${report.modules.size} responderam" +
                    if (report.motorControlOk) "" else " · motor sem resposta (resultados fracos)",
                    color = SharanTheme.TextMain, fontSize = 16.sp,
                    fontWeight = FontWeight.Bold)
                if (present.isEmpty())
                    Text("Nenhum módulo respondeu com presença estrita — sem prova de ausência (TP2.0/sequência).",
                        color = Amber, fontSize = 13.sp,
                        modifier = Modifier.padding(top = 4.dp))
                present.forEach { r ->
                    Text("[${r.def.vag}] ${r.def.name}" +
                        (r.part?.let { " · $it" } ?: "") +
                        if (r.dtcs.isEmpty()) " · sem DTCs na resposta"
                        else " · " + r.dtcs.joinToString(", ") { it.display },
                        color = if (r.dtcs.isEmpty()) Green else Red,
                        fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                    r.dtcs.forEach { d ->
                        Text("  ${d.display} — ${d.statusText()}",
                            color = Muted, fontSize = 12.sp)
                    }
                }
                Text(report.filterNote + " Só leitura, nunca apagar (PIN futuro não implementado).",
                    color = Muted, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 6.dp))
                Button(onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Sharan Care — varrimento módulos")
                        putExtra(Intent.EXTRA_TEXT, report.toText())
                    }
                    context.startActivity(Intent.createChooser(send, "Partilhar varrimento"))
                }, modifier = Modifier.padding(top = 8.dp)) {
                    Text("Partilhar relatório completo (raw)")
                }
            }
        }
        if (preventive.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            val alert = preventive.any { it.contains(";ALERTA;") }
            CardBox(alert = alert) {
                Text("Diagnóstico preventivo", color = SharanTheme.TextMain,
                    fontSize = 18.sp, fontWeight = FontWeight.Bold)
                preventive.drop(1).forEach { line ->
                    val parts = line.split(";")
                    Text(if (parts.size >= 4) "${parts[1]} · ${parts[2]} — ${parts[3]} (${parts.getOrNull(4) ?: ""})"
                         else line.removePrefix("preventivo;"),
                        color = when {
                            line.contains(";ALERTA;") -> Red
                            line.contains(";ATENCAO;") -> Amber
                            else -> Green },
                        fontSize = 14.sp, modifier = Modifier.padding(top = 5.dp))
                }
                Text("Rotina a cada 50 km ou a pedido · vai no pacote Drive para análise",
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

@Composable
private fun FuelEntryCard(fuelCount: Int, initialOdometerKm: Double,
                          onFuelSaved: (Double, Double) -> Unit) {
    var litres by remember { mutableStateOf("") }
    var km by remember { mutableStateOf(initialOdometerKm.toLong().toString()) }
    var note by remember { mutableStateOf("") }
    CardBox {
        Label("Abastecimento — litros e km")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 10.dp)) {
            OutlinedTextField(litres, { litres = it }, label = { Text("Litros") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f), singleLine = true)
            OutlinedTextField(km, { km = it }, label = { Text("Km") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f), singleLine = true)
        }
        Button(onClick = {
            val l = litres.replace(',', '.').toDoubleOrNull()
            val k = km.replace(".", "").replace(',', '.').toDoubleOrNull()
            if (l != null && k != null && l > 0) {
                // Feedback imediato; gravação em background (pai).
                onFuelSaved(l, k)
                note = "Abastecimento guardado: $l L aos ${fmt(k, 0)} km."
                litres = ""
            } else note = "Preenche litros e km válidos."
        }, modifier = Modifier.padding(top = 12.dp)) { Text("Guardar abastecimento") }
        Text("$fuelCount registo(s) · calibra as médias de consumo",
            color = Muted, modifier = Modifier.padding(top = 8.dp))
        if (note.isNotEmpty()) Text(note, color = Green, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun DpfScreen(settings: Settings, wide: Boolean = true) {
    val state = ObdManager.state
    val dpf = if (state.showingLastSession) state.dpf else state.dpf.expired(System.currentTimeMillis())
    val sootPct = DpfDisplay.sootPercent(dpf.sootGrams.value)
    val hasReading = dpf.sootGrams.value != null
    val status = DpfDisplay.status(state.phase, sootPct, hasReading)
    val color = when (status) {
        DpfDisplay.Status.TRANQUILO -> Green
        DpfDisplay.Status.ATENCAO -> Amber
        DpfDisplay.Status.A_REGENERAR, DpfDisplay.Status.CRITICO -> Red
        DpfDisplay.Status.SEM_LEITURA -> Grey
    }
    var detailOpen by remember { mutableStateOf(false) }

    if (wide) {
        val adW = AdBlueDisplay.display(dpf.adblueLitres.value,
            dpf.adblueLevelPct.value, dpf.adblueRangeKm.value, settings.adblueTankLitres)
        val ashGW = AshDisplay.grams(dpf.ashGrams.value, dpf.ashLitres.value)
        Column(Modifier.fillMaxSize()) {
        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            // Esquerda: fuligem % em arco + blocos segmentados.
            CardBox(Modifier.weight(1.05f).fillMaxHeight()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Fuligem no DPF", color = SharanTheme.TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text("Nível atual de fuligem", color = Muted, fontSize = 12.sp)
                    }
                    Text("● ${DpfDisplay.statusLabel(status)}", color = color,
                        fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxHeight().aspectRatio(1f)) {
                        val stroke = size.minDimension * 0.075f
                        val inset = stroke
                        val arcSize = androidx.compose.ui.geometry.Size(size.width - inset * 2, size.height - inset * 2)
                        drawArc(Color(0xFF0E3A66), 135f, 270f, false, Offset(inset, inset), arcSize,
                            style = Stroke(stroke, cap = StrokeCap.Round))
                        val frac = ((sootPct ?: 0.0) / 100).toFloat().coerceIn(0f, 1f)
                        if (frac > 0f) {
                            drawArc(Color(0xFF0B6FC4), 135f, 270f * frac, false, Offset(inset, inset), arcSize,
                                style = Stroke(stroke * 1.6f, cap = StrokeCap.Round))
                            drawArc(Accent, 135f, 270f * frac, false, Offset(inset, inset), arcSize,
                                style = Stroke(stroke, cap = StrokeCap.Round))
                        }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(sootPct?.let { fmt(it, 0) } ?: "—", color = SharanTheme.TextMain,
                                fontSize = 76.sp, fontWeight = FontWeight.Bold)
                            Text("%", color = Muted, fontSize = 30.sp,
                                modifier = Modifier.padding(bottom = 14.dp))
                        }
                        Text("Fuligem acumulada", color = Muted, fontSize = 14.sp)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val filledSeg = DpfDisplay.segments(sootPct, 8)
                    for (i in 0 until 8) Box(Modifier.weight(1f).height(34.dp)
                        .background(if (i < filledSeg) Brush.verticalGradient(
                            listOf(Accent, Color(0xFF0B6FC4))) else
                            Brush.verticalGradient(listOf(Color(0xFF05264E), Color(0xFF031633))),
                            RoundedCornerShape(7.dp))
                        .border(1.dp, BorderBlue.copy(alpha = 0.6f), RoundedCornerShape(7.dp)))
                }
                Row(Modifier.fillMaxWidth().padding(top = 5.dp),
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("0%", color = Muted, fontSize = 11.sp)
                    Text("100% = 24 g (referência ≈)", color = Muted, fontSize = 11.sp)
                }
                Text(DpfDisplay.recommendation(status), color = Muted, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 8.dp), maxLines = 2)
            }
            // Centro: métricas + cinzas/estado.
            Column(Modifier.weight(1.5f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    VehicleCard(Modifier.weight(1f).fillMaxHeight(), "Fuligem", "Massa acumulada",
                        "${fmt(dpf.sootGrams.value, 1)} g", "Limite: 24 g",
                        dpf.sootGrams.value?.let { (it / 24).toFloat() }, Amber, fill = true, iconRes = R.drawable.ic_dpf_honey, distribution = true)
                    VehicleCard(Modifier.weight(1f).fillMaxHeight(), "Km desde regeneração", "Distância percorrida",
                        "${fmt(dpf.kmSinceRegen.value, 1)} km", "Duração ${fmt(dpf.regenDurationMin.value, 0)} min",
                        dpf.kmSinceRegen.value?.let { (it / 300).toFloat() }, fill = true, iconRes = R.drawable.ic_injector)
                    VehicleCard(Modifier.weight(1f).fillMaxHeight(), "Pressão escape", "Diferencial (DPF)",
                        "${fmt(dpf.diffPressureKpa.value, 1)} kPa",
                        "Escape ${fmt(dpf.exhaustTempC.value, 0)} °C · plausível em carga, por fechar",
                        dpf.diffPressureKpa.value?.let { (it / 10).toFloat() }, fill = true, iconRes = R.drawable.ic_turbo)
                }
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    VehicleCard(Modifier.weight(1.4f).fillMaxHeight(), "Cinzas", "Acumuladas no filtro",
                        ashGW?.let { "${if (it.second) "≈ " else ""}${fmt(it.first, 1)} g" } ?: "— g",
                        "Limite ${fmt(dpf.ashLimitGrams.value ?: AshDisplay.REFERENCE_LIMIT_G, 0)} g" +
                            (if (dpf.ashLimitGrams.value == null) " (referência)" else " (ECU)") +
                            AshDisplay.percent(ashGW?.first, dpf.ashLimitGrams.value)
                                ?.let { " · ${fmt(it, 0)}% ${AshStatus.label(AshStatus.state(it))}" }
                                .orEmpty() +
                            (dpf.ashLitres.value?.let { " · ${fmt(it, 2)} L" } ?: ""),
                        ashGW?.let { (it.first / (dpf.ashLimitGrams.value ?: AshDisplay.REFERENCE_LIMIT_G)).toFloat() }, fill = true, iconRes = R.drawable.ic_dpf_filter)
                    CardBox(Modifier.weight(1f).fillMaxHeight()) {
                        Text("Estado do filtro", color = SharanTheme.TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text("Saúde geral", color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(12.dp))
                        Text(DpfDisplay.statusLabel(status), color = color, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                        Text("Fase ${state.phase.name.lowercase()} · fonte ${sourceLabel(dpf.sootGrams)}",
                            color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
            // Direita: AdBlue + regeneração.
            Column(Modifier.weight(1.05f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                CardBox(Modifier.weight(1.35f).fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("AdBlue", color = SharanTheme.TextMain, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            Text("Nível do depósito", color = Muted, fontSize = 12.sp)
                        }
                        Text(if (adW.litres == null && adW.pctDirect == null) "● Sem leitura" else "● Suficiente",
                            color = if (adW.litres == null && adW.pctDirect == null) Grey else Green, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(14.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(adW.litres?.let { "${fmt(it, 1)} L" }
                            ?: adW.pctDirect?.let { "${fmt(it, 0)}%" } ?: "—",
                            color = SharanTheme.TextMain,
                            fontSize = 56.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.width(16.dp))
                        Column {
                            Text(if (adW.litres != null) "Litros ECU 1A6C" else "% direto PID 85",
                                color = Muted, fontSize = 14.sp)
                            if (adW.litres != null && adW.pctDirect != null)
                                Text("${fmt(adW.pctDirect, 0)} % direto PID 85",
                                    color = Muted, fontSize = 14.sp)
                            Text("Autonomia " + (adW.rangeKm?.let {
                                "${if (adW.rangeEstimated) "≈ " else ""}${fmt(it, 0)} km" +
                                if (adW.rangeEstimated) " (estimativa litros×680)" else "" } ?: "—"),
                                color = Muted, fontSize = 14.sp)
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    MiniBar(adW.barFrac)
                    Row(Modifier.fillMaxWidth().padding(top = 5.dp),
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("0%", color = Muted, fontSize = 11.sp)
                        Text("100%", color = Muted, fontSize = 11.sp)
                    }
                }
                CardBox(Modifier.weight(1f).fillMaxWidth()) {
                    Label("Regeneração do DPF")
                    Text("Última: há ${fmt(dpf.kmSinceRegen.value, 1)} km", color = Muted,
                        modifier = Modifier.padding(top = 10.dp))
                    val estW = RegenForecast.estimate(dpf.sootGrams.value, dpf.kmSinceRegen.value,
                        state.phase == RegenPhase.ATIVA || state.phase == RegenPhase.PROVAVEL)
                    Text("Próxima: " + (estW?.let { "≈ ${fmt(it.lowKm, 0)}–${fmt(it.highKm, 0)} km (hipótese 18,5 g)" } ?: "—"),
                        color = Muted, modifier = Modifier.padding(top = 6.dp))
                    Text("Dica: mantém rotação média em viagem para facilitar a regeneração.",
                        color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
                }
            }
        }
        }
        return
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Column(
            Modifier.fillMaxWidth()
                .background(CardBg, RoundedCornerShape(28.dp))
                .border(1.dp, BorderBlue, RoundedCornerShape(28.dp))
                .padding(22.dp)
        ) {
            Text("DPF", color = SharanTheme.TextMain, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Row(Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(sootPct?.let { fmt(it, 0) } ?: "—", color = color,
                            fontSize = 84.sp, fontWeight = FontWeight.Bold)
                        Text("%", color = Muted, fontSize = 30.sp,
                            modifier = Modifier.padding(bottom = 16.dp, start = 4.dp))
                    }
                    Text("Colmatação por\nfuligem", color = Muted, fontSize = 19.sp)
                    Text("100% = 24 g (referência regeneração)", color = Muted, fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp))
                }
                // Grelha de blocos preenchida proporcionalmente (9x5).
                Column(
                    Modifier.weight(1.15f)
                        .background(Panel, RoundedCornerShape(20.dp))
                        .border(1.dp, BorderBlue, RoundedCornerShape(20.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    val filled = DpfDisplay.segments(sootPct, 45)
                    for (row in 0 until 5) {
                        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            for (col in 0 until 9) {
                                Box(
                                    Modifier.weight(1f).height(22.dp)
                                        .background(
                                            if (row * 9 + col < filled) color.copy(alpha = 0.85f)
                                            else Bg,
                                            RoundedCornerShape(6.dp),
                                        )
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
            // Barra segmentada = AdBlue (pedido Rafael 14/12): colmatação
            // já está na %/grelha. Autonomia real ECU + litros ≈ pela
            // capacidade calibrável; sem leitura barra vazia e —.
            val adRange = dpf.adblueRangeKm.value
            val adPct = dpf.adblueLevelPct.value
            val adLitresDirect = dpf.adblueLitres.value
            val adDisp = AdBlueDisplay.display(adLitresDirect, adPct,
                adRange, settings.adblueTankLitres)
            val adLitres = adDisp.litres
            val adFill = adDisp.barFrac?.let { it * 100.0 }
            val adColor = when {
                adFill == null -> Grey
                (adRange != null && adRange < 1000) || (adPct != null && adPct < 15) -> Red
                (adRange != null && adRange < 2400) || (adPct != null && adPct < 30) -> Amber
                else -> Green
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom) {
                Text("AdBlue", color = SharanTheme.TextMain, fontSize = 19.sp,
                    fontWeight = FontWeight.Bold)
                Text(
                    when {
                        adLitres != null ->
                            "${fmt(adLitres, 1)} L" +
                                (adPct?.let { " · ${fmt(it, 0)}% PID 85" } ?: "") +
                                (adDisp.rangeKm?.let { " · ${if (adDisp.rangeEstimated) "≈ " else ""}${fmt(it, 0)} km" } ?: "")
                        adPct != null -> "${fmt(adPct, 0)}% PID 85"
                        adRange != null -> "${fmt(adRange, 0)} km de autonomia"
                        else -> "— sem leitura"
                    },
                    color = adColor, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                val filledSeg = DpfDisplay.segments(adFill, 18)
                for (i in 0 until 18) {
                    Box(Modifier.weight(1f).height(20.dp).background(
                        if (i < filledSeg) adColor else SharanTheme.Elevated,
                        RoundedCornerShape(5.dp)))
                }
            }
            Text(
                when {
                    adFill == null -> "Sem leitura AdBlue da ECU · sondagem no log técnico"
                    adRange != null && adRange < 2400 -> "Atestar AdBlue em breve"
                    else -> "Litros ECU 1A6C · % direto PID 85 à parte · autonomia ≈ litros×680 (estimativa)"
                },
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            Text(DpfDisplay.statusLabel(status), color = color, fontSize = 28.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 18.dp))
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                DpfMetric(Modifier.weight(1f), "PRESSÃO DIFERENCIAL",
                    dpf.diffPressureKpa.value?.let { "${fmt(it, 1)} kPa" } ?: "— kPa")
                DpfMetric(Modifier.weight(1f), "TEMPERATURA DE ESCAPE",
                    dpf.exhaustTempC.value?.let { "${fmt(it, 0)} °C" } ?: "— °C")
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                DpfMetric(Modifier.weight(1f), "KM DESDE A ÚLTIMA REGENERAÇÃO",
                    dpf.kmSinceRegen.value?.let { "${fmt(it, 1)} km" } ?: "— km")
                val ashG = AshDisplay.grams(dpf.ashGrams.value, dpf.ashLitres.value)
                val ashPct = AshDisplay.percent(ashG?.first, dpf.ashLimitGrams.value)
                DpfMetric(Modifier.weight(1f), "CINZAS ACUMULADAS",
                    ashG?.let { "${if (it.second) "≈ " else ""}${fmt(it.first, 0)} g" } ?: "— g",
                    sub = ashPct?.let { "${fmt(it, 0)}% do limite " +
                        "${fmt(dpf.ashLimitGrams.value ?: AshDisplay.REFERENCE_LIMIT_G, 0)} g" +
                        (if (dpf.ashLimitGrams.value == null) " (referência)" else " (ECU)") +
                        " · ${AshStatus.label(AshStatus.state(it))}" +
                        (dpf.ashLitres.value?.let { l -> " · ${fmt(l, 2)} L" } ?: "") }
                        ?: "massa por fechar no carro")
            }
            Text(
                (if (detailOpen) "ⓘ Detalhe ▴" else "ⓘ Detalhe ▾"),
                color = Accent, fontSize = 19.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 20.dp).clickable { detailOpen = !detailOpen },
            )
            if (detailOpen) {
                Column(Modifier.padding(top = 10.dp)) {
                    Text("Fuligem calculada: ${fmt(dpf.sootGrams.value, 2)} g " +
                        "(${sourceLabel(dpf.sootGrams)}, confiança ${dpf.sootGrams.confidence.name.lowercase()})",
                        color = SharanTheme.TextMain, fontSize = 15.sp)
                    Text("Duração da regeneração: ${fmt(dpf.regenDurationMin.value, 0)} min " +
                        "(calculada pela app desde a deteção por pós-injeção)",
                        color = SharanTheme.TextMain, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
                    Text("Estado: ${DpfDisplay.statusLabel(status)} · fase ${state.phase.name.lowercase()}",
                        color = SharanTheme.TextMain, fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp))
                    Text("Pressão 14F5/escape 11B2 plausíveis em carga (26/12), por fechar; cinzas 82% = vigiar; ≈ estimativa etiquetada.",
                        color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
                    Text(DpfDisplay.recommendation(status), color = Muted, fontSize = 15.sp,
                        modifier = Modifier.padding(top = 8.dp))
                }
            }
        }
    }
}

@Composable
private fun DpfMetric(modifier: Modifier, label: String, value: String, sub: String? = null) {
    Column(modifier) {
        Text(label, color = Muted, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(value, color = SharanTheme.TextMain, fontSize = 36.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 4.dp))
        if (sub != null) Text(sub, color = Muted, fontSize = 11.sp)
    }
}

@Composable
private fun IdRow(label: String, field: IdField, display: String? = field.value) {
    Row(Modifier.fillMaxWidth().padding(top = 7.dp),
        horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.weight(1.4f)) {
            Text(display ?: "—", color = SharanTheme.TextMain, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text(field.sourceLabel +
                if (field.atMs > 0) " · " + java.text.SimpleDateFormat(
                    "dd/MM HH:mm", PT_LOCALE).format(java.util.Date(field.atMs)) else "",
                color = Muted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun VehicleIdentityCard() {
    val state = ObdManager.state
    val v = state.vehicle
    val profile = ProfileSelector.select(v)
    var revealVin by remember { mutableStateOf(false) }
    var editKey by remember { mutableStateOf<String?>(null) }
    var editValue by remember { mutableStateOf("") }
    CardBox {
        Label("Viatura identificada")
        Text(
            when {
                state.identityReading -> "A ler a viatura da ECU…"
                v.identified -> v.lastReadNote
                else -> "Por identificar — liga à ECU"
            },
            color = if (v.identified) Green else Amber,
            fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
        Text(
            "Perfil: ${profile.label} — " +
                (if (profile.manualOverride) "escolhido por ti"
                 else "escolhido pela ECU") +
                ", confiança ${profile.confidence.name.lowercase()}",
            color = SharanTheme.TextMain, modifier = Modifier.padding(top = 6.dp))
        listOfNotNull(profile.fuel?.let { "Combustível: $it" },
            profile.oilSpec?.let { "Óleo: $it" },
            profile.timingBeltKm?.let { "Correia: ${fmt(it.toDouble(), 0)} km" },
            profile.dpfCheckNote).forEach {
            Text(it, color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 3.dp))
        }
        if (profile.kind == VehicleProfileKind.GENERICO)
            Text("Sem DIDs VAG assumidos: DPF sem leitura até o perfil ser confirmado.",
                color = Amber, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))

        IdRow("VIN", v.vin, if (revealVin) v.vin.value else VehicleIdentity.maskVin(v.vin.value))
        if (v.vin.value != null) TextButton(onClick = { revealVin = !revealVin }) {
            Text(if (revealVin) "Ocultar VIN" else "Revelar VIN (só aqui)")
        }
        IdRow("Marca/modelo", v.brandModel)
        IdRow("Ano-modelo", v.year)
        IdRow("Motor", v.engineCode)
        IdRow("Quilómetros", v.odometerKm,
            v.odometerKm.value?.toDoubleOrNull()?.let { "${fmt(it, 0)} km" } ?: v.odometerKm.value)
        IdRow("Peça ECU", v.ecuPart)
        IdRow("Software ECU", v.ecuSoftware)
        IdRow("Hardware ECU", v.ecuHardware)
        IdRow("Série ECU", v.ecuSerial)
        IdRow("Calibração", v.calibrationId)
        IdRow("CVN", v.cvn)
        IdRow("Nome ECU", v.ecuName)
        Text("PIDs Mode 01 suportados: ${v.supportedPids.size}" +
            if (0xA6 in v.supportedPids) " · odómetro A6 declarado"
            else " · odómetro A6 não declarado; km sondados no motor 100E/108C/10A2 e quadrante 22B8/2203",
            color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))

        v.divergences.forEach { (key, field) ->
            Column(Modifier.fillMaxWidth().padding(top = 10.dp)
                .background(SharanTheme.Elevated, RoundedCornerShape(12.dp)).padding(10.dp)) {
                Text("Divergência em $key: a tua correção é «${field.value}», a ECU diz «${field.pendingEcu}».",
                    color = Amber, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 6.dp)) {
                    OutlinedButton(onClick = { ObdManager.resolveDivergence(key, false) }) {
                        Text("Manter correção") }
                    Button(onClick = { ObdManager.resolveDivergence(key, true) }) {
                        Text("Aceitar ECU") }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 12.dp)) {
            Button(onClick = { ObdManager.requestIdentityReread() },
                enabled = !state.identityReading) { Text("Ler outra vez da ECU") }
        }
        Text("Corrigir dados errados (a tua correção tem prioridade):",
            color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(top = 6.dp)) {
            listOf("engineCode" to "Motor", "odometerKm" to "Km",
                "brandModel" to "Modelo", "year" to "Ano", "vin" to "VIN").forEach { (key, label) ->
                OutlinedButton(onClick = {
                    editKey = key; editValue = v.field(key).value ?: ""
                }) { Text(label, fontSize = 12.sp) }
            }
        }
        if (editKey != null) {
            OutlinedTextField(editValue, { editValue = it },
                label = { Text("Valor correto: ${editKey}") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp), singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 6.dp)) {
                Button(onClick = {
                    if (editValue.isNotBlank()) ObdManager.correctVehicleField(editKey!!, editValue)
                    editKey = null
                }) { Text("Guardar correção") }
                OutlinedButton(onClick = { editKey = null }) { Text("Cancelar") }
            }
        }
        Text("Perfil:", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(top = 6.dp)) {
            OutlinedButton(onClick = { ObdManager.setProfileOverride(null) }) {
                Text("Automático", fontSize = 12.sp) }
            OutlinedButton(onClick = { ObdManager.setProfileOverride("SHARAN_DFLA") }) {
                Text("Sharan DFLA", fontSize = 12.sp) }
            OutlinedButton(onClick = { ObdManager.setProfileOverride("GENERICO") }) {
                Text("Genérico", fontSize = 12.sp) }
        }
    }
}

/** Snapshot atual p/ relatório: depósitos, serviço, temp óleo. */
private fun reportSnapshot(store: Store): List<String> {
    // Sem leitura viva (desligado/expirado): último estado guardado c/ data.
    val live = ObdManager.state
    if (live.dpf.kmSinceRegen.value == null && live.rpm.value == null) {
        val (lines, atMs) = store.lastReportSnapshot()
        if (lines.isNotEmpty()) return listOf("versao;${pt.sharancare.clean.BuildConfig.VERSION_NAME}",
            "nota;ultimo estado lido em ${java.util.Date(atMs)}") + lines
    }
    val s = ObdManager.state; val d = s.dpf; val c = s.cluster
    fun v(r: Reading, unit: String) = r.value?.let { "%.1f %s".format(it, unit) } ?: "sem leitura"
    return listOf(
        "versao;${pt.sharancare.clean.BuildConfig.VERSION_NAME}",
        "km;${s.vehicle.odometerKm.value ?: "sem leitura"};${s.vehicle.odometerKm.sourceLabel}",
        "adblue_pct;${v(d.adblueLevelPct, "%")}",
        "adblue_litros;${v(d.adblueLitres, "L")}",
        "adblue_autonomia_km;${v(d.adblueRangeKm, "km")}",
        "gasoleo_pct;${v(d.fuelLevelPct, "%")}",
        "gasoleo_litros;${v(d.fuelLevelLitres, "L")}",
        "gasoleo_escala;1008 x% OBDb POR_VALIDAR",
        "gasoleo_autonomia_km;${v(c.fuelRangeKm, "km")}",
        "servico_oleo_km;${v(c.oilServiceKm, "km")}",
        "servico_oleo_dias;${v(c.oilServiceDays, "dias")}",
        "inspecao_km;${v(c.inspectionKm, "km")}",
        "inspecao_dias;${v(c.inspectionDays, "dias")}",
        "esi_km_desde_muda;${v(c.esiKmSince, "km")}",
        "esi_dias_desde_muda;${v(c.esiDaysSince, "dias")}",
        "esi_fuligem_km;${v(c.esiSootKm, "km")}",
        "esi_termica_km;${v(c.esiThermalKm, "km")}",
        "esi_max_km;${v(c.esiMaxKm, "km")}",
        "esi_max_dias;${v(c.esiMaxDays, "dias")}",
        "temp_oleo_c;${v(c.oilTempC, "C")}",
        "fuligem_g;${v(d.sootGrams, "g")}",
        "km_desde_regen;${v(d.kmSinceRegen, "km")}",
    ) + store.preventiveResultLines()
}

@Composable
private fun ConfigScreen(store: Store, settings: Settings, snapshot: StoreSnapshot, wide: Boolean = true,
                         onChange: (Settings) -> Unit,
                         onAdoptSettings: (Settings) -> Unit,
                         onRefreshSnapshot: () -> Unit,
                         onAuthorizeDriveFolder: () -> Unit = {}) {
    val context = LocalContext.current
    val s = ObdManager.state
    // Snapshot cacheado (background): composição não lê Store.
    val calibration = snapshot.calibration
    Column(Modifier.verticalScroll(rememberScrollState())) {
        if (wide) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
        CardBox {
            Row(verticalAlignment = Alignment.CenterVertically) { ProIcon(R.drawable.ic_gear, 40.dp); Spacer(Modifier.width(10.dp)); Label("Versão da app") }
            Text("Sharan Care ${pt.sharancare.clean.BuildConfig.VERSION_NAME} (build ${pt.sharancare.clean.BuildConfig.VERSION_CODE})",
                color = SharanTheme.TextMain, fontSize = 20.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
        }
        Spacer(Modifier.height(12.dp))
        VehicleIdentityCard()
        Spacer(Modifier.height(12.dp))
        CardBox {
            Row(verticalAlignment = Alignment.CenterVertically) { ProIcon(R.drawable.ic_bluetooth, 40.dp); Spacer(Modifier.width(10.dp)); Label("Comunicações") }
            Text("Adaptador memorizado: ${settings.adapterName ?: "nenhum"}", color = SharanTheme.TextMain,
                modifier = Modifier.padding(top = 8.dp))
            Text("Estado: ${s.message}", color = Muted, fontSize = 13.sp)
            var refreshDevices by remember { mutableStateOf(0) }
            val devices = remember(s.conn, refreshDevices) { ObdManager.bondedDevices(context) }
            if (devices.isEmpty()) Text(
                "Sem aparelhos emparelhados visíveis. Emparelha o adaptador nas definições Android e concede permissão Bluetooth.",
                color = Amber, modifier = Modifier.padding(top = 8.dp))
            devices.forEach { info ->
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp)
                        .background(Panel, RoundedCornerShape(12.dp))
                        .clickable {
                            onChange(settings.copy(adapterAddress = info.device.address, adapterName = info.name))
                            ObdManager.clearAdapterSetup()
                            ObdManager.connect(context, info.device.address, info.name)
                        }.padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("${info.name} ${info.masked}" + if (info.suggested) " · sugerido" else "",
                        color = SharanTheme.TextMain, fontWeight = FontWeight.Bold)
                    Text(if (info.device.address == settings.adapterAddress) "memorizado" else "escolher",
                        color = Accent, fontSize = 13.sp)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                OutlinedButton(onClick = {
                    ObdManager.requestAdapterSetup("Escolhe o adaptador entre os aparelhos emparelhados")
                }) { Text("Trocar adaptador") }
                OutlinedButton(onClick = { refreshDevices++ }) { Text("Atualizar lista") }
            }
            OutlinedButton(onClick = { ObdManager.requestCloseConfirmation() },
                modifier = Modifier.padding(top = 10.dp)) {
                Text("Fechar sessão e sair") }
            SwitchRow("Ligar automaticamente ao abrir", settings.autoConnect) {
                onChange(settings.copy(autoConnect = it))
            }
            SwitchRow("Reconectar automaticamente", settings.reconnect) {
                onChange(settings.copy(reconnect = it))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                if (settings.adapterAddress != null && !s.connected) {
                    Button(onClick = { ObdManager.connectSaved(context) }) { Text("Ligar agora") }
                }
                if (s.connected || s.conn == ConnState.A_LIGAR ||
                    s.conn == ConnState.SEM_RESPOSTA) {
                    OutlinedButton(onClick = { ObdManager.requestCloseConfirmation() }) { Text("Desligar") }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
                }
                Column(Modifier.weight(1f)) {
        CardBox {
            Label("Viatura")
            Text("Quilómetros: ${fmt(settings.odometerKm, 0)} km (atualiza ao registar abastecimento em Viagem)",
                color = SharanTheme.TextMain, modifier = Modifier.padding(top = 10.dp))
            Text(
                if (calibration != null)
                    "Calibração de consumo: ${fmt(calibration, 2)}× (${snapshot.fuel.size} abastecimentos, cobertura ${snapshot.calibrationCoverage?.let { fmt(it * 100, 0) + "%" } ?: "—"})"
                else "Calibração de consumo: sem calibração ainda (${snapshot.fuel.size} abastecimento(s); regista mais e viagens)",
                color = Muted, modifier = Modifier.padding(top = 10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 10.dp)) {
                Text("Depósito AdBlue: ${fmt(settings.adblueTankLitres, 0)} L " +
                    "(calibra no atesto; fontes 16–17 L)",
                    color = Muted, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = {
                    onChange(settings.copy(adblueTankLitres =
                        (settings.adblueTankLitres - 1).coerceIn(5.0, 30.0))) }) { Text("−") }
                OutlinedButton(onClick = {
                    onChange(settings.copy(adblueTankLitres =
                        (settings.adblueTankLitres + 1).coerceIn(5.0, 30.0))) }) { Text("+") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 10.dp)) {
                Text("Última muda de óleo: ${fmt(settings.lastOilChangeKm, 0)} km",
                    color = Muted, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { onChange(settings.copy(
                    lastOilChangeKm = (settings.lastOilChangeKm - 1000).coerceAtLeast(0.0))) }) { Text("−") }
                OutlinedButton(onClick = { onChange(settings.copy(
                    lastOilChangeKm = settings.lastOilChangeKm + 1000)) }) { Text("+") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 6.dp)) {
                Text("Intervalo de revisão: ${fmt(settings.serviceIntervalKm, 0)} km",
                    color = Muted, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { onChange(settings.copy(serviceIntervalKm =
                    when { settings.serviceIntervalKm > 20000 -> 20000.0
                        settings.serviceIntervalKm > 15000 -> 15000.0
                        else -> 30000.0 })) }) { Text("Alternar") }
            }
            SwitchRow("Sinais acústicos de regeneração (início/fim)", settings.regenChimes) {
                onChange(settings.copy(regenChimes = it))
            }
            Text("Dois sons diferentes tipo VW: início ascendente, fim descendente. Respeita o modo silencioso.",
                color = Muted, modifier = Modifier.padding(top = 4.dp))
            Text("Volume do alerta: ${(settings.regenChimeVolume * 100).toInt()}%",
                color = Muted, modifier = Modifier.padding(top = 10.dp))
            var volumeLocal by remember(settings.regenChimeVolume) {
                mutableStateOf(settings.regenChimeVolume) }
            Slider(
                value = volumeLocal,
                onValueChange = { volumeLocal = it },
                onValueChangeFinished = { onChange(settings.copy(regenChimeVolume = volumeLocal)) },
                valueRange = 0f..1f,
            )
            var soundNote by remember { mutableStateOf("") }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = {
                    soundNote = ObdManager.testRegenChime(context, RegenChime.INICIO, volumeLocal) ?: ""
                }) { Text("Testar início") }
                OutlinedButton(onClick = {
                    soundNote = ObdManager.testRegenChime(context, RegenChime.FIM, volumeLocal) ?: ""
                }) { Text("Testar fim") }
            }
            if (soundNote.isNotEmpty()) Text(soundNote, color = Amber,
                modifier = Modifier.padding(top = 6.dp))
            SwitchRow("Som se desligar o motor a regenerar", settings.soundOnInterrupt) {
                onChange(settings.copy(soundOnInterrupt = it))
            }
            SwitchRow("GPS só para resumo da viagem", settings.gpsSummary) {
                onChange(settings.copy(gpsSummary = it))
            }
            Text("Escala automática do ecrã: ${LocalUiScale.current.label} " +
                "${fmt(LocalUiScale.current.widthDp.toDouble(), 0)}×${fmt(LocalUiScale.current.heightDp.toDouble(), 0)} dp · " +
                "fator ${fmt(LocalUiScale.current.factor.toDouble(), 2)}× (textos e ícones incluídos)",
                color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            Text("Tamanho da letra: ${fmt(settings.fontScale.toDouble(), 2)}×", color = Muted,
                modifier = Modifier.padding(top = 10.dp))
            var fontLocal by remember(settings.fontScale) { mutableStateOf(settings.fontScale) }
            Slider(
                value = fontLocal,
                onValueChange = { fontLocal = it },
                onValueChangeFinished = { onChange(settings.copy(fontScale = fontLocal)) },
                valueRange = 0.85f..1.35f,
            )
        }
        Spacer(Modifier.height(12.dp))
        CardBox {
            Label("Cópia de segurança")
            val dataStatus = snapshot.dataStatus
            fun fmtDate(ms: Long): String = if (ms == 0L) "nunca" else
                java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", PT_LOCALE).format(java.util.Date(ms))
            Text("Dados: ${dataStatus.result}",
                color = SharanTheme.TextMain, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            Text("Esquema de dados v${dataStatus.schemaVersion} · última cópia exportada: ${fmtDate(dataStatus.lastBackupExportMs)}",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            Text(snapshot.startupSourceNote, color = Muted, fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp))
            snapshot.cloudBackupName?.let {
                Text("Ficheiro da nuvem escolhido: $it", color = Muted, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp))
            }
            if (dataStatus.backupReminder)
                Text("Há registos mais recentes do que a última cópia. Exporta uma cópia manual e guarda-a na tua nuvem.",
                    color = Amber, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            Text("Última sessão entra automaticamente do Drive, sem escolheres nada: autorização inicial única neste equipamento e depois carrega sozinha sempre que não há tempo real. Escolher manualmente é só para consultar dias/sessões anteriores. Fusão pelo mais recente, nunca apaga nem sobrescreve novo com velho. Detalhe 15 dias; médias globais em agregados.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            var backupNote by remember { mutableStateOf("") }
            // Todo o IO/parse SAF em background serializado; callbacks
            // só atualizam estado na main. Settings importados já
            // persistidos são adotados sem regravar.
            fun saf(errorPrefix: String,
                    work: () -> Pair<String, Settings?>) {
                UiBackground.store.execute {
                    val result = try { work() }
                        catch (e: Exception) {
                            "$errorPrefix${e.message}" to null }
                    UiBackground.postMain {
                        backupNote = result.first
                        result.second?.let { onAdoptSettings(it) }
                        onRefreshSnapshot()
                    }
                }
            }
            val exportLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    context.applicationContext.contentResolver
                        .openOutputStream(uri)?.use {
                            it.write(store.exportBackup().toByteArray()) }
                        ?: error("não foi possível abrir o ficheiro")
                    store.markBackupExported()
                    "Cópia guardada. Guarda-a na tua nuvem." to null
                }
            }
            val importLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) saf("Importação falhou: ") {
                    val text = context.applicationContext.contentResolver
                        .openInputStream(uri)?.bufferedReader()?.readText()
                        ?: error("ficheiro vazio")
                    val note = if (text.trimStart().startsWith("{"))
                        store.importBackup(text) else store.importReportCsv(text)
                    ObdManager.refreshLastSession()
                    note to store.settings()
                }
            }
            val cloudChooseLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    // Permissão persistente: leve, fica na main.
                    val permissionError = try {
                        context.contentResolver.takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        snapshot.cloudBackupUri?.takeIf { it != uri.toString() }
                            ?.let { old ->
                                try { context.contentResolver
                                    .releasePersistableUriPermission(
                                        android.net.Uri.parse(old),
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                                catch (_: Exception) {}
                            }
                        null
                    } catch (e: Exception) { e }
                    if (permissionError != null)
                        backupNote = "Não foi possível guardar a permissão: ${permissionError.message}"
                    else saf("Não foi possível guardar a permissão: ") {
                        store.cloudBackupUri = uri.toString()
                        store.cloudBackupName =
                            uri.lastPathSegment ?: "cópia Sharan Care"
                        // Escolher importa logo a última sessão (fusão
                        // segura, serializada com o merge automático).
                        val note = store.mergeCloudBackup { true }
                        ObdManager.refreshLastSession()
                        note to store.settings()
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                Button(onClick = { exportLauncher.launch("sharan-care-3-copia.json") }) {
                    Text("Exportar cópia") }
                OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "text/csv", "text/comma-separated-values")) }) {
                    Text("Consultar sessão anterior") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = {
                    cloudChooseLauncher.launch(arrayOf("application/json", "text/plain"))
                }) { Text("Autorizar Drive (1 vez)") }
                snapshot.cloudBackupUri?.let { cloudUri ->
                    OutlinedButton(onClick = {
                        saf("Falhou: ") {
                            // Nunca sobrescrever direto: funde antes
                            // (outro equipamento pode ter dados novos).
                            if (!store.writeCloudBackup(force = true))
                                error(store.syncNote)
                            "Cópia atualizada no ficheiro da nuvem." to null
                        }
                    }) { Text("Exportar para a nuvem") }
                }
            }
            var autoSync by remember { mutableStateOf(snapshot.autoSync) }
            LaunchedEffect(snapshot.autoSync) { autoSync = snapshot.autoSync }
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 8.dp)) {
                Switch(checked = autoSync, onCheckedChange = { enabled ->
                    autoSync = enabled
                    backupNote = if (enabled)
                        "Sincronização automática ligada (ficheiro escolhido)." else
                        "Sincronização automática desligada; cópia só manual."
                    UiBackground.store.execute {
                        try { store.autoSync = enabled } catch (_: Exception) {}
                        UiBackground.postMain { onRefreshSnapshot() }
                    }
                })
                Text(" Sincronização automática", color = SharanTheme.TextMain)
            }
            Text(snapshot.syncNote, color = Muted, fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp))
            Text(snapshot.pendingNote, color = if (snapshot.pendingNote.startsWith("Pendente")) Amber else Muted,
                fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            Text(if (snapshot.driveFolderAuthorized)
                    "Pasta Drive autorizada: ${snapshot.driveFolderName ?: "Sharan Care"}"
                else "Pasta Drive por autorizar: necessária uma vez para o OFF " +
                    "atualizar cópia, relatório e série sem pedir destino.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = onAuthorizeDriveFolder) {
                    Text(if (snapshot.driveFolderAuthorized) "Trocar pasta Drive" else "Autorizar pasta Drive (1 vez)") }
                if (snapshot.driveFolderAuthorized) Button(onClick = {
                    backupNote = "A guardar no Drive…"
                    saf("Drive: ") {
                        store.createPendingPackage(reportSnapshot(store),
                            System.currentTimeMillis())
                        if (!store.retryPendingSync())
                            error("pendente local. ${store.syncNote}")
                        "Guardado no Drive. ${store.syncNote}" to null
                    }
                }) { Text("Atualizar no Drive") }
            }
            snapshot.globalAverageL100?.let {
                Text("Média global (agregados + detalhe 15 dias): ≈ ${fmt(it)} L/100",
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp)) }
            val reportCsvLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("text/csv")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    context.applicationContext.contentResolver
                        .openOutputStream(uri, "wt")?.use {
                            it.write(store.reportCsv(reportSnapshot(store))
                                .toByteArray()) } ?: error("inacessível")
                    "Relatório CSV guardado onde escolheste (pasta Drive incluída)." to null
                } }
            val reportPdfLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    val doc = android.graphics.pdf.PdfDocument()
                    try {
                        val page = doc.startPage(android.graphics.pdf.PdfDocument.PageInfo
                            .Builder(595, 842, 1).create())
                        val paint = android.graphics.Paint().apply { textSize = 12f }
                        store.reportText(reportSnapshot(store)).lines().take(55)
                            .forEachIndexed { i, line ->
                                page.canvas.drawText(line.take(95), 40f,
                                    50f + i * 14f, paint) }
                        doc.finishPage(page)
                        context.applicationContext.contentResolver
                            .openOutputStream(uri, "wt")?.use { doc.writeTo(it) }
                            ?: error("inacessível")
                    } finally { doc.close() }
                    "Relatório PDF guardado onde escolheste." to null
                } }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = { reportCsvLauncher.launch("sharan-care-3-relatorio.csv") }) {
                    Text("Relatório CSV") }
                OutlinedButton(onClick = { reportPdfLauncher.launch("sharan-care-3-relatorio.pdf") }) {
                    Text("Relatório PDF") }
            }
            val seriesCsvLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("text/csv")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    context.applicationContext.contentResolver
                        .openOutputStream(uri, "wt")?.use {
                            it.write(store.sensorSeriesCsv().toByteArray()) }
                        ?: error("inacessível")
                    "Série de sensores CSV guardada (15 dias, 1 amostra/s)." to null
                } }
            val seriesJsonLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    context.applicationContext.contentResolver
                        .openOutputStream(uri, "wt")?.use {
                            it.write(store.sensorSeriesJson().toByteArray()) }
                        ?: error("inacessível")
                    "Série de sensores JSON guardada (15 dias, 1 amostra/s)." to null
                } }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = { seriesCsvLauncher.launch("sharan-care-3-serie-sensores.csv") }) {
                    Text("Série sensores CSV") }
                OutlinedButton(onClick = { seriesJsonLauncher.launch("sharan-care-3-serie-sensores.json") }) {
                    Text("Série sensores JSON") }
            }
            Text("JSON: botão Exportar cópia acima. Relatórios só a pedido, para a pasta que escolheres.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            if (backupNote.isNotEmpty()) Text(backupNote, color = Amber,
                modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(12.dp))
        CardBox {
            Label("Sessão de diagnóstico")
            Text("Captura pedidos/respostas raw (odómetro, AdBlue, DPF, consumo) " +
                "para ajustar a programação. Só leitura, sem VIN nem localização. " +
                "Não é stream direto para o Muse: partilhas o ficheiro quando quiseres, " +
                "ou gravas em blocos num ficheiro da nuvem escolhido por ti.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            var refs by remember { mutableStateOf(
                "km 180861; AdBlue autonomia 8000 km; média 8,3/8,5; ralenti 0,8 L/h") }
            var diagOn by remember { mutableStateOf(ObdManager.diagSessionActive) }
            var diagNote by remember { mutableStateOf("") }
            OutlinedTextField(refs, { refs = it },
                label = { Text("Referências do quadrante") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            val diagFileLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("text/plain")) { uri ->
                if (uri != null) {
                    // Permissão persistente leve na main; relatório+IO
                    // em background, nota atualizada na main.
                    val permissionError = try {
                        context.contentResolver.takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        null
                    } catch (e: Exception) { e }
                    if (permissionError != null)
                        diagNote = "Falhou: ${permissionError.message}"
                    else {
                        val refsSnapshot = refs
                        UiBackground.io.execute {
                            val note = try {
                                context.applicationContext.contentResolver
                                    .openOutputStream(uri, "wt")?.use {
                                        it.write(ObdManager
                                            .diagnosticReport(refsSnapshot)
                                            .toByteArray()) }
                                "Sessão gravada no ficheiro escolhido. " +
                                    "Repete para atualizar os blocos; para quando quiseres."
                            } catch (e: Exception) { "Falhou: ${e.message}" }
                            UiBackground.postMain { diagNote = note }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                Button(onClick = {
                    diagOn = !diagOn; ObdManager.setDiagSession(diagOn)
                }) { Text(if (diagOn) "Parar sessão" else "Iniciar sessão") }
                OutlinedButton(onClick = {
                    val refsSnapshot = refs
                    UiBackground.io.execute {
                        val report = try {
                            ObdManager.diagnosticReport(refsSnapshot)
                        } catch (_: Exception) { "" }
                        UiBackground.postMain {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT,
                                    "Sharan Care — sessão diagnóstico")
                                putExtra(Intent.EXTRA_TEXT, report)
                            }
                            try {
                                context.startActivity(
                                    Intent.createChooser(send, "Partilhar sessão"))
                            } catch (_: Exception) {}
                        }
                    }
                }) { Text("Partilhar") }
                OutlinedButton(onClick = {
                    diagFileLauncher.launch("sharan-care-3-diagnostico.txt")
                }) { Text("Ficheiro nuvem") }
            }
            var relayOn by remember { mutableStateOf(
                pt.sharancare.clean.obd.RelayServer.running) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                OutlinedButton(onClick = {
                    // Bind/stop em background; botão otimista e depois
                    // sincronizado com o estado real (recusa sem
                    // endereço seguro mostra a mensagem na nota).
                    val target = !relayOn
                    relayOn = target
                    UiBackground.io.execute {
                        val note = try {
                            if (target) pt.sharancare.clean.obd.RelayServer.start(
                                { ObdManager.relayCommand(it) },
                                { ObdManager.log(it) })
                            else {
                                pt.sharancare.clean.obd.RelayServer.stop {
                                    ObdManager.log(it) }
                                "Relay parado."
                            }
                        } catch (e: Exception) { "Falhou: ${e.message}" }
                        val running =
                            pt.sharancare.clean.obd.RelayServer.running
                        UiBackground.postMain {
                            relayOn = running; diagNote = note }
                    }
                }) { Text(if (relayOn) "Parar relay" else "Relay ao vivo (Tailscale)") }
            }
            Text("Relay: Muse liga via Tailscale ao IP:porta com o token do ecrã; " +
                "allowlist só-leitura, VIN bloqueado, nunca expor à internet pública.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            if (diagNote.isNotEmpty()) Text(diagNote, color = Amber,
                modifier = Modifier.padding(top = 8.dp))
            Text("VIN redigido; sem matrícula nem localização.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        }
                }
            }
        } else {
        CardBox {
            Label("Versão da app")
            Text("Sharan Care ${pt.sharancare.clean.BuildConfig.VERSION_NAME} (build ${pt.sharancare.clean.BuildConfig.VERSION_CODE})",
                color = SharanTheme.TextMain, fontSize = 20.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
        }
        Spacer(Modifier.height(12.dp))
        VehicleIdentityCard()
        Spacer(Modifier.height(12.dp))
        CardBox {
            Label("Comunicações")
            Text("Adaptador memorizado: ${settings.adapterName ?: "nenhum"}", color = SharanTheme.TextMain,
                modifier = Modifier.padding(top = 8.dp))
            Text("Estado: ${s.message}", color = Muted, fontSize = 13.sp)
            var refreshDevices by remember { mutableStateOf(0) }
            val devices = remember(s.conn, refreshDevices) { ObdManager.bondedDevices(context) }
            if (devices.isEmpty()) Text(
                "Sem aparelhos emparelhados visíveis. Emparelha o adaptador nas definições Android e concede permissão Bluetooth.",
                color = Amber, modifier = Modifier.padding(top = 8.dp))
            devices.forEach { info ->
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp)
                        .background(Panel, RoundedCornerShape(12.dp))
                        .clickable {
                            onChange(settings.copy(adapterAddress = info.device.address, adapterName = info.name))
                            ObdManager.clearAdapterSetup()
                            ObdManager.connect(context, info.device.address, info.name)
                        }.padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("${info.name} ${info.masked}" + if (info.suggested) " · sugerido" else "",
                        color = SharanTheme.TextMain, fontWeight = FontWeight.Bold)
                    Text(if (info.device.address == settings.adapterAddress) "memorizado" else "escolher",
                        color = Accent, fontSize = 13.sp)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                OutlinedButton(onClick = {
                    ObdManager.requestAdapterSetup("Escolhe o adaptador entre os aparelhos emparelhados")
                }) { Text("Trocar adaptador") }
                OutlinedButton(onClick = { refreshDevices++ }) { Text("Atualizar lista") }
            }
            OutlinedButton(onClick = { ObdManager.requestCloseConfirmation() },
                modifier = Modifier.padding(top = 10.dp)) {
                Text("Fechar sessão e sair") }
            SwitchRow("Ligar automaticamente ao abrir", settings.autoConnect) {
                onChange(settings.copy(autoConnect = it))
            }
            SwitchRow("Reconectar automaticamente", settings.reconnect) {
                onChange(settings.copy(reconnect = it))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                if (settings.adapterAddress != null && !s.connected) {
                    Button(onClick = { ObdManager.connectSaved(context) }) { Text("Ligar agora") }
                }
                if (s.connected || s.conn == ConnState.A_LIGAR ||
                    s.conn == ConnState.SEM_RESPOSTA) {
                    OutlinedButton(onClick = { ObdManager.requestCloseConfirmation() }) { Text("Desligar") }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        CardBox {
            Label("Viatura")
            Text("Quilómetros: ${fmt(settings.odometerKm, 0)} km (atualiza ao registar abastecimento em Viagem)",
                color = SharanTheme.TextMain, modifier = Modifier.padding(top = 10.dp))
            Text(
                if (calibration != null)
                    "Calibração de consumo: ${fmt(calibration, 2)}× (${snapshot.fuel.size} abastecimentos, cobertura ${snapshot.calibrationCoverage?.let { fmt(it * 100, 0) + "%" } ?: "—"})"
                else "Calibração de consumo: sem calibração ainda (${snapshot.fuel.size} abastecimento(s); regista mais e viagens)",
                color = Muted, modifier = Modifier.padding(top = 10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 10.dp)) {
                Text("Depósito AdBlue: ${fmt(settings.adblueTankLitres, 0)} L " +
                    "(calibra no atesto; fontes 16–17 L)",
                    color = Muted, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = {
                    onChange(settings.copy(adblueTankLitres =
                        (settings.adblueTankLitres - 1).coerceIn(5.0, 30.0))) }) { Text("−") }
                OutlinedButton(onClick = {
                    onChange(settings.copy(adblueTankLitres =
                        (settings.adblueTankLitres + 1).coerceIn(5.0, 30.0))) }) { Text("+") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 10.dp)) {
                Text("Última muda de óleo: ${fmt(settings.lastOilChangeKm, 0)} km",
                    color = Muted, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { onChange(settings.copy(
                    lastOilChangeKm = (settings.lastOilChangeKm - 1000).coerceAtLeast(0.0))) }) { Text("−") }
                OutlinedButton(onClick = { onChange(settings.copy(
                    lastOilChangeKm = settings.lastOilChangeKm + 1000)) }) { Text("+") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 6.dp)) {
                Text("Intervalo de revisão: ${fmt(settings.serviceIntervalKm, 0)} km",
                    color = Muted, modifier = Modifier.weight(1f))
                OutlinedButton(onClick = { onChange(settings.copy(serviceIntervalKm =
                    when { settings.serviceIntervalKm > 20000 -> 20000.0
                        settings.serviceIntervalKm > 15000 -> 15000.0
                        else -> 30000.0 })) }) { Text("Alternar") }
            }
            SwitchRow("Sinais acústicos de regeneração (início/fim)", settings.regenChimes) {
                onChange(settings.copy(regenChimes = it))
            }
            Text("Dois sons diferentes tipo VW: início ascendente, fim descendente. Respeita o modo silencioso.",
                color = Muted, modifier = Modifier.padding(top = 4.dp))
            Text("Volume do alerta: ${(settings.regenChimeVolume * 100).toInt()}%",
                color = Muted, modifier = Modifier.padding(top = 10.dp))
            var volumeLocal by remember(settings.regenChimeVolume) {
                mutableStateOf(settings.regenChimeVolume) }
            Slider(
                value = volumeLocal,
                onValueChange = { volumeLocal = it },
                onValueChangeFinished = { onChange(settings.copy(regenChimeVolume = volumeLocal)) },
                valueRange = 0f..1f,
            )
            var soundNote by remember { mutableStateOf("") }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = {
                    soundNote = ObdManager.testRegenChime(context, RegenChime.INICIO, volumeLocal) ?: ""
                }) { Text("Testar início") }
                OutlinedButton(onClick = {
                    soundNote = ObdManager.testRegenChime(context, RegenChime.FIM, volumeLocal) ?: ""
                }) { Text("Testar fim") }
            }
            if (soundNote.isNotEmpty()) Text(soundNote, color = Amber,
                modifier = Modifier.padding(top = 6.dp))
            SwitchRow("Som se desligar o motor a regenerar", settings.soundOnInterrupt) {
                onChange(settings.copy(soundOnInterrupt = it))
            }
            SwitchRow("GPS só para resumo da viagem", settings.gpsSummary) {
                onChange(settings.copy(gpsSummary = it))
            }
            Text("Escala automática do ecrã: ${LocalUiScale.current.label} " +
                "${fmt(LocalUiScale.current.widthDp.toDouble(), 0)}×${fmt(LocalUiScale.current.heightDp.toDouble(), 0)} dp · " +
                "fator ${fmt(LocalUiScale.current.factor.toDouble(), 2)}× (textos e ícones incluídos)",
                color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
            Text("Tamanho da letra: ${fmt(settings.fontScale.toDouble(), 2)}×", color = Muted,
                modifier = Modifier.padding(top = 10.dp))
            var fontLocal by remember(settings.fontScale) { mutableStateOf(settings.fontScale) }
            Slider(
                value = fontLocal,
                onValueChange = { fontLocal = it },
                onValueChangeFinished = { onChange(settings.copy(fontScale = fontLocal)) },
                valueRange = 0.85f..1.35f,
            )
        }
        Spacer(Modifier.height(12.dp))
        CardBox {
            Label("Cópia de segurança")
            val dataStatus = snapshot.dataStatus
            fun fmtDate(ms: Long): String = if (ms == 0L) "nunca" else
                java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", PT_LOCALE).format(java.util.Date(ms))
            Text("Dados: ${dataStatus.result}",
                color = SharanTheme.TextMain, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            Text("Esquema de dados v${dataStatus.schemaVersion} · última cópia exportada: ${fmtDate(dataStatus.lastBackupExportMs)}",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            Text(snapshot.startupSourceNote, color = Muted, fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp))
            snapshot.cloudBackupName?.let {
                Text("Ficheiro da nuvem escolhido: $it", color = Muted, fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp))
            }
            if (dataStatus.backupReminder)
                Text("Há registos mais recentes do que a última cópia. Exporta uma cópia manual e guarda-a na tua nuvem.",
                    color = Amber, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            Text("Última sessão entra automaticamente do Drive, sem escolheres nada: autorização inicial única neste equipamento e depois carrega sozinha sempre que não há tempo real. Escolher manualmente é só para consultar dias/sessões anteriores. Fusão pelo mais recente, nunca apaga nem sobrescreve novo com velho. Detalhe 15 dias; médias globais em agregados.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            var backupNote by remember { mutableStateOf("") }
            // Todo o IO/parse SAF em background serializado; callbacks
            // só atualizam estado na main. Settings importados já
            // persistidos são adotados sem regravar.
            fun saf(errorPrefix: String,
                    work: () -> Pair<String, Settings?>) {
                UiBackground.store.execute {
                    val result = try { work() }
                        catch (e: Exception) {
                            "$errorPrefix${e.message}" to null }
                    UiBackground.postMain {
                        backupNote = result.first
                        result.second?.let { onAdoptSettings(it) }
                        onRefreshSnapshot()
                    }
                }
            }
            val exportLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    context.applicationContext.contentResolver
                        .openOutputStream(uri)?.use {
                            it.write(store.exportBackup().toByteArray()) }
                        ?: error("não foi possível abrir o ficheiro")
                    store.markBackupExported()
                    "Cópia guardada. Guarda-a na tua nuvem." to null
                }
            }
            val importLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) saf("Importação falhou: ") {
                    val text = context.applicationContext.contentResolver
                        .openInputStream(uri)?.bufferedReader()?.readText()
                        ?: error("ficheiro vazio")
                    val note = if (text.trimStart().startsWith("{"))
                        store.importBackup(text) else store.importReportCsv(text)
                    ObdManager.refreshLastSession()
                    note to store.settings()
                }
            }
            val cloudChooseLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) {
                    // Permissão persistente: leve, fica na main.
                    val permissionError = try {
                        context.contentResolver.takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        snapshot.cloudBackupUri?.takeIf { it != uri.toString() }
                            ?.let { old ->
                                try { context.contentResolver
                                    .releasePersistableUriPermission(
                                        android.net.Uri.parse(old),
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                                catch (_: Exception) {}
                            }
                        null
                    } catch (e: Exception) { e }
                    if (permissionError != null)
                        backupNote = "Não foi possível guardar a permissão: ${permissionError.message}"
                    else saf("Não foi possível guardar a permissão: ") {
                        store.cloudBackupUri = uri.toString()
                        store.cloudBackupName =
                            uri.lastPathSegment ?: "cópia Sharan Care"
                        // Escolher importa logo a última sessão (fusão
                        // segura, serializada com o merge automático).
                        val note = store.mergeCloudBackup { true }
                        ObdManager.refreshLastSession()
                        note to store.settings()
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                Button(onClick = { exportLauncher.launch("sharan-care-3-copia.json") }) {
                    Text("Exportar cópia") }
                OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/json", "text/plain", "text/csv", "text/comma-separated-values")) }) {
                    Text("Consultar sessão anterior") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = {
                    cloudChooseLauncher.launch(arrayOf("application/json", "text/plain"))
                }) { Text("Autorizar Drive (1 vez)") }
                snapshot.cloudBackupUri?.let { cloudUri ->
                    OutlinedButton(onClick = {
                        saf("Falhou: ") {
                            // Nunca sobrescrever direto: funde antes
                            // (outro equipamento pode ter dados novos).
                            if (!store.writeCloudBackup(force = true))
                                error(store.syncNote)
                            "Cópia atualizada no ficheiro da nuvem." to null
                        }
                    }) { Text("Exportar para a nuvem") }
                }
            }
            var autoSync by remember { mutableStateOf(snapshot.autoSync) }
            LaunchedEffect(snapshot.autoSync) { autoSync = snapshot.autoSync }
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 8.dp)) {
                Switch(checked = autoSync, onCheckedChange = { enabled ->
                    autoSync = enabled
                    backupNote = if (enabled)
                        "Sincronização automática ligada (ficheiro escolhido)." else
                        "Sincronização automática desligada; cópia só manual."
                    UiBackground.store.execute {
                        try { store.autoSync = enabled } catch (_: Exception) {}
                        UiBackground.postMain { onRefreshSnapshot() }
                    }
                })
                Text(" Sincronização automática", color = SharanTheme.TextMain)
            }
            Text(snapshot.syncNote, color = Muted, fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp))
            Text(snapshot.pendingNote, color = if (snapshot.pendingNote.startsWith("Pendente")) Amber else Muted,
                fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            Text(if (snapshot.driveFolderAuthorized)
                    "Pasta Drive autorizada: ${snapshot.driveFolderName ?: "Sharan Care"}"
                else "Pasta Drive por autorizar: necessária uma vez para o OFF " +
                    "atualizar cópia, relatório e série sem pedir destino.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = onAuthorizeDriveFolder) {
                    Text(if (snapshot.driveFolderAuthorized) "Trocar pasta Drive" else "Autorizar pasta Drive (1 vez)") }
                if (snapshot.driveFolderAuthorized) Button(onClick = {
                    backupNote = "A guardar no Drive…"
                    saf("Drive: ") {
                        store.createPendingPackage(reportSnapshot(store),
                            System.currentTimeMillis())
                        if (!store.retryPendingSync())
                            error("pendente local. ${store.syncNote}")
                        "Guardado no Drive. ${store.syncNote}" to null
                    }
                }) { Text("Atualizar no Drive") }
            }
            snapshot.globalAverageL100?.let {
                Text("Média global (agregados + detalhe 15 dias): ≈ ${fmt(it)} L/100",
                    color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp)) }
            val reportCsvLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("text/csv")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    context.applicationContext.contentResolver
                        .openOutputStream(uri, "wt")?.use {
                            it.write(store.reportCsv(reportSnapshot(store))
                                .toByteArray()) } ?: error("inacessível")
                    "Relatório CSV guardado onde escolheste (pasta Drive incluída)." to null
                } }
            val reportPdfLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    val doc = android.graphics.pdf.PdfDocument()
                    try {
                        val page = doc.startPage(android.graphics.pdf.PdfDocument.PageInfo
                            .Builder(595, 842, 1).create())
                        val paint = android.graphics.Paint().apply { textSize = 12f }
                        store.reportText(reportSnapshot(store)).lines().take(55)
                            .forEachIndexed { i, line ->
                                page.canvas.drawText(line.take(95), 40f,
                                    50f + i * 14f, paint) }
                        doc.finishPage(page)
                        context.applicationContext.contentResolver
                            .openOutputStream(uri, "wt")?.use { doc.writeTo(it) }
                            ?: error("inacessível")
                    } finally { doc.close() }
                    "Relatório PDF guardado onde escolheste." to null
                } }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = { reportCsvLauncher.launch("sharan-care-3-relatorio.csv") }) {
                    Text("Relatório CSV") }
                OutlinedButton(onClick = { reportPdfLauncher.launch("sharan-care-3-relatorio.pdf") }) {
                    Text("Relatório PDF") }
            }
            val seriesCsvLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("text/csv")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    context.applicationContext.contentResolver
                        .openOutputStream(uri, "wt")?.use {
                            it.write(store.sensorSeriesCsv().toByteArray()) }
                        ?: error("inacessível")
                    "Série de sensores CSV guardada (15 dias, 1 amostra/s)." to null
                } }
            val seriesJsonLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) saf("Falhou: ") {
                    context.applicationContext.contentResolver
                        .openOutputStream(uri, "wt")?.use {
                            it.write(store.sensorSeriesJson().toByteArray()) }
                        ?: error("inacessível")
                    "Série de sensores JSON guardada (15 dias, 1 amostra/s)." to null
                } }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 8.dp)) {
                OutlinedButton(onClick = { seriesCsvLauncher.launch("sharan-care-3-serie-sensores.csv") }) {
                    Text("Série sensores CSV") }
                OutlinedButton(onClick = { seriesJsonLauncher.launch("sharan-care-3-serie-sensores.json") }) {
                    Text("Série sensores JSON") }
            }
            Text("JSON: botão Exportar cópia acima. Relatórios só a pedido, para a pasta que escolheres.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            if (backupNote.isNotEmpty()) Text(backupNote, color = Amber,
                modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(12.dp))
        CardBox {
            Label("Sessão de diagnóstico")
            Text("Captura pedidos/respostas raw (odómetro, AdBlue, DPF, consumo) " +
                "para ajustar a programação. Só leitura, sem VIN nem localização. " +
                "Não é stream direto para o Muse: partilhas o ficheiro quando quiseres, " +
                "ou gravas em blocos num ficheiro da nuvem escolhido por ti.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            var refs by remember { mutableStateOf(
                "km 180861; AdBlue autonomia 8000 km; média 8,3/8,5; ralenti 0,8 L/h") }
            var diagOn by remember { mutableStateOf(ObdManager.diagSessionActive) }
            var diagNote by remember { mutableStateOf("") }
            OutlinedTextField(refs, { refs = it },
                label = { Text("Referências do quadrante") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            val diagFileLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.CreateDocument("text/plain")) { uri ->
                if (uri != null) {
                    // Permissão persistente leve na main; relatório+IO
                    // em background, nota atualizada na main.
                    val permissionError = try {
                        context.contentResolver.takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        null
                    } catch (e: Exception) { e }
                    if (permissionError != null)
                        diagNote = "Falhou: ${permissionError.message}"
                    else {
                        val refsSnapshot = refs
                        UiBackground.io.execute {
                            val note = try {
                                context.applicationContext.contentResolver
                                    .openOutputStream(uri, "wt")?.use {
                                        it.write(ObdManager
                                            .diagnosticReport(refsSnapshot)
                                            .toByteArray()) }
                                "Sessão gravada no ficheiro escolhido. " +
                                    "Repete para atualizar os blocos; para quando quiseres."
                            } catch (e: Exception) { "Falhou: ${e.message}" }
                            UiBackground.postMain { diagNote = note }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                Button(onClick = {
                    diagOn = !diagOn; ObdManager.setDiagSession(diagOn)
                }) { Text(if (diagOn) "Parar sessão" else "Iniciar sessão") }
                OutlinedButton(onClick = {
                    val refsSnapshot = refs
                    UiBackground.io.execute {
                        val report = try {
                            ObdManager.diagnosticReport(refsSnapshot)
                        } catch (_: Exception) { "" }
                        UiBackground.postMain {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT,
                                    "Sharan Care — sessão diagnóstico")
                                putExtra(Intent.EXTRA_TEXT, report)
                            }
                            try {
                                context.startActivity(
                                    Intent.createChooser(send, "Partilhar sessão"))
                            } catch (_: Exception) {}
                        }
                    }
                }) { Text("Partilhar") }
                OutlinedButton(onClick = {
                    diagFileLauncher.launch("sharan-care-3-diagnostico.txt")
                }) { Text("Ficheiro nuvem") }
            }
            var relayOn by remember { mutableStateOf(
                pt.sharancare.clean.obd.RelayServer.running) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(top = 10.dp)) {
                OutlinedButton(onClick = {
                    // Bind/stop em background; botão otimista e depois
                    // sincronizado com o estado real (recusa sem
                    // endereço seguro mostra a mensagem na nota).
                    val target = !relayOn
                    relayOn = target
                    UiBackground.io.execute {
                        val note = try {
                            if (target) pt.sharancare.clean.obd.RelayServer.start(
                                { ObdManager.relayCommand(it) },
                                { ObdManager.log(it) })
                            else {
                                pt.sharancare.clean.obd.RelayServer.stop {
                                    ObdManager.log(it) }
                                "Relay parado."
                            }
                        } catch (e: Exception) { "Falhou: ${e.message}" }
                        val running =
                            pt.sharancare.clean.obd.RelayServer.running
                        UiBackground.postMain {
                            relayOn = running; diagNote = note }
                    }
                }) { Text(if (relayOn) "Parar relay" else "Relay ao vivo (Tailscale)") }
            }
            Text("Relay: Muse liga via Tailscale ao IP:porta com o token do ecrã; " +
                "allowlist só-leitura, VIN bloqueado, nunca expor à internet pública.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            if (diagNote.isNotEmpty()) Text(diagNote, color = Amber,
                modifier = Modifier.padding(top = 8.dp))
            Text("VIN redigido; sem matrícula nem localização.",
                color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
        }
        }
    }
}
@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = SharanTheme.TextMain, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
