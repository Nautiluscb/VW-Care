package pt.sharancare.clean
import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.*
/** Relatório Car Scanner Amarok EA288 17/12 21:08, só visíveis. */
class CarScanner084Test {
    @Test fun egtFourSensors() {
        // 221.8/225.2/251.9/215.4 -> raw=(t+40)*10
        val v = ElmParser.mode01SensorValues("41780F0A3A0A5C0B6709FA")
        assertEquals(221.8, v["escape1"]!!, 0.001)
        assertEquals(225.2, v["escape2"]!!, 0.001)
        assertEquals(251.9, v["escape3"]!!, 0.001)
        assertEquals(215.4, v["escape4"]!!, 0.001)
    }
    @Test fun cacNoxEgr() {
        val cac = ElmParser.mode01SensorValues("41770372540000")
        assertEquals(74.0, cac["cac1"]!!, 0.001)
        assertEquals(44.0, cac["cac2"]!!, 0.001)
        // NOx 4 ppm -> raw direto 4 (OBDb J1979)
        val nox = ElmParser.mode01SensorValues("4183010004000000000000")
        assertEquals(4.0, nox["nox1"]!!, 0.001)
        val egr = ElmParser.mode01SensorValues("416907000080000000")
        assertEquals(0.0, egr["egr_real"]!!, 0.001)
        assertEquals(0.0, egr["egr_erro"]!!, 0.001)
    }
    @Test fun reagentPid85() {
        // consumo/pedido raw 8/200=0.04 L/h; nível 169*100/255=66.27%
        val v = ElmParser.mode01SensorValues("41850700080008A900000000")
        assertEquals(0.04, v["adblue_consumo"]!!, 0.001)
        assertEquals(0.04, v["adblue_pedido"]!!, 0.001)
        assertEquals(66.27, v["adblue_nivel"]!!, 0.01)
        assertEquals(66.27, ElmParser.mode01Values("41850700080008A900000000")[0x85]!!, 0.01)
    }
    @Test fun permanentDtcsReadOnly() {
        assertTrue(isReadOnlyCommand("0A"))
        assertFalse(isReadOnlyCommand("04"))
        assertEquals(listOf("P0401"), ElmParser.dtcs("4A010401", 0x0A))
        assertNotNull(SensorCatalog.byId("escape3"))
        assertTrue(SensorCatalog.sanitize(listOf("nox1")).contains("nox1"))
    }
}
