package com.ihsantokatli.overlaytranslate.ocr

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.OnFailureListener
import com.google.android.gms.tasks.OnSuccessListener
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.ihsantokatli.overlaytranslate.model.TextEntity

/** ML Kit ile Bitmap veya InputImage üzerindeki metinleri ve koordinatlarını tanır. */
class OcrManager : AutoCloseable {

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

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
    private fun Text.toTextEntities(): List<TextEntity> = textBlocks.map { block ->
        TextEntity(
            originalText = block.text,
            boundingBox = block.boundingBox?.let { Rect(it) }
        )
    }

    /** Bu yöneticinin kullandığı ML Kit recognizer kaynağını kapatır. */
    override fun close() {
        recognizer.close()
    }
}
