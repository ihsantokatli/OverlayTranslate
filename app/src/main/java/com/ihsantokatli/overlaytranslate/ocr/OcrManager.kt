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

    /** TextEntity.boundingBox Rect'i left/top/right/bottom koordinatlarını taşır. */
    private fun Text.toTextEntities(): List<TextEntity> = textBlocks.mapNotNull { block ->
        val text = block.text.trim()
        val box = block.boundingBox?.let { Rect(it) }

        // Yalnızca noktalama/boşluk içeren bloklar çeviriye ve overlay'e girmesin.
        val meaningful = text.any { it.isLetterOrDigit() }
        if (text.isEmpty() || !meaningful || box == null ||
            box.width() <= 0 || box.height() <= 0
        ) {
            null
        } else {
            TextEntity(
                originalText = text,
                boundingBox = box
            )
        }
    }.sortedWith(compareBy<TextEntity> { it.boundingBox!!.top }.thenBy { it.boundingBox!!.left })

    /** Bu yöneticinin kullandığı ML Kit recognizer kaynağını kapatır. */
    override fun close() {
        recognizer.close()
    }
}
