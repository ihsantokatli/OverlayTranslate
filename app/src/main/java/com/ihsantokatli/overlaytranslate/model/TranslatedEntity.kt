package com.ihsantokatli.overlaytranslate.model

import android.graphics.Rect

/**
 * Çeviri modülünden (Bilal) Overlay modülüne (Yağmur) akan çevrilmiş metin ve koordinat varlığı.
 *
 * @param originalText Algılanan orijinal metin
 * @param translatedText Çevrilmiş hedef metin
 * @param boundingBox Ekrandaki koordinat kutusu (Rect)
 */
data class TranslatedEntity(
    val originalText: String = "",
    val translatedText: String = "",
    val boundingBox: Rect? = null
) {
    /**
     * Alternatif parametre adlarıyla kullanım için ikincil yapıcı (constructor).
     */
    constructor(text: String, rect: Rect?) : this(
        originalText = text,
        translatedText = text,
        boundingBox = rect
    )

    // Bilal'in olası "text" veya "rect" getter kullanımları için esneklik:
    val text: String
        get() = translatedText.ifBlank { originalText }

    val rect: Rect?
        get() = boundingBox
}

/**
 * TextEntity -> TranslatedEntity dönüşüm uzantısı.
 */
fun TextEntity.toTranslatedEntity(): TranslatedEntity =
    TranslatedEntity(
        originalText = this.originalText,
        translatedText = this.translatedText.orEmpty(),
        boundingBox = this.boundingBox
    )

/**
 * TranslatedEntity -> TextEntity dönüşüm uzantısı.
 */
fun TranslatedEntity.toTextEntity(): TextEntity =
    TextEntity(
        originalText = this.originalText,
        translatedText = this.translatedText,
        boundingBox = this.boundingBox
    )

