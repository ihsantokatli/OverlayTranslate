package com.ihsantokatli.overlaytranslate.overlay

import android.graphics.Color
import kotlin.math.roundToInt

/**
 * Overlay çizim ayarlarını (yazı ölçeği, arka plan rengi, saydamlık vb.) tutan model.
 * Dışarıdan ayar verilmediğinde varsayılan değerler mevcut görünümü birebir korur.
 *
 * @param fontScale Yazı boyutu ölçeği (varsayılan: 1.0f).
 * @param textScale [fontScale] için alternatif/eşanlamlı parametre.
 * @param backgroundColor Arka plan rengi (varsayılan: #1E1E2E).
 * @param backgroundAlpha Arka plan saydamlığı (0.0f - 1.0f arası, varsayılan: 0.9f -> #E6).
 * @param opacity [backgroundAlpha] için alternatif/eşanlamlı parametre.
 * @param textColor Çeviri metni rengi (varsayılan: Color.WHITE).
 */
data class OverlayStyle(
    val fontScale: Float = 1.0f,
    val textScale: Float = fontScale,
    val backgroundColor: Int = DEFAULT_BACKGROUND_COLOR,
    val backgroundAlpha: Float = DEFAULT_BACKGROUND_ALPHA,
    val opacity: Float = backgroundAlpha,
    val textColor: Int = DEFAULT_TEXT_COLOR
) {
    /** Etkin yazı ölçeği. */
    val effectiveTextScale: Float
        get() = if (textScale != 1.0f) textScale else fontScale

    /** Etkin saydamlık (0.0f - 1.0f arası). */
    val effectiveAlpha: Float
        get() = if (opacity != DEFAULT_BACKGROUND_ALPHA) opacity else backgroundAlpha

    /**
     * Arka plan rengi ile saydamlığı birleştirerek ARGB piksel rengini üretir.
     * Varsayılan değerlerle "#E61E1E2E" rengini verir.
     */
    fun getEffectiveBackgroundColor(): Int {
        val alphaInt = (effectiveAlpha.coerceIn(0f, 1f) * 255).roundToInt()
        return Color.argb(
            alphaInt,
            Color.red(backgroundColor),
            Color.green(backgroundColor),
            Color.blue(backgroundColor)
        )
    }

    companion object {
        val DEFAULT_BACKGROUND_COLOR: Int = Color.parseColor("#1E1E2E")
        const val DEFAULT_BACKGROUND_ALPHA: Float = 0.9f // #E6 (230/255 ≈ 0.902f)
        const val DEFAULT_TEXT_COLOR: Int = Color.WHITE

        val DEFAULT = OverlayStyle()
    }
}
