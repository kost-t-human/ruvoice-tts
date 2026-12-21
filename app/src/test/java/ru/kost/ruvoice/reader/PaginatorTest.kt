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

    @Test fun lineTallerThanPage() {
        val b = listOf(para(1), para(1, h = 500), para(1))
        assertEquals(
            listOf(PageSpan(0, 0, 0, 1), PageSpan(1, 0, 1, 1), PageSpan(2, 0, 2, 1)),
            Paginator.paginate(b, 100)
        )
    }
}
