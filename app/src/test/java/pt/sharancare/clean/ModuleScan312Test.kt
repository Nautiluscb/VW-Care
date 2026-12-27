package pt.sharancare.clean

import pt.sharancare.clean.domain.*

import org.junit.Assert.*
import org.junit.Test

class ModuleScan312Test {
    private class Fake(val script: Map<String, ArrayDeque<String>>) : ModuleScanTransport {
        val sent = mutableListOf<String>()
        override fun command(cmd: String, timeoutMs: Long): String {
            sent += cmd
            return script[cmd]?.removeFirstOrNull() ?: "OK"
        }
    }
    private fun fake(vararg p: Pair<String, List<String>>) =
        Fake(p.associate { it.first to ArrayDeque(it.second) })

    @Test fun allowlistBlocksClearAndWrites() {
        assertFalse(ModuleScanAllowlist.allowed("14FFFFFF")); assertFalse(ModuleScanAllowlist.allowed("2EF18700"))
        assertFalse(ModuleScanAllowlist.allowed("3101")); assertFalse(ModuleScanAllowlist.allowed("2701"))
        assertFalse(ModuleScanAllowlist.allowed("22F190")); assertFalse(ModuleScanAllowlist.allowed("ATH1"))
        assertFalse(ModuleScanAllowlist.allowed("1902FF\r14FFFFFF"))
        assertTrue(ModuleScanAllowlist.allowed("1902FF")); assertTrue(ModuleScanAllowlist.allowed("ATSH714"))
        assertTrue(ModuleScanAllowlist.allowed("ATCRA77E")); assertTrue(ModuleScanAllowlist.allowed("ATST96"))
    }

    /** Regressão 27/12 13:49/13:50: conjuntos diferentes, sessão não
     *  confirmada, DTC ilegível. Eco/resíduo NÃO pode contar presença. */
    @Test fun echoAndResidualDoNotProvePresence() {
        assertFalse(ModuleScanElm.answeredService("3E00", "3E00"))          // eco
        assertFalse(ModuleScanElm.answeredService("3E00", "3E00\rNO DATA"))
        assertFalse(ModuleScanElm.answeredService("3E00", "5003001E01E0"))  // resíduo 1003
        assertFalse(ModuleScanElm.answeredService("1003", "7E00"))          // resíduo 3E00
        assertFalse(ModuleScanElm.answeredService("3E00", "NO DATA"))
        assertFalse(ModuleScanElm.answeredService("3E00", "CAN ERROR"))
        assertTrue(ModuleScanElm.answeredService("3E00", "7E00"))
        assertTrue(ModuleScanElm.answeredService("3E00", "7F3E12"))
        assertTrue(ModuleScanElm.answeredService("1003", "5003001E01E0"))
    }

    @Test fun absentModuleWithEchoOnly() {
        val elm = fake("3E00" to listOf("3E00", "3E00"), "1003" to listOf("1003"))
        val r = ModuleScanner(elm).scanModule(MODULE_SCAN_MODULES.first { it.vag == "03" })
        assertFalse(r.present); assertTrue(r.dtcs.isEmpty())
        assertTrue("1902FF" !in elm.sent)
    }

    /** P203B00 arquivado/inativo: máscara FF primeiro apanha-o. */
    @Test fun p203bArchivedViaMaskFF() {
        val elm = fake(
            "3E00" to listOf("7E00", "7E00"),
            "1003" to listOf("5003001E01E0"),
            "1901FF" to listOf("5901FF000001"),
            "1902FF" to listOf("5902FF203B0060"),
            "1001" to listOf("5001"),
        )
        val r = ModuleScanner(elm).scanModule(MODULE_SCAN_MODULES.first { it.vag == "01" })
        assertTrue(r.present); assertEquals(1, r.dtcCount)
        assertEquals("P203B-00", r.dtcs.single().display)
        assertTrue(r.dtcs.single().statusText().contains("arquivado"))
        assertTrue(elm.sent.indexOf("1902FF") < elm.sent.indexOf("1001"))
        assertTrue("190209" !in elm.sent)
        // Sem flow-control manual desnecessário (sequência Rafael simples).
        assertTrue(elm.sent.none { it.startsWith("ATFCSH") })
        assertTrue(elm.sent.none { it.startsWith("14") || it.startsWith("2E") })
    }

    @Test fun dtcDecodeAndMultiFrame() {
        assertEquals("P0133-00", ModuleScanDtcDecoder.list("1902FF", "5902FF0133002F")!!.single().display)
        val mf = ModuleScanDtcDecoder.list("1902FF", "014\r0:5902FF0133002F\r1:40031108")!!
        assertEquals(listOf("P0133-00", "C0003-11"), mf.map { it.display })
        assertEquals(1, ModuleScanDtcDecoder.count("1901FF", "7F1978\r5901FF000001"))
        assertNull(ModuleScanDtcDecoder.list("1902FF", "NO DATA"))
    }

    @Test fun identityAsciiAndHex() {
        val ascii = "62F187" + "04L906016HD".map { "%02X".format(it.code) }.joinToString("")
        assertEquals("04L906016HD", ModuleScanIdentity.parse("22F187", ascii, 0xF187))
        assertEquals("hex:0102FF", ModuleScanIdentity.parse("22F189", "62F1890102FF", 0xF189))
        assertNull(ModuleScanIdentity.parse("22F19E", "7F2231", 0xF19E))
    }

    @Test fun scanAllMotorControlAndRawLogInReport() {
        val elm = fake(
            "3E00" to List(60) { "NO DATA" },
            "1003" to List(60) { "NO DATA" },
        )
        val report = ModuleScanner(elm).scanAll()
        assertEquals(19, report.modules.size)
        assertFalse(report.motorControlOk)
        assertTrue(report.modules.none { it.present })
        val text = report.toText()
        assertTrue(text.contains("RAW LOG COMPLETO"))
        assertTrue(text.contains("ATSH7E0 ->"))
        assertTrue(text.contains("Controlo motor 01: SEM resposta"))
    }

    @Test fun tableMatchesRafael() {
        assertEquals(19, MODULE_SCAN_MODULES.size)
        val m = MODULE_SCAN_MODULES.associateBy { it.vag }
        assertEquals("7E0", m["01"]!!.txHex); assertEquals("714", m["17"]!!.txHex)
        assertEquals("77E", m["17"]!!.rxHex); assertEquals("710", m["19"]!!.txHex)
        assertEquals("75A", m["0D"]!!.txHex); assertEquals("7C8", m["6D"]!!.rxHex)
    }
}
