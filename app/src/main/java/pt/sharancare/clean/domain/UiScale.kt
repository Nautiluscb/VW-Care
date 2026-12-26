package pt.sharancare.clean.domain

import kotlin.math.max
import kotlin.math.min

/**
 * Escala dinâmica automática (3.0.11, pedido Rafael 26/12): um único
 * sistema por largura/altura/fontScale do sistema. O fator [factor]
 * multiplica a densidade Compose (dp: cartões, mostradores, gráficos,
 * ícones, espaçamentos) e [textFactor] ajusta o sp por cima, com
 * limites mínimo/máximo para nunca truncar/esmagar nem explodir.
 * O espaço de desenho fica normalizado: telemóvel ~400x800 dp,
 * tablet/K706 ~1100x700 dp. Layout largo (opção B) continua a ser
 * escolhido pela largura REAL (>720 dp), não pela normalizada.
 */
object UiScale {
    enum class ScreenClass { TELEMOVEL, TABLET, K706 }

    data class Scale(
        val screenClass: ScreenClass,
        val factor: Float,      // dp (cartões/mostradores/ícones/gráficos)
        val textFactor: Float,  // sp total pretendido (antes fontScale user)
        val wide: Boolean,
        val widthDp: Float,
        val heightDp: Float,
    ) {
        /** fontScale a fornecer ao Compose: sp = density*factor*fontScale
         *  tem de dar textFactor (x fontScale sistema x ajuste Rafael). */
        fun composeFontScale(systemFontScale: Float, userFontScale: Float): Float =
            (systemFontScale * userFontScale * textFactor / factor)
                .coerceIn(0.7f, 2.2f)
        val label: String get() = when (screenClass) {
            ScreenClass.TELEMOVEL -> "Telemóvel"
            ScreenClass.TABLET -> "Tablet"
            ScreenClass.K706 -> "K706"
        }
    }

    const val WIDE_MIN_DP = 720f
    const val FACTOR_MIN = 0.82f
    const val FACTOR_MAX = 1.18f
    const val TEXT_MIN = 0.88f
    const val TEXT_MAX = 1.12f

    fun compute(widthDp: Float, heightDp: Float,
                systemFontScale: Float = 1f): Scale {
        val w = max(widthDp, 1f); val h = max(heightDp, 1f)
        val wide = w > WIDE_MIN_DP
        val cls = when {
            !wide -> ScreenClass.TELEMOVEL
            // Autorrádio: largo e baixo (ex. 1024x600, 1280x720 dp).
            h <= 760f && w / h >= 1.45f -> ScreenClass.K706
            else -> ScreenClass.TABLET
        }
        val refW = if (wide) 1100f else 400f
        val refH = if (wide) 700f else 800f
        val wRatio = w / refW; val hRatio = h / refH
        // Largura manda (cartões em linha), altura trava (K706 baixo
        // encolhe para caber sem esmagar; portrait alto não explode).
        var f = 0.65f * wRatio + 0.35f * hRatio
        f = min(f, wRatio * 1.20f)
        f = min(f, hRatio * 1.25f)
        f = f.coerceIn(FACTOR_MIN, FACTOR_MAX)
        // Texto segue o fator mas com limites mais apertados; fontScale
        // do sistema grande reduz o extra para não truncar títulos.
        var t = f.coerceIn(TEXT_MIN, TEXT_MAX)
        if (systemFontScale > 1.15f)
            t = max(TEXT_MIN, t / (systemFontScale / 1.15f))
        return Scale(cls, f, t, wide, w, h)
    }
}
