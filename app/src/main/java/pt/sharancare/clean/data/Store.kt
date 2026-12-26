package pt.sharancare.clean.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import pt.sharancare.clean.domain.Aggregates
import pt.sharancare.clean.domain.CloudWriteDecision
import pt.sharancare.clean.domain.Confidence
import pt.sharancare.clean.domain.IdField
import pt.sharancare.clean.domain.MonthlyAggregates
import pt.sharancare.clean.domain.OdometerGuard
import pt.sharancare.clean.domain.OffSyncPolicy
import pt.sharancare.clean.domain.DriveCanonical
import pt.sharancare.clean.domain.PendingSyncMeta
import pt.sharancare.clean.domain.SensorSeries
import pt.sharancare.clean.domain.ReportDate
import pt.sharancare.clean.domain.SeriesPrunePolicy
import pt.sharancare.clean.domain.TripSummary
import pt.sharancare.clean.domain.TripType
import pt.sharancare.clean.domain.VehicleProfile
import pt.sharancare.clean.domain.ClusterProfile
import pt.sharancare.clean.domain.ClusterProfileCodec
import java.util.UUID

data class FuelEntry(val id: String, val tsMs: Long, val litres: Double, val odometerKm: Double, val origin: String)

data class Settings(
    val adapterAddress: String? = null,
    val adapterName: String? = null,
    val autoConnect: Boolean = true,
    val reconnect: Boolean = true,
    val odometerKm: Double = 181029.0,
    val soundOnInterrupt: Boolean = true,
    val regenChimes: Boolean = true,
    val regenChimeVolume: Float = 0.8f,
    val gpsSummary: Boolean = true,
    val fontScale: Float = 1.0f,
    val diagSensors: List<String> = pt.sharancare.clean.domain.SensorCatalog.DEFAULT,
    val adblueTankLitres: Double = 17.0,
    val lastOilChangeKm: Double = 163000.0,
    val serviceIntervalKm: Double = 30000.0,
    val updatedAtMs: Long = 0,
)

/** Acumuladores da viagem em curso, persistidos para sobreviver ao processo.
 *  Campos GPS (0.8.1) com defaults: rascunhos antigos sem eles leem 0. */
data class TripDraft(
    val startedAtMs: Long, val distanceKm: Double, val litres: Double,
    val maxSpeedKmh: Double, val stops: Int,
    val urbanKm: Double, val roadKm: Double, val motorwayKm: Double,
    val engineOnSec: Double,
    val gpsDistanceKm: Double = 0.0,
    val gpsUrbanKm: Double = 0.0,
    val gpsRoadKm: Double = 0.0,
    val gpsMotorwayKm: Double = 0.0,
    val gpsFixes: Int = 0,
    val litresMeasured: Double = 0.0, // 3.0.11: parte 111A/5E de litres
)

/**
 * Dados locais primeiro; UUID/timestamp/origem únicos prontos para Drive depois.
 *
 * Concorrência (council 0.8.1 P1): há VÁRIAS instâncias de Store no
 * processo (MainActivity, ObdManager, serviço), por isso o lock é um
 * único monitor partilhado no companion — TODAS as mutações e
 * read-modify-write (settings/fuel/trips/vehicle/draft/cloud
 * uri/notas/autoSync/snapshot/cluster/série/import/export) passam por
 * ele. É reentrante (saveVehicleProfile -> saveSettings é seguro) e a
 * revisão só incrementa dentro dele, o que mantém as caches de todas
 * as instâncias consistentes.
 *
 * IO da nuvem NÃO segura o lock global (bloquearia a UI): leitura e
 * escrita do ficheiro correm sob um lock de sincronização dedicado
 * (CLOUD_LOCK), que serializa merge/write entre si; dentro dele, cada
 * secção de prefs/import/export entra no lock global por instantes.
 * Ordem de locks é sempre CLOUD_LOCK -> LOCK, nunca o inverso, e
 * nenhum código sob LOCK chama merge/write da nuvem: sem deadlock.
 * Limite conhecido: outro equipamento a escrever no mesmo ficheiro
 * entre a nossa leitura e escrita não é detetável via SAF/Drive
 * (sem compare-and-swap); a fusão registo a registo na escrita
 * seguinte recupera o que esse equipamento tiver gravado.
 */
class Store(private val appContext: Context) {
    private val context get() = appContext
    private var settingsCache: Settings? = null
    private var fuelCache: List<FuelEntry>? = null
    private var tripsCache: List<TripSummary>? = null
    private var vehicleCache: VehicleProfile? = null
    private var cacheRevision = -1L
    private val prefs = context.getSharedPreferences("sharan_care_clean", Context.MODE_PRIVATE)

    companion object {
        /** Lock global de dados: um só para todas as instâncias. */
        private val LOCK = Any()
        /** Serializa merge/write da nuvem (IO fora do LOCK). */
        private val CLOUD_LOCK = Any()
        @Volatile private var instance: Store? = null
        // Cache da série de sensores partilhada (chave = path|tamanho|mtime).
        private var seriesCacheKey: String? = null
        private var seriesCacheLines: List<String> = emptyList()
        private var seriesCacheAtMs: Long = 0L

        /** Instância única preferida; o construtor continua válido e
         *  seguro graças ao lock global partilhado. */
        fun get(context: Context): Store = instance ?: synchronized(LOCK) {
            instance ?: Store(context.applicationContext).also { instance = it }
        }
    }

    private inline fun <T> locked(block: () -> T): T = synchronized(LOCK, block)

    /** Revisão persistida: qualquer escrita (nesta ou noutra instância) invalida caches.
     *  Só ler/incrementar sob LOCK. */
    private fun revision(): Long = prefs.getLong("data_revision", 0)
    private fun freshCaches() {
        val r = revision()
        if (r != cacheRevision) {
            cacheRevision = r
            settingsCache = null; fuelCache = null; tripsCache = null; vehicleCache = null
        }
    }
    private fun bumpRevision(e: android.content.SharedPreferences.Editor) {
        e.putLong("data_revision", revision() + 1)
    }
    /** Editor já com revisão incrementada; só sob LOCK. */
    private fun editor() = prefs.edit().also { bumpRevision(it) }
    private fun afterWrite() { cacheRevision = revision() }

    val origin: String = locked {
        prefs.getString("origin_id", null) ?: run {
            val o = UUID.randomUUID().toString()
            prefs.edit().putString("origin_id", o).apply(); o
        }
    }

    fun settings(): Settings = locked { settingsLocked() }
    private fun settingsLocked(): Settings { freshCaches(); return settingsCache ?: Settings(
        adapterAddress = prefs.getString("adapter_address", null),
        adapterName = prefs.getString("adapter_name", null),
        autoConnect = prefs.getBoolean("auto_connect", true),
        reconnect = prefs.getBoolean("reconnect", true),
        odometerKm = OdometerGuard.repair(prefs.getFloat("odometer_km", 181029f).toDouble(),
            prefs.getFloat("last_oil_km", 163000f).toDouble()),
        soundOnInterrupt = prefs.getBoolean("sound_interrupt", true),
        regenChimes = prefs.getBoolean("sound_regen", true),
        regenChimeVolume = prefs.getFloat("sound_regen_volume", 0.8f).coerceIn(0f,1f),
        gpsSummary = prefs.getBoolean("gps_summary", true),
        fontScale = prefs.getFloat("font_scale", 1.0f),
        diagSensors = pt.sharancare.clean.domain.SensorCatalog.sanitize(
            (prefs.getString("diag_sensors", null)?.split(",") ?: emptyList())),
        adblueTankLitres = prefs.getFloat("adblue_tank_litres", 17f).toDouble().coerceIn(5.0, 30.0),
        lastOilChangeKm = prefs.getFloat("last_oil_km", 163000f).toDouble(),
        serviceIntervalKm = prefs.getFloat("service_interval_km", 30000f).toDouble().coerceIn(5000.0, 40000.0),
        updatedAtMs = prefs.getLong("settings_updated_ms", 0),
    ).also { settingsCache = it } }

    fun saveSettings(sIn: Settings, keepTimestamp: Boolean = false) =
        locked { saveSettingsLocked(sIn, keepTimestamp) }

    private fun saveSettingsLocked(sIn: Settings, keepTimestamp: Boolean = false) {
        freshCaches()
        // Devil P1: cada save real renova timestamp (fusão mais-recente);
        // importação mantém o timestamp do ficheiro.
        val prevKm = settingsCache?.odometerKm ?: prefs.getFloat("odometer_km", 0f).toDouble()
        val guarded = if (OdometerGuard.acceptable(sIn.odometerKm, prevKm)) sIn
            else sIn.copy(odometerKm = OdometerGuard.repair(sIn.odometerKm,
                sIn.lastOilChangeKm).takeIf { OdometerGuard.acceptable(it, prevKm) } ?: prevKm)
        val s = if (keepTimestamp && guarded.updatedAtMs > 0) guarded
            else guarded.copy(updatedAtMs = System.currentTimeMillis())
        settingsCache = s
        editor()
            .putString("adapter_address", s.adapterAddress)
            .putString("adapter_name", s.adapterName)
            .putBoolean("auto_connect", s.autoConnect)
            .putBoolean("reconnect", s.reconnect)
            .putFloat("odometer_km", s.odometerKm.toFloat())
            .putBoolean("sound_interrupt", s.soundOnInterrupt)
            .putBoolean("sound_regen", s.regenChimes)
            .putFloat("sound_regen_volume", s.regenChimeVolume.coerceIn(0f,1f))
            .putBoolean("gps_summary", s.gpsSummary)
            .putFloat("font_scale", s.fontScale)
            .putString("diag_sensors",
                pt.sharancare.clean.domain.SensorCatalog.sanitize(s.diagSensors).joinToString(","))
            .putFloat("adblue_tank_litres", s.adblueTankLitres.coerceIn(5.0, 30.0).toFloat())
            .putFloat("last_oil_km", s.lastOilChangeKm.toFloat())
            .putFloat("service_interval_km", s.serviceIntervalKm.coerceIn(5000.0, 40000.0).toFloat())
            .putLong("settings_updated_ms", s.updatedAtMs)
            .apply(); afterWrite()
    }

    private fun parseArray(key: String): JSONArray =
        try { JSONArray(prefs.getString(key, "[]")) } catch (_: Exception) { JSONArray() }

    /** Raw ilegível nunca é destruído por uma reescrita: fica copiado
     *  numa chave de preservação antes de a chave principal ser escrita. */
    private fun preserveUnreadableLocked(key: String) {
        val raw = prefs.getString(key, null) ?: return
        if (raw.isBlank()) return
        val readable = try { JSONArray(raw); true } catch (_: Exception) { false }
        if (!readable && prefs.getString("${key}_unreadable_backup", null) != raw)
            prefs.edit().putString("${key}_unreadable_backup", raw).apply()
    }

    private fun fuelFrom(o: JSONObject): FuelEntry? = try {
        FuelEntry(o.getString("id"), o.getLong("ts"), o.getDouble("litres"),
            o.getDouble("km"), o.optString("origin", origin))
    } catch (_: Exception) { null }

    private fun fuelToJson(it: FuelEntry): JSONObject =
        JSONObject().put("id", it.id).put("ts", it.tsMs)
            .put("litres", it.litres).put("km", it.odometerKm).put("origin", it.origin)

    /** Objetos raw que não fazem parse: preservados nas reescritas. */
    private fun invalidFuelRawLocked(): List<JSONObject> {
        val arr = parseArray("fuel")
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i)
            if (o == null || fuelFrom(o) == null) o ?: JSONObject().put("_raw", arr.opt(i)?.toString()) else null
        }
    }

    fun fuelEntries(): List<FuelEntry> = locked { fuelEntriesLocked() }
    private fun fuelEntriesLocked(): List<FuelEntry> { freshCaches(); return fuelCache ?: run {
        val arr = parseArray("fuel")
        (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { fuelFrom(it) } }
            .sortedBy { it.odometerKm }.also { fuelCache = it } } }

    fun addFuel(litres: Double, odometerKm: Double): FuelEntry = locked {
        val e = FuelEntry(UUID.randomUUID().toString(), System.currentTimeMillis(), litres, odometerKm, origin)
        preserveUnreadableLocked("fuel")
        val arr = JSONArray()
        (fuelEntriesLocked() + e).forEach { arr.put(fuelToJson(it)) }
        invalidFuelRawLocked().forEach { arr.put(it) }
        editor().putString("fuel", arr.toString()).commit()
        fuelCache = null; afterWrite()
        e
    }

    private fun tripFrom(o: JSONObject): TripSummary? {
        if (o.optBoolean("sim", false)) return null // resíduo do simulador removido
        return try {
            TripSummary(
                id = o.getString("id"), startedAtMs = o.getLong("start"), endedAtMs = o.getLong("end"),
                distanceKm = o.getDouble("dist"), durationMin = o.getDouble("dur"),
                avgSpeedKmh = o.getDouble("avg"), maxSpeedKmh = o.getDouble("max"),
                stops = o.optInt("stops", 0), litresEstimated = o.getDouble("litres"),
                type = TripType.valueOf(o.getString("type")),
                urbanPct = o.getDouble("urban"), roadPct = o.getDouble("road"),
                motorwayPct = o.getDouble("motorway"), origin = o.optString("origin", origin),
                distanceSource = o.optString("distSrc", "OBD"),
                calcVersion = o.optInt("calcVersion", 1),
            )
        } catch (_: Exception) { null }
    }

    private fun tripToJson(it: TripSummary): JSONObject = JSONObject()
        .put("id", it.id).put("start", it.startedAtMs).put("end", it.endedAtMs)
        .put("dist", it.distanceKm).put("dur", it.durationMin).put("avg", it.avgSpeedKmh)
        .put("max", it.maxSpeedKmh).put("stops", it.stops)
        .put("litres", it.litresEstimated).put("type", it.type.name)
        .put("urban", it.urbanPct).put("road", it.roadPct).put("motorway", it.motorwayPct)
        .put("origin", it.origin).put("distSrc", it.distanceSource)
        .put("calcVersion", it.calcVersion)

    /** Registos inválidos/desconhecidos preservados nas reescritas de
     *  viagens (exceto resíduo "sim", removido de propósito). */
    private fun invalidTripRawLocked(): List<JSONObject> {
        val arr = parseArray("trips")
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i)
            when {
                o == null -> JSONObject().put("_raw", arr.opt(i)?.toString())
                o.optBoolean("sim", false) -> null
                tripFrom(o) == null -> o
                else -> null
            }
        }
    }

    fun trips(): List<TripSummary> = locked { tripsLocked() }
    private fun tripsLocked(): List<TripSummary> { freshCaches(); return tripsCache ?: run {
        val arr = parseArray("trips")
        (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { tripFrom(it) } }
            .sortedByDescending { it.startedAtMs }.also { tripsCache = it } } }

    /** Escreve detalhe + agregados num só edit (nunca um sem o outro). */
    private fun writeTripsAndAggregatesLocked(
        detail: List<TripSummary>, aggregates: MonthlyAggregates,
    ) {
        preserveUnreadableLocked("trips")
        val arr = JSONArray()
        detail.forEach { arr.put(tripToJson(it)) }
        invalidTripRawLocked().forEach { arr.put(it) }
        preserveUnreadableAggregatesLocked()
        editor()
            .putString("trips", arr.toString())
            .putString("monthly_aggregates", aggregatesToJson(aggregates).toString())
            .commit()
        tripsCache = null; afterWrite()
    }

    /**
     * Upsert por ID + teto de 300: mesma viagem outra vez substitui
     * (não duplica); expulsas pelo teto são agregadas por ID, não perdidas.
     */
    fun addTrip(t: TripSummary) = locked {
        val result = Aggregates.upsertAndCap(tripsLocked(), t, aggregatesModelLocked())
        writeTripsAndAggregatesLocked(result.detail, result.aggregates)
    }

    fun saveTripDraft(d: TripDraft?) = locked {
        if (d == null) {
            editor().remove("trip_draft").commit(); afterWrite()
        } else {
            val o = JSONObject()
                .put("start", d.startedAtMs).put("dist", d.distanceKm).put("litres", d.litres)
                .put("max", d.maxSpeedKmh).put("stops", d.stops)
                .put("urban", d.urbanKm).put("road", d.roadKm).put("motorway", d.motorwayKm)
                .put("engineSec", d.engineOnSec)
                .put("gpsDist", d.gpsDistanceKm).put("gpsUrban", d.gpsUrbanKm)
                .put("gpsRoad", d.gpsRoadKm).put("gpsMotorway", d.gpsMotorwayKm)
                .put("gpsFixes", d.gpsFixes)
                .put("litresMeasured", d.litresMeasured)
            editor().putString("trip_draft", o.toString()).commit(); afterWrite()
        }
    }

    fun tripDraft(): TripDraft? = locked {
        try {
            val raw = prefs.getString("trip_draft", null)
            if (raw == null) null else {
                val o = JSONObject(raw)
                TripDraft(o.getLong("start"), o.getDouble("dist"), o.getDouble("litres"),
                    o.getDouble("max"), o.getInt("stops"), o.getDouble("urban"),
                    o.getDouble("road"), o.getDouble("motorway"), o.getDouble("engineSec"),
                    gpsDistanceKm = o.optDouble("gpsDist", 0.0),
                    gpsUrbanKm = o.optDouble("gpsUrban", 0.0),
                    gpsRoadKm = o.optDouble("gpsRoad", 0.0),
                    gpsMotorwayKm = o.optDouble("gpsMotorway", 0.0),
                    gpsFixes = o.optInt("gpsFixes", 0),
                    litresMeasured = o.optDouble("litresMeasured", 0.0))
            }
        } catch (_: Exception) { null }
    }

    private fun fieldFrom(o: JSONObject?, key: String): IdField {
        val f = o?.optJSONObject(key) ?: return IdField()
        return IdField(
            value = f.optString("v").takeIf { it.isNotEmpty() },
            manual = f.optBoolean("manual", false),
            atMs = f.optLong("at", 0),
            confidence = try { Confidence.valueOf(f.optString("conf", "NENHUMA")) }
                catch (_: Exception) { Confidence.NENHUMA },
            pendingEcu = f.optString("pending").takeIf { it.isNotEmpty() },
            sourceName = f.optString("src").takeIf { it.isNotEmpty() },
        )
    }
    fun vehicleProfile(): VehicleProfile = locked { vehicleProfileLocked() }
    private fun vehicleProfileLocked(): VehicleProfile { freshCaches(); return vehicleCache ?: run {
        val raw = prefs.getString("vehicle_profile", null)
        if (raw == null) {
            // Semente honesta: km já registado entra como manual, resto por identificar.
            VehicleProfile(odometerKm = IdField(
                settingsLocked().odometerKm.toLong().toString(), manual = true,
                confidence = Confidence.MEDIA))
        } else try {
            val o = JSONObject(raw)
            VehicleProfile(
                vin = fieldFrom(o, "vin"), brandModel = fieldFrom(o, "brandModel"),
                year = fieldFrom(o, "year"), engineCode = fieldFrom(o, "engineCode"),
                ecuPart = fieldFrom(o, "ecuPart"), ecuSoftware = fieldFrom(o, "ecuSoftware"),
                ecuHardware = fieldFrom(o, "ecuHardware"), ecuSerial = fieldFrom(o, "ecuSerial"),
                calibrationId = fieldFrom(o, "calibrationId"), cvn = fieldFrom(o, "cvn"),
                ecuName = fieldFrom(o, "ecuName"), odometerKm = fieldFrom(o, "odometerKm"),
                supportedPids = o.optJSONArray("pids")?.let { a ->
                    (0 until a.length()).map { a.getInt(it) }.toSet() } ?: emptySet(),
                lastReadMs = o.optLong("lastRead", 0),
                lastReadNote = o.optString("note", "Por identificar — liga à ECU"),
                profileOverride = o.optString("profileOverride").takeIf { it.isNotEmpty() },
            )
        } catch (_: Exception) { VehicleProfile() }
    }.let { prof ->
        // Reparação 16/12: âncora truncada 18086 -> 180860 (x10 coerente
        // com última muda 163000). Sem forçar: só quando impossível.
        val km = prof.odometerKm.value?.toDoubleOrNull()
        val fixed = km?.let { OdometerGuard.repair(it, settingsLocked().lastOilChangeKm) }
        val base = if (km != null && fixed != null && fixed != km)
            prof.copy(odometerKm = prof.odometerKm.copy(
                value = fixed.toLong().toString(),
                sourceName = "≈ estimado (âncora reparada x10)"))
        else prof
        // Âncora quadrante 20/12/2026 16:22: 181029 km (K706 mostrava
        // 180002 estimado). Âncora velha sobe para a referência datada;
        // estimativa calibrada + viagem, nunca leitura ECU inventada.
        val bkm = base.odometerKm.value?.toDoubleOrNull()
        if (bkm != null && bkm in 170000.0..181028.0)
            base.copy(odometerKm = base.odometerKm.copy(value = "181029",
                atMs = 1797783720000L,
                sourceName = "≈ estimado (âncora quadrante 20/12/2026 + viagem)"))
        else base
    }.also { vehicleCache = it } }

    fun saveVehicleProfile(p: VehicleProfile) = locked { saveVehicleProfileLocked(p) }
    private fun saveVehicleProfileLocked(p: VehicleProfile) {
        freshCaches()
        vehicleCache = p
        fun f(field: IdField) = JSONObject()
            .put("v", field.value ?: "").put("manual", field.manual)
            .put("at", field.atMs).put("conf", field.confidence.name)
            .put("pending", field.pendingEcu ?: "").put("src", field.sourceName ?: "")
        val o = JSONObject()
            .put("vin", f(p.vin)).put("brandModel", f(p.brandModel)).put("year", f(p.year))
            .put("engineCode", f(p.engineCode)).put("ecuPart", f(p.ecuPart))
            .put("ecuSoftware", f(p.ecuSoftware)).put("ecuHardware", f(p.ecuHardware))
            .put("ecuSerial", f(p.ecuSerial)).put("calibrationId", f(p.calibrationId))
            .put("cvn", f(p.cvn)).put("ecuName", f(p.ecuName)).put("odometerKm", f(p.odometerKm))
            .put("pids", JSONArray(p.supportedPids.sorted()))
            .put("lastRead", p.lastReadMs).put("note", p.lastReadNote)
            .put("profileOverride", p.profileOverride ?: "")
        editor().putString("vehicle_profile", o.toString()).apply(); afterWrite()
        p.odometerKm.value?.toDoubleOrNull()?.let { km ->
            if (km > 0 && settingsLocked().odometerKm != km)
                saveSettingsLocked(settingsLocked().copy(odometerKm = km))
        }
    }

    private fun invalidCount(key: String, valid: Int): Int {
        val raw = prefs.getString(key, null) ?: return 0
        val arr = try { JSONArray(raw) } catch (_: Exception) { return 1 }
        return (arr.length() - valid).coerceAtLeast(0)
    }

    fun dataStatus(): DataHealth.Status = locked { dataStatusLocked() }
    private fun dataStatusLocked(): DataHealth.Status {
        freshCaches()
        val fuel = fuelEntriesLocked(); val trips = tripsLocked()
        return DataHealth.Status(
            schemaVersion = prefs.getInt("data_schema_version", 0),
            lastCheckMs = prefs.getLong("data_last_check_ms", 0),
            lastCheckAppVersion = prefs.getString("data_last_check_app", "") ?: "",
            result = prefs.getString("data_last_check_result", "Por verificar") ?: "Por verificar",
            fuelCount = fuel.size, tripCount = trips.size,
            invalidRecords = invalidCount("fuel", fuel.size) + invalidCount("trips", trips.size),
            lastBackupExportMs = prefs.getLong("last_backup_export_ms", 0),
            latestRecordMs = maxOf(
                fuel.maxOfOrNull { it.tsMs } ?: 0,
                trips.maxOfOrNull { it.endedAtMs } ?: 0,
            ),
        )
    }

    /**
     * Primeiro arranque após atualização: verifica integridade e migra o
     * esquema sem apagar nada. Registos ilegíveis ficam guardados e são
     * contados no resultado; nunca são removidos automaticamente.
     * Migração 0.8.1: agregados antigos [litros,km,count] passam a
     * contribuições com ID sintético (hash do conteúdo) — ver Aggregates.
     */
    fun verifyDataOnUpdate(
        appVersion: String = pt.sharancare.clean.BuildConfig.VERSION_NAME,
        appVersionCode: Int = pt.sharancare.clean.BuildConfig.VERSION_CODE,
    ): DataHealth.Status = locked {
        migrateLegacyAggregatesLocked()
        val storedSchema = prefs.getInt("data_schema_version", 0)
        val lastCode = prefs.getInt("data_last_checked_version_code", 0)
        if (!DataHealth.needsCheck(lastCode, appVersionCode, storedSchema))
            return@locked dataStatusLocked()
        // Migração 0 -> 1: só acrescenta metadados; dados existentes intocados.
        // Instalação nova: NÃO carimbar settings com "agora" — isso fazia
        // os dados locais parecerem mais recentes que a cópia da nuvem e
        // bloqueava a importação da última sessão. updatedAtMs só muda
        // quando Rafael altera definições a sério.
        val st = dataStatusLocked()
        val result = if (st.invalidRecords == 0)
            "Dados atualizados e íntegros (${st.fuelCount} abastecimentos, ${st.tripCount} viagens)"
        else
            "Dados atualizados; ${st.invalidRecords} registo(s) ilegível(eis) preservado(s) sem apagar"
        editor()
            .putInt("data_schema_version", DataHealth.SCHEMA_VERSION)
            .putInt("data_last_checked_version_code", appVersionCode)
            .putLong("data_last_check_ms", System.currentTimeMillis())
            .putString("data_last_check_app", appVersion)
            .putString("data_last_check_result", result)
            .apply()
        afterWrite()
        settingsCache = null; fuelCache = null; tripsCache = null; vehicleCache = null
        dataStatusLocked()
    }

    var cloudBackupUri: String?
        get() = locked { prefs.getString("cloud_backup_uri", null) }
        set(v) = locked { editor().putString("cloud_backup_uri", v).commit(); afterWrite() }
    var cloudBackupName: String?
        get() = locked { prefs.getString("cloud_backup_name", null) }
        set(v) = locked { prefs.edit().putString("cloud_backup_name", v).commit() }
    var startupSourceNote: String
        get() = locked { prefs.getString("startup_source_note", "Fonte no arranque: dados locais") ?: "" }
        set(v) = locked { prefs.edit().putString("startup_source_note", v).apply() }

    var autoSync: Boolean
        get() = locked { prefs.getBoolean("auto_sync", true) }
        set(v) = locked { prefs.edit().putBoolean("auto_sync", v).apply() }
    var syncNote: String
        get() = locked { prefs.getString("sync_note", "Sincronização: por iniciar") ?: "" }
        set(v) = locked { prefs.edit().putString("sync_note", v).apply() }

    /**
     * Escreve cópia atualizada no ficheiro da nuvem escolhido (consentido).
     * Council P1: relê o ficheiro atual e FUNDE antes de escrever — uma
     * cópia mais recente de outro equipamento nunca é sobrescrita com
     * dados velhos. Ficheiro vazio escreve direto; ficheiro inválido/
     * não-Sharan ou ilegível NÃO é sobrescrito (pode ser de outra app
     * ou de uma versão futura) e a syncNote explica.
     */
    fun writeCloudBackup(force: Boolean = false): Boolean = synchronized(CLOUD_LOCK) {
        val uriText = cloudBackupUri ?: return@synchronized false
        if (!autoSync && !force) return@synchronized false
        val uri = android.net.Uri.parse(uriText)
        // IO fora do lock global; CLOUD_LOCK serializa merge/write.
        val existingText: String? = try {
            context.contentResolver.openInputStream(uri)
                ?.bufferedReader()?.readText()
        } catch (_: Exception) { null }
        val validSharan = existingText != null && existingText.isNotBlank() &&
            runCatching { peekBackupExportedMs(existingText); true }.getOrDefault(false)
        when (CloudWriteDecision.decide(
            CloudWriteDecision.classify(existingText, validSharan))) {
            CloudWriteDecision.Decision.DO_NOT_OVERWRITE -> {
                syncNote = if (existingText == null)
                    "Sincronização não feita: não consegui ler o ficheiro da nuvem " +
                        "para fundir antes de escrever; não sobrescrevi nada " +
                        "(dados locais intactos). Escolhe o ficheiro outra vez em Configuração."
                else
                    "Sincronização não feita: o ficheiro da nuvem não é uma cópia " +
                        "Sharan Care válida; não sobrescrevi nada (dados locais intactos). " +
                        "Escolhe outro ficheiro em Configuração."
                return@synchronized false
            }
            CloudWriteDecision.Decision.MERGE_THEN_WRITE -> {
                try {
                    importBackup(existingText!!, preserveConnectionSettings = true)
                } catch (e: Exception) {
                    syncNote = "Sincronização não feita: fundir a cópia atual da nuvem " +
                        "falhou (${e.message}); ficheiro não sobrescrito."
                    return@synchronized false
                }
            }
            CloudWriteDecision.Decision.WRITE -> Unit // ficheiro vazio/novo
        }
        try {
            pruneOldTrips()
            // Escrever de uma vez, reler e verificar origem+sequência;
            // se outro equipamento escreveu entretanto (sem CAS no
            // SAF), fundir o que lá está e reescrever uma vez.
            var verified = false
            repeat(2) { attempt ->
                if (verified) return@repeat
                val payload = exportBackup()
                val seq = JSONObject(payload).optLong("exportSequence", 0)
                context.contentResolver.openOutputStream(uri, "wt")?.use {
                    it.write(payload.toByteArray()) } ?: error("ficheiro inacessível")
                val back = try {
                    context.contentResolver.openInputStream(uri)
                        ?.bufferedReader()?.readText()
                } catch (_: Exception) { null }
                val backObj = back?.let { runCatching { JSONObject(it) }.getOrNull() }
                verified = backObj != null &&
                    backObj.optString("origin") == origin &&
                    backObj.optLong("exportSequence", 0) == seq
                if (!verified && attempt == 0 && back != null && back.isNotBlank() &&
                    runCatching { peekBackupExportedMs(back); true }.getOrDefault(false)) {
                    importBackup(back, preserveConnectionSettings = true)
                }
            }
            if (!verified) error("escrita da cópia não confirmada ao reler")
            markBackupExported()
            syncNote = "Sincronizado automaticamente às " +
                java.text.SimpleDateFormat("HH:mm", java.util.Locale("pt", "PT"))
                    .format(java.util.Date())
            true
        } catch (e: Exception) {
            syncNote = "Sincronização falhou: ${e.message} (dados locais intactos)"
            false
        }
    }

    /** Sem tempo real (arranque/offline): lê o ficheiro da nuvem escolhido
     *  uma vez neste equipamento e funde registo a registo pelo mais
     *  recente. Cópia velha não sobrescreve novo; instalação nova recebe
     *  a última sessão. [shouldContinue] é verificado antes de ler e
     *  antes de importar (ex.: ligação ECU entretanto estabelecida —
     *  tempo real manda): se false, não importa nem mexe nas notas.
     *  Devolve nota simples para o ecrã. */
    fun mergeCloudBackup(shouldContinue: () -> Boolean = { true }): String =
        synchronized(CLOUD_LOCK) {
            if (!shouldContinue()) return@synchronized startupSourceNote
            try {
                // Package separado (3.0): sem ficheiro escolhido, descobre
                // sozinho a cópia na pasta Drive já autorizada — inclui a
                // cópia antiga da linha 0.8 — e funde todos os registos.
                data class Candidate(val uri: Uri, val name: String,
                                     val text: String, val exportedMs: Long)
                val uris = linkedMapOf<String, String>()
                cloudBackupUri?.let { uris[it] = cloudBackupName ?: "cópia" }
                val folderText = driveFolderUri
                if (folderText != null && hasDriveFolderPermission()) {
                    runCatching { listDriveChildren(Uri.parse(folderText)) }
                        .getOrDefault(emptyList())
                        .filter { it.name == "sharan-care-3-copia.json" ||
                            it.name == "sharan-care-copia.json" }
                        .forEach { uris[it.uri.toString()] = it.name }
                }
                if (uris.isEmpty()) {
                    startupSourceNote = DataHealth.NO_CLOUD_FILE_NOTE
                    return@synchronized startupSourceNote
                }
                val candidates = uris.mapNotNull { (uriText, name) ->
                    val text = readUriText(Uri.parse(uriText))
                        ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val ms = runCatching { peekBackupExportedMs(text) }
                        .getOrNull() ?: return@mapNotNull null
                    if (!DataHealth.shouldMergeCloud(true, ms)) null
                    else Candidate(Uri.parse(uriText), name, text, ms)
                }.sortedBy { it.exportedMs }
                if (candidates.isEmpty()) {
                    startupSourceNote =
                        "Dados locais (cópia da nuvem ainda vazia; a primeira " +
                            "sincronização grava a cópia)."
                    return@synchronized startupSourceNote
                }
                if (!shouldContinue()) return@synchronized startupSourceNote
                candidates.forEach {
                    importBackup(it.text, preserveConnectionSettings = true)
                }
                val newest = candidates.last()
                // Memoriza a cópia 3.0 da pasta (ou a mais recente) para
                // os próximos arranques não dependerem de escolha manual.
                val preferred = candidates.lastOrNull {
                    it.name == "sharan-care-3-copia.json" } ?: newest
                cloudBackupUri = preferred.uri.toString()
                cloudBackupName = preferred.name
                startupSourceNote = "Última sessão carregada do Drive (" +
                    java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", java.util.Locale("pt", "PT"))
                        .format(java.util.Date(newest.exportedMs)) + "), fundida sem apagar."
                startupSourceNote
            } catch (e: Exception) {
                startupSourceNote = "Dados locais (Drive inacessível: ${e.message})."
                startupSourceNote
            }
        }


    // ---- Rotina OFF / pacote pendente Drive (0.8.2) ----
    // Pasta SAF autorizada uma vez (idealmente Sharan Care no Drive).
    // O pacote pendente local é a fonte de retry: cópia+relatório+
    // série+meta gravados atomicamente antes de tentar Drive; só sai
    // após escrita confirmada do mesmo ID. Retry funde o pendente nos
    // dados locais e regenera conteúdo fresco antes de escrever, por
    // isso pendente antigo nunca sobrescreve sessão nova nem registos
    // do outro equipamento (cópia funde antes; relatório tem guarda
    // de timestamp; série funde por timestamp).
    var driveFolderUri: String?
        get() = locked { prefs.getString("drive_folder_uri", null) }
        set(v) = locked { editor().putString("drive_folder_uri", v).commit(); afterWrite() }
    var driveFolderName: String?
        get() = locked { prefs.getString("drive_folder_name", null) }
        set(v) = locked { prefs.edit().putString("drive_folder_name", v).commit() }

    fun hasDriveFolderPermission(): Boolean {
        val uriText = driveFolderUri ?: return false
        return try {
            // Leitura persistente chega para tentar: fornecedores
            // Drive em autorrádios nem sempre dão escrita persistente;
            // a escrita real é confirmada ao reler (estado visível).
            context.contentResolver.persistedUriPermissions.any {
                it.uri.toString() == uriText &&
                    (it.isWritePermission || it.isReadPermission)
            }
        } catch (_: Exception) { false }
    }

    data class PendingSyncPackage(
        val meta: PendingSyncMeta,
        val copyJson: String,
        val reportCsv: String,
        val seriesCsv: String,
        val seriesJson: String,
        val seriesLines: List<String>,
    )
    data class PendingSyncStatus(
        val pending: Boolean,
        val createdAtMs: Long = 0L,
        val note: String = "Drive sincronizado",
    )

    private val pendingDir get() = java.io.File(context.filesDir, "pending-sync")
    private fun pendingMetaFile(dir: java.io.File = pendingDir) =
        java.io.File(dir, "meta.json")

    private fun writeFileAtomic(file: java.io.File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = java.io.File(file.parentFile, file.name + ".tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8)); out.flush()
            try { out.fd.sync() } catch (_: Exception) {}
        }
        if (!tmp.renameTo(file)) {
            // rename sobre existente pode falhar em alguns FS: troca segura.
            val bak = java.io.File(file.parentFile, file.name + ".bak")
            if (file.exists() && !file.renameTo(bak)) error("não consegui gravar ${file.name}")
            if (!tmp.renameTo(file)) {
                if (bak.exists()) bak.renameTo(file)
                error("não consegui gravar ${file.name}")
            }
            bak.delete()
        }
    }

    private fun savePendingRaw(pkg: PendingSyncPackage) {
        val parent = context.filesDir
        val tmpDir = java.io.File(parent, "pending-sync.tmp-${pkg.meta.id}")
        val oldDir = java.io.File(parent, "pending-sync.old-${pkg.meta.id}")
        tmpDir.deleteRecursively(); oldDir.deleteRecursively()
        tmpDir.mkdirs()
        writeFileAtomic(java.io.File(tmpDir, "sharan-care-3-copia.json"), pkg.copyJson)
        writeFileAtomic(java.io.File(tmpDir, "sharan-care-3-relatorio.csv"), pkg.reportCsv)
        writeFileAtomic(java.io.File(tmpDir, "sharan-care-3-serie-sensores.csv"), pkg.seriesCsv)
        writeFileAtomic(java.io.File(tmpDir, "sharan-care-3-serie-sensores.json"), pkg.seriesJson)
        writeFileAtomic(java.io.File(tmpDir, "series-lines.txt"),
            pkg.seriesLines.joinToString("\n") + if (pkg.seriesLines.isEmpty()) "" else "\n")
        val meta = JSONObject()
            .put("id", pkg.meta.id).put("createdAtMs", pkg.meta.createdAtMs)
            .put("sequence", pkg.meta.sequence).put("appVersion", pkg.meta.appVersion)
            .put("reportAtMs", pkg.meta.reportAtMs)
        writeFileAtomic(pendingMetaFile(tmpDir), meta.toString())
        // Troca de diretório: pendente antigo só sai quando o novo está
        // completo em disco; falha a meio mantém o antigo.
        if (pendingDir.exists() && !pendingDir.renameTo(oldDir))
            error("não consegui substituir pacote pendente")
        if (!tmpDir.renameTo(pendingDir)) {
            if (oldDir.exists()) oldDir.renameTo(pendingDir)
            error("não consegui gravar pacote pendente")
        }
        oldDir.deleteRecursively()
        locked {
            prefs.edit().putString("pending_sync_id", pkg.meta.id)
                .putLong("pending_sync_at_ms", pkg.meta.createdAtMs)
                .putLong("pending_sync_sequence", pkg.meta.sequence).commit()
        }
    }

    fun readPendingPackage(): PendingSyncPackage? = try {
        val metaFile = pendingMetaFile()
        if (!metaFile.exists()) null else {
            val o = JSONObject(metaFile.readText())
            fun read(name: String) = java.io.File(pendingDir, name)
                .takeIf { it.exists() }?.readText() ?: error("pendente incompleto: $name")
            PendingSyncPackage(
                meta = PendingSyncMeta(
                    id = o.getString("id"), createdAtMs = o.optLong("createdAtMs", 0),
                    sequence = o.optLong("sequence", 0),
                    appVersion = o.optString("appVersion", ""),
                    reportAtMs = o.optLong("reportAtMs", 0)),
                copyJson = read("sharan-care-3-copia.json"),
                reportCsv = read("sharan-care-3-relatorio.csv"),
                seriesCsv = read("sharan-care-3-serie-sensores.csv"),
                seriesJson = read("sharan-care-3-serie-sensores.json"),
                seriesLines = read("series-lines.txt").lines().filter { it.isNotBlank() },
            )
        }
    } catch (_: Exception) { null }

    fun pendingSyncStatus(): PendingSyncStatus {
        val pkg = readPendingPackage()
        return if (pkg == null) PendingSyncStatus(false, note = syncNote)
        else PendingSyncStatus(true, pkg.meta.createdAtMs,
            "Pendente de sincronizar com o Drive desde " +
                java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale("pt", "PT"))
                    .format(java.util.Date(pkg.meta.createdAtMs)) +
                " — gravado localmente, tenta outra vez ao abrir.")
    }

    private fun clearPendingIf(id: String): Boolean {
        val current = readPendingPackage()?.meta?.id
        if (!OffSyncPolicy.shouldClearPending(id, current)) return false
        pendingDir.deleteRecursively()
        locked {
            prefs.edit().remove("pending_sync_id").remove("pending_sync_at_ms").commit()
        }
        return true
    }

    /** Funde pendente antigo nos dados locais (registos/série) sem
     *  tocar definições de ligação deste equipamento. */
    private fun mergePendingIntoLocal(pkg: PendingSyncPackage) {
        try { importBackup(pkg.copyJson, preserveConnectionSettings = true) }
        catch (_: Exception) { /* cópia pendente inválida não bloqueia fecho novo */ }
        if (pkg.seriesLines.isNotEmpty()) locked {
            try {
                val local = if (seriesFile.exists()) seriesFile.readLines() else emptyList()
                val merged = OffSyncPolicy.mergeSeriesLines(
                    local, pkg.seriesLines, System.currentTimeMillis())
                writeFileAtomic(seriesFile,
                    merged.joinToString("\n") + if (merged.isEmpty()) "" else "\n")
                seriesCacheKey = null
            } catch (_: Exception) {}
        }
    }

    /**
     * Cria pacote pendente fresco a partir dos dados locais atuais.
     * [reportLines] vem do estado final da sessão (ObdManager); sem
     * linhas, usa o último snapshot guardado. Lança se a gravação
     * local falhar — quem chama NÃO fecha a app às cegas.
     */
    fun createPendingPackage(
        reportLines: List<String> = emptyList(),
        reportAtMs: Long = 0L,
    ): PendingSyncPackage {
        readPendingPackage()?.let { mergePendingIntoLocal(it) }
        pruneOldTrips()
        val now = System.currentTimeMillis()
        val (savedLines, savedAt) = lastReportSnapshot()
        val lines = reportLines.ifEmpty {
            if (savedLines.isEmpty()) emptyList()
            else listOf("versao;${pt.sharancare.clean.BuildConfig.VERSION_NAME}",
                "nota;ultimo estado lido em ${java.util.Date(savedAt)}") + savedLines
        }
        val effectiveReportAt = OffSyncPolicy.clampSessionMs(
            maxOf(reportAtMs, if (reportLines.isEmpty()) savedAt else 0L), now)
        val seriesLines = sensorSeriesLines()
        val sequence = locked {
            val next = prefs.getLong("pending_sync_sequence", 0) + 1
            prefs.edit().putLong("pending_sync_sequence", next).commit(); next
        }
        val pkg = PendingSyncPackage(
            meta = PendingSyncMeta(
                id = UUID.randomUUID().toString(), createdAtMs = now,
                sequence = sequence,
                appVersion = pt.sharancare.clean.BuildConfig.VERSION_NAME,
                reportAtMs = effectiveReportAt),
            copyJson = exportBackup(),
            reportCsv = if (lines.isEmpty()) "" else reportCsv(lines),
            seriesCsv = SensorSeries.toCsv(seriesLines),
            seriesJson = SensorSeries.toJson(seriesLines),
            seriesLines = seriesLines,
        )
        savePendingRaw(pkg)
        syncNote = "Pendente de sincronizar com o Drive (gravado localmente)."
        return pkg
    }

    private fun readUriText(uri: Uri): String? = try {
        context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
    } catch (_: Exception) { null }

    private fun documentMeta(uri: Uri): Pair<Long, Long>? = try {
        context.contentResolver.query(uri, arrayOf(
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED),
            null, null, null)?.use { c ->
            if (c.moveToFirst()) (if (c.isNull(0)) -1L else c.getLong(0)) to
                (if (c.isNull(1)) 0L else c.getLong(1)) else null
        }
    } catch (_: Exception) { null }

    private fun writeUriText(uri: Uri, text: String) {
        val before = documentMeta(uri)
        val bytes = text.toByteArray(Charsets.UTF_8)
        context.contentResolver.openOutputStream(uri, "wt")?.use {
            it.write(bytes); it.flush()
        } ?: error("ficheiro inacessível")
        // Confirmação: reler e comparar. O Drive SAF pode devolver
        // cache velha logo após escrever (suspeita K706): segunda
        // leitura e, se o tamanho gravado bater certo e a data
        // avançou, aceitar como escrito em vez de falhar sempre.
        var back = readUriText(uri)
        if (back == text) return
        try { Thread.sleep(350) } catch (_: InterruptedException) {}
        back = readUriText(uri)
        if (back == text) return
        val after = documentMeta(uri)
        if (after != null && after.first == bytes.size.toLong() &&
                (before == null || after.second >= before.second)) return
        error("escrita não confirmada ao reler (relido " +
            "${back?.toByteArray(Charsets.UTF_8)?.size ?: -1} bytes, " +
            "esperado ${bytes.size})")
    }

    private data class DriveChild(val uri: Uri, val name: String, val modifiedMs: Long,
                                  val docId: String = "")

    private fun listDriveChildren(treeUri: Uri): List<DriveChild> {
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
        val out = mutableListOf<DriveChild>()
        context.contentResolver.query(childrenUri, arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        ), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val docId = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(3) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                out += DriveChild(
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                    name, if (c.isNull(2)) 0L else c.getLong(2), docId)
            }
        } ?: error("pasta Drive inacessível")
        return out
    }

    private fun createDriveChild(treeUri: Uri, name: String, mime: String): Uri {
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        return DocumentsContract.createDocument(
            context.contentResolver, parentUri, mime, name)
            ?: error("não consegui criar $name na pasta Drive")
    }

    /** Atualiza os mesmos ficheiros sharan-care-3-* na pasta
     *  autorizada, um canónico por nome (documentId memorizado ou
     *  mais recente); duplicados antigos ficam ignorados e contados
     *  no estado, nunca se cria outro se já existe um. Fusão antes
     *  de escrever, como sempre. */
    var lastDriveDuplicates: Int = 0
        private set
    private fun syncFolderPackage(pkg: PendingSyncPackage): Boolean {
        val treeText = driveFolderUri ?: return false
        if (!hasDriveFolderPermission()) {
            syncNote = "Pendente: autorização da pasta Drive revogada ou em falta. " +
                "Autoriza outra vez em Configuração; dados gravados localmente."
            return false
        }
        val treeUri = Uri.parse(treeText)
        val children = try { listDriveChildren(treeUri) } catch (e: Exception) {
            syncNote = "Pendente: pasta Drive inacessível (${e.message}); " +
                "dados gravados localmente."
            return false
        }
        lastDriveDuplicates = 0
        fun targets(name: String, mime: String): List<Uri> {
            val canon = DriveCanonical.choose(
                children.map { DriveCanonical.Child(it.docId, it.name, it.modifiedMs) },
                name, prefs.getString("drive_file_id_$name", null))
            lastDriveDuplicates += DriveCanonical.duplicateCount(
                children.map { DriveCanonical.Child(it.docId, it.name, it.modifiedMs) }, name)
            if (canon == null) {
                val created = createDriveChild(treeUri, name, mime)
                try {
                    prefs.edit().putString("drive_file_id_$name",
                        DocumentsContract.getDocumentId(created)).commit()
                } catch (_: Exception) {}
                return listOf(created)
            }
            prefs.edit().putString("drive_file_id_$name", canon.docId).commit()
            return listOf(children.first { it.docId == canon.docId }.uri)
        }
        return try {
            // Cópia: fundir cada existente válido antes de escrever;
            // inválido/ilegível nunca é sobrescrito.
            val copyTargets = targets("sharan-care-3-copia.json", "application/json")
            for (uri in copyTargets) {
                val existing = readUriText(uri)
                when (CloudWriteDecision.decide(CloudWriteDecision.classify(
                    existing, existing != null && existing.isNotBlank() &&
                        runCatching { peekBackupExportedMs(existing); true }
                            .getOrDefault(false)))) {
                    CloudWriteDecision.Decision.DO_NOT_OVERWRITE ->
                        error("cópia existente na pasta não é válida/legível; não sobrescrevi")
                    CloudWriteDecision.Decision.MERGE_THEN_WRITE ->
                        importBackup(existing!!, preserveConnectionSettings = true)
                    CloudWriteDecision.Decision.WRITE -> Unit
                }
            }
            val freshCopy = exportBackup()
            copyTargets.forEach { writeUriText(it, freshCopy) }

            // Relatório: outro equipamento mais recente manda.
            val reportTargets = if (pkg.reportCsv.isBlank()) emptyList()
                else targets("sharan-care-3-relatorio.csv", "text/csv")
            for (uri in reportTargets) {
                val existing = readUriText(uri)
                val existingMs = existing?.let {
                    ReportDate.parseEstadoEm(it.lines()) }
                if (existing != null && existing.isNotBlank() &&
                    OffSyncPolicy.shouldWriteReport(pkg.meta.reportAtMs, existingMs))
                    writeUriText(uri, pkg.reportCsv)
                else if (existing.isNullOrBlank()) writeUriText(uri, pkg.reportCsv)
                // existente mais recente: fica, sem erro nem sobrescrita
            }

            // Série: fundir CSV existente + nosso; JSON deriva da fusão.
            val seriesCsvTargets = targets("sharan-care-3-serie-sensores.csv", "text/csv")
            var mergedCsv = pkg.seriesCsv
            for (uri in seriesCsvTargets) {
                val existing = readUriText(uri)
                if (!existing.isNullOrBlank())
                    mergedCsv = OffSyncPolicy.mergeSeriesCsv(
                        existing, mergedCsv, System.currentTimeMillis())
            }
            seriesCsvTargets.forEach { writeUriText(it, mergedCsv) }
            val mergedLines = seriesLinesFromCsv(mergedCsv)
            val mergedJson = SensorSeries.toJson(mergedLines)
            targets("sharan-care-3-serie-sensores.json", "application/json")
                .forEach { writeUriText(it, mergedJson) }
            // Série fundida também volta ao local (outro equipamento).
            locked {
                val local = if (seriesFile.exists()) seriesFile.readLines() else emptyList()
                val merged = OffSyncPolicy.mergeSeriesLines(
                    local, mergedLines, System.currentTimeMillis())
                writeFileAtomic(seriesFile,
                    merged.joinToString("\n") + if (merged.isEmpty()) "" else "\n")
                seriesCacheKey = null
            }
            true
        } catch (e: Exception) {
            syncNote = "Pendente: sincronização da pasta Drive falhou (${e.message}); " +
                "dados gravados localmente e tenta outra vez ao abrir."
            false
        }
    }

    private fun seriesLinesFromCsv(csv: String): List<String> {
        val lines = csv.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return emptyList()
        val header = lines.first().split(";")
        val cols = header.drop(2)
        return lines.drop(1).mapNotNull { line ->
            val parts = line.split(";")
            val ts = parts.firstOrNull()?.toLongOrNull() ?: return@mapNotNull null
            val values = mutableMapOf<String, Double?>()
            cols.forEachIndexed { i, col ->
                values[col] = parts.getOrNull(i + 2)?.toDoubleOrNull()
            }
            SensorSeries.line(ts, values)
        }
    }

    /**
     * Tenta sincronizar o pendente agora. Regenera conteúdo fresco
     * após fundir pendente+locais (sessão nova não é sobrescrita por
     * pendente antigo) e só limpa o pendente após sucesso confirmado
     * de todos os destinos autorizados. Sem destino: fica pendente.
     */
    fun syncPendingPackage(): Boolean = synchronized(CLOUD_LOCK) {
        val pending = readPendingPackage() ?: return@synchronized true
        // Conteúdo fresco superset: funde pendente e grava novo pacote
        // antes de escrever (falha a meio mantém pendente completo).
        val fresh = try {
            createPendingPackage(reportAtMs = pending.meta.reportAtMs)
        } catch (e: Exception) {
            syncNote = "Pendente mantido: gravação local falhou (${e.message})."
            return@synchronized false
        }
        val hasFolder = driveFolderUri != null
        val hasCloudFile = cloudBackupUri != null
        if (!hasFolder && !hasCloudFile) {
            syncNote = "Pendente: falta autorizar a pasta Drive em Configuração; " +
                "dados gravados localmente."
            return@synchronized false
        }
        var ok = true
        if (hasFolder) ok = syncFolderPackage(fresh) && ok
        // Ficheiro da nuvem escolhido: OFF confirmado é pedido explícito,
        // sincroniza mesmo com autoSync desligado (force). Se a pasta já
        // sincronizou a cópia e este ficheiro for o mesmo, reescrever o
        // mesmo conteúdo fundido é inofensivo.
        if (hasCloudFile) ok = writeCloudBackup(force = true) && ok
        if (ok) {
            markBackupExported()
            clearPendingIf(fresh.meta.id)
            syncNote = "Drive atualizado às " +
                java.text.SimpleDateFormat("HH:mm", java.util.Locale("pt", "PT"))
                    .format(java.util.Date()) + " (cópia, relatório e série)" +
                if (lastDriveDuplicates > 0)
                    "; $lastDriveDuplicates duplicado(s) antigo(s) ignorado(s), escreve só no ficheiro canónico."
                else "."
        }
        ok
    }

    fun retryPendingSync(): Boolean =
        if (readPendingPackage() == null) true else syncPendingPackage()

    // ---- Agregados mensais (formato novo com contribuições por ID) ----
    // JSON: {"2026-12":{"v":2,"trips":{"<id>":[litros,km,count,endedMs]}}}
    // Formato antigo {"2026-12":[litros,km,count]} continua a ser lido
    // (migração legacy) e importado; a escrita é sempre no formato novo.

    private fun aggregatesToJson(model: MonthlyAggregates): JSONObject {
        val root = JSONObject()
        for ((month, aggregate) in model.months) {
            val trips = JSONObject()
            for ((id, c) in aggregate.contributions)
                trips.put(id, JSONArray().put(c.litres).put(c.km)
                    .put(c.count).put(c.endedAtMs))
            root.put(month, JSONObject().put("v", 2).put("trips", trips))
        }
        return root
    }

    /** Parse estrito (importação): qualquer malformação lança ANTES de
     *  mutar. Aceita formato novo e antigo, mês a mês. */
    private fun parseAggregatesJson(root: JSONObject): MonthlyAggregates {
        val months = mutableMapOf<String, pt.sharancare.clean.domain.MonthAggregate>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val month = keys.next()
            when (val value = root.get(month)) {
                is JSONArray -> {
                    require(value.length() >= 3) { "agregado antigo incompleto em $month" }
                    months[month] = Aggregates.legacyMonth(month,
                        value.getDouble(0), value.getDouble(1), value.getDouble(2).toInt())
                }
                is JSONObject -> {
                    val trips = value.optJSONObject("trips")
                        ?: throw IllegalArgumentException("agregado sem contribuições em $month")
                    val contributions = mutableMapOf<String, pt.sharancare.clean.domain.Contribution>()
                    val ids = trips.keys()
                    while (ids.hasNext()) {
                        val id = ids.next()
                        val a = trips.optJSONArray(id)
                            ?: throw IllegalArgumentException("contribuição inválida em $month/$id")
                        require(a.length() >= 2) { "contribuição incompleta em $month/$id" }
                        contributions[id] = pt.sharancare.clean.domain.Contribution(
                            litres = a.getDouble(0), km = a.getDouble(1),
                            count = if (a.length() > 2) a.getDouble(2).toInt() else 1,
                            endedAtMs = if (a.length() > 3) a.getLong(3) else 0L)
                    }
                    months[month] = pt.sharancare.clean.domain.MonthAggregate(contributions)
                }
                else -> throw IllegalArgumentException("agregado inválido em $month")
            }
        }
        val model = MonthlyAggregates(
            months.filterValues { it.contributions.isNotEmpty() })
        Aggregates.validate(model)
        return model
    }

    /** Modelo local; raw ilegível devolve vazio mas fica preservado
     *  (preserveUnreadableAggregatesLocked) antes de qualquer reescrita. */
    private fun aggregatesModelLocked(): MonthlyAggregates {
        val raw = prefs.getString("monthly_aggregates", null) ?: return MonthlyAggregates()
        if (raw.isBlank()) return MonthlyAggregates()
        return try { parseAggregatesJson(JSONObject(raw)) }
        catch (_: Exception) { MonthlyAggregates() }
    }

    private fun preserveUnreadableAggregatesLocked() {
        val raw = prefs.getString("monthly_aggregates", null) ?: return
        if (raw.isBlank()) return
        val readable = try { parseAggregatesJson(JSONObject(raw)); true }
            catch (_: Exception) { false }
        if (!readable && prefs.getString("monthly_aggregates_unreadable_backup", null) != raw)
            prefs.edit().putString("monthly_aggregates_unreadable_backup", raw).apply()
    }

    /** Migração one-shot do formato antigo, sem perda de totais. */
    private fun migrateLegacyAggregatesLocked() {
        val raw = prefs.getString("monthly_aggregates", null) ?: return
        val root = try { JSONObject(raw) } catch (_: Exception) { return }
        val hasLegacy = root.keys().asSequence().any { root.opt(it) is JSONArray }
        if (!hasLegacy) return
        val model = try { parseAggregatesJson(root) } catch (_: Exception) { return }
        preserveUnreadableAggregatesLocked()
        editor().putString("monthly_aggregates", aggregatesToJson(model).toString()).apply()
        afterWrite()
    }

    /** Retenção: detalhe 15 dias; antes disso agrega por mês com ID
     *  (idempotente) e só poda depois de agregado gravado — mesmo edit. */
    fun pruneOldTrips(nowMs: Long = System.currentTimeMillis()): Int = locked {
        val cutoff = nowMs - Aggregates.RETENTION_MS
        val result = Aggregates.prune(aggregatesModelLocked(), tripsLocked(), cutoff)
        if (result.prunedCount == 0) 0 else {
            writeTripsAndAggregatesLocked(result.kept, result.aggregates)
            result.prunedCount
        }
    }

    /** Totais mensais [litros, km, viagens] (API de relatórios/UI). */
    fun monthlyAggregates(): Map<String, DoubleArray> = locked {
        Aggregates.totals(aggregatesModelLocked())
    }

    /** Média global: agregados + detalhe ainda não agregado, ponderada.
     *  Detalhe já agregado (reimportado) não conta outra vez. */
    fun globalAverageL100(): Double? = locked {
        Aggregates.globalAverage(aggregatesModelLocked(), tripsLocked())
    }

    /** Último estado lido p/ relatório (sobrevive a desligar/expirar). */
    fun saveReportSnapshot(lines: List<String>, atMs: Long) = locked {
        prefs.edit().putString("report_snapshot", lines.joinToString("\n"))
            .putLong("report_snapshot_ms", atMs).commit()
    }
    private val seriesFile get() = java.io.File(context.filesDir, "sensor-series.csv")

    /**
     * Amostra 1/s: append simples; verificação de poda no máximo 1x/hora
     * (antes: acima de 3 MB reescrevia o ficheiro a cada amostra).
     * Na verificação, poda se >3 MB ou se a linha mais antiga passar a
     * retenção de 15 dias — retenção em disco eventualmente aplicada,
     * teto de tamanho garantido por SeriesPrunePolicy.pruneLines.
     */
    fun appendSensorSample(line: String) = locked {
        try {
            seriesFile.appendText(line + "\n")
            val now = System.currentTimeMillis()
            val lastCheck = prefs.getLong("series_prune_check_ms", 0L)
            if (SeriesPrunePolicy.shouldCheck(now, lastCheck)) {
                prefs.edit().putLong("series_prune_check_ms", now).apply()
                val oldestTs = try {
                    seriesFile.bufferedReader().use {
                        it.readLine()?.substringBefore(";")?.toLongOrNull() }
                } catch (_: Exception) { null }
                if (SeriesPrunePolicy.needsPrune(seriesFile.length(), oldestTs, now)) {
                    val kept = SeriesPrunePolicy.pruneLines(seriesFile.readLines(), now)
                    seriesFile.writeText(
                        kept.joinToString("\n") + if (kept.isEmpty()) "" else "\n")
                    seriesCacheKey = null
                }
            }
        } catch (_: Exception) {}
    }

    /** Linhas dentro da retenção; cache por tamanho/mtime evita reler
     *  ~3 MB a cada abertura do gráfico/exportação sem mudanças. */
    // Diagnóstico preventivo 3.0.6: distância acumulada própria
    // (viagens+viagem atual, sem depender de odómetro direto),
    // último km da rotina e último resultado p/ relatório/Drive.
    fun preventiveAccumulatedKm(currentSumKm: Double): Double = locked {
        val acc = prefs.getFloat("prev_acc_km", 0f).toDouble()
        val lastSum = prefs.getFloat("prev_last_sum_km", -1f).toDouble()
        val delta = if (lastSum < 0 || currentSumKm < lastSum) 0.0
            else currentSumKm - lastSum
        val next = acc + delta
        prefs.edit().putFloat("prev_acc_km", next.toFloat())
            .putFloat("prev_last_sum_km", currentSumKm.toFloat()).apply()
        next
    }
    fun preventiveLastRoutineKm(): Double? = locked {
        if (prefs.contains("prev_last_km"))
            prefs.getFloat("prev_last_km", 0f).toDouble() else null
    }
    fun savePreventive(accumulatedKm: Double, lines: List<String>) = locked {
        prefs.edit().putFloat("prev_last_km", accumulatedKm.toFloat())
            .putString("prev_result", lines.joinToString("\n")).apply()
    }
    fun preventiveResultLines(): List<String> = locked {
        prefs.getString("prev_result", null)?.lines()?.filter { it.isNotBlank() }
            ?: emptyList()
    }

    fun sensorSeriesLines(): List<String> = locked {
        try {
            if (!seriesFile.exists()) emptyList() else {
                val now = System.currentTimeMillis()
                val key = "${seriesFile.absolutePath}|${seriesFile.length()}|" +
                    "${seriesFile.lastModified()}"
                if (key == seriesCacheKey && now - seriesCacheAtMs < 60_000L)
                    seriesCacheLines
                else {
                    val lines = pt.sharancare.clean.domain.SensorSeries
                        .prune(seriesFile.readLines(), now)
                    seriesCacheKey = key; seriesCacheLines = lines; seriesCacheAtMs = now
                    lines
                }
            }
        } catch (_: Exception) { emptyList() }
    }
    fun sensorSeriesCsv(): String =
        pt.sharancare.clean.domain.SensorSeries.toCsv(sensorSeriesLines())
    fun sensorSeriesJson(): String =
        pt.sharancare.clean.domain.SensorSeries.toJson(sensorSeriesLines())

    fun saveLastSessionSnapshot(text: String) = locked {
        prefs.edit().putString("last_session_snapshot", text).commit()
    }
    fun lastSessionSnapshot(): String = locked { lastSessionSnapshotLocked() }
    private fun lastSessionSnapshotLocked(): String =
        prefs.getString("last_session_snapshot", "") ?: ""

    /** Perfil ClusterProbe persistido (candidatos quadrante confirmados/
     *  pendentes). Aditivo: instalações antigas começam vazio, sem apagar. */
    fun clusterProfile(): ClusterProfile = locked { clusterProfileLocked() }
    private fun clusterProfileLocked(): ClusterProfile =
        ClusterProfileCodec.decode(prefs.getString("cluster_probe_profile", null))
    fun saveClusterProfile(profile: ClusterProfile) =
        locked { saveClusterProfileLocked(profile) }
    private fun saveClusterProfileLocked(profile: ClusterProfile) {
        val encoded = ClusterProfileCodec.encode(profile)
        if (encoded == prefs.getString("cluster_probe_profile", null)) return
        editor().putString("cluster_probe_profile", encoded).apply()
        afterWrite()
    }

    fun lastReportSnapshot(): Pair<List<String>, Long> = locked {
        (prefs.getString("report_snapshot", "") ?: "").lines().filter { it.isNotEmpty() } to
            prefs.getLong("report_snapshot_ms", 0L)
    }

    fun reportCsv(snapshot: List<String> = emptyList()): String = locked {
        val sb = StringBuilder()
        snapshot.forEach { sb.append(it).append("\n") }
        sb.append("data;km;litros_estimados;media_L100;tipo;fonte;calcVersion\n")
        tripsLocked().forEach { sb.append("${java.util.Date(it.startedAtMs)};${it.distanceKm};" +
            "${it.litresEstimated};${it.consumptionL100 ?: ""};${it.type.label};${it.distanceSource};${it.calcVersion}\n") }
        Aggregates.totals(aggregatesModelLocked()).forEach { (k, a) ->
            sb.append("agregado $k;${a[1]};${a[0]};${if (a[1] > 0) a[0] / a[1] * 100 else ""};${a[2].toInt()} viagens;agregado\n") }
        sb.toString()
    }
    fun reportText(snapshot: List<String> = emptyList()): String = locked { buildString {
        appendLine("Sharan Care — relatório")
        snapshot.forEach { appendLine(it.replace(";", ": ")) }
        appendLine("Média global: ${Aggregates.globalAverage(aggregatesModelLocked(), tripsLocked())?.let { "%.2f L/100".format(it) } ?: "—"}")
        appendLine("Detalhe: últimos 15 dias; anteriores em agregados mensais.")
        tripsLocked().take(50).forEach { appendLine(
            "${java.util.Date(it.startedAtMs)} · ${"%.1f".format(it.distanceKm)} km · " +
            "≈${it.consumptionL100?.let { v -> "%.1f".format(v) } ?: "—"} L/100 · ${it.type.label}") }
        Aggregates.totals(aggregatesModelLocked()).forEach { (k, a) -> appendLine(
            "Agregado $k: ${"%.0f".format(a[1])} km · ${"%.1f".format(a[0])} L · ${a[2].toInt()} viagens") }
    } }

    /**
     * Relatório CSV importado em modo offline: vira última sessão, mas
     * só se for mais recente que a guardada. A data manda é a linha
     * `estado_em;...` do relatório (não a hora da importação); relatório
     * antigo ou sem data havendo sessão local não substitui nada.
     * Manual é para dias anteriores consultados de propósito — mesmo
     * assim nunca apaga uma sessão mais recente.
     */
    fun importReportCsv(text: String): String = locked {
        val lines = text.lines()
        val reportMs = ReportDate.parseEstadoEm(lines)
        val existingAtMs = lastSessionSnapshotLocked().lines()
            .firstOrNull { it.startsWith("at=") }
            ?.substringAfter("=")?.toLongOrNull() ?: 0L
        val fmt = java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", java.util.Locale("pt", "PT"))
        when (ReportDate.decide(reportMs, existingAtMs)) {
            ReportDate.Decision.REJECT_NOT_NEWER ->
                "Relatório de ${fmt.format(java.util.Date(reportMs!!))} não importado: " +
                    "a última sessão guardada (${fmt.format(java.util.Date(existingAtMs))}) " +
                    "é mais recente. Nada foi alterado."
            ReportDate.Decision.REJECT_UNKNOWN_DATE ->
                "Relatório sem data (estado_em) não importado: já existe uma última " +
                    "sessão guardada e não dá para confirmar que o relatório é mais " +
                    "recente. Nada foi alterado."
            ReportDate.Decision.IMPORT -> {
                val atMs = reportMs ?: System.currentTimeMillis()
                val snap = pt.sharancare.clean.obd.LastSessionCodec
                    .fromReportLines(lines, atMs)
                    ?: error("relatório sem dados reconhecíveis")
                prefs.edit().putString("last_session_snapshot", snap).apply()
                if (reportMs != null)
                    "Relatório de ${fmt.format(java.util.Date(reportMs))} importado: " +
                        "dados visíveis em modo offline (interruptor vermelho)."
                else
                    "Relatório importado (sem data estado_em): dados visíveis em " +
                        "modo offline (interruptor vermelho)."
            }
        }
    }

    /** Timestamp interno da cópia, sem importar nada. */
    fun peekBackupExportedMs(text: String): Long {
        val root = JSONObject(text)
        require(root.optString("app") in setOf("sharan-care-clean","sharan-care-3")) { "ficheiro não é cópia Sharan Care" }
        DataHealth.validateBackup(root.optInt("backupVersion", 1), root.optInt("schemaVersion", 0))
        return root.optLong("exportedAtMs", 0)
    }

    /** Marca a exportação só depois de o ficheiro estar realmente escrito. */
    fun markBackupExported(atMs: Long = System.currentTimeMillis()) = locked {
        editor()
            .putLong("last_backup_export_ms", atMs)
            .putString("last_backup_app_version", pt.sharancare.clean.BuildConfig.VERSION_NAME)
            .putInt("last_backup_schema_version", DataHealth.SCHEMA_VERSION)
            .apply(); afterWrite()
    }

    /**
     * Cópia de segurança local JSON (14/12): definições sem credenciais,
     * adaptador, viatura/correções, abastecimentos e viagens resumo.
     * VIN fora por defeito; só entra se Rafael o pedir explicitamente.
     * Leitura consistente sob o lock global. Agregados saem no formato
     * novo com IDs/contribuições (importação antiga continua a funcionar
     * no sentido inverso: esta versão lê cópias antigas).
     */
    private fun nextExportSequenceLocked(): Long {
        val next = prefs.getLong("export_sequence", 0) + 1
        prefs.edit().putLong("export_sequence", next).commit()
        return next
    }

    fun exportBackup(includeVin: Boolean = false): String = locked {
        val s = settingsLocked()
        val vehicle = try { JSONObject(prefs.getString("vehicle_profile", "{}")) }
            catch (_: Exception) { JSONObject() }
        if (!includeVin) vehicle.optJSONObject("vin")?.put("v", "")?.put("pending", "")
        JSONObject()
            .put("app", "sharan-care-3").put("backupVersion", DataHealth.BACKUP_VERSION)
            .put("appVersion", pt.sharancare.clean.BuildConfig.VERSION_NAME)
            .put("schemaVersion", DataHealth.SCHEMA_VERSION)
            .put("exportedAtMs", System.currentTimeMillis())
            // Origem+sequência monotónica: verificação pós-escrita e
            // deteção de escrita concorrente de outro equipamento.
            // Campos aditivos: 0.8.1 lê esta cópia sem rejeitar.
            .put("origin", origin)
            .put("exportSequence", nextExportSequenceLocked())
            .put("settings", JSONObject()
                .put("adapterAddress", s.adapterAddress ?: JSONObject.NULL)
                .put("adapterName", s.adapterName ?: JSONObject.NULL)
                .put("autoConnect", s.autoConnect).put("reconnect", s.reconnect)
                .put("odometerKm", s.odometerKm)
                .put("soundOnInterrupt", s.soundOnInterrupt)
                .put("regenChimes", s.regenChimes)
                .put("regenChimeVolume", s.regenChimeVolume.toDouble())
                .put("gpsSummary", s.gpsSummary)
                .put("fontScale", s.fontScale.toDouble())
                .put("diagSensors", s.diagSensors.joinToString(","))
                .put("adblueTankLitres", s.adblueTankLitres)
                .put("lastOilChangeKm", s.lastOilChangeKm)
                .put("serviceIntervalKm", s.serviceIntervalKm)
                .put("updatedAtMs", s.updatedAtMs))
            .put("vehicle", vehicle)
            .put("fuel", parseArray("fuel"))
            .put("trips", parseArray("trips"))
            .put("lastSession", lastSessionSnapshotLocked())
            .put("clusterProfile", ClusterProfileCodec.encode(clusterProfileLocked()))
            .put("monthlyAggregates", aggregatesToJson(aggregatesModelLocked()))
            .toString(2)
    }

    /**
     * Importa e funde por id (nunca apaga registos existentes).
     * Validação (cabeçalho, versões, tipos, agregados) acontece ANTES
     * de qualquer mutação: cópia inválida não toca nos dados locais.
     * A mutação em si corre sob o lock global. Devolve resumo.
     */
    fun importBackup(text: String, preserveConnectionSettings: Boolean = false): String {
        // ---- Fase 1: parse + validação, sem tocar em nada ----
        val root = JSONObject(text)
        require(root.optString("app") in setOf("sharan-care-clean","sharan-care-3")) { "ficheiro não é cópia Sharan Care" }
        DataHealth.validateBackup(
            root.optInt("backupVersion", 1), root.optInt("schemaVersion", 0))
        fun requireObjectIfPresent(key: String): JSONObject? {
            if (!root.has(key) || root.isNull(key)) return null
            return root.optJSONObject(key)
                ?: throw IllegalArgumentException("campo $key inválido na cópia")
        }
        fun requireArrayIfPresent(key: String): JSONArray? {
            if (!root.has(key) || root.isNull(key)) return null
            return root.optJSONArray(key)
                ?: throw IllegalArgumentException("campo $key inválido na cópia")
        }
        val incomingSettings = requireObjectIfPresent("settings")
        val incomingFuel = requireArrayIfPresent("fuel")
        val incomingTrips = requireArrayIfPresent("trips")
        val incomingVehicle = requireObjectIfPresent("vehicle")
        val incomingAggregates = requireObjectIfPresent("monthlyAggregates")
            ?.let { parseAggregatesJson(it) } // valida já; lança sem mutar

        // ---- Fase 2: fusão sob o lock global ----
        return locked {
            incomingSettings?.takeIf { o ->
                DataHealth.incomingIsNewer(settingsLocked().updatedAtMs, o.optLong("updatedAtMs", 0)) ||
                    settingsLocked().updatedAtMs == 0L
            }?.let { o ->
                val cur = settingsLocked()
                saveSettingsLocked(cur.copy(
                    // Dois equipamentos: adaptador já escolhido neste
                    // equipamento nunca é imposto pelo outro; numa
                    // instalação nova (sem adaptador) aceita o da cópia.
                    adapterAddress = if (preserveConnectionSettings || cur.adapterAddress != null)
                        cur.adapterAddress else o.optString("adapterAddress")
                            .takeIf { it.isNotEmpty() && it != "null" },
                    adapterName = if (preserveConnectionSettings || cur.adapterAddress != null)
                        cur.adapterName else o.optString("adapterName")
                            .takeIf { it.isNotEmpty() && it != "null" },
                    autoConnect = if (preserveConnectionSettings) cur.autoConnect
                        else o.optBoolean("autoConnect", cur.autoConnect),
                    reconnect = if (preserveConnectionSettings) cur.reconnect
                        else o.optBoolean("reconnect", cur.reconnect),
                    odometerKm = maxOf(cur.odometerKm,
                        o.optDouble("odometerKm", cur.odometerKm)),
                    soundOnInterrupt = o.optBoolean("soundOnInterrupt", cur.soundOnInterrupt),
                    regenChimes = o.optBoolean("regenChimes", cur.regenChimes),
                    regenChimeVolume = o.optDouble("regenChimeVolume", cur.regenChimeVolume.toDouble()).toFloat().coerceIn(0f, 1f),
                    gpsSummary = o.optBoolean("gpsSummary", cur.gpsSummary),
                    fontScale = o.optDouble("fontScale", cur.fontScale.toDouble()).toFloat(),
                    diagSensors = pt.sharancare.clean.domain.SensorCatalog.sanitize(
                        o.optString("diagSensors").split(",").filter { it.isNotBlank() }
                            .ifEmpty { cur.diagSensors }),
                    adblueTankLitres = o.optDouble("adblueTankLitres", cur.adblueTankLitres),
                    lastOilChangeKm = o.optDouble("lastOilChangeKm", cur.lastOilChangeKm),
                    serviceIntervalKm = o.optDouble("serviceIntervalKm", cur.serviceIntervalKm)
                        .coerceIn(5000.0, 40000.0),
                    updatedAtMs = o.optLong("updatedAtMs", cur.updatedAtMs),
                ), keepTimestamp = true)
            }
            fun merge(key: String, incoming: JSONArray?, tsKey: String): Int {
                if (incoming == null) return 0
                preserveUnreadableLocked(key)
                val existing = parseArray(key)
                val indexById = mutableMapOf<String, Int>()
                for (i in 0 until existing.length())
                    existing.optJSONObject(i)?.optString("id")?.takeIf { it.isNotEmpty() }
                        ?.let { indexById[it] = i }
                var changed = 0
                for (i in 0 until incoming.length()) {
                    val item = incoming.optJSONObject(i) ?: continue
                    val id = item.optString("id"); if (id.isEmpty()) continue
                    val at = indexById[id]
                    if (at == null) {
                        indexById[id] = existing.length(); existing.put(item); changed++
                    } else if (DataHealth.incomingIsNewer(
                            existing.optJSONObject(at)?.optLong(tsKey, 0) ?: 0,
                            item.optLong(tsKey, 0))) {
                        existing.put(at, item); changed++
                    }
                }
                editor().putString(key, existing.toString()).apply()
                afterWrite()
                return changed
            }
            val fuelAdded = merge("fuel", incomingFuel, "ts"); fuelCache = null
            val tripsAdded = merge("trips", incomingTrips, "end"); tripsCache = null
            // Agregados: união de IDs (disjuntos somam, mesmo agregado
            // deduplica). Detalhe importado já agregado fica no detalhe
            // mas fora da média global; a poda seguinte retira-o.
            var aggregates = aggregatesModelLocked()
            if (incomingAggregates != null)
                aggregates = Aggregates.merge(aggregates, incomingAggregates)
            // Teto de detalhe também na importação: expulsas agregadas.
            val capped = Aggregates.capDetail(tripsLocked(), aggregates)
            if (incomingAggregates != null || capped.evictedCount > 0 ||
                capped.detail.size != tripsLocked().size)
                writeTripsAndAggregatesLocked(capped.detail, capped.aggregates)
            incomingVehicle?.takeIf { it.length() > 0 }?.let { v ->
                // Sem VIN no ficheiro, mantém o VIN atual em vez de o apagar.
                val incomingVin = v.optJSONObject("vin")?.optString("v").orEmpty()
                if (incomingVin.isEmpty()) {
                    val cur = try { JSONObject(prefs.getString("vehicle_profile", "{}")) }
                        catch (_: Exception) { JSONObject() }
                    cur.optJSONObject("vin")?.let { v.put("vin", it) }
                }
                val curV = try { JSONObject(prefs.getString("vehicle_profile", "{}")) }
                    catch (_: Exception) { JSONObject() }
                for (key in listOf("vin","brandModel","year","engineCode","ecuPart","ecuSoftware",
                        "ecuHardware","ecuSerial","calibrationId","cvn","ecuName","odometerKm")) {
                    val incAt = v.optJSONObject(key)?.optLong("at", 0) ?: 0
                    val curAt = curV.optJSONObject(key)?.optLong("at", 0) ?: 0
                    if (!DataHealth.incomingIsNewer(curAt, incAt))
                        curV.optJSONObject(key)?.let { v.put(key, it) }
                }
                editor().putString("vehicle_profile", v.toString()).apply()
                afterWrite(); vehicleCache = null
            }
            // Perfil ClusterProbe: fusão por identidade, nunca apaga confirmado.
            root.optString("clusterProfile").takeIf { it.isNotEmpty() }?.let { inc ->
                saveClusterProfileLocked(ClusterProfileCodec.merge(
                    clusterProfileLocked(), ClusterProfileCodec.decode(inc)))
            }
            // Última sessão do ficheiro: só se mais recente que a local.
            root.optString("lastSession").takeIf { it.isNotEmpty() }?.let { inc ->
                fun atOf(t: String) = t.lines().firstOrNull { it.startsWith("at=") }
                    ?.substringAfter("=")?.toLongOrNull() ?: 0L
                if (atOf(inc) > atOf(lastSessionSnapshotLocked()))
                    prefs.edit().putString("last_session_snapshot", inc).apply()
            }
            "Cópia importada: $fuelAdded abastecimento(s), $tripsAdded viagem(ns) novos ou mais recentes; nada apagado."
        }
    }
}
