package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.domain.TripLayout

/** 3.0.9: proporções Viagem tablet/K706 vs imagem opção B e foto real. */
class TripLayout309Test {
    @Test fun kpisMuitoMaisBaixosQue308() {
        assertEquals(72f, TripLayout.KPI_HEIGHT_DP, 0.01f) // era 122dp
        assertTrue(TripLayout.KPI_HEIGHT_DP < 122f * 0.65f)
        assertEquals(64f, TripLayout.kpiHeightDp(424f), 0.01f)
        assertEquals(72f, TripLayout.kpiHeightDp(544f), 0.01f)
    }

    @Test fun graficoProporcaoImagemOpcaoB() {
        // Ecrã 720dp: menu Viagem ≈544dp (topo 64 + barra 60 + margens).
        val chart = TripLayout.chartHeightDp(544f)
        val bottom = TripLayout.bottomHeightDp(544f)
        // Imagem: gráfico 29,8% e inferior 28,0% da altura total.
        assertEquals(0.298f, chart / 720f, 0.02f)
        assertEquals(0.280f, bottom / 720f, 0.03f)
        assertTrue(chart > bottom)
        // Plotagem legível: bem acima dos ~45dp da foto 3.0.8.
        assertTrue(TripLayout.plotHeightDp(chart, compact = false) >= 120f)
    }

    @Test fun ecraBaixoCompactoSemEsmagar() {
        // Ecrã 600dp: menu ≈424dp, tier compacto.
        val chart = TripLayout.chartHeightDp(424f)
        val bottom = TripLayout.bottomHeightDp(424f)
        assertTrue(TripLayout.plotHeightDp(chart, compact = true) >= 70f)
        assertTrue(bottom >= 125f) // 4 viagens + botão no título cabem
        assertTrue(424f < TripLayout.COMPACT_BELOW_DP)
        assertTrue(364f < TripLayout.SCROLL_BELOW_DP) // rola, não esmaga
    }

    @Test fun somaDasBandasFecha() {
        for (h in listOf(424f, 544f, 700f)) {
            val sum = TripLayout.SELECTOR_ROW_DP + TripLayout.kpiHeightDp(h) +
                3 * TripLayout.GAP_DP + TripLayout.chartHeightDp(h) +
                TripLayout.bottomHeightDp(h)
            assertEquals(h, sum, 0.5f)
        }
    }
}
