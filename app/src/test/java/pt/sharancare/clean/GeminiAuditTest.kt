package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.data.DataHealth
import pt.sharancare.clean.domain.*
import pt.sharancare.clean.obd.ConnState
import pt.sharancare.clean.obd.LastSessionCodec
import pt.sharancare.clean.obd.ObdState

/**
 * Testes propostos pelo Gemini (P0/P1/P2) + achados 1ª auditoria,
 * TODOS implementados (pedido Rafael 16/12), adaptados só na sintaxe
 * à API real. Asserts Gemini errados documentados e corrigidos:
 * - negativeNrc("7F2278 621A6C1763") != 0x31: 0x78 é pending, com
 *   dados a seguir é sucesso => null. 0x31 só em negativa final.
 * - AFR ralenti ~62 não pode ser o ponto MAF 7,72@835 (dava 0,54 L/h
 *   vs 0,8 quadrante): 62 é o teto em carga mínima (<0,30 g/rev),
 *   curva passa no ponto calibrado AFR44.
 * Referências quadrante: 180869 km, média 8,5, AdBlue 8000 km,
 * serviço 2300 km/129 dias (16/12).
 */
private fun trip(km: Double, litres: Double, start: Long = 0L,
                 src: String = "OBD", calc: Int = 1) = TripSummary(
    "t$start$km", start, start + 1, km, 10.0, 30.0, 50.0, 1, litres,
    TripType.URBANO, 80.0, 20.0, 0.0, "teste", src, calc)
private fun rd(v: Double, at: Long) = Reading(v, Source.ECU_UDS, Confidence.ALTA, at)

class GeminiP0Test {
    @Test fun dpfExpiredClearsEverythingIncludingRegenFlags() {
        val now = 1_000_000L
        val dpf = DpfState(
            sootGrams = rd(12.47, now), regenDurationMin = rd(3.0, now),
            kmSinceRegen = rd(198.0, now), diffPressureKpa = rd(1.7, now),
            exhaustTempC = rd(206.0, now), ashLitres = rd(0.16, now),
            ashGrams = rd(68.8, now), ashLimitGrams = rd(80.0, now),
            adblueRangeKm = rd(8000.0, now), adblueLevelPct = rd(70.0, now),
            adblueLitres = rd(11.97, now), fuelLevelPct = rd(13.0, now),
            fuelLevelLitres = rd(9.1, now),
            regenActiveConfirmed = true, regenProbable = true)
        val off = dpf.expired(now, 0) // desligar: TUDO fora, mesmo at==now
        assertNull(off.sootGrams.value); assertNull(off.regenDurationMin.value)
        assertNull(off.kmSinceRegen.value); assertNull(off.diffPressureKpa.value)
        assertNull(off.exhaustTempC.value); assertNull(off.ashLitres.value)
        assertNull(off.ashGrams.value); assertNull(off.ashLimitGrams.value)
        assertNull(off.adblueRangeKm.value); assertNull(off.adblueLevelPct.value)
        assertNull(off.adblueLitres.value); assertNull(off.fuelLevelPct.value)
        assertNull(off.fuelLevelLitres.value)
        assertFalse(off.regenActiveConfirmed); assertFalse(off.regenProbable)
        // Expiração normal: fresco mantém, velho cai (lentos 360 s).
        assertEquals(12.47, dpf.expired(now + 1_000).sootGrams.value!!, 0.001)
        assertTrue(dpf.expired(now + 1_000).regenActiveConfirmed)
        val stale = dpf.expired(now + 400_000)
        assertNull(stale.sootGrams.value); assertNull(stale.ashLitres.value)
        assertFalse(stale.regenActiveConfirmed); assertFalse(stale.regenProbable)
    }

    @Test fun plausibilityExhaustAndDiffPressure() {
        assertNull(Plausibility.exhaustTempC(2023.0)) // captura 14/12
        assertEquals(206.0, Plausibility.exhaustTempC(206.0)!!, 0.001)
        assertNull(Plausibility.exhaustTempC(null))
        assertEquals(1.7, Plausibility.diffPressureKpa(1.7, 7.72)!!, 0.001)
        assertNull(Plausibility.diffPressureKpa(15.0, 7.72)) // sem caudal
        assertEquals(12.0, Plausibility.diffPressureKpa(12.0, 45.0)!!, 0.001)
        assertNull(Plausibility.diffPressureKpa(-3.0, 45.0))
        assertNull(Plausibility.diffPressureKpa(null, 45.0))
    }

    @Test fun elmParserPendingZerosAndDtcs() {
        // Gemini assert 0x31 ERRADO: pending 0x78 + dados = sucesso.
        assertNull(ElmParser.negativeNrc("7F2278 621A6C1763"))
        assertEquals(5987L, ElmParser.udsValue("7F2278 621A6C1763", 0x1A6C, setOf(2, 4)))
        assertEquals(11.97, 5987 / 500.0, 0.01) // AdBlue vs 8000 km quadrante
        assertNull(ElmParser.negativeNrc("7F2278")) // pending sozinho: esperar
        assertTrue(ElmParser.hasPendingOnly("7F2278"))
        assertFalse(ElmParser.hasPendingOnly("7F2278 621A6C1763"))
        assertEquals(0x31, ElmParser.negativeNrc("7F2278 7F2231")) // final manda
        assertEquals(0x31, ElmParser.negativeNrc("7F2231"))
        // Zeros à direita são valor, nunca cortar: 0x1200 != 0x12.
        assertEquals(0x1200L, ElmParser.udsValue("62114F1200", 0x114F, setOf(2)))
        assertEquals(0L, ElmParser.udsValue("62114F0000", 0x114F, setOf(2)))
        assertNull(ElmParser.dtcs("NO DATA"))
        assertNull(ElmParser.dtcs("NO DATA", 0x07))
        assertEquals(emptyList<String>(), ElmParser.dtcs("430000"))
    }

    @Test fun readOnlyAllowlistStrict() {
        for (ok in listOf("1003", "1001", "3E00", "221A6C", "ATFCSM1",
            "010C", "010C0D051", "03", "07", "0902", "22F190", "ATSH714",
            "ATCRA77E", "ATFCSH714", "191A")) assertTrue(ok, isReadOnlyCommand(ok))
        for (bad in listOf("04", "14FFFF", "2E1234", "3101", "1002", "1003FF",
            "22114F\r04", "010CXYZ", "22114f", "", "22", "01", "ATXYZ",
            "2701", "2F1234", "3E80", " 010C", "010C ")) assertFalse(bad, isReadOnlyCommand(bad))
    }

    @Test fun consumptionCorrectedLitresWindow() {
        assertEquals(10.0, Consumption.correctedLitres(0L, 10.0), 0.001)
        assertEquals(10.0, Consumption.correctedLitres(
            Consumption.AFR44_END_MS + 1, 10.0), 0.001)
        assertEquals(20.0, Consumption.correctedLitres(
            Consumption.AFR44_START_MS, 10.0), 0.001) // dentro: x2
        assertEquals(20.0, Consumption.correctedLitres(
            Consumption.AFR44_END_MS - 1, 10.0), 0.001)
        // calcVersion 2 nunca x2, mesmo na janela.
        assertEquals(10.0, Consumption.correctedLitres(
            Consumption.AFR44_START_MS, 10.0, calcVersion = 2), 0.001)
    }

    @Test fun topAverage30dExcludesShortAndGps() {
        val now = 100L * 86_400_000
        val trips = listOf(
            trip(100.7, 8.70, now - 1000),               // 8,64 ~ quadrante 8,5
            trip(2.0, 0.37, now - 2000),                 // curta fora
            trip(50.0, 20.0, now - 3000, src = "GPS resumo"), // GPS fora
            trip(100.0, 20.0, now - 40L * 86_400_000))   // velha fora
        assertEquals(8.64, Consumption.topAverage30d(trips, now)!!, 0.05)
        assertNull(Consumption.topAverage30d(listOf(trip(2.0, 0.37, now)), now))
        assertNull(Consumption.topAverage30d(
            listOf(trip(50.0, 4.0, now, src = "GPS resumo")), now))
        assertNull(Consumption.weightedAverage(
            listOf(trip(50.0, 4.0, now, src = "GPS resumo"))))
    }
}

class GeminiP1Test {
    @Test fun dataHealthMergeStartupBackup() {
        assertTrue(DataHealth.incomingIsNewer(100, 200))
        assertFalse(DataHealth.incomingIsNewer(200, 100))
        assertFalse(DataHealth.incomingIsNewer(100, 100))
        assertEquals(DataHealth.StartupSource.NUVEM, DataHealth.chooseStartupSource(100, 200))
        assertEquals(DataHealth.StartupSource.LOCAL, DataHealth.chooseStartupSource(200, 100))
        assertEquals(DataHealth.StartupSource.LOCAL, DataHealth.chooseStartupSource(100, 100))
        assertTrue(DataHealth.shouldMergeCloud(true, 100))
        assertFalse(DataHealth.shouldMergeCloud(false, 100))
        assertFalse(DataHealth.shouldMergeCloud(true, 0))
        DataHealth.validateBackup(1, DataHealth.SCHEMA_VERSION)
        assertThrows(IllegalArgumentException::class.java) {
            DataHealth.validateBackup(1, DataHealth.SCHEMA_VERSION + 1) } // futuro recusa
        assertThrows(IllegalArgumentException::class.java) {
            DataHealth.validateBackup(99, 1) }
    }

    @Test fun lastSessionOfflineNoActiveRegenUnknownPhase() {
        val now = 1_797_430_000_000L
        val live = ObdState(conn = ConnState.LIGADO, rpm = rd(835.0, now),
            dpf = DpfState(sootGrams = rd(12.47, now),
                adblueLitres = rd(11.97, now), adblueRangeKm = rd(8000.0, now),
                regenActiveConfirmed = true, regenProbable = true),
            cluster = ClusterData(oilServiceKm = rd(2300.0, now),
                oilServiceDays = rd(129.0, now)),
            phase = RegenPhase.ATIVA)
        val restored = LastSessionCodec.decode(
            LastSessionCodec.encode(live, now), ObdState())!!
        assertEquals(ConnState.DESLIGADO, restored.conn)
        assertTrue(restored.showingLastSession)
        assertFalse(restored.dpf.regenActiveConfirmed)
        assertFalse(restored.dpf.regenProbable)
        assertEquals(RegenPhase.DESCONHECIDO, restored.phase)
        assertEquals(8000.0, restored.dpf.adblueRangeKm.value!!, 0.1)
        assertEquals(2300.0, restored.cluster.oilServiceKm.value!!, 0.1)
        assertEquals(129.0, restored.cluster.oilServiceDays.value!!, 0.1)
    }

    @Test fun odometerGuardRepairAcceptable() {
        assertEquals(180860.0, OdometerGuard.repair(18086.0, 163000.0), 0.001)
        assertEquals(180869.0, OdometerGuard.repair(180869.0, 163000.0), 0.001)
        assertTrue(OdometerGuard.acceptable(180869.0, 180861.0))
        assertFalse(OdometerGuard.acceptable(18086.0, 180869.0))
        assertTrue(OdometerGuard.acceptable(180869.0, 0.0))
    }

    @Test fun vehicleIdentityManualPending() {
        val manual = VehicleIdentity.correctManually("180869", 1000)
        val merged = VehicleIdentity.mergeEcu(manual, "180870", 2000,
            Confidence.MEDIA, "Quadrante ECU")
        assertEquals("180869", merged.value) // manual nunca sobrescrito
        assertEquals("180870", merged.pendingEcu)
        assertEquals("180870", VehicleIdentity.acceptPending(merged, 3000).value)
        assertNull(VehicleIdentity.keepManual(merged).pendingEcu)
        assertNull(VehicleIdentity.mergeEcu(manual, "180869", 2000).pendingEcu)
    }

    @Test fun regenEvidenceTrackerChimeTransitions() {
        val e = RegenEvidence()
        assertEquals(false to true, e.update(0, listOf(5L), 200.0))
        assertEquals(true to false, e.update(3_000, listOf(5L), 200.0))
        // Perda de comunicação (nulls): não é fim imediato.
        assertEquals(true to false, e.update(6_000, listOf(null, null), 200.0))
        val t = RegenTracker()
        assertTrue(t.update(0, true, false, 1800.0, 70.0, true).contains("iniciou"))
        assertTrue(t.update(6_000, false, false, null, null, false).isEmpty())
        assertTrue(t.activeConfirmed); assertFalse(t.interrupted) // sem fim
        // Motor desligado confirmado: interrupção.
        assertTrue(t.update(12_000, true, false, 0.0, 0.0, true)
            .contains("interrompeu_motor_desligado"))
        assertTrue(t.interrupted); assertFalse(t.activeConfirmed)
        val g = RegenChimeGate()
        assertEquals(RegenChime.INICIO, g.decide("iniciou", 0, true))
        assertNull(g.decide("iniciou", 60_000, true)) // debounce
        assertEquals(RegenChime.FIM, g.decide("concluiu", 600_000, true))
        assertNull(g.decide("concluiu", 660_000, true))
        assertNull(g.decide("interrompeu_motor_desligado", 900_000, true))
        assertNull(RegenChimeGate().decide("iniciou", 0, false))
    }

    @Test fun gpsChooseDistanceAndProvider() {
        assertEquals("OBD", GpsLogic.chooseDistance(3.76, 2.0, 21, true).second)
        assertEquals("GPS resumo", GpsLogic.chooseDistance(3.76, 3.7, 21, true).second)
        assertEquals("OBD", GpsLogic.chooseDistance(10.0, 10.2, 2, true).second)
        assertEquals("OBD", GpsLogic.chooseDistance(10.0, 10.2, 21, false).second)
        assertEquals("fused", GpsLogic.chooseProvider(true, true, setOf("fused", "gps"), 33))
        assertEquals("gps", GpsLogic.chooseProvider(true, false, setOf("fused", "gps"), 29))
        assertEquals("network", GpsLogic.chooseProvider(false, true, setOf("gps", "network"), 33))
        assertNull(GpsLogic.chooseProvider(false, true, setOf("gps"), 33))
        assertNull(GpsLogic.chooseProvider(false, false, setOf("fused", "gps", "network"), 33))
    }
}

class GeminiP2Test {
    @Test fun oilWearDaysHighRhythmAndCap() {
        // Quadrante 2300 km/129 d: ritmo recente alto não dá 43 dias.
        val e = OilWearModel.estimate(180869.0, 163000.0, 30000.0,
            70.0, 27.0, 59.0, spanDays = 3.0)!!
        assertTrue("dias=${e.remainingDays}", e.remainingDays!! in 100.0..170.0)
        assertTrue(e.remainingKm in 1200.0..3600.0)
        val cap = OilWearModel.estimate(163000.0, 163000.0, 40000.0,
            0.0, 60.0, null)!!
        assertEquals(400.0, cap.remainingDays!!, 0.001) // teto temporal
    }

    @Test fun regenForecastOrderAndActiveZero() {
        val e = RegenForecast.estimate(12.47, 198.0)!!
        assertTrue(e.lowKm < e.midKm && e.midKm < e.highKm)
        assertEquals(0.0, RegenForecast.estimate(12.47, 198.0, true)!!.midKm, 0.001)
        assertEquals(2, RegenForecast.estimate(12.47, 198.0, true)!!.urgency)
        assertEquals(0.0, RegenForecast.estimate(24.0, 300.0)!!.midKm, 0.001)
        assertNull(RegenForecast.estimate(null, 198.0))
        assertNull(RegenForecast.estimate(12.47, null))
        assertNull(RegenForecast.estimate(12.47, 10.0))
    }

    @Test fun ashDisplayConversionLabelled() {
        val (g, estimated) = AshDisplay.grams(null, 0.16)!!
        assertTrue(estimated) // conversão etiquetada, não leitura
        assertEquals(68.8, g, 0.1)
        val (g2, est2) = AshDisplay.grams(30.2, 0.07)!!
        assertFalse(est2); assertEquals(30.2, g2, 0.001)
        assertEquals(86.0, AshDisplay.percent(g, null)!!, 0.5)
        assertEquals(50.0, AshDisplay.percent(40.0, 80.0)!!, 0.001)
        assertNull(AshDisplay.grams(null, null))
        assertNull(AshDisplay.grams(999.0, null))
    }

    @Test fun sensorCatalogSanitize() {
        val many = SensorCatalog.ALL.filter { it.validated }.map { it.id } +
            listOf("rpm", "turbo_pedido", "inexistente")
        val clean = SensorCatalog.sanitize(many)
        assertEquals(6, clean.size)
        assertEquals(clean.distinct(), clean)
        assertFalse("turbo_pedido" in clean)
        assertEquals(listOf("rpm", "maf"), SensorCatalog.sanitize(
            listOf("rpm", "rpm", "turbo_pedido", "maf")))
        // Só inválidos => DEFAULT (comportamento real: nunca ecrã vazio).
        assertEquals(SensorCatalog.DEFAULT, SensorCatalog.sanitize(listOf("turbo_pedido")))
    }

    @Test fun sensorSeriesPruneRetentionAndKeyFor() {
        val now = 1_797_430_000_000L
        val lines = listOf(
            SensorSeries.line(now - SensorSeries.RETENTION_MS - 1, mapOf("rpm" to 1.0)),
            SensorSeries.line(now - SensorSeries.RETENTION_MS, mapOf("rpm" to 2.0)),
            SensorSeries.line(now, mapOf("rpm" to 835.0, "exhaust_c" to 206.0)),
            "lixo")
        val kept = SensorSeries.prune(lines, now)
        assertEquals(2, kept.size) // fronteira 15d mantém, anterior e lixo fora
        assertEquals("exhaust_c", SensorSeries.keyFor("escape"))
        assertEquals("coolant_c", SensorSeries.keyFor("liquido"))
        assertEquals("maf", SensorSeries.keyFor("maf"))
        val parsed = SensorSeries.parse(kept)
        assertEquals(206.0, parsed.last().second["exhaust_c"]!!, 0.001)
    }
}

class Audit1Test {
    @Test fun afrIdle62CurvePassesClusterPointAndSmoothing() {
        assertEquals(62.0, Consumption.afrFor(3.0, 835.0), 0.001) // carga mínima
        assertTrue(Consumption.afrFor(7.72, 835.0) in 55.0..62.0) // 3.0.8 patamar pobre ralenti
        assertTrue(Consumption.litresPerHourFromMaf(7.72, 835.0) in 0.5..0.9)
        assertTrue(Consumption.afrFor(43.4, 2273.0) in 22.0..30.0) // carga
        val sm = MafSmoother()
        assertEquals(0.8, sm.smooth(0.8), 0.001)
        assertEquals(0.8, sm.smooth(0.8), 0.001)
        assertEquals(0.8, sm.smooth(3.5), 0.001) // pico isolado cai (mediana)
        assertEquals(3.5, sm.smooth(3.5), 0.001) // sustentado passa
        sm.reset(); assertEquals(1.0, sm.smooth(1.0), 0.001)
    }

    @Test fun fuelLevelDirectPctTank70() {
        val reserve = FuelLevel.choose(13, null, null, null) // x%=13% OBDb
        assertEquals(13.0, reserve.pct!!, 0.001)
        assertEquals(9.1, reserve.litres!!, 0.01) // 13% de 70 L, estimado
        assertTrue(reserve.litresEstimated); assertFalse(reserve.pctEstimated)
        val direct = FuelLevel.choose(50, 35.0, null, null)
        assertEquals(50.0, direct.pct!!, 0.001)
        assertEquals(35.0, direct.litres!!, 0.001)
        assertFalse(direct.litresEstimated)
        val fromLitres = FuelLevel.choose(null, null, 7.0, null)
        assertEquals(10.0, fromLitres.pct!!, 0.001); assertTrue(fromLitres.pctEstimated)
        assertNull(FuelLevel.choose(300, null, null, null).pct) // >100% fora
        assertNull(FuelLevel.choose(null, 90.0, null, null).litres) // >70 L fora
    }

    @Test fun didBlacklistNrc31AndTimeouts() {
        val b = DidBlacklist()
        b.note(0x406B, null, 0x31)
        assertTrue(b.blocked(0x406B)) // NRC31: bloqueio imediato sessão
        repeat(2) { b.note(0x29B1, null, null) }
        assertFalse(b.blocked(0x29B1))
        b.note(0x29B1, null, null); assertTrue(b.blocked(0x29B1)) // 3 timeouts
        b.note(0x29B1, 123L, null); assertFalse(b.blocked(0x29B1)) // respondeu
        b.unblock(listOf(0x406B)); assertFalse(b.blocked(0x406B))
        b.note(0x406B, null, 0x31); b.reset(); assertFalse(b.blocked(0x406B))
        assertTrue(PollBudget.PROBE_TIMEOUT_MS < PollBudget.ESSENTIAL_TIMEOUT_MS)
    }

    @Test fun clusterProbePromotesActualValueAndEsi() {
        fun u16(v: Int) = listOf(v shr 8 and 0xFF, v and 0xFF)
        // Valor lido 2310 (dentro tol) promove 2310 após dupla
        // confirmação, não ref 2300; 1ª observação fica pendente.
        val t0 = ClusterProbe.REFERENCE_AT_MS
        fun twice(raw: Map<Int, List<Int>>) =
            ClusterProbe.decodeWithProfile(raw, t0 + 61_000,
                profileIn = ClusterProbe.decodeWithProfile(raw, t0).profile).data
        val cd = twice(mapOf(0x2206 to u16(2310), 0x2299 to u16(129)))
        assertEquals(2310.0, cd.oilServiceKm.value!!, 0.1)
        assertEquals(129.0, cd.oilServiceDays.value!!, 0.1)
        // ESI fecha 2300/129: promove; não fecha: só contadores.
        val esi = mapOf(0x2243 to u16(179), 0x2244 to u16(601),
            0x224A to u16(49), 0x224B to u16(49),
            0x22A0 to u16(300), 0x22A1 to u16(730))
        val cd2 = twice(esi)
        assertEquals(2300.0, cd2.oilServiceKm.value!!, 0.1)
        assertEquals(129.0, cd2.oilServiceDays.value!!, 0.1)
        assertEquals(17900.0, cd2.esiKmSince.value!!, 0.1)
        val cd3 = twice(esi + (0x224A to u16(10)))
        assertNull(cd3.oilServiceKm.value)
        // Ambíguo (2 DIDs fecham): não promove.
        val amb = twice(mapOf(0x2206 to u16(2300), 0x2299 to u16(2300)))
        assertNull(amb.oilServiceKm.value)
    }

    @Test fun calcVersionTripConsumption() {
        val start = Consumption.AFR44_START_MS + 1000
        assertEquals(17.3, trip(100.0, 8.65, start, calc = 1).consumptionL100!!, 0.1)
        assertEquals(8.65, trip(100.0, 8.65, start, calc = 2).consumptionL100!!, 0.1)
        assertEquals(5, Consumption.CURRENT_CALC_VERSION) // 3.0.8 AFR ralenti
    }
}
