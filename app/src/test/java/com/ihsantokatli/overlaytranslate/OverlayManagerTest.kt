package com.ihsantokatli.overlaytranslate

import android.graphics.Rect
import com.ihsantokatli.overlaytranslate.model.TextEntity
import com.ihsantokatli.overlaytranslate.model.TranslatedEntity
import com.ihsantokatli.overlaytranslate.model.toTextEntity
import com.ihsantokatli.overlaytranslate.model.toTranslatedEntity
import com.ihsantokatli.overlaytranslate.overlay.OverlayBoundsCalculator
import com.ihsantokatli.overlaytranslate.overlay.OverlayStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayManagerTest {

    @Test
    fun testTranslatedEntityCreationAndConversions() {
        val rect = Rect(10, 20, 110, 60)
        val textEntity = TextEntity(
            originalText = "Hello",
            translatedText = "Merhaba",
            boundingBox = rect
        )

        val translatedEntity = textEntity.toTranslatedEntity()
        assertEquals("Hello", translatedEntity.originalText)
        assertEquals("Merhaba", translatedEntity.translatedText)
        assertEquals("Merhaba", translatedEntity.text)
        assertEquals(rect, translatedEntity.boundingBox)
        assertEquals(rect, translatedEntity.rect)

        val convertedBack = translatedEntity.toTextEntity()
        assertEquals("Hello", convertedBack.originalText)
        assertEquals("Merhaba", convertedBack.translatedText)
        assertEquals(rect, convertedBack.boundingBox)

        // İkincil yapıcı testi
        val entity2 = TranslatedEntity("Test metni", rect)
        assertEquals("Test metni", entity2.translatedText)
        assertEquals("Test metni", entity2.text)
        assertEquals(rect, entity2.rect)
    }

    @Test
    fun testOverlayBoundsWithinScreen() {
        val screenW = 1080
        val screenH = 2400
        val box = Rect(100, 200, 300, 250) // w=200, h=50

        val bounds = OverlayBoundsCalculator.calculateBounds(
            box = box,
            measuredWidth = 150,
            measuredHeight = 40,
            screenWidth = screenW,
            screenHeight = screenH
        )

        assertEquals(100, bounds.x)
        assertEquals(200, bounds.y)
        assertEquals(200, bounds.width)
        assertEquals(50, bounds.height)
    }

    @Test
    fun testOverlayBoundsRightOverflowPrevention() {
        val screenW = 1080
        val screenH = 2400
        // Kutu sağ kenara çok yakın: x=1000, genişlik=150 -> x+w=1150 > 1080
        val box = Rect(1000, 500, 1050, 550) // w=50, h=50
        val measuredWidth = 150

        val bounds = OverlayBoundsCalculator.calculateBounds(
            box = box,
            measuredWidth = measuredWidth,
            measuredHeight = 50,
            screenWidth = screenW,
            screenHeight = screenH
        )

        // Sağa taşmamalı: x + width <= screenW
        assertTrue("X + width ekranı aşmamalı", bounds.x + bounds.width <= screenW)
        assertEquals(screenW - 150, bounds.x)
        assertEquals(150, bounds.width)
    }

    @Test
    fun testOverlayBoundsBottomOverflowPrevention() {
        val screenW = 1080
        val screenH = 2400
        // Kutu alt kenara çok yakın: y=2350, h=80 -> y+h=2430 > 2400
        val box = Rect(200, 2350, 400, 2390) // w=200, h=40
        val measuredHeight = 80

        val bounds = OverlayBoundsCalculator.calculateBounds(
            box = box,
            measuredWidth = 200,
            measuredHeight = measuredHeight,
            screenWidth = screenW,
            screenHeight = screenH
        )

        // Alta taşmamalı: y + height <= screenH
        assertTrue("Y + height ekranı aşmamalı", bounds.y + bounds.height <= screenH)
        assertEquals(screenH - 80, bounds.y)
        assertEquals(80, bounds.height)
    }

    @Test
    fun testOverlayBoundsLeftAndTopClampToZero() {
        val screenW = 1080
        val screenH = 2400
        val box = Rect(-20, -30, 80, 20)

        val bounds = OverlayBoundsCalculator.calculateBounds(
            box = box,
            measuredWidth = 100,
            measuredHeight = 50,
            screenWidth = screenW,
            screenHeight = screenH
        )

        assertTrue(bounds.x >= 0)
        assertTrue(bounds.y >= 0)
    }

    @Test
    fun testOverlayBoundsDynamicNotchAndStatusBarOffset() {
        val screenW = 1080
        val screenH = 2400
        val box = Rect(150, 300, 400, 350) // top=300, w=250, h=50
        val statusBarHeight = 72
        val notchLeft = 40

        // Durum çubuğu veya çentik ofseti verildiğinde koordinatların dinamik telafisi:
        val bounds = OverlayBoundsCalculator.calculateBounds(
            box = box,
            measuredWidth = 250,
            measuredHeight = 50,
            screenWidth = screenW,
            screenHeight = screenH,
            offsetX = notchLeft,
            offsetY = statusBarHeight
        )

        // 150 - 40 = 110
        assertEquals(110, bounds.x)
        // 300 - 72 = 228
        assertEquals(228, bounds.y)
        assertEquals(250, bounds.width)
        assertEquals(50, bounds.height)
    }

    @Test
    fun testOverlayBoundsImmersiveModeZeroOffset() {
        val screenW = 1080
        val screenH = 2400
        // Tam ekran oyun modunda durum çubuğu gizlidir, ofset 0'dır
        val box = Rect(200, 500, 400, 550)

        val bounds = OverlayBoundsCalculator.calculateBounds(
            box = box,
            measuredWidth = 200,
            measuredHeight = 50,
            screenWidth = screenW,
            screenHeight = screenH,
            offsetX = 0,
            offsetY = 0
        )

        assertEquals(200, bounds.x)
        assertEquals(500, bounds.y)
    }

    @Test
    fun testOverlayStyleDefaultsAndEffectiveValues() {
        val style = OverlayStyle()
        assertEquals(1.0f, style.fontScale, 0.001f)
        assertEquals(1.0f, style.effectiveTextScale, 0.001f)
        assertEquals(0.9f, style.effectiveAlpha, 0.001f)

        val customStyle = OverlayStyle(
            fontScale = 1.2f,
            textScale = 1.5f,
            backgroundAlpha = 0.5f
        )
        assertEquals(1.5f, customStyle.effectiveTextScale, 0.001f)
        assertEquals(0.5f, customStyle.effectiveAlpha, 0.001f)
        assertNotNull(customStyle.getEffectiveBackgroundColor())
    }
}
