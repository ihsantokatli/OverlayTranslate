package com.ihsantokatli.overlaytranslate.model

import android.graphics.Rect

data class TextEntity(
    val originalText: String,
    val translatedText: String? = null,
    val boundingBox: Rect? = null
)