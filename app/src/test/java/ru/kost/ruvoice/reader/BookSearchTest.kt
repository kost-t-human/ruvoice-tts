package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.book.*

class BookSearchTest {
    private val texts = listOf("Ёлка стояла у окна.", "Под елкой лежал подарок, а рядом другая ЕЛКА.", "Кот смотрел на\u00A0ёлку и молчал весь этот длинный зимний вечер, пока не погасли свечи.", "Утро.")
    private val doc = run {
        var off = 0
        BookDoc("t", "a", "ru", listOf(Chapter("c", texts.map { t -> Para(ParaKind.TEXT, t, emptyList(), emptyList(), off).also { off += t.length + 1 } })), emptyMap(), null)
    }
    private val starts = doc.chapters[0].paras.map { it.start }
    private fun at(h: BookSearch.Hit) = h.snippet.substring(h.mark)

    @Test fun ignoresCaseAndYo() {
        val hits = BookSearch(doc, " елк").after(0, 20)
        assertEquals(listOf(starts[0], starts[1] + 4, starts[1] + 40, starts[2] + 15), hits.map { it.offset })
        assertEquals(listOf("Ёлк", "елк", "ЕЛК", "ёлк"), hits.map(::at))
        assertEquals("неразрывный пробел - пробел", 1, BookSearch(doc, "на  ЕЛКУ").after(0, 20).size)
    }

    @Test fun backwardFromPlaceNearestFirst() {
        val s = BookSearch(doc, "елк")
        val here = starts[1] + 10
        assertEquals(listOf(starts[1] + 4, starts[0]), s.before(here, 20).map { it.offset })
        assertEquals("дальше по книге только по просьбе", listOf(starts[1] + 40, starts[2] + 15), s.after(here, 20).map { it.offset })
        val first = s.before(here, 1)
        assertEquals("следующая порция", listOf(starts[0]), s.before(first.last().offset, 20).map { it.offset })
    }

    @Test fun snippetKeepsWordsWhole() {
        val h = BookSearch(doc, "зимний").after(0, 5).single()
        assertEquals("зимний", at(h))
        assertTrue(h.snippet, h.snippet.startsWith("…") && !h.snippet.startsWith("… "))
        assertTrue(h.snippet, h.snippet.trimEnd('…', '.').split(' ').all { it.trimStart('…') in texts[2].trimEnd('.').split(' ', '\u00A0') || '\u00A0' in it })
    }

    @Test fun nothingAndStop() {
        assertTrue(BookSearch(doc, "   ").after(0, 5).isEmpty())
        assertTrue(BookSearch(doc, "собака").before(doc.length, 5).isEmpty())
        assertTrue(BookSearch(doc, "елк") { true }.after(0, 5).isEmpty())
    }
}
