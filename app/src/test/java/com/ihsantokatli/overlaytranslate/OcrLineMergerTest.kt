package com.ihsantokatli.overlaytranslate

import com.ihsantokatli.overlaytranslate.ocr.OcrLine
import com.ihsantokatli.overlaytranslate.ocr.OcrLineMerger
import org.junit.Assert.assertEquals
import org.junit.Test

class OcrLineMergerTest {

    private fun line(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        OcrLine(text, left, top, right, bottom)

    @Test
    fun altAltaSarilmamisCumleTekKutuyaDonusur() {
        val merged = OcrLineMerger.merge(
            listOf(
                line("Bu cümle alt", 100, 100, 500, 130),
                line("alta yazılmış", 100, 135, 520, 165),
                line("ve üç parçaya", 100, 170, 480, 200),
                line("ayrılmış.", 100, 205, 300, 235)
            )
        )

        assertEquals(1, merged.size)
        assertEquals("Bu cümle alt alta yazılmış ve üç parçaya ayrılmış.", merged[0].text)
        assertEquals(100, merged[0].left)
        assertEquals(100, merged[0].top)
        assertEquals(520, merged[0].right)
        assertEquals(235, merged[0].bottom)
    }

    @Test
    fun sirasizGelenSatirlarYineBirlesir() {
        val merged = OcrLineMerger.merge(
            listOf(
                line("son satır", 100, 170, 300, 200),
                line("ilk satır", 100, 100, 500, 130),
                line("orta satır", 100, 135, 520, 165)
            )
        )

        assertEquals(1, merged.size)
        assertEquals("ilk satır orta satır son satır", merged[0].text)
    }

    @Test
    fun yanYanaKolonlarBirlesmez() {
        val merged = OcrLineMerger.merge(
            listOf(
                line("sol kolon", 100, 100, 300, 130),
                line("sağ kolon", 600, 105, 800, 135)
            )
        )

        assertEquals(2, merged.size)
    }

    @Test
    fun buyukDikeyBoslukBirlesmez() {
        val merged = OcrLineMerger.merge(
            listOf(
                line("ilk paragraf", 100, 100, 500, 130),
                line("ikinci paragraf", 100, 300, 500, 330)
            )
        )

        assertEquals(2, merged.size)
    }

    @Test
    fun ayriBloklardakiCumlelerBuyukBosluktaBirlesmez() {
        val merged = OcrLineMerger.merge(
            listOf(
                line("Birinci cümle.", 100, 100, 500, 130),
                line("İkinci cümle.", 100, 250, 500, 280)
            )
        )

        assertEquals(2, merged.size)
    }

    @Test
    fun ayniBalondakiBirdenCokCumleTekParagrafOlur() {
        val merged = OcrLineMerger.merge(
            listOf(
                OcrLine("Merhaba, bugün hava güzel.", 100, 100, 500, 160, groupId = 7),
                OcrLine("Hadi dışarı çıkalım.", 100, 180, 480, 240, groupId = 7)
            )
        )

        assertEquals(1, merged.size)
        assertEquals(
            "Merhaba, bugün hava güzel. Hadi dışarı çıkalım.",
            merged[0].text
        )
    }

    @Test
    fun webtoonBuyukFontluGenisArlikliSatirlarBirlesir() {
        val merged = OcrLineMerger.merge(
            listOf(
                OcrLine("Bak", 320, 100, 680, 160, groupId = 3),
                OcrLine("orada ne", 260, 185, 740, 245, groupId = 3),
                OcrLine("oluyor?", 380, 270, 620, 330, groupId = 3)
            )
        )

        assertEquals(1, merged.size)
        assertEquals("Bak orada ne oluyor?", merged[0].text)
        assertEquals(260, merged[0].left)
        assertEquals(740, merged[0].right)
        assertEquals(330, merged[0].bottom)
    }

    @Test
    fun ayriBalonlarBirlesmez() {
        val merged = OcrLineMerger.merge(
            listOf(
                OcrLine("Birinci balon", 100, 100, 400, 160, groupId = 1),
                OcrLine("İkinci balon", 100, 400, 400, 460, groupId = 2)
            )
        )

        assertEquals(2, merged.size)
    }

    @Test
    fun maddeIsaretiyleBaslayanSatirBirlesmez() {
        val merged = OcrLineMerger.merge(
            listOf(
                line("Başlık", 100, 100, 500, 130),
                line("• ilk madde", 100, 135, 500, 165)
            )
        )

        assertEquals(2, merged.size)
    }

    @Test
    fun ayniSatirdakiAyriKelimelerBirlesir() {
        val merged = OcrLineMerger.merge(
            listOf(
                OcrLine("REPLENISH", 75, 70, 140, 85, groupId = 3),
                OcrLine("MY", 145, 70, 170, 85, groupId = 3),
                OcrLine("POWER", 175, 70, 220, 85, groupId = 3)
            )
        )

        assertEquals(1, merged.size)
        assertEquals("REPLENISH MY POWER", merged[0].text)
    }

    @Test
    fun webtoonIkiBalonAyriParagraflarOlur() {
        val merged = OcrLineMerger.merge(
            listOf(
                OcrLine("I'LL", 100, 50, 130, 63, groupId = 1),
                OcrLine("NEED", 135, 50, 170, 63, groupId = 1),
                OcrLine("TO", 175, 50, 195, 63, groupId = 1),
                OcrLine("REPLENISH", 75, 70, 140, 83, groupId = 1),
                OcrLine("MY", 145, 70, 170, 83, groupId = 1),
                OcrLine("POWER", 175, 70, 220, 83, groupId = 1),
                OcrLine("FOR", 100, 90, 130, 103, groupId = 1),
                OcrLine("SOME", 135, 90, 170, 103, groupId = 1),
                OcrLine("TIME", 175, 90, 210, 103, groupId = 1),
                OcrLine("NOW.", 215, 90, 250, 103, groupId = 1),
                OcrLine("...I'M", 165, 275, 205, 288, groupId = 2),
                OcrLine("VERY", 210, 275, 245, 288, groupId = 2),
                OcrLine("SORRY.", 180, 295, 230, 308, groupId = 2)
            )
        )

        assertEquals(2, merged.size)
        assertEquals("I'LL NEED TO REPLENISH MY POWER FOR SOME TIME NOW.", merged[0].text)
        assertEquals("...I'M VERY SORRY.", merged[1].text)
    }

    @Test
    fun tekSatirDegismedenDoner() {
        val merged = OcrLineMerger.merge(
            listOf(line("  tek   satır  ", 10, 20, 200, 50))
        )

        assertEquals(1, merged.size)
        assertEquals("tek satır", merged[0].text)
    }
}
