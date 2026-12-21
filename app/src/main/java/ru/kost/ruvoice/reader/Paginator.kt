package ru.kost.ruvoice.reader

/** Строки абзаца: верх и низ каждой от верха абзаца, gapBefore - отступ перед абзацем. */
class ParaBlock(val lineTop: IntArray, val lineBottom: IntArray, val gapBefore: Int)

/** Страница: от (firstPara, firstLine) до (lastPara, endLine), endLine исключительно. */
data class PageSpan(val firstPara: Int, val firstLine: Int, val lastPara: Int, val endLine: Int)

object Paginator {
    /** Строка не режется, абзац может идти на следующую страницу, gapBefore вверху страницы не считается.
     *  Строка выше страницы занимает страницу одна. */
    fun paginate(blocks: List<ParaBlock>, pageHeight: Int): List<PageSpan> {
        val pages = ArrayList<PageSpan>()
        var fp = -1; var fl = 0; var lp = 0; var le = 0
        var used = 0
        for ((p, b) in blocks.withIndex()) {
            for (l in b.lineBottom.indices) {
                val h = b.lineBottom[l] - if (l > 0) b.lineBottom[l - 1] else 0
                val gap = if (l == 0 && fp >= 0) b.gapBefore else 0
                if (fp >= 0 && used + gap + h > pageHeight) {
                    pages.add(PageSpan(fp, fl, lp, le))
                    fp = -1; used = 0
                }
                val g = if (l == 0 && fp >= 0) b.gapBefore else 0
                if (fp < 0) { fp = p; fl = l }
                used += g + h
                lp = p; le = l + 1
            }
        }
        if (fp >= 0) pages.add(PageSpan(fp, fl, lp, le))
        return if (pages.isEmpty()) listOf(PageSpan(0, 0, 0, 0)) else pages
    }
}
