package com.ihsantokatli.overlaytranslate.model

import android.graphics.Rect

/**
 * Çevirisi yapılmış metin ve ekrandaki konumunu temsil eden veri modeli.
 *
 * @property original OCR modülünden gelen orijinal (kaynak) metin.
 * @property translated Çevirisi yapılmış hedef metin.
 * @property rect Metnin ekrandaki koordinatları / sınırlayıcı kutusu (Rect).
 */
data class TranslatedEntity(
    val original: String,
    val translated: String,
    val rect: Rect? = null
) {
    /**
     * Kod tabanında (OCR, Overlay veya geçmiş modüllerinde) yer alan
     * alternatif alan isimleriyle tam uyumluluk sağlayan yardımcı özellikler.
     */
    val originalText: String get() = original
    val translatedText: String get() = translated
    val boundingBox: Rect? get() = rect

    /**
     * Alternatif parametre isimleriyle oluşturulabilmesi için ikincil yapıcı (constructor).
     */
    constructor(
        originalText: String,
        translatedText: String,
        boundingBox: Rect? = null
    ) : this(
        original = originalText,
        translated = translatedText,
        rect = boundingBox
    )
}

/**
 * Mevcut TextEntity nesnesini TranslatedEntity nesnesine dönüştüren yardımcı uzantı fonksiyonu.
 */
fun TextEntity.toTranslatedEntity(translated: String): TranslatedEntity =
    TranslatedEntity(
        original = this.originalText,
        translated = translated,
        rect = this.boundingBox
    )

/**
 * TranslatedEntity nesnesini TextEntity modeline dönüştüren yardımcı uzantı fonksiyonu.
 */
fun TranslatedEntity.toTextEntity(): TextEntity =
    TextEntity(
        originalText = this.original,
        translatedText = this.translated,
        boundingBox = this.rect
    )
