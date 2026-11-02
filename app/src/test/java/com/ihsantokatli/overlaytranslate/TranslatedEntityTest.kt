package com.ihsantokatli.overlaytranslate

import android.graphics.Rect
import com.ihsantokatli.overlaytranslate.model.TextEntity
import com.ihsantokatli.overlaytranslate.model.TranslatedEntity
import com.ihsantokatli.overlaytranslate.model.toTextEntity
import com.ihsantokatli.overlaytranslate.model.toTranslatedEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranslatedEntityTest {

    @Test
    fun testTranslatedEntityCreationAndProperties() {
        // Mock / dummy Rect or null
        val entity = TranslatedEntity(
            original = "Hello World",
            translated = "Merhaba Dünya",
            rect = null
        )

        assertEquals("Hello World", entity.original)
        assertEquals("Merhaba Dünya", entity.translated)
        assertNull(entity.rect)

        // Uyumluluk getter'ları kontrolü
        assertEquals("Hello World", entity.originalText)
        assertEquals("Merhaba Dünya", entity.translatedText)
        assertNull(entity.boundingBox)
    }

    @Test
    fun testTextEntityToTranslatedEntityConversion() {
        val textEntity = TextEntity(
            originalText = "Start Game",
            translatedText = null,
            boundingBox = null
        )

        val translatedEntity = textEntity.toTranslatedEntity("Oyunu Başlat")

        assertEquals("Start Game", translatedEntity.original)
        assertEquals("Oyunu Başlat", translatedEntity.translated)
        assertEquals(textEntity.boundingBox, translatedEntity.rect)

        val backToText = translatedEntity.toTextEntity()
        assertEquals("Start Game", backToText.originalText)
        assertEquals("Oyunu Başlat", backToText.translatedText)
        assertEquals(translatedEntity.rect, backToText.boundingBox)
    }
}
