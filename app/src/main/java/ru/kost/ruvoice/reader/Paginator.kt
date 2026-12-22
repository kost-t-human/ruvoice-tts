package ru.kost.ruvoice.reader

/** Строки абзаца: верх и низ каждой от верха абзаца, gapBefore - отступ перед абзацем.
 *  keepWithNext (заголовок): абзац не рвется и не остается последним на странице. */
class ParaBlock(val lineTop: IntArray, val lineBottom: IntArray, val gapBefore: Int, val keepWithNext: Boolean = false)

/** Страница: от (firstPara, firstLine) до (lastPara, endLine), endLine исключительно. */
data class PageSpan(val firstPara: Int, val firstLine: Int, val lastPara: Int, val endLine: Int)

/** Сноски внизу страницы: [bottoms] - низ каждой строки каждой сноски от ее верха, [rule] - место под черту (одна на страницу),
 *  [limit] - выше все вместе не бывают, [of] - сноски, метки которых стоят в строке (абзац, строка). */
class FootNotes(val bottoms: List<IntArray>, val rule: Int, val limit: Int, val of: (Int, Int) -> List<Int>) {
    /** Сколько строк видно у каждой из [on] в месте [room]: по одной у всех, остальное по порядку. */
    fun lines(on: Collection<Int>, room: Int = limit): List<Int> {
        var left = room - least(on)
        return on.map { i ->
            val b = bottoms[i]; val last = b.indexOfLast { it - b[0] <= left }.coerceAtLeast(0)
            left -= b[last] - b[0]; last + 1
        }
    }
    /** Высота вместе с чертой, когда от каждой видна одна строка. */
    fun least(on: Collection<Int>): Int = if (on.isEmpty()) 0 else rule + on.sumOf { bottoms[it][0] }
    fun height(on: Collection<Int>, room: Int = limit): Int = if (on.isEmpty()) 0 else rule + on.zip(lines(on, room)).sumOf { (i, n) -> bottoms[i][n - 1] }
}

object Paginator {
    /** Пока строк текста на странице меньше, сноскам можно и выше [FootNotes.limit]: при крупном шрифте с метками в каждой
     *  строке на странице стояло бы по одной. */
    private const val MIN_LINES = 3

    /** Строка не режется, абзац может идти на следующую страницу, gapBefore вверху страницы не считается.
     *  Строка выше страницы занимает страницу одна. [widows]: первая строка абзаца не остается одна внизу, последняя
     *  одна вверху (абзац из 2-3 строк переходит целиком). Если на странице нет разреза по правилам, режется как влезло.
     *  [notes]: строка с меткой входит только вместе с местом под сноску. */
    fun paginate(blocks: List<ParaBlock>, pageHeight: Int, widows: Boolean = true, notes: FootNotes? = null): List<PageSpan> {
        val para = ArrayList<Int>(); val line = ArrayList<Int>()
        for ((p, b) in blocks.withIndex()) for (l in b.lineBottom.indices) { para += p; line += l }
        val n = para.size
        if (n == 0) return listOf(PageSpan(0, 0, 0, 0))
        fun h(k: Int): Int { val b = blocks[para[k]]; val l = line[k]; return b.lineBottom[l] - if (l > 0) b.lineBottom[l - 1] else 0 }
        fun gap(k: Int) = if (line[k] == 0) blocks[para[k]].gapBefore else 0
        /** Можно ли начать страницу со строки k. */
        fun canBreakBefore(k: Int): Boolean {
            val p = para[k]; val l = line[k]; val b = blocks[p]
            if (l == 0) return p == 0 || !blocks[p - 1].keepWithNext
            return !b.keepWithNext && (!widows || (l != 1 && l != b.lineBottom.size - 1))
        }
        val pages = ArrayList<PageSpan>()
        var start = 0
        while (start < n) {
            var used = h(start); var end = start + 1
            var on = notes?.of(para[start], line[start]).orEmpty().toSet(); var foot = notes?.height(on) ?: 0
            while (end < n) {
                val more = notes?.of(para[end], line[end]).orEmpty()
                val all = if (more.isEmpty()) on else on + more
                val f = if (all.size == on.size) foot else notes!!.height(all)
                if (used + gap(end) + h(end) + f > pageHeight || f > foot && f > notes!!.limit && end - start >= MIN_LINES) break
                used += gap(end) + h(end); on = all; foot = f; end++
            }
            if (end < n) end = (end downTo start + 1).firstOrNull { canBreakBefore(it) } ?: end
            pages += PageSpan(para[start], line[start], para[end - 1], line[end - 1] + 1)
            start = end
        }
        return pages
    }
}
