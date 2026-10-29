package com.ihsantokatli.overlaytranslate.model

/**
 * Çeviri geçmişinde gösterilecek tek bir kayıt.
 * Servis tarafından üretilir, UI tarafından okunur (StateFlow ile).
 *
 * @param sourceText Orijinal (kaynak) metin
 * @param translatedText Çevrilmiş metin
 * @param date Kaydın oluşturulma zamanı (görüntüleme için biçimlenmiş metin)
 */
data class TranslationHistoryItem(
    val sourceText: String,
    val translatedText: String,
    val date: String
)
