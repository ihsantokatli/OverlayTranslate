package com.ihsantokatli.overlaytranslate

import com.ihsantokatli.overlaytranslate.translation.TranslationLanguages
import com.ihsantokatli.overlaytranslate.translation.modelFileCandidates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationModelTest {

    @Test
    fun desteklenmeyenDilListedeYok() {
        assertTrue(TranslationLanguages.ALL.none { it.code == "ru" })
        assertTrue(TranslationLanguages.labels.none { it.contains("Rus", ignoreCase = true) })
        assertNull(TranslationLanguages.labelOf("ru"))
        // Eski bir tercih kaydı gelirse güvenli varsayılana düşer.
        assertEquals("en", TranslationLanguages.codeOf("Bilinmeyen Dil"))
    }

    @Test
    fun ingilizceYerlesikModeldir() {
        assertTrue(TranslationLanguages.isBuiltIn("en"))
        assertTrue(modelFileCandidates("en").isEmpty())
    }

    @Test
    fun modelDosyaAdlariIngilizceCiftiyleEslesir() {
        assertEquals(
            listOf("en_tr.zip", "tr_en.zip"),
            modelFileCandidates("tr")
        )
        assertEquals(
            listOf("en_ko.zip", "ko_en.zip"),
            modelFileCandidates("ko")
        )
    }
}
