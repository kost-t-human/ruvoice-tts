package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.book.*
import ru.kost.ruvoice.text.WordForms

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
        assertEquals("само слово, с которого ищут дальше, не в счет", listOf(starts[1] + 40, starts[2] + 15), s.after(starts[1] + 4 + 1, 20).map { it.offset })
        val first = s.before(here, 1)
        assertEquals("следующая порция", listOf(starts[0]), s.before(first.last().offset, 20).map { it.offset })
    }

    @Test fun fromStartStopsAtPlace() {
        val s = BookSearch(doc, "елк"); val here = starts[1] + 10
        assertEquals(listOf(starts[0], starts[1] + 4), s.after(0, 20, here).map { it.offset })
        assertEquals("следующая порция", listOf(starts[1] + 4), s.after(starts[0] + 1, 20, here).map { it.offset })
        assertTrue(s.after(0, 20, 0).isEmpty())
    }

    @Test fun pastQueries() {
        assertEquals(listOf("Елка", "кот"), SearchPast.with(listOf("кот", "ёлка"), "  Елка "))
        assertEquals(listOf("кот"), SearchPast.with(listOf("кот"), "  "))
        assertEquals((12 downTo 3).map { "$it" }, (1..12).fold(emptyList<String>()) { l, i -> SearchPast.with(l, "$i") })
    }

    @Test fun snippetKeepsWordsWhole() {
        val h = BookSearch(doc, "зимний").after(0, 5).single()
        assertEquals("зимний", at(h))
        assertTrue(h.snippet, h.snippet.startsWith("…") && !h.snippet.startsWith("… "))
        assertTrue(h.snippet, h.snippet.trimEnd('…', '.').split(' ').all { it.trimStart('…') in texts[2].trimEnd('.').split(' ', '\u00A0') || '\u00A0' in it })
    }

    /** "Где было раньше": слово в любом падеже, но целиком, и без чужих слов с тем же началом. */
    @Test fun wordInAnyCase() {
        fun book(vararg t: String): BookDoc { var off = 0; return BookDoc("t", "a", "ru", listOf(Chapter("c", t.map { s -> Para(ParaKind.TEXT, s, emptyList(), emptyList(), off).also { off += s.length + 1 } })), emptyMap(), null) }
        fun found(word: String, vararg t: String) = BookSearch(book(*t), "", WordForms.all(word.lowercase())).after(0, 20).map(::at)
        assertEquals(listOf("Анна", "АННЫ", "Анну"), found("Анной", "Желанный гость, Жанна и Анна.", "АННЫ нет, аннотация есть, Анну ждут."))
        assertEquals(listOf("Иванов", "Ива\u00ADнова"), found("Иванову", "Иван и Иванов.", "Иванович, Ива\u00ADнова."))
        assertEquals(listOf("Ровнин", "Ровниной"), found("Ровнину", "Ровно в пять Ровнин пришел к Ровниной."))
        assertEquals(listOf("Болконский", "Болконской"), found("Болконским", "Князь Болконский о Болконской."))
        assertEquals("апостроф в книге другой", listOf("О’Брайен"), found("О'Брайен", "Вошел О’Брайен."))
        assertEquals("беглая гласная", listOf("Павел"), found("Павла", "Павлины и Павел."))
        assertEquals(listOf("Дуня"), found("Дуне", "Дунай, Дуня"))
        assertEquals("слово без падежей", listOf("говорил"), found("говорил", "Он говорил, она говорит"))
        assertEquals(listOf("Анн", "Иванов", "Ровнин", "Болконск", "Павл", "говорил", "Anna"), listOf("Анной", "Иванову", "Ровнину", "Болконского", "Павла", "говорил", "Anna").map(WordForms::stem))
    }

    @Test fun nothingAndStop() {
        assertTrue(BookSearch(doc, "   ").after(0, 5).isEmpty())
        assertTrue(BookSearch(doc, "собака").before(doc.length, 5).isEmpty())
        assertTrue(BookSearch(doc, "елк") { true }.after(0, 5).isEmpty())
    }

    private val noted = run {
        fun p(t: String, at: Int, vararg n: NoteRef) = Para(ParaKind.TEXT, t, emptyList(), n.toList(), at)
        BookDoc("", "", "ru", listOf(Chapter("", listOf(p("Слово феномен[1] тут.", 0, NoteRef(16, "a", "[1]")), p("Ещё раз[1] и два[2].", 22, NoteRef(10, "a", "[1]"), NoteRef(19, "b", "[2]"))))),
            mapOf("a" to listOf(p("Феномен - явление.", 0)), "b" to listOf(p("[2] Ноумен, не феномен и не феноменология.", 0)), "c" to listOf(p("Феномен без метки.", 0))), null)
    }

    @Test fun notesAreSearched() {
        val s = BookSearch(noted, "феномен"); val hits = s.after(0, 20)
        assertEquals(listOf(6 to false, 13 to true, 38 to true), hits.map { it.offset to it.note }); assertEquals("Феномен", at(hits[1]))
        assertEquals(listOf(38, 13, 6), s.before(100, 20).map { it.offset }); assertEquals(listOf(38), s.after(14, 20).map { it.offset })
        assertEquals("метка и сноска с одним местом - одна запись", listOf(13), BookSearch(noted, "[1]").after(0, 20).map { it.offset }.take(1)); assertEquals(1, BookSearch(noted, "[2]").after(0, 20).size)
        assertEquals("слово книги ищется только в тексте", listOf(6), BookSearch(noted, "", setOf("феномен")).after(0, 20).map { it.offset })
    }

    @Test fun notesAreListed() = assertEquals(listOf(13 to "[1] Феномен - явление.", 38 to "[2] Ноумен, не феномен и не феноменология."), ReaderRules.notes(noted, false).map { it.offset to it.text })
}
