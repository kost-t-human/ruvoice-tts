package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Деление на главы по заголовкам из текста и по образцу (просьба 27.12.2026). */
class HeadLikeTest {
    private val body = "Он шел по улице и думал о своем, пока не стемнело."
    private fun p(t: String, kind: ParaKind = ParaKind.TEXT, bold: Boolean = false) = Para(kind, t, if (bold) listOf(StyleSpan(0, t.length, Style.BOLD)) else emptyList(), emptyList(), 0)
    private fun doc(vararg cs: Pair<String, List<Para>>, title: String = "Книга"): BookDoc {
        var off = 0
        return BookDoc(title, "", "ru", cs.map { (t, ps) -> Chapter(t, ps.map { p -> p.copy(start = off).also { off += p.text.length + 1 } }) }, emptyMap(), null, images = mapOf(0 to ImageRef("k", "")))
    }
    private fun one(vararg ts: String) = doc("" to ts.map { p(it) })
    private fun names(d: BookDoc) = d.toc.map { it.title }
    /** Деление трогает только главы. */
    private fun kept(a: BookDoc, b: BookDoc) { assertEquals(a.chapters.flatMap { it.paras }, b.chapters.flatMap { it.paras }); assertEquals(a.length, b.length); assertEquals(a.images, b.images) }

    @Test fun splitsPlainHeads() {
        val d = one("Предисловие автора.", body, "Глава 1", body, "Глава 2. Лес", body, "Глава 3", body, "Эпилог", body)
        val r = HeadLike.auto(d); assertEquals(listOf("Книга", "Глава 1", "Глава 2. Лес", "Глава 3", "Эпилог"), names(r)); kept(d, r)
        assertEquals(listOf("I", "II", "III"), names(HeadLike.auto(one("I", body, "II", body, "III", body))))
        assertEquals("римские внутри глав", listOf("Глава 1", "Глава 2"), names(HeadLike.auto(one("Глава 1", "I", body, "II", body, "Глава 2", "I", body))))
        assertEquals("часть с главой", listOf("Часть 1. Глава 1", "Глава 2", "Часть 2. Глава 3"), names(HeadLike.auto(one("Часть 1", "Глава 1", body, "Глава 2", body, "Часть 2", "Глава 3", body))))
    }

    @Test fun leavesOwnChapters() {
        val d = doc("Начало" to listOf(p("Начало", ParaKind.TITLE), p("Глава 1"), p(body)), "Конец" to listOf(p("Конец", ParaKind.TITLE), p("Глава 2"), p(body)))
        assertSame(d, HeadLike.auto(d))
        for (t in listOf(one(body, "Глава 1", body), one("Содержание", "Глава 1", "Глава 2", "Глава 3", body, body))) assertSame(t, HeadLike.auto(t))
    }

    /** Оглавление текстом в начале: за ним сразу первая глава. */
    @Test fun skipsPrintedToc() = assertEquals(listOf("Книга", "Глава 1", "Глава 2", "Глава 3"), names(HeadLike.auto(one("Содержание", "Глава 1. Лес", "Глава 2. Дом", "Глава 3. Река", "Глава 1", body, "Глава 2", body, "Глава 3", body))))

    /** Название книги перед первой главой своей главой не становится; картинка и пустая строка заголовкам не мешают. */
    @Test fun titleStays() {
        val d = doc("Книга" to listOf(p("Книга", ParaKind.TITLE), p("", ParaKind.IMAGE), p("Глава 1"), p(body), p("Глава 2"), p(body)))
        val r = HeadLike.auto(d); assertEquals(listOf("Глава 1", "Глава 2"), names(r)); assertEquals(0, r.toc[0].start); kept(d, r)
    }

    @Test fun bySample() {
        fun texts(d: BookDoc, s: String) = HeadLike.find(d, s).map { at -> d.chapters.flatMap { it.paras }.first { it.start == at }.text }
        val word = one("Глава первая", body, "ГЛАВА 2", body, "Часть 3", body); assertEquals(listOf("Глава первая", "ГЛАВА 2"), texts(word, "Глава первая"))
        val day = one("День 1", body, "День 2. Утро", body, "День был 3 раза хорош", "день 15", body); assertEquals(listOf("День 1", "День 2. Утро", "день 15"), texts(day, "День 1"))
        val bare = one("1", body, "2", "3 дня спустя они ушли.", "3", body, "1812"); assertEquals(listOf("1", "2", "3", "1812"), texts(bare, "2"))
        val bold = doc("" to listOf(p("Утро", bold = true), p(body), p("Вечер", bold = true), p(body, bold = true), p("Ночь"))); assertEquals(listOf("Утро", "Вечер", body), texts(bold, "Утро"))
        val sub = doc("" to listOf(p("Лес", ParaKind.SUBTITLE), p(body), p("Река", ParaKind.SUBTITLE))); assertEquals(listOf("Лес", "Река"), texts(sub, "Лес"))
        val same = one("Из дневника", body, "Из  дневника ", body); assertEquals(2, texts(same, "Из дневника").size)
        assertEquals(emptyList<String>(), texts(same, "Нет такого"))
        val r = HeadLike.apply(day, "День 1"); assertEquals(listOf("День 1", "День 2. Утро", "день 15"), names(r)); kept(day, r)
        for (s in listOf("", " ", "Нет такого")) assertSame(day, HeadLike.apply(day, s))
    }

    /** Заголовки файла остаются: части, послесловие. Длинная глава по-прежнему режется для верстки. */
    @Test fun keepsFileHeads() {
        val d = doc("Часть 1" to listOf(p("Часть 1", ParaKind.TITLE), p("День 1"), p(body), p("День 2"), p(body)), "Послесловие" to listOf(p("Послесловие", ParaKind.TITLE), p(body)))
        val r = HeadLike.apply(d, "День 1"); assertEquals(listOf("Часть 1. День 1", "День 2", "Послесловие"), names(r)); kept(d, r)
        val long = one(*(listOf("День 1") + List(2000) { body } + listOf("День 2", body)).toTypedArray()); val l = HeadLike.apply(long, "День 1")
        assertEquals(listOf("День 1", "День 2"), names(l)); assertTrue(l.chapters.size > 2); kept(long, l)
    }

    /** Весь путь: fb2 одной секцией. */
    @Test fun fromFb2() {
        val fb2 = "<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook><description><title-info><book-title>Книга</book-title><lang>ru</lang></title-info></description><body><section>" +
            (1..5).joinToString("") { "<p>Глава $it</p><p>$body</p>" } + "</section></body></FictionBook>"
        assertEquals((1..5).map { "Глава $it" }, names(BookParser.parse(fb2.toByteArray(), "k.fb2")))
    }
}
