package pt.sharancare.clean.domain

/**
 * Proporções do menu Viagem tablet/K706 (3.0.9), medidas na imagem
 * opção B aprovada (2048x1152): topo 8,8%, título 7,9%, KPIs 15,3%,
 * gráfico Eco 29,8%, linha inferior 28,0%, barra 6,8% da altura.
 * Os KPIs da imagem têm linha «vs. ontem» que não temos (sem inventar
 * dados): cartão mais baixo que os 15,3% e o ganho vai para o gráfico,
 * como Rafael pediu na foto real do K706 (26/12). Gráfico e linha
 * inferior mantêm a razão da imagem (29,8 : 28,0 ≈ 1,06; usamos 1,12
 * para o gráfico respirar mais, sem esmagar as últimas viagens).
 */
object TripLayout {
    const val KPI_HEIGHT_DP = 72f          // era 122 dp na 3.0.8
    const val KPI_HEIGHT_COMPACT_DP = 64f  // ecrã largo mas baixo
    const val SELECTOR_ROW_DP = 34f       // 3.0.10: sem título; só Hoje/7/30
    const val GAP_DP = 10f
    const val CHART_WEIGHT = 1.12f
    const val BOTTOM_WEIGHT = 1.0f
    /** Abaixo disto o largo passa a rolável com alturas fixas legíveis. */
    const val SCROLL_BELOW_DP = 400f
    const val COMPACT_BELOW_DP = 470f

    fun kpiHeightDp(tripHeightDp: Float): Float =
        if (tripHeightDp < COMPACT_BELOW_DP) KPI_HEIGHT_COMPACT_DP else KPI_HEIGHT_DP

    /** Altura restante p/ gráfico+inferior depois de seletor/KPIs/gaps. */
    fun flexibleDp(tripHeightDp: Float): Float =
        (tripHeightDp - SELECTOR_ROW_DP - kpiHeightDp(tripHeightDp) - 3 * GAP_DP)
            .coerceAtLeast(0f)

    fun chartHeightDp(tripHeightDp: Float): Float =
        flexibleDp(tripHeightDp) * CHART_WEIGHT / (CHART_WEIGHT + BOTTOM_WEIGHT)

    fun bottomHeightDp(tripHeightDp: Float): Float =
        flexibleDp(tripHeightDp) * BOTTOM_WEIGHT / (CHART_WEIGHT + BOTTOM_WEIGHT)

    /** Área de plotagem: cartão menos padding/cabeçalho de uma linha/datas. */
    fun plotHeightDp(chartHeightDp: Float, compact: Boolean): Float =
        chartHeightDp - if (compact) 78f else 82f
}
