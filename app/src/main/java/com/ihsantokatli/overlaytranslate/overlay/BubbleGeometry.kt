package com.ihsantokatli.overlaytranslate.overlay

/**
 * Baloncuk konumunu ekran sınırlarına sığdıran saf yardımcılar.
 * Android'e bağımlı olmadığı için JVM testlerinde doğrulanabilir.
 */
object BubbleGeometry {

    fun clampX(x: Int, bubbleSize: Int, screenWidth: Int): Int =
        x.coerceIn(0, maxOf(0, screenWidth - bubbleSize))

    fun clampY(y: Int, bubbleSize: Int, screenHeight: Int): Int =
        y.coerceIn(0, maxOf(0, screenHeight - bubbleSize))

    /**
     * Baloncuğu bırakıldığı yarımın en yakın kenarına yapıştırır.
     * Sol yarıdaysa 0, sağ yarıdaysa ekran genişliği - baloncuk boyutu.
     */
    fun snapX(x: Int, bubbleSize: Int, screenWidth: Int): Int =
        if (x + bubbleSize / 2 < screenWidth / 2) {
            0
        } else {
            maxOf(0, screenWidth - bubbleSize)
        }
}
