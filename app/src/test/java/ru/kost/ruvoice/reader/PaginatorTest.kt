package ru.kost.ruvoice.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class PaginatorTest {
    private fun para(lines: Int, h: Int = 10, gap: Int = 0) =
        ParaBlock(IntArray(lines) { it * h }, IntArray(lines) { (it + 1) * h }, gap)

    @Test fun fitsOnePage() {
        val b = List(3) { para(2, gap = 5) }
        assertEquals(listOf(PageSpan(0, 0, 2, 2)), Paginator.paginate(b, 100))
    }

    @Test fun splitsBetweenLines() {
        val pages = Paginator.paginate(listOf(para(25)), 100)
        assertEquals(
            listOf(PageSpan(0, 0, 0, 10), PageSpan(0, 10, 0, 20), PageSpan(0, 20, 0, 25)),
            pages
        )
    }

    @Test fun paragraphTallerThanPage() {
        val pages = Paginator.paginate(listOf(para(25)), 100)
        val seen = IntArray(25)
        for (p in pages) for (l in p.firstLine until p.endLine) seen[l]++
        assertEquals(List(25) { 1 }, seen.toList())
    }

    @Test fun gapNotAtPageTop() {
        // 9 строк + gap 5 + 1 строка = 105 > 100, значит второй абзац начинает страницу
        // и его gap не съедает высоту: 10 строк по 10 влезают в 100
        val b = listOf(para(9), para(10, gap = 5))
        assertEquals(
            listOf(PageSpan(0, 0, 0, 9), PageSpan(1, 0, 1, 10)),
            Paginator.paginate(b, 100)
        )
    }

    @Test fun emptyChapterHasOnePage() {
        assertEquals(listOf(PageSpan(0, 0, 0, 0)), Paginator.paginate(emptyList(), 100))
    }

    private fun title(lines: Int) = ParaBlock(IntArray(lines) { it * 10 }, IntArray(lines) { (it + 1) * 10 }, 0, keepWithNext = true)

    @Test fun noOrphanAtBottom() {
        // жадно первая строка второго абзаца осталась бы одна внизу
        val b = listOf(para(9), para(5))
        assertEquals(listOf(PageSpan(0, 0, 0, 9), PageSpan(1, 0, 1, 5)), Paginator.paginate(b, 100))
        assertEquals(listOf(PageSpan(0, 0, 1, 1), PageSpan(1, 1, 1, 5)), Paginator.paginate(b, 100, widows = false))
    }

    @Test fun noWidowAtTop() {
        assertEquals(listOf(PageSpan(0, 0, 0, 9), PageSpan(0, 9, 0, 11)), Paginator.paginate(listOf(para(11)), 100))
        assertEquals(listOf(PageSpan(0, 0, 0, 10), PageSpan(0, 10, 0, 11)), Paginator.paginate(listOf(para(11)), 100, widows = false))
    }

    @Test fun threeLineParagraphMovesWhole() {
        assertEquals(listOf(PageSpan(0, 0, 0, 8), PageSpan(1, 0, 1, 3)), Paginator.paginate(listOf(para(8), para(3)), 100))
    }

    @Test fun titleNotLastOnPage() {
        assertEquals(listOf(PageSpan(0, 0, 0, 9), PageSpan(1, 0, 2, 5)), Paginator.paginate(listOf(para(9), title(1), para(5)), 100))
        assertEquals(listOf(PageSpan(0, 0, 0, 8), PageSpan(1, 0, 2, 5)), Paginator.paginate(listOf(para(8), title(2), para(5)), 100))
        // заголовок в две строки не рвется
        assertEquals(listOf(PageSpan(0, 0, 0, 9), PageSpan(1, 0, 2, 5)), Paginator.paginate(listOf(para(9), title(2), para(5)), 100))
        // и при выключенных вдовах
        assertEquals(listOf(PageSpan(0, 0, 0, 9), PageSpan(1, 0, 2, 5)), Paginator.paginate(listOf(para(9), title(1), para(5)), 100, widows = false))
    }

    @Test fun noAllowedBreakCutsAsBefore() {
        assertEquals(listOf(PageSpan(0, 0, 0, 10), PageSpan(0, 10, 0, 15)), Paginator.paginate(listOf(title(15)), 100))
    }

    @Test fun lineTallerThanPage() {
        val b = listOf(para(1), para(1, h = 500), para(1))
        assertEquals(
            listOf(PageSpan(0, 0, 0, 1), PageSpan(1, 0, 1, 1), PageSpan(2, 0, 2, 1)),
            Paginator.paginate(b, 100)
        )
    }
}
