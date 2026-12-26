package pt.sharancare.clean
import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.DtcCatalog
class Dtc0812Test {
 @Test fun subsetRelevante() { assertTrue(DtcCatalog.size()>=60)
  assertTrue(DtcCatalog.describe("P2002").contains("DPF"))
  assertTrue(DtcCatalog.describe("P20EE").contains("SCR"))
  assertTrue(DtcCatalog.describe("P9999").contains("sem descrição")) }
}
