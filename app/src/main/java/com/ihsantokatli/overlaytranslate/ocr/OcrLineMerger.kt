package com.ihsantokatli.overlaytranslate.ocr

/**
 * OCR'ın tek satır gibi algıladığı metin parçası. Android sınıflarına
 * bağımlı değildir; birleştirme kuralları JVM testlerinde doğrulanabilir.
 */
data class OcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    // ML Kit'in hangi metin bloğundan geldiği. Aynı blok (çoğunlukla aynı
    // balon/paragraf) içindeki satırlar daha esnek birleştirilir.
    val groupId: Int = -1
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * Alt alta gelen OCR satırlarını aynı cümleye aitse tek kutuda birleştirir.
 *
 * ML Kit bazen sarılmış bir cümleyi 2-3-2-1 gibi ayrı satır/blok olarak
 * döndürür. Bu durumda her satır ayrı çevrilip ayrı kutuya çizilir ve cümle
 * bölünmüş görünür. Birleştirme şu ölçütleri kullanır:
 * - dikey aralık satır yüksekliğine göre makul olmalı,
 * - yatay örtüşme olmalı (yan yana sütunlar birleşmez),
 * - satır yükseklikleri benzer olmalı,
 * - madde işareti ayrı maddeyi gösterir.
 *
 * Aynı ML Kit bloğundan (çoğunlukla aynı konuşma balonu/paragrafı) gelen
 * satırlarda aralık ve örtüşme kuralları esnetilir; cümle sonu olsa bile
 * satırlar tek paragraf olarak birleştirilir. Webtoon gibi büyük fontlu ve
 * satır aralığı geniş metinlerde asıl amaç budur.
 */
object OcrLineMerger {

    private val WHITESPACE = Regex("\\s+")
    private val SENTENCE_END = setOf('.', '!', '?', ':', ';', '…')
    private val BULLET_PREFIX = setOf('•', '·', '*', '-', '–', '›', '»')

    fun merge(lines: List<OcrLine>): List<OcrLine> {
        if (lines.isEmpty()) return emptyList()

        val sorted = lines.sortedWith(compareBy<OcrLine> { it.top }.thenBy { it.left })
        val groups = mutableListOf<Group>()

        for (line in sorted) {
            val normalized = line.copy(text = line.text.replace(WHITESPACE, " ").trim())
            if (normalized.text.isEmpty()) continue

            var best: Group? = null
            var bestScore = Float.MAX_VALUE
            for (group in groups) {
                if (!canMerge(group.last, normalized)) continue
                val score = (normalized.top - group.last.bottom).toFloat() /
                    maxOf(1, group.last.height)
                if (score < bestScore) {
                    best = group
                    bestScore = score
                }
            }

            if (best == null) {
                groups.add(Group(normalized))
            } else {
                best.add(normalized)
            }
        }

        return groups.map { it.toOcrLine() }
    }

    private fun canMerge(above: OcrLine, below: OcrLine): Boolean {
        val maxHeight = maxOf(above.height, below.height, 1)
        val gap = below.top - above.bottom
        val sameGroup = above.groupId >= 0 && above.groupId == below.groupId

        // Aynı balon/paragraf içinde satır aralığı daha geniş olabilir.
        // Blok ayrı olsa bile webtoon'da büyük font nedeniyle aralık 2 satır
        // yüksekliğine kadar çıkabiliyor.
        val maxGapFactor = if (sameGroup) 3.0f else 2.2f
        val minOverlap = if (sameGroup) 0.15f else 0.30f
        if (gap < -(maxHeight / 2) || gap > maxHeight * maxGapFactor) return false

        val minHeight = minOf(above.height, below.height)
        if (minHeight.toFloat() / maxHeight < 0.5f) return false

        // Yan yana sütunların birleşmemesi için yatay örtüşme gerekir.
        val overlap = minOf(above.right, below.right) - maxOf(above.left, below.left)
        val minWidth = minOf(above.width, below.width)
        if (minWidth <= 0 || overlap.toFloat() / minWidth < minOverlap) return false

        val next = below.text.firstOrNull() ?: return false
        // Madde işaretiyle başlayan satır ayrı maddedir.
        if (next in BULLET_PREFIX) return false

        // Farklı bloklarda ve belirgin boşluk varsa yeni cümle sayılır.
        // Aynı blokta cümle sonu olsa bile paragrafı bölmeyiz.
        if (!sameGroup) {
            val previous = above.text.lastOrNull() ?: return false
            if (previous in SENTENCE_END && next.isUpperCase() &&
                gap > maxHeight * 0.8f
            ) {
                return false
            }
        }

        return true
    }

    private class Group(first: OcrLine) {
        private val parts = mutableListOf(first)
        var last: OcrLine = first
            private set

        var left = first.left
            private set
        var top = first.top
            private set
        var right = first.right
            private set
        var bottom = first.bottom
            private set

        fun add(line: OcrLine) {
            parts.add(line)
            last = line
            left = minOf(left, line.left)
            top = minOf(top, line.top)
            right = maxOf(right, line.right)
            bottom = maxOf(bottom, line.bottom)
        }

        fun toOcrLine(): OcrLine = OcrLine(
            text = parts.joinToString(" ") { it.text },
            left = left,
            top = top,
            right = right,
            bottom = bottom
        )
    }
}
