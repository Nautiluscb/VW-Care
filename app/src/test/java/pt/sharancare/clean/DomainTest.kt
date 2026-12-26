package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*

class DomainTest {

    @Test fun mode01SingleAndMulti() {
        assertEquals(1726.0, ElmParser.mode01Values("410C1AF8\r>")[0x0C]!!, 0.01)
        val multi = ElmParser.mode01Values("410C1AF8410D3C41055A")
        assertEquals(60.0, multi[0x0D]!!, 0.01)
        assertEquals(50.0, multi[0x05]!!, 0.01)
        assertTrue(ElmParser.mode01Values("NO DATA").isEmpty())
        assertEquals(5.0, ElmParser.mode01Values("415E0064")[0x5E]!!, 0.01)
    }

    @Test fun bitmapChain() {
        // 0x20 suportado => pedir 0120; sem esse bit, não pedir.
        val withNext = ElmParser.supportedPids("410080000001", 0x00)
        assertTrue(ElmParser.hasNextBlock(withNext, 0x00))
        val without = ElmParser.supportedPids("410018186000", 0x00)
        assertFalse(ElmParser.hasNextBlock(without, 0x00))
        assertTrue(0x0C in without)
    }

    @Test fun dtcNullVersusEmpty() {
        assertEquals(listOf("P0401", "P2002"), ElmParser.dtcs("4304012002", 0x03))
        assertEquals(emptyList<String>(), ElmParser.dtcs("430000", 0x03))
        assertNull(ElmParser.dtcs("NO DATA", 0x03)) // sem resposta ≠ sem erros
        assertNull(ElmParser.dtcs("", 0x03))
        assertNull(ElmParser.dtcs("7F0331", 0x03))
    }

    @Test fun udsValidation() {
        assertEquals(917L, ElmParser.udsValue("62114F0395", DpfDids.SOOT_CALC, setOf(2)))
        assertEquals(9.17, DpfDids.sootGrams(917), 0.001)
        assertNull(ElmParser.udsValue("7F2231", DpfDids.SOOT_CALC, setOf(2))) // negativa
        assertNull(ElmParser.udsValue("6211500395", DpfDids.SOOT_CALC, setOf(2))) // DID trocado
        assertNull(ElmParser.udsValue("62114F0395FF", DpfDids.SOOT_CALC, setOf(2))) // bytes extra
        assertEquals(917L, ElmParser.udsValue("62114F03950000", DpfDids.SOOT_CALC, setOf(2))) // padding
        assertNull(ElmParser.udsValue("62114F03", DpfDids.SOOT_CALC, setOf(2))) // curto
        assertEquals(900L, ElmParser.udsValue("621AC000000384", DpfDids.LOG_DURATION, setOf(2, 4)))
        // Baseline esperado (não prova): 65 km => 65000 m no DID 1156 u24.
        assertEquals(65000L, ElmParser.udsValue("62115600FDE8", DpfDids.DIST_SINCE_REGEN, setOf(3)))
        assertEquals(65.0, DpfDids.kmSince(65000), 0.001)
    }

    @Test fun staleExpires() {
        val r = Reading(2000.0, Source.ECU, Confidence.ALTA, atMs = 1_000)
        assertTrue(r.fresh(5_000, 6_000))
        assertFalse(r.fresh(8_000, 6_000))
        assertNull(r.orExpired(8_000, 6_000).value)
        val dpf = DpfState(
            sootGrams = Reading(9.0, Source.ECU_UDS, Confidence.BAIXA, 1_000),
            regenActiveConfirmed = true,
        ).expired(100_000)
        assertNull(dpf.sootGrams.value)
        assertFalse(dpf.regenActiveConfirmed)
    }

    @Test fun trianglePriorityAndGrey() {
        val now = 10_000L
        val confirmedOnly = DpfState(regenActiveConfirmed = true,
            regenDurationMin = Reading(6.0, Source.ECU_UDS, Confidence.BAIXA, now))
        assertEquals(TriangleColor.VERMELHO_PULSANTE, triangleColor(true, confirmedOnly, now))
        val withData = DpfState(sootGrams = Reading(9.17, Source.ECU_UDS, Confidence.BAIXA, now))
        assertEquals(TriangleColor.AZUL, triangleColor(true, withData, now))
        assertEquals(TriangleColor.CINZENTO, triangleColor(false, withData, now))
        assertEquals(TriangleColor.CINZENTO, triangleColor(true, DpfState(), now))
        assertEquals(TriangleColor.CINZENTO, triangleColor(true, withData, now + 60_000)) // expirado
    }

    @Test fun regenEvidenceConfirmedVsProbable() {
        // Pós-injeção a zero / sem resposta: nada.
        val e1 = RegenEvidence()
        assertEquals(false to false, e1.update(0, listOf(0L, 0L), 65.0))
        assertEquals(false to false, e1.update(3_000, listOf(null, null), 65.0))
        // 1 leitura !=0: provável; sustentada: confirmada.
        val e2 = RegenEvidence()
        assertEquals(false to true, e2.update(0, listOf(5L, 0L), 65.0))
        assertEquals(true to false, e2.update(3_000, listOf(5L, 0L), 65.0))
        // Duração calculada pela app desde a deteção.
        assertEquals(1.0, e2.durationMin(60_000)!!, 0.001)
        // Fim: 25 s sem pós-injeção.
        assertEquals(true to false, e2.update(10_000, listOf(0L, 0L), 65.0))
        assertEquals(false to false, e2.update(40_000, listOf(0L, 0L), 65.0))
        // Fim confirmado: distância desde a última volta a 0.
        val e3 = RegenEvidence()
        e3.update(0, listOf(5L, null), 120.0)
        e3.update(3_000, listOf(5L, null), 120.0)
        assertEquals(false to false, e3.update(6_000, listOf(0L, null), 0.0))
    }

    @Test fun pidBlacklistAndAllowlist() {
        val b = PidBlacklist()
        repeat(3) { b.note(listOf(0x5E, 0x0C), setOf(0x0C)) }
        assertTrue(b.blocked(0x5E)); assertFalse(b.blocked(0x0C))
        assertEquals(listOf(0x0C), b.filter(listOf(0x5E, 0x0C)))
        assertTrue(isReadOnlyCommand("010C")); assertTrue(isReadOnlyCommand("22114F"))
        assertTrue(isReadOnlyCommand("ATRV")); assertFalse(isReadOnlyCommand("04"))
        assertFalse(isReadOnlyCommand("2E1234")); assertFalse(isReadOnlyCommand("3101"))
    }

    @Test fun regenTrackerSoundOnlyEngineOffConfirmed() {
        val t = RegenTracker()
        assertTrue(t.update(0, true, false, 2000.0, 80.0, true).contains("iniciou"))
        // Perda de ligação: sem interrupção, sem som.
        assertTrue(t.update(1000, false, false, null, null, false).isEmpty())
        assertFalse(t.interrupted)
        // Motor desligado com ECU a responder: interrupção.
        assertTrue(t.update(2000, true, false, 0.0, 0.0, true)
            .contains("interrompeu_motor_desligado"))
        assertTrue(t.interrupted)
        // Conclusão normal.
        val t2 = RegenTracker()
        t2.update(0, true, false, 2000.0, 90.0, true)
        assertTrue(t2.update(600_000, false, false, 2000.0, 90.0, true).contains("concluiu"))
        // Parado a regenerar com dt fracionário: evento uma vez, com >=.
        val t3 = RegenTracker()
        t3.update(0, true, false, 850.0, 0.0, true)
        var events = emptyList<String>()
        repeat(4) { events += t3.update(1000L * it, true, false, 850.0, 0.0, true, dtSeconds = 2.5) }
        assertEquals(1, events.count { it == "parado_a_regenerar" })
    }

    @Test fun regenChimeGateTransitionsAndDebounce() {
        val g = RegenChimeGate()
        // Primeira confirmação da sessão toca uma vez (app aberta já a regenerar).
        assertEquals(RegenChime.INICIO, g.decide("iniciou", 0, true))
        // Oscilação de evidência não repete dentro do debounce.
        assertNull(g.decide("iniciou", 60_000, true))
        assertEquals(RegenChime.FIM, g.decide("concluiu", 600_000, true))
        assertNull(g.decide("concluiu", 660_000, true))
        // Nova regeneração muito depois volta a tocar.
        assertEquals(RegenChime.INICIO, g.decide("iniciou", 3_600_000, true))
        // Desligado nas definições e interrupção não passam por aqui.
        val g2 = RegenChimeGate()
        assertNull(g2.decide("iniciou", 0, false))
        assertNull(g2.decide("interrompeu_motor_desligado", 0, true))
        // Fim exige evidência fresca e motor a trabalhar.
        val t = RegenTracker()
        t.update(0, true, false, 2000.0, 90.0, true)
        assertTrue(t.update(600_000, false, false, 2000.0, 90.0, true,
            evidenceFresh = false).isEmpty()) // sem leitura UDS ≠ concluiu
        assertTrue(t.activeConfirmed)
        assertTrue(t.update(601_000, false, false, null, 90.0, true).isEmpty())
        assertTrue(t.update(602_000, false, false, 2000.0, 90.0, true)
            .contains("concluiu"))
    }

    @Test fun consumptionAndCalibration() {
        // Quadrante 15/12: ralenti 0,8 L/h; app antiga dava o dobro em carga.
        // AdBlue quadrante 15/12: autonomia 8000, ~11 L; zero rejeitado.
        val ad = AdBlueCandidates.choose(0.0, 8000.0, null, 0.0, null, null, null, 17.0)
        assertEquals(8000.0, ad.rangeKm!!, 0.1)
        assertEquals(11.2, ad.litres!!, 0.3)
        assertTrue(ad.litresEstimated)
        assertTrue(VariableTable.ALL.all { it.reference.isNotEmpty() })
        // Ralenti real: MAF 7,72 @835rpm -> ~0,76 L/h (quadrante 0,8)
        assertTrue(Consumption.litresPerHourFromMaf(7.72, 835.0) in 0.5..0.9) // 0.8.7 curva lambda
        // Carga: MAF 43,4 @2273rpm -> ~8,5 L/h (AFR~22, não metade)
        assertTrue(Consumption.litresPerHourFromMaf(43.4, 2273.0) in 6.0..9.0)
        // Litros antigos certos: sem divisão. Só janela AFR44 x2.
        assertEquals(10.0, Consumption.correctedLitres(0L, 10.0), 0.001)
        assertEquals(20.0, Consumption.correctedLitres(
            Consumption.AFR44_START_MS + 1000, 10.0), 0.001)
        assertEquals(6.8, Consumption.litresPer100(34.0, 500.0)!!, 0.001)
        assertNull(Consumption.litresPer100(1.0, 0.1))
        assertEquals(6.8, Consumption.averageFromFuelEntries(
            listOf(40.0 to 180000.0, 34.0 to 180500.0))!!, 0.001)
        // Calibração real: 55 L reais vs 50 estimados no período.
        val f = Consumption.calibrationFactor(
            listOf(0L to 40.0, 1_000_000L to 55.0),
            listOf(500_000L to 50.0),
        )
        assertEquals(1.1, f!!, 0.001)
        // Sem dados suficientes: sem calibração.
        assertNull(Consumption.calibrationFactor(listOf(0L to 40.0), listOf(0L to 50.0)))
        assertNull(Consumption.calibrationFactor(
            listOf(0L to 40.0, 1000L to 5.0), listOf(500L to 3.0)))
    }

    @Test fun topAverageDistinctFromFuelAverage() {
        val now = 100L * 86_400_000
        val trips = listOf(TripSummary("1", now - 1000, now, 500.0, 600.0, 50.0, 90.0,
            5, 35.0, TripType.ESTRADA, 20.0, 70.0, 10.0, "origem"))
        val top = Consumption.topAverage30d(trips, now)
        val fuel = Consumption.averageFromFuelEntries(listOf(40.0 to 0.0, 34.0 to 500.0))
        assertEquals(7.0, top!!, 0.001) // litros antigos certos, sem /2 (causa 4,3 vs 8,5)
        assertEquals(6.8, fuel!!, 0.001)
        assertNotEquals(top, fuel)
        assertNull(Consumption.topAverage30d(emptyList(), now))
    }

    @Test fun tripClassification() {
        assertEquals(TripType.URBANO_CURTO, TripClassifier.classify(5.0, 15.0, 22.0, 50.0, 90.0, 0.0))
        assertEquals(TripType.AUTOESTRADA, TripClassifier.classify(120.0, 75.0, 96.0, 125.0, 5.0, 80.0))
        assertEquals(TripType.URBANO, TripClassifier.classify(18.0, 45.0, 28.0, 60.0, 80.0, 0.0))
        assertEquals(TripType.ESTRADA, TripClassifier.classify(60.0, 60.0, 65.0, 95.0, 15.0, 10.0))
        val (u, r, m) = TripClassifier.bandPercents(30.0, 50.0, 20.0)
        assertEquals(100.0, u + r + m, 0.001)
    }

    @Test fun alertsProbableAndUnknownDtc() {
        val dpf = DpfState(sootGrams = Reading(26.0, Source.ECU_UDS, Confidence.BAIXA, 0))
        val alerts = buildAlerts(dpf, RegenPhase.PROVAVEL, false, null, 90.0, 14.2, 70.0, true)
        assertFalse(alerts.any { it.title.contains("provável") }) // estado vive no cartão, sem duplicar
        assertFalse(alerts.any { it.title.contains("erro(s)") }) // DTC desconhecido não inventa
        val ok = buildAlerts(DpfState(), RegenPhase.NORMAL, false, 0, 88.0, 14.2, 10.0, true)
        assertTrue(ok.isEmpty()) // sem anomalias acionáveis
    }

    @Test fun mode09VinMultiFrameAndUdsText() {
        // VIN fictício de teste (17 chars), ISO-TP com molduras ELM327.
        val vin = "WVWZZZ7NZGV000001"
        val hex = vin.map { "%02X".format(it.code) }.joinToString("")
        val raw = "014\r0:490201" + hex.substring(0, 6) + "\r1:" + hex.substring(6, 20) +
            "\r2:" + hex.substring(20) + "\r>"
        assertEquals(vin, ElmParser.mode09Text(raw, 0x02))
        assertTrue(VehicleIdentity.validVin(vin))
        assertEquals("Volkswagen", VehicleIdentity.brandFromVin(vin))
        assertEquals("2016", VehicleIdentity.yearFromVin(vin)) // código G
        assertEquals("WVW••••••0001", VehicleIdentity.maskVin(vin))
        // UDS F187 peça / F189 software como texto ASCII.
        fun uds(did: String, text: String) = "62" + did +
            text.map { "%02X".format(it.code) }.joinToString("")
        assertEquals("04L907309K", ElmParser.udsText(uds("F187", "04L907309K"), 0xF187))
        assertEquals("04L906016HD", ElmParser.udsText(uds("F189", "04L906016HD"), 0xF189))
        assertNull(ElmParser.udsText("7F2231", 0xF187))
        // Bitmap Mode 09: PIDs 02,04,06,0A suportados.
        val supported = ElmParser.mode09Supported("490054400000")
        assertTrue(0x02 in supported && 0x04 in supported && 0x0A in supported)
        assertTrue(isReadOnlyCommand("0902")); assertTrue(isReadOnlyCommand("22F190"))
    }

    @Test fun odometerA6AndPlausibility() {
        // 180000,0 km => raw 1800000 = 0x1B7740
        assertEquals(180000.0, ElmParser.odometerKm("41A6001B7740")!!, 0.001)
        assertNull(ElmParser.odometerKm("NO DATA"))
        assertTrue(VehicleIdentity.odometerPlausible(180500.0, 180000.0))
        assertFalse(VehicleIdentity.odometerPlausible(90000.0, 180000.0)) // salto implausível
        assertFalse(VehicleIdentity.odometerPlausible(500000.0, 180000.0))
        assertFalse(VehicleIdentity.odometerPlausible(-1.0, null))
        assertTrue(VehicleIdentity.odometerPlausible(180000.0, null))
    }

    @Test fun ecuMergeVersusManualCorrection() {
        val ecu = VehicleIdentity.mergeEcu(IdField(), "DFLA", 1000)
        assertEquals("DFLA", ecu.value); assertFalse(ecu.manual)
        val manual = VehicleIdentity.correctManually("CUVC", 2000)
        val merged = VehicleIdentity.mergeEcu(manual, "DFLA", 3000)
        assertEquals("CUVC", merged.value) // correção não sobrescrita
        assertEquals("DFLA", merged.pendingEcu) // divergência para decidir
        assertEquals("DFLA", VehicleIdentity.acceptPending(merged, 4000).value)
        assertNull(VehicleIdentity.keepManual(merged).pendingEcu)
        // ECU igual à correção: sem divergência.
        assertNull(VehicleIdentity.mergeEcu(manual, "cuvc", 3000).pendingEcu)
    }

    @Test fun profileSelectionKnownUnknownManual() {
        val sharan = VehicleProfile(
            vin = IdField("WVWZZZ7NZGV000001"),
            brandModel = IdField("Volkswagen Sharan 7N"),
            engineCode = IdField("DFLA"),
            ecuSoftware = IdField("04L906016HD"),
        )
        val sel = ProfileSelector.select(sharan)
        assertEquals(VehicleProfileKind.SHARAN_DFLA, sel.kind)
        assertEquals(Confidence.ALTA, sel.confidence)
        assertTrue(sel.useVagDpfDids)
        assertEquals("VW 507 00 · 4,7 l", sel.oilSpec)
        assertEquals(210000, sel.timingBeltKm)
        // Desconhecida identificada: genérico, sem DIDs VAG.
        val unknown = VehicleProfile(vin = IdField("VF1RFB00G57250363"))
        val gen = ProfileSelector.select(unknown)
        assertEquals(VehicleProfileKind.GENERICO, gen.kind)
        assertFalse(gen.useVagDpfDids)
        // Por identificar.
        assertEquals(VehicleProfileKind.POR_IDENTIFICAR,
            ProfileSelector.select(VehicleProfile()).kind)
        // Correção manual tem prioridade nos dois sentidos.
        assertEquals(VehicleProfileKind.GENERICO,
            ProfileSelector.select(sharan.copy(profileOverride = "GENERICO")).kind)
        val forced = ProfileSelector.select(unknown.copy(profileOverride = "SHARAN_DFLA"))
        assertEquals(VehicleProfileKind.SHARAN_DFLA, forced.kind)
        assertTrue(forced.manualOverride)
    }

    @Test fun dpfDisplayScalesAndStatus() {
        // % fuligem: 100% = 24 g (referência v-cu, estimativa).
        assertEquals(38.21, DpfDisplay.sootPercent(9.17)!!, 0.01)
        assertEquals(100.0, DpfDisplay.sootPercent(45.0)!!, 0.001) // clamp
        assertNull(DpfDisplay.sootPercent(null))
        // Conversões DID (por validar): pressão mbar/10, temp K, cinzas /100.
        assertEquals(7.0, DpfDids.diffPressureKpa(70)!!, 0.001)
        assertEquals(354.0, DpfDids.exhaustTempC(6271), 0.001)
        assertEquals(0.42, DpfDids.ashLitres(42), 0.001) // 1153 volume L
        // Estados do cartão DPF.
        assertEquals(DpfDisplay.Status.SEM_LEITURA,
            DpfDisplay.status(RegenPhase.DESCONHECIDO, null, false))
        assertEquals(DpfDisplay.Status.TRANQUILO,
            DpfDisplay.status(RegenPhase.NORMAL, 42.0, true))
        assertEquals(DpfDisplay.Status.ATENCAO,
            DpfDisplay.status(RegenPhase.A_APROXIMAR, 65.0, true))
        assertEquals(DpfDisplay.Status.A_REGENERAR,
            DpfDisplay.status(RegenPhase.ATIVA, 70.0, true))
        assertEquals(DpfDisplay.Status.CRITICO,
            DpfDisplay.status(RegenPhase.RECOMENDADO_TRAJETO_LONGO, 90.0, true))
        assertEquals("Filtro tranquilo", DpfDisplay.statusLabel(DpfDisplay.Status.TRANQUILO))
        assertEquals("Sem leitura", DpfDisplay.statusLabel(DpfDisplay.Status.SEM_LEITURA))
    }

    @Test fun ecuTextPaddingRemoved() {
        // Teste real 14/12: peça/HW com padding 0x55.
        fun uds(did: String, text: String) = "62" + did +
            text.map { "%02X".format(it.code) }.joinToString("")
        assertEquals("04L906016HD", ElmParser.udsText(uds("F187", "04L906016HDUUUUUU"), 0xF187))
        assertEquals("04L907309K", ElmParser.udsText(uds("F191", "04L907309K UUUUUU"), 0xF191))
        assertEquals("4634", ElmParser.udsText(uds("F189", "4634"), 0xF189))
        assertEquals("DFLA", VehicleIdentity.engineFromSoftware("4634", "04L907309K", "04L906016HD"))
        val profile = VehicleProfile(ecuPart = IdField("04L906016HD"),
            ecuSoftware = IdField("4634"), ecuHardware = IdField("04L907309K"))
        assertEquals(VehicleProfileKind.SHARAN_DFLA, ProfileSelector.select(profile).kind)
    }

    @Test fun clusterOdometerScalesAndChoice() {
        fun raw(did: String, hex: String) = "62" + did + hex
        // 180502 km: 2203 u24 = 0x02C116; 22B8 u32 metros = 180502000 = 0x0AC23DF0
        val c1 = ClusterOdometer.decode(0x2203, raw("2203", "02C116"))!!
        assertEquals(180502.0, c1.km, 0.001)
        val c2 = ClusterOdometer.decode(0x22B8, raw("22B8", "0AC23DF0"))!!
        assertEquals(180502.0, c2.km, 0.001)
        // 2203 PQ35 2 bytes x10 km: 18050*10=180500; 0530 sem evidência: null
        val c3 = ClusterOdometer.decode(0x2203, raw("2203", "4682"))!!
        assertEquals(180500.0, c3.km, 0.001)
        assertNull(ClusterOdometer.decode(0x0530, raw("0530", "00000000000002C116")))
        // 2294 autonomia nunca é candidato a odómetro.
        assertNull(ClusterOdometer.decode(0x2294, raw("2294", "02C116")))
        // Dois DIDs concordam: ganha maior resolução.
        assertEquals(0x22B8, ClusterOdometer.choose(listOf(c1, c2), 180502.0)!!.did)
        // Um DID perto do conhecido: aceita. Longe/implausível: rejeita.
        assertNull(ClusterOdometer.choose(listOf(c1), 180000.0)) // 3.0.8: fraco isolado não promove
        val far = ClusterOdometer.Candidate(0x2203, 90000.0, emptyList())
        assertNull(ClusterOdometer.choose(listOf(far), 180502.0))
        val range = ClusterOdometer.Candidate(0x2203, 650.0, emptyList())
        assertNull(ClusterOdometer.choose(listOf(range), 180502.0))
        // Divergência com correção manual fica pendente, fonte quadrante.
        val manual = VehicleIdentity.correctManually("180502", 1000)
        val merged = VehicleIdentity.mergeEcu(manual, "180510", 2000,
            Confidence.MEDIA, sourceName = "Quadrante ECU")
        assertEquals("180502", merged.value)
        assertEquals("180510", merged.pendingEcu)
    }

    @Test fun gpsProviderAndSegmentLogic() {
        assertEquals("fused", GpsLogic.chooseProvider(false, true, setOf("fused", "gps", "network")))
        assertEquals("gps", GpsLogic.chooseProvider(true, false, setOf("gps", "network")))
        assertEquals("network", GpsLogic.chooseProvider(false, true, setOf("gps", "network")))
        assertNull(GpsLogic.chooseProvider(false, true, setOf("gps"))) // GPS exige fine
        assertNull(GpsLogic.chooseProvider(false, false, setOf("fused")))
        assertTrue(GpsLogic.segmentPlausible(0.25, 10.0, 12f))
        assertFalse(GpsLogic.segmentPlausible(0.25, 10.0, 200f)) // precisão má
        assertFalse(GpsLogic.segmentPlausible(2.0, 10.0, 5f)) // salto
        assertFalse(GpsLogic.segmentPlausible(0.1, 300.0, 5f)) // intervalo longo
    }

    @Test fun dpfRealLog14Dec() {
        // Log real 14/12 08:40:40 no DFLA de Rafael.
        val soot = ElmParser.udsValue("62114F043D", DpfDids.SOOT_CALC, setOf(2))!!
        assertEquals(10.85, DpfDids.sootGrams(soot), 0.001)
        // 1156 devolve u32 metros (não u24): 0001498D = 84365 m.
        val dist = ElmParser.udsValue("6211560001498D", DpfDids.DIST_SINCE_REGEN, setOf(3, 4))!!
        assertEquals(84365L, dist)
        assertEquals(84.365, DpfDids.kmSince(dist), 0.001)
        // u24 também aceite (outras ECUs/referências).
        assertEquals(65000L, ElmParser.udsValue("62115600FDE8", DpfDids.DIST_SINCE_REGEN, setOf(3, 4)))
        // Resposta negativa UDS descodificada para log.
        assertEquals(0x31, ElmParser.negativeNrc("7F2231")) // NRC, não serviço
        assertNull(ElmParser.negativeNrc("6211560001498D"))
        // EGT PID 78 suportado no DFLA: máscara + 4 sensores (raw/10-40).
        val egt = ElmParser.mode01Values("4178010FA0010000000000")
        assertEquals(360.0, egt[0x78]!!, 0.001)
    }

    @Test fun reconnectBackoffSemSpam() {
        assertEquals(8_000L, ReconnectPolicy.delayMs(0))
        assertEquals(16_000L, ReconnectPolicy.delayMs(1))
        assertEquals(300_000L, ReconnectPolicy.delayMs(20))
        assertTrue(ReconnectPolicy.shouldLog(0))
        assertFalse(ReconnectPolicy.shouldLog(5))
    }

    @Test fun allowlistEstrita() {
        assertTrue(isReadOnlyCommand("221156")); assertTrue(isReadOnlyCommand("1003"))
        assertTrue(isReadOnlyCommand("ATSH714")); assertTrue(isReadOnlyCommand("010C"))
        assertFalse(isReadOnlyCommand("1002")); assertFalse(isReadOnlyCommand("ATXYZ"))
        assertFalse(isReadOnlyCommand("2E1234")); assertFalse(isReadOnlyCommand("140000"))
        assertTrue(isReadOnlyCommand("ATCRA")); assertFalse(isReadOnlyCommand("3101"))
    }

    @Test fun gpsEscolhaFonteQualidade() {
        assertEquals("GPS resumo", GpsLogic.chooseDistance(10.0, 10.4, 20, true).second)
        assertEquals("OBD", GpsLogic.chooseDistance(10.0, 30.0, 20, true).second) // incoerente
        assertEquals("OBD", GpsLogic.chooseDistance(10.0, 10.4, 1, true).second) // poucos fixes
        assertEquals("OBD", GpsLogic.chooseDistance(10.0, 10.4, 20, false).second)
        // Fused só API31+: K706 antigo cai para gps/network.
        assertEquals("gps", GpsLogic.chooseProvider(true, false, setOf("fused", "gps"), sdkInt = 29))
        assertEquals("fused", GpsLogic.chooseProvider(true, false, setOf("fused", "gps"), sdkInt = 33))
    }

    @Test fun odometerEngineAndClusterCandidates() {
        fun raw(did: String, data: String) = "62$did$data"
        // 180502 km: motor 108C u32 km; 10A2 /1000; quadrante 22B8 /1000
        val e1 = ClusterOdometer.decode("7E0", 0x108C, raw("108C", "0002C116"))!!
        assertEquals(180502.0, e1.km, 0.001); assertEquals("Motor ECU", e1.source)
        val e2 = ClusterOdometer.decode("7E0", 0x10A2, raw("10A2", "0AC23DF0"))!!
        assertEquals(180502.0, e2.km, 1.0)
        val c = ClusterOdometer.decode("714", 0x22B8, raw("22B8", "0AC23DF0"))!!
        assertEquals(180502.0, c.km, 1.0)
        // concordância motor+quadrante ganha; longe do conhecido rejeitado
        assertTrue(ClusterOdometer.choose(listOf(e1, c), 180502.0) != null)
        val far = ClusterOdometer.Candidate(0x108C, 90000.0, emptyList(), "7E0", "Motor ECU", 3)
        assertNull(ClusterOdometer.choose(listOf(far), 180502.0))
        assertNull(ClusterOdometer.decode("7E0", 0x295B, raw("295B", "02C11E")))
        assertEquals(180530.5, ClusterOdometer.estimatedKm(180502.0, 28.5)!!, 0.001)
        assertNull(ClusterOdometer.estimatedKm(null, 10.0))
    }

    @Test fun candidatosAdBlueOdometroRevisao0110() {
        // Odómetro motor 100E 180758 km; alternativas 100D/295A.
        val km = 180758
        val hex = "%08X".format(km)
        assertEquals(180758.0, ClusterOdometer.decode("7E0", 0x100E, "62100E$hex")!!.km, 0.001)
        assertEquals(180758.0, ClusterOdometer.decode("7E0", 0x295A, "62295A$hex")!!.km, 0.001)
        // AdBlue concordante promove; divergente não inventa.
        val ok = AdBlueCandidates.choose(8.5, 9000.0, 8.0, 50.0, 120.0, 9200.0, 51.0, 17.0)
        assertEquals(8.5, ok.litres!!, 0.001); assertEquals(9000.0, ok.rangeKm!!, 0.001)
        val div = AdBlueCandidates.choose(8.5, null, 2.0, null, null, null, null, 17.0)
        assertNull(div.litres)
        // PID 0185 byte F nível (018B não é nível).
        assertEquals(50.2, ElmParser.mode01Values("418504000000008000000000")[0x85]!!, 0.1)
        // Revisão: 163000 + 30000 - 180758 = 12242 km estimados.
        val svc = ServiceForecast.estimate(180758.0, 163000.0, 30000.0)!!
        assertEquals(12242.0, svc.remainingKm, 0.001); assertEquals(0, svc.urgency)
        assertNull(ServiceForecast.estimate(null, 163000.0, 30000.0))
    }

    @Test fun plausibilidadeTemperatura2023() {
        // Captura Rafael 14/12 20:33: 2023 °C impossível -> sem leitura.
        assertNull(Plausibility.exhaustTempC(2023.0))
        assertEquals(206.3, Plausibility.exhaustTempC(206.3)!!, 0.001)
        assertFalse(RegenCombined.probableByExhaust(
            Plausibility.exhaustTempC(2023.0), 18.0, 9))
        // Expiração total apaga também campos lentos (devil P0).
        val now = 1_000_000L
        val dpf = DpfState(exhaustTempC = Reading(2023.0, Source.ECU_UDS, Confidence.BAIXA, now),
            ashLitres = Reading(0.16, Source.ECU_UDS, Confidence.BAIXA, now))
        assertNull(dpf.expired(now, 0).exhaustTempC.value)
        assertNull(dpf.expired(now, 0).ashLitres.value)
    }

    @Test fun cinzasGramasPercentagem() {
        val (g, estimated) = AshDisplay.grams(null, 0.16)!!
        assertTrue(estimated); assertEquals(68.8, g, 0.1)
        assertEquals(86.0, AshDisplay.percent(g, null)!!, 0.5)
        val (g2, est2) = AshDisplay.grams(30.2, 0.07)!!
        assertFalse(est2); assertEquals(30.2, g2, 0.001)
        assertNull(AshDisplay.grams(null, null))
    }

    @Test fun estimativaProximaRegeneracao() {
        val e = RegenForecast.estimate(13.67, 229.8)!!
        assertTrue(e.lowKm < e.midKm && e.midKm < e.highKm)
        assertEquals(1, e.urgency) // 3.0.8 hipótese gatilho 18,5 g: ~81 km
        assertEquals(2, RegenForecast.estimate(23.0, 300.0)!!.urgency)
        assertNull(RegenForecast.estimate(null, 200.0))
        assertNull(RegenForecast.estimate(10.0, 5.0))
        assertEquals(0.0, RegenForecast.estimate(10.0, 100.0, true)!!.midKm, 0.001)
    }

    @Test fun sensoresSelecaoEDecode() {
        assertEquals(6, SensorCatalog.sanitize(
            SensorCatalog.ALL.filter { it.validated }.map { it.id }).size)
        assertEquals(listOf("rpm"), SensorCatalog.sanitize(
            listOf("rpm", "rpm", "turbo_pedido", "inexistente")))
        assertEquals(SensorCatalog.DEFAULT, SensorCatalog.sanitize(emptyList()))
        // OBDb Sharan: EGT1 assinado, turbo /128, marcha s8.
        assertEquals(206.3, SensorDecode.decode("egt1", 4794)!!, 0.2)
        assertNull(SensorDecode.decode("egt1", 22961))
        assertEquals(150.0, SensorDecode.decode("turbo_real", 19200)!!, 0.001)
        assertEquals(3.0, SensorDecode.decode("marcha", 3)!!, 0.001)
    }

    @Test fun relayReal1612SessaoEPending() {
        // Replay Relay 16/12: pending 7F2278 antes dos dados não anula.
        assertEquals(5987L, ElmParser.udsValue("7F2278 621A6C1763", 0x1A6C, setOf(2, 4)))
        assertEquals(11.97, ElmParser.udsValue("7F2278 621A6C1763", 0x1A6C, setOf(2, 4))!! / 500.0, 0.01)
        assertEquals(17L, ElmParser.udsValue("6214F50011", 0x14F5, setOf(2)))
        assertEquals(16L, ElmParser.udsValue("6211530010", 0x1153, setOf(2)))
        assertEquals(1247L, ElmParser.udsValue("62114F04DF", 0x114F, setOf(2)))
        // 100E=0x01D9 não fecha 180861: sem candidato promovido.
        assertNull(ClusterOdometer.decode("7E0", 0x100E, "7F2278 62100E01D9"))
        // AdBlue 1A6C promovido como leitura, não estimativa.
        val c = AdBlueCandidates.choose(11.97, null, null, null, null, null, null, 17.0)
        assertEquals(11.97, c.litres!!, 0.01); assertEquals(false, c.litresEstimated)
    }

    @Test fun guardaOdometro1612() {
        assertEquals(180860.0, OdometerGuard.repair(18086.0, 163000.0), 0.001)
        assertEquals(180861.0, OdometerGuard.repair(180861.0, 163000.0), 0.001)
        assertEquals(false, OdometerGuard.acceptable(18088.0, 180861.0))
        assertEquals(true, OdometerGuard.acceptable(180900.0, 180861.0))
    }

    @Test fun mediaPonderada1612() {
        fun trip(km: Double, l: Double) = TripSummary("x", System.currentTimeMillis(),
            0, km, 10.0, 30.0, 50.0, 1, l, TripType.URBANO, 80.0, 20.0, 0.0, "t")
        // Curtas inflacionadas fora; longa 100,7 km/8,70 L manda: 8,64.
        val avg = Consumption.weightedAverage(listOf(
            trip(2.0, 0.37), trip(0.8, 0.18), trip(100.7, 8.70), trip(3.8, 0.52)))!!
        assertEquals(8.64, avg, 0.05)
        // GPS 2,0 vs OBD 3,76: OBD (16/12).
        assertEquals("OBD", GpsLogic.chooseDistance(3.76, 2.0, 21, true).second)
        assertEquals("GPS resumo", GpsLogic.chooseDistance(3.76, 3.7, 21, true).second)
    }
}

class ClusterOilWearTest {
    @org.junit.Test fun oilWearCalibratedToCluster() {
        val e = pt.sharancare.clean.domain.OilWearModel.estimate(
            180869.0, 163000.0, 30000.0, 70.0, 27.0, 17.8)!!
        // Quadrante 16/12: 2.300 km / 129 dias — modelo perto, etiquetado estimativa
        org.junit.Assert.assertTrue(e.remainingKm in 1200.0..3600.0)
        org.junit.Assert.assertTrue(e.wearFactor in 1.3..1.7)
    }
    @org.junit.Test fun oilWearDaysLongTermNotRecentRhythm() {
        // Captura 16/12: ritmo recente dava 43 dias vs 129 quadrante.
        val recent = pt.sharancare.clean.domain.OilWearModel.estimate(
            180869.0, 163000.0, 30000.0, 70.0, 27.0, 59.0, spanDays = 3.0)!!
        org.junit.Assert.assertTrue("dias=${recent.remainingDays}",
            recent.remainingDays!! in 100.0..170.0)
        // Janela longa manda: ritmo observado 30 km/dia em 15 dias.
        val long = pt.sharancare.clean.domain.OilWearModel.estimate(
            180869.0, 163000.0, 30000.0, 70.0, 27.0, 30.0, spanDays = 15.0)!!
        org.junit.Assert.assertTrue(long.remainingDays!! <= recent.remainingDays!!) // âncora 20/12 manda
        org.junit.Assert.assertTrue(long.remainingDays!! <= 400.0)
    }
    @org.junit.Test fun diffPressureNeedsFlow() {
        val P = pt.sharancare.clean.domain.Plausibility
        org.junit.Assert.assertEquals(1.7, P.diffPressureKpa(1.7, 7.72)!!, 0.001) // ralenti Relay
        org.junit.Assert.assertNull(P.diffPressureKpa(6.4, 7.72)) // kPa alto sem caudal
        org.junit.Assert.assertEquals(6.4, P.diffPressureKpa(6.4, 60.0)!!, 0.001)
        org.junit.Assert.assertNull(P.diffPressureKpa(40.0, 60.0))
    }
    @org.junit.Test fun clusterPromotesOnlyCoherent() {
        val raw = mapOf(0x2206 to listOf(0x08, 0xFC), // 2300
            0x2299 to listOf(0x00, 0x81), // 129
            0xF45C to listOf(90)) // 50C
        val t0 = pt.sharancare.clean.domain.ClusterProbe.REFERENCE_AT_MS
        val first = pt.sharancare.clean.domain.ClusterProbe.decodeWithProfile(raw, t0)
        org.junit.Assert.assertNull(first.data.oilServiceKm.value) // 1ª obs. não promove
        val cd = pt.sharancare.clean.domain.ClusterProbe.decodeWithProfile(
            raw, t0 + 61_000, profileIn = first.profile).data
        org.junit.Assert.assertEquals(2300.0, cd.oilServiceKm.value!!, 0.1)
        org.junit.Assert.assertEquals(129.0, cd.oilServiceDays.value!!, 0.1)
        org.junit.Assert.assertEquals(50.0, cd.oilTempC.value!!, 0.1)
        val none = pt.sharancare.clean.domain.ClusterProbe.decode(
            mapOf(0x2206 to listOf(0x01, 0x02)), t0)
        org.junit.Assert.assertNull(none.oilServiceKm.value)
    }
    @org.junit.Test fun esiCountersPromoteOnlyIfClose() {
        fun u16(v: Int) = listOf(v shr 8 and 0xFF, v and 0xFF)
        // 2243=179 (17.900km), 224A=10, 224B=15 -> 30000-17900-1000-1500=9600 nao fecha
        val raw = mapOf(0x2243 to u16(179), 0x2244 to u16(601),
            0x224A to u16(10), 0x224B to u16(15), 0x22A0 to u16(300), 0x22A1 to u16(730))
        val t0 = pt.sharancare.clean.domain.ClusterProbe.REFERENCE_AT_MS
        val first = pt.sharancare.clean.domain.ClusterProbe.decodeWithProfile(raw, t0)
        val cd = pt.sharancare.clean.domain.ClusterProbe.decodeWithProfile(
            raw, t0 + 61_000, profileIn = first.profile).data
        org.junit.Assert.assertEquals(17900.0, cd.esiKmSince.value!!, 0.1)
        org.junit.Assert.assertEquals(601.0, cd.esiDaysSince.value!!, 0.1)
        org.junit.Assert.assertEquals(129.0, cd.oilServiceDays.value!!, 0.1) // 730-601 fecha
        org.junit.Assert.assertNull(cd.oilServiceKm.value) // 9600 != 2300: nao promove
        // Se equivalentes fecharem: 30000-17900-4900-4900=2300 promove
        val raw2 = raw + mapOf(0x224A to u16(49), 0x224B to u16(49))
        val f2 = pt.sharancare.clean.domain.ClusterProbe.decodeWithProfile(raw2, t0)
        val cd2 = pt.sharancare.clean.domain.ClusterProbe.decodeWithProfile(
            raw2, t0 + 61_000, profileIn = f2.profile).data
        org.junit.Assert.assertEquals(2300.0, cd2.oilServiceKm.value!!, 0.1)
    }

    @org.junit.Test fun lastSessionRoundTripLabelledNotLive() {
        val now = 1797430000000L
        val live = pt.sharancare.clean.obd.ObdState(
            conn = pt.sharancare.clean.obd.ConnState.LIGADO,
            rpm = Reading(835.0, Source.ECU, Confidence.ALTA, now),
            coolantC = Reading(46.0, Source.ECU, Confidence.ALTA, now),
            dpf = DpfState(sootGrams = Reading(12.47, Source.ECU_UDS, Confidence.ALTA, now),
                kmSinceRegen = Reading(198.0, Source.ECU_UDS, Confidence.ALTA, now),
                adblueLitres = Reading(11.97, Source.ECU_UDS, Confidence.ALTA, now),
                adblueLevelPct = Reading(70.4, Source.ECU_UDS, Confidence.ALTA, now),
                fuelLevelPct = Reading(13.0, Source.ECU_UDS, Confidence.BAIXA, now),
                regenActiveConfirmed = true),
            cluster = ClusterData(oilServiceKm = Reading(2300.0, Source.ECU_UDS, Confidence.ALTA, now),
                oilServiceDays = Reading(129.0, Source.ECU_UDS, Confidence.ALTA, now)),
            sensorValues = mapOf("marcha" to Reading(3.0, Source.ECU_UDS, Confidence.ALTA, now)),
            tripDistanceKm = 12.3, tripLitres = 1.05)
        val enc = pt.sharancare.clean.obd.LastSessionCodec.encode(live, now)
        val restored = pt.sharancare.clean.obd.LastSessionCodec.decode(enc,
            pt.sharancare.clean.obd.ObdState())!!
        org.junit.Assert.assertTrue(restored.showingLastSession)
        org.junit.Assert.assertEquals(now, restored.lastSessionAtMs)
        org.junit.Assert.assertEquals(pt.sharancare.clean.obd.ConnState.DESLIGADO, restored.conn)
        org.junit.Assert.assertFalse(restored.dpf.regenActiveConfirmed)
        org.junit.Assert.assertEquals(12.47, restored.dpf.sootGrams.value!!, 0.01)
        org.junit.Assert.assertEquals(11.97, restored.dpf.adblueLitres.value!!, 0.01)
        org.junit.Assert.assertEquals(2300.0, restored.cluster.oilServiceKm.value!!, 0.1)
        org.junit.Assert.assertEquals(3.0, restored.sensorValues["marcha"]!!.value!!, 0.01)
        org.junit.Assert.assertNull(pt.sharancare.clean.obd.LastSessionCodec.decode("",
            pt.sharancare.clean.obd.ObdState()))
    }

    @org.junit.Test fun sensorSeriesCsvJsonPrune() {
        val now = 1797430000000L
        val lines = listOf(
            SensorSeries.line(now - 20L*86400000, mapOf("rpm" to 800.0)),
            SensorSeries.line(now, mapOf("rpm" to 835.0, "soot_g" to 12.47, "marcha" to 3.0)))
        val kept = SensorSeries.prune(lines, now)
        org.junit.Assert.assertEquals(1, kept.size)
        val csv = SensorSeries.toCsv(kept)
        org.junit.Assert.assertTrue(csv.contains("timestamp_ms;iso;rpm"))
        org.junit.Assert.assertTrue(csv.contains("835.0"))
        org.junit.Assert.assertTrue(csv.contains("marcha"))
        val json = SensorSeries.toJson(kept)
        org.junit.Assert.assertTrue(json.contains("\"soot_g\":12.47"))
        org.junit.Assert.assertEquals("exhaust_c", SensorSeries.keyFor("escape"))
    }
}

class ServiceAnchor0811Test {
    @org.junit.Test fun reproducesCluster20261220() {
        val e = pt.sharancare.clean.domain.OilWearModel.estimate(
            181029.0, 163000.0, 30000.0, 70.0, 27.0, 59.0,
            spanDays = 3.0, nowMs = 1797783720000L)!!
        org.junit.Assert.assertEquals(2200.0, e.remainingKm, 0.001)
        org.junit.Assert.assertEquals(125.0, e.remainingDays!!, 0.001)
        // +100 km e +10 dias: decaimento km+dias
        val later = pt.sharancare.clean.domain.OilWearModel.estimate(
            181129.0, 163000.0, 30000.0, null, null, null,
            nowMs = 1797783720000L + 10L*86400000L)!!
        org.junit.Assert.assertEquals(2100.0, later.remainingKm, 0.001)
        org.junit.Assert.assertEquals(115.0, later.remainingDays!!, 0.001)
        // Regressão K706: nunca 4966/283 com âncora nova
        org.junit.Assert.assertTrue(e.remainingKm < 3000 && e.remainingDays!! < 150)
    }
}

class TopAverageFallback0811Test {
    @org.junit.Test fun newDeviceImportedCopyShowsMergedAverage() {
        val now = 1797783720000L
        // K706 sem viagens locais, cópia fundida 8,7: não mostra —
        org.junit.Assert.assertEquals(8.7,
            pt.sharancare.clean.domain.Consumption.topAverageWithFallback(
                emptyList(), now, 8.7, null)!!, 0.001)
        org.junit.Assert.assertNull(
            pt.sharancare.clean.domain.Consumption.topAverageWithFallback(
                emptyList(), now, null, null))
    }
}

class GlobalAverage304Test {
    @org.junit.Test fun topIsGlobalAllRecordsNot30d() {
        // Agregados+detalhe fundidos mandam, mesmo sem viagens recentes.
        org.junit.Assert.assertEquals(8.7,
            pt.sharancare.clean.domain.Consumption.globalTopAverage(
                emptyList(), 8.7)!!, 0.001)
        org.junit.Assert.assertNull(
            pt.sharancare.clean.domain.Consumption.globalTopAverage(
                emptyList(), null))
    }
}
