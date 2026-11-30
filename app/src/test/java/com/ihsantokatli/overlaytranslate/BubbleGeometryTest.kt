package com.ihsantokatli.overlaytranslate

import com.ihsantokatli.overlaytranslate.overlay.BubbleGeometry
import org.junit.Assert.assertEquals
import org.junit.Test

class BubbleGeometryTest {

    private val bubbleSize = 120
    private val screenWidth = 1080
    private val screenHeight = 2400

    @Test
    fun clampKeepsPositionInsideScreen() {
        assertEquals(500, BubbleGeometry.clampX(500, bubbleSize, screenWidth))
        assertEquals(700, BubbleGeometry.clampY(700, bubbleSize, screenHeight))
    }

    @Test
    fun clampMovesOverflowInsideScreen() {
        assertEquals(0, BubbleGeometry.clampX(-40, bubbleSize, screenWidth))
        assertEquals(screenWidth - bubbleSize, BubbleGeometry.clampX(2000, bubbleSize, screenWidth))
        assertEquals(0, BubbleGeometry.clampY(-1, bubbleSize, screenHeight))
        assertEquals(
            screenHeight - bubbleSize,
            BubbleGeometry.clampY(9999, bubbleSize, screenHeight)
        )
    }

    @Test
    fun clampHandlesScreenSmallerThanBubble() {
        assertEquals(0, BubbleGeometry.clampX(10, bubbleSize, 80))
        assertEquals(0, BubbleGeometry.clampY(10, bubbleSize, 80))
    }

    @Test
    fun snapGoesToNearestEdge() {
        assertEquals(0, BubbleGeometry.snapX(100, bubbleSize, screenWidth))
        assertEquals(
            screenWidth - bubbleSize,
            BubbleGeometry.snapX(700, bubbleSize, screenWidth)
        )
    }

    @Test
    fun snapUsesBubbleCenter() {
        // Merkez tam ekranın ortasındaysa sağ kenara yapışır.
        val centeredX = screenWidth / 2 - bubbleSize / 2
        assertEquals(
            screenWidth - bubbleSize,
            BubbleGeometry.snapX(centeredX, bubbleSize, screenWidth)
        )
    }
}
