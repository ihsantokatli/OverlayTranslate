package com.ihsantokatli.overlaytranslate.translation

import com.google.mlkit.nl.translate.TranslateLanguage

/**
 * Uygulamada seçilebilen diller.
 *
 * Kiril alfabesi kullanan diller listede yoktur: ML Kit OCR Kiril alfabesini
 * desteklemediği için kaynak dil olarak kullanılamıyordu. Ürün kararıyla
 * hem kaynak hem hedef dil listesinden ve dil paketi yönetiminden kaldırıldı.
 */
data class TranslationLanguage(
    val label: String,
    val code: String,
    /** İngilizce ML Kit içinde gömülüdür; indirilemez ve silinemez. */
    val isBuiltIn: Boolean = false
)

object TranslationLanguages {

    /** Arayüzde gösterilecek desteklenen diller. */
    val ALL: List<TranslationLanguage> = listOf(
        TranslationLanguage("İngilizce", TranslateLanguage.ENGLISH, isBuiltIn = true),
        TranslationLanguage("Türkçe", TranslateLanguage.TURKISH),
        TranslationLanguage("Korece", TranslateLanguage.KOREAN),
        TranslationLanguage("Japonca", TranslateLanguage.JAPANESE),
        TranslationLanguage("İspanyolca", TranslateLanguage.SPANISH)
    )

    val labels: List<String> = ALL.map { it.label }

    /** Türkçe etiketi ML Kit dil koduna çevirir. Bilinmeyen etiket İngilizce'ye düşer. */
    fun codeOf(label: String): String =
        ALL.firstOrNull { it.label == label }?.code ?: TranslateLanguage.ENGLISH

    fun labelOf(code: String): String? =
        ALL.firstOrNull { it.code == code }?.label

    fun isBuiltIn(code: String): Boolean =
        ALL.firstOrNull { it.code == code }?.isBuiltIn == true
}
