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

    /** Сноски по [lines] строк высотой 8, черта 4; [at] - (абзац, строка) и номера сносок. Предел - треть от 100. */
    private fun notes(vararg lines: Int, at: Map<Pair<Int, Int>, List<Int>>) =
        FootNotes(lines.map { n -> IntArray(n) { (it + 1) * 8 } }, 4, 33) { p, l -> at[p to l].orEmpty() }

    @Test fun markMovesWithItsNote() {
        // девятая строка влезла бы (90), но с чертой и сноской это 102
        val n = notes(1, at = mapOf((0 to 8) to listOf(0)))
        assertEquals(listOf(PageSpan(0, 0, 0, 8), PageSpan(0, 8, 0, 16)), Paginator.paginate(listOf(para(16)), 100, notes = n))
        // а с восьмой строкой - 92: место есть, текста на странице столько же
        assertEquals(listOf(PageSpan(0, 0, 0, 8), PageSpan(0, 8, 0, 16)), Paginator.paginate(listOf(para(16)), 100, notes = notes(1, at = mapOf((0 to 7) to listOf(0)))))
    }

    @Test fun noteTakesThirdAtMost() {
        // сноска в 40 строк: от нее видно три (4 + 24 <= 33), тексту остается 7 строк
        val n = notes(40, at = mapOf((0 to 0) to listOf(0)))
        assertEquals(listOf(3), n.lines(listOf(0))); assertEquals(28, n.height(listOf(0)))
        assertEquals(listOf(PageSpan(0, 0, 0, 7), PageSpan(0, 7, 0, 17)), Paginator.paginate(listOf(para(17)), 100, notes = n))
        // вторая видна хотя бы строкой, лишнее отдает первая
        assertEquals(listOf(2, 1), notes(40, 5, at = emptyMap()).lines(listOf(0, 1)))
        // четвертой сноске в трети места нет: ее строка на следующей странице
        val four = notes(1, 1, 1, 1, at = (0..3).associate { (0 to 2 + it) to listOf(it) })
        assertEquals(PageSpan(0, 0, 0, 5), Paginator.paginate(listOf(para(20)), 100, notes = four).first())
    }

    /** Низкое окно и метка в каждой строке: в трети место одной сноске, но строк книги на странице три. */
    @Test fun lowPageKeepsThreeLines() {
        val low = FootNotes(List(20) { intArrayOf(8) }, 4, 20) { _, l -> listOf(l) }
        assertEquals(PageSpan(0, 0, 0, 3), Paginator.paginate(listOf(para(20)), 60, notes = low).first())
    }

    @Test fun sameNoteTwiceCountsOnce() {
        val n = notes(2, at = mapOf((0 to 0) to listOf(0), (0 to 7) to listOf(0, 0)))
        assertEquals(PageSpan(0, 0, 0, 8), Paginator.paginate(listOf(para(20)), 100, notes = n).first())
    }

    @Test fun noteAtLastLineOfChapter() {
        val n = notes(1, at = mapOf((0 to 9) to listOf(0)))
        assertEquals(listOf(PageSpan(0, 0, 0, 8), PageSpan(0, 8, 0, 10)), Paginator.paginate(listOf(para(10)), 100, notes = n))
    }

    /** Без меток на странице, как и без сносок вовсе, разбивка прежняя. */
    @Test fun noMarksSamePages() {
        val b = List(40) { if (it % 9 == 0) title(1) else para(1 + it % 13, gap = it % 7) }
        for (h in listOf(30, 100, 333)) assertEquals(Paginator.paginate(b, h), Paginator.paginate(b, h, notes = notes(3, at = emptyMap())))
    }
}
