package com.ihsantokatli.overlaytranslate.ocr

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.OnFailureListener
import com.google.android.gms.tasks.OnSuccessListener
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.ihsantokatli.overlaytranslate.model.TextEntity

/** Kaynak metnin alfabesine göre kullanılacak OCR recognizer script'i. */
enum class OcrScript {
    /** Latin alfabesi (İngilizce, Türkçe, İspanyolca, ...) */
    LATIN,
    /** Kore alfabesi (Hangul) */
    KOREAN,
    /** Japonca (Kanji, Hiragana, Katakana) */
    JAPANESE
}

/** ML Kit ile Bitmap veya InputImage üzerindeki metinleri ve koordinatlarını tanır. */
class OcrManager : AutoCloseable {

    companion object {
        private val WHITESPACE = Regex("\\s+")
    }

    // Kaynak dile göre doğru recognizer'ı seçen fabrika.
    // Daha sonra script değişirse eski recognizer close edilip yenisini açılır.
    // Not: Latin'in DEFAULT_OPTIONS sabiti var; Kore/Japonca seçenekleri için
    // sadece Builder olduğu için builder üzerinden oluşturuluyor.
    private fun createRecognizer(script: OcrScript): TextRecognizer =
        when (script) {
            OcrScript.LATIN ->
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            OcrScript.KOREAN ->
                TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            OcrScript.JAPANESE ->
                TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        }

    private var script: OcrScript = OcrScript.LATIN
    private var recognizer: TextRecognizer = createRecognizer(script)

    /**
     * Kaynak metnin alfabesine göre doğru recognizer'ı seçer.
     * Script değiştiyse eski recognizer'ı kapatıp yenisini açar.
     */
    fun setScript(newScript: OcrScript) {
        if (newScript == script) return
        recognizer.close()
        script = newScript
        recognizer = createRecognizer(newScript)
    }

    /** Verilen ML Kit dil kodundan uygun script'i seçip recognizer'ı günceller. */
    fun setLanguage(languageCode: String) {
        setScript(scriptForLanguage(languageCode))
    }

    /** Dil kodunu OCR script'ine çevirir. Desteklenmeyenler (örn. Kiril/Rusça) Latin'e düşer. */
    private fun scriptForLanguage(languageCode: String): OcrScript = when (languageCode) {
        "ko" -> OcrScript.KOREAN // TranslateLanguage.KOREAN
        "ja" -> OcrScript.JAPANESE // TranslateLanguage.JAPANESE
        else -> OcrScript.LATIN
    }

    /** Bitmap'i verilen dönme açısıyla InputImage'a çevirip OCR'ı asenkron başlatır. */
    fun recognize(
        bitmap: Bitmap,
        rotation: Int = 0,
        onSuccess: (List<TextEntity>) -> Unit,
        onFailure: (Exception) -> Unit
    ) {
        recognize(InputImage.fromBitmap(bitmap, rotation), onSuccess, onFailure)
    }

    /** Hazır InputImage üzerinde OCR'ı asenkron başlatır. */
    fun recognize(
        inputImage: InputImage,
        onSuccess: (List<TextEntity>) -> Unit,
        onFailure: (Exception) -> Unit
    ) {
        recognizer.process(inputImage)
            .addOnSuccessListener(OnSuccessListener { result ->
                onSuccess(result.toTextEntities())
            })
            .addOnFailureListener(OnFailureListener { exception ->
                onFailure(exception)
            })
    }

    /**
     * Blok yerine satır düzeyinde çalışır: ML Kit sarılmış bir cümleyi bazen
     * alt alta birden çok satır/blok olarak döndürür (2-3-2-1 gibi). Ardışık
     * satırlar [OcrLineMerger] ile birleştirilip tek çeviri kutusu üretilir.
     */
    private fun Text.toTextEntities(): List<TextEntity> {
        val lines = textBlocks.flatMap { block ->
            val blockLines = block.lines.mapNotNull { toOcrLine(it.text, it.boundingBox) }
            // Bazı scriptlerde satır listesi boş dönebilir; blok kullanılır.
            if (blockLines.isNotEmpty()) blockLines else listOfNotNull(
                toOcrLine(block.text, block.boundingBox)
            )
        }

        return OcrLineMerger.merge(lines)
            .sortedWith(compareBy<OcrLine> { it.top }.thenBy { it.left })
            .map { line ->
                TextEntity(
                    originalText = line.text,
                    boundingBox = Rect(line.left, line.top, line.right, line.bottom)
                )
            }
    }

    /** Anlamlı metin ve geçerli kutu içeren satırı birleştirilebilir parçaya çevirir. */
    private fun toOcrLine(text: String, box: Rect?): OcrLine? {
        val normalized = text.replace(WHITESPACE, " ").trim()
        if (normalized.isEmpty() || !normalized.any { it.isLetterOrDigit() }) return null
        if (box == null || box.width() <= 0 || box.height() <= 0) return null
        return OcrLine(normalized, box.left, box.top, box.right, box.bottom)
    }

    /** Bu yöneticinin kullandığı ML Kit recognizer kaynağını kapatır. */
    override fun close() {
        recognizer.close()
    }
}
