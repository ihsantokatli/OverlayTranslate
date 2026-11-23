package com.ihsantokatli.overlaytranslate.ocr

/**
 * OCR'ın parçalara ayırdığı metinleri birleştirir. Android sınıflarına
 * bağımlı değildir; kurallar JVM testlerinde doğrulanabilir.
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
 * Webtoon konuşma balonlarındaki metinleri tek paragraf hâline getirir.
 *
 * ML Kit stilize fontlarda bir cümleyi şu şekillerde bölebiliyor:
 * - aynı görsel satırı birden çok parça (kelime/kelime grubu) olarak verir,
 * - sarılmış cümleyi alt alta ayrı satırlar olarak verir.
 *
 * Birleştirme iki yönde çalışır:
 * 1. **Yatay:** aynı satırda, aralarında küçük boşluk olan parçalar birleşir.
 * 2. **Dikey:** alt alta gelen, yatay örtüşen satırlar birleşir.
 *
 * İki ayrı konuşma balonu arasındaki boşluk satır yüksekliğinin çok
 * üstünde olduğu için birleştirilmez.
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
                val score = matchScore(group, normalized) ?: continue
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

    /**
     * [line] bu gruba eklenirse birleşme kalitesini döndürür; düşük değer
     * daha iyi eşleşme demektir. `null` birleştirilemeyeceği anlamına gelir.
     */
    private fun matchScore(group: Group, line: OcrLine): Float? {
        val last = group.last
        val height = maxOf(last.height, line.height, 1)

        // 1) Aynı görsel satırda yan yana kelimeler.
        // Son eklenen parça o satırın sağındaki kelimedir.
        val horizontalGap = line.left - last.right
        if (horizontalGap >= -(height / 2) && horizontalGap <= height * 0.8f) {
            val overlapY = minOf(last.bottom, line.bottom) - maxOf(last.top, line.top)
            val minHeight = minOf(last.height, line.height)
            if (minHeight > 0 && overlapY.toFloat() / minHeight >= 0.6f) {
                // Yatay eşleşme her zaman dikey eşleşmeden önce gelir.
                return maxOf(0, horizontalGap).toFloat() / height
            }
        }

        // 2) Alt satır: son parçanın hemen altında ve yatay örtüşen.
        val gap = line.top - last.bottom
        if (gap < -(height / 2) || gap > height * 2.0f) return null

        val overlapX = minOf(group.right, line.right) - maxOf(group.left, line.left)
        val minWidth = minOf(group.width, line.width)
        if (minWidth <= 0 || overlapX.toFloat() / minWidth < 0.3f) return null

        val minHeight = minOf(last.height, line.height)
        if (minHeight.toFloat() / height < 0.5f) return null

        val next = line.text.firstOrNull() ?: return null
        // Madde işaretiyle başlayan satır ayrı maddedir.
        if (next in BULLET_PREFIX) return null

        // Farklı bloklarda ve belirgin boşluk varsa yeni cümle sayılır.
        // Aynı blokta cümle sonu olsa bile paragrafı bölmeyiz.
        if (!group.sameGroup && last.text.lastOrNull() in SENTENCE_END &&
            next.isUpperCase() && gap > height * 0.8f
        ) {
            return null
        }

        return 1f + gap.toFloat() / height
    }

    private class Group(first: OcrLine) {
        private val parts = mutableListOf(first)
        var last: OcrLine = first
            private set

        var groupId: Int = first.groupId
            private set

        var left = first.left
            private set
        var top = first.top
            private set
        var right = first.right
            private set
        var bottom = first.bottom
            private set

        // Grup içindeki tüm satırlar aynı ML Kit bloğundan geldiyse true.
        val sameGroup: Boolean get() = groupId >= 0
        val width: Int get() = right - left
        val height: Int get() = bottom - top

        fun add(line: OcrLine) {
            parts.add(line)
            last = line
            if (groupId != line.groupId) groupId = -1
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
            bottom = bottom,
            groupId = groupId
        )
    }
}
