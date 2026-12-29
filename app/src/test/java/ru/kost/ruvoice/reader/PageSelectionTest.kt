package ru.kost.ruvoice.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind

/** Выделение на странице: слово, края, текст через абзацы. */
class PageSelectionTest {
    private var at = 0
    private fun chapter(vararg ps: Pair<ParaKind, String>) = Chapter(ps[0].second, ps.map { (k, t) -> Para(k, t, emptyList(), emptyList(), at).also { at += t.length + 1 } })
    private val doc = BookDoc("Туман", "", "ru", listOf(
        chapter(ParaKind.TITLE to "Глава 1", ParaKind.TEXT to "Кто-то во\u00ADшел в 1945 году.", ParaKind.IMAGE to "", ParaKind.TEXT to "Раз - два, три."),
        chapter(ParaKind.TITLE to "Глава 2", ParaKind.SCENE to "", ParaKind.TEXT to "Утро. Дом А0-01, 25-го.")), emptyMap(), null)
    private fun of(s: String) = doc.chapters.flatMap { it.paras }.first { s in it.text }.let { p -> (p.start + p.text.indexOf(s)).let { it until it + s.length } }
    private fun word(at: Int) = PageSelection.word(doc, at)

    @Test fun word() {
        for (i in of("Кто-то")) assertEquals("$i", of("Кто-то"), word(i))
        assertEquals("мягкий перенос внутри", of("во\u00ADшел"), word(of("шел").first))
        assertEquals("касание по правой половине последней буквы", of("Раз"), word(of("Раз").last + 1))
        assertEquals("число", of("1945"), word(of("1945").first + 1))
        for (w in listOf("А0-01", "25-го")) assertEquals(of(w), word(of(w).first + 2))
        assertNull("пробел", word(of(" два").first)); assertNull("тире", word(of("- ").first))
        assertNull("картинка", word(doc.chapters[0].paras[2].start)); assertNull("смена сцены", word(doc.chapters[1].paras[1].start))
    }

    @Test fun edges() {
        fun move(s: IntRange, end: Boolean, to: Int) = PageSelection.move(s, end, to, 500_000)
        assertEquals(10..24 to true, move(10..19, true, 25)); assertEquals(5..19 to false, move(10..19, false, 5))
        assertEquals("конец левее начала", 5..9 to false, move(10..19, true, 5)); assertEquals("начало правее конца", 20..29 to true, move(10..19, false, 30))
        assertEquals("пусто не бывает", 10..10 to true, move(10..19, true, 10)); assertEquals(19..19 to false, move(10..19, false, 20))
        assertEquals("предел", 10 until 10 + PageSelection.MAX to true, move(10..19, true, 400_000))
        assertEquals("предел назад", 300_001 - PageSelection.MAX..300_000 to false, move(299_990..300_000, false, 0))
        assertEquals("предел и смена ролей", 300_000 - PageSelection.MAX..299_999 to false, move(300_000..300_010, true, 0))
        assertEquals("за концом книги", 10..99 to true, PageSelection.move(10..19, true, 500, 100)); assertEquals(0..19 to false, PageSelection.move(10..19, false, -5, 100))
    }

    @Test fun growsByWords() {
        val w = of("1945")
        fun grow(to: Int) = PageSelection.grow(doc, w, to)
        assertEquals(w, grow(w.first + 1)); assertEquals(w.first..of("году").last, grow(of("году").first + 1))
        assertEquals("назад", of("во\u00ADшел").first..w.last, grow(of("шел").first))
        assertEquals("на пробеле - по последнее пройденное", w.first..of("Раз").last, grow(of("- ").first))
        assertEquals("назад на пробеле", of("два").first..of("три").last, PageSelection.grow(doc, of("три"), of(" два").first))
        assertEquals("другая глава", w.first..of("Утро").last, grow(of("Утро").first + 2))
        assertEquals("картинка - по конец абзаца перед ней", w.first..of("году.").last, grow(doc.chapters[0].paras[2].start))
    }

    @Test fun text() {
        fun text(a: String, b: String) = PageSelection.text(doc, of(a).first..of(b).last)
        assertEquals("вошел в", text("во\u00ADшел", " в ").trimEnd())
        assertEquals("ровно выделенное", " в ", text(" в ", " в "))
        assertEquals("то-то вошел в 1945 году.\nРаз - ", text("то", "- "))
        assertEquals("через главу, без \"* * *\"", "три.\nГлава 2\nУтро", text("три", "Утро"))
        assertEquals("одна картинка", "", doc.chapters[0].paras[2].start.let { PageSelection.text(doc, it..it) })
        assertEquals("конец абзаца", "году.", PageSelection.text(doc, of("году.").let { it.first..it.last + 1 }))
    }

    @Test fun single() {
        fun one(s: String) = PageSelection.single(doc, of(s))
        assertTrue(one("Кто-то")); assertTrue(one("во\u00ADшел"))
        for (s in listOf("Раз - два", "три.", "1945", "Кто", " в")) assertFalse(s, one(s))
    }

    /** Фраза для замены: от двух до пяти слов подряд, задетое слово целиком; через точку, скобку и абзац - нет. */
    @Test fun phrase() {
        val p = Para(ParaKind.TEXT, "Он видел старый, ржавый замок на горе. Кто-то вышел (тихо).", emptyList(), emptyList(), 50); val next = Para(ParaKind.TEXT, "Утро", emptyList(), emptyList(), 50 + p.text.length + 1)
        val d = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(p, next))), emptyMap(), null)
        fun of(s: String) = (50 + p.text.indexOf(s)).let { PageSelection.phrase(d, it until it + s.length)?.word }
        assertEquals("видел старый", of("видел старый")); assertEquals("задетые и знаки", "старый, ржавый", of("рый, ржав")); assertEquals("замок на горе", of(" замок на горе."))
        assertEquals("Он видел старый, ржавый замок", of("Он видел старый, ржавый замок")); assertNull("шесть", of("Он видел старый, ржавый замок на"))
        assertNull("одно слово", of("старый")); assertNull(of("горе. Кто-то")); assertNull(of("вышел (тихо"))
        assertNull("два абзаца", PageSelection.phrase(d, 50 + p.text.indexOf("Кто")..next.start + 2)); assertNull(PageSelection.phrase(d, next.start..next.start + 3))
    }
}
