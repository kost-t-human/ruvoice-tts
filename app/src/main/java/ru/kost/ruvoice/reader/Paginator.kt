package ru.kost.ruvoice.reader

/** Строки абзаца: верх и низ каждой от верха абзаца, gapBefore - отступ перед абзацем.
 *  keepWithNext (заголовок): абзац не рвется и не остается последним на странице. */
class ParaBlock(val lineTop: IntArray, val lineBottom: IntArray, val gapBefore: Int, val keepWithNext: Boolean = false)

/** Страница: от (firstPara, firstLine) до (lastPara, endLine), endLine исключительно. */
data class PageSpan(val firstPara: Int, val firstLine: Int, val lastPara: Int, val endLine: Int)

object Paginator {
    /** Строка не режется, абзац может идти на следующую страницу, gapBefore вверху страницы не считается.
     *  Строка выше страницы занимает страницу одна. [widows]: первая строка абзаца не остается одна внизу, последняя
     *  одна вверху (абзац из 2-3 строк переходит целиком). Если на странице нет разреза по правилам, режется как влезло. */
    fun paginate(blocks: List<ParaBlock>, pageHeight: Int, widows: Boolean = true): List<PageSpan> {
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
            while (end < n && used + gap(end) + h(end) <= pageHeight) { used += gap(end) + h(end); end++ }
            if (end < n) end = (end downTo start + 1).firstOrNull { canBreakBefore(it) } ?: end
            pages += PageSpan(para[start], line[start], para[end - 1], line[end - 1] + 1)
            start = end
        }
        return pages
    }
}
