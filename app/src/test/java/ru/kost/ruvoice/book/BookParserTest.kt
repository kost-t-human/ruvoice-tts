package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BookParserTest {
    private fun fb2(body: String, desc: String = "", enc: String = "utf-8") =
        """<?xml version="1.0" encoding="$enc"?><FictionBook xmlns:l="http://www.w3.org/1999/xlink"><description><title-info>$desc</title-info></description>$body</FictionBook>"""
    private fun parse(s: String, enc: String = "utf-8") = BookParser.parse(s.toByteArray(charset(enc)), "a.fb2")

    @Test fun fb2Structure() {
        val doc = parse(fb2("""<body>
            <section><title><p>Глава 1</p></title><epigraph><p>Э</p><text-author>А</text-author></epigraph>
            <p>Текст <emphasis>курсив</emphasis> и <strong>жир</strong>.</p>
            <poem><stanza><v>строка1</v><v>строка2</v></stanza></poem><cite><p>Ц</p></cite><subtitle>П</subtitle><image l:href="#i1"/></section>
            <section><title><p>Глава 2</p></title><p>Второй.</p></section></body>""",
            "<book-title>Т</book-title><author><first-name>И</first-name><last-name>Ф</last-name></author>"))
        assertEquals("Т", doc.title); assertEquals("И Ф", doc.author)
        assertEquals(2, doc.chapters.size)
        assertEquals("Глава 1", doc.chapters[0].title)
        val ps = doc.chapters[0].paras
        assertEquals(listOf(ParaKind.TITLE, ParaKind.EPIGRAPH, ParaKind.AUTHOR, ParaKind.TEXT, ParaKind.POEM, ParaKind.POEM,
            ParaKind.CITE, ParaKind.SUBTITLE, ParaKind.IMAGE), ps.map { it.kind })
        assertEquals(listOf(StyleSpan(6, 12, Style.ITALIC), StyleSpan(15, 18, Style.BOLD)), ps[3].styles)
        assertEquals("", ps.last().text)
    }

    @Test fun fb2Notes() {
        val doc = parse(fb2("""<body><section><p>Слово<a l:href="#n1" type="note">[1]</a> дальше.</p></section></body>
            <body name="notes"><section id="n1"><title><p>1</p></title><p>Текст сноски.</p></section></body>"""))
        val p = doc.chapters[0].paras[0]
        assertEquals("Слово[1] дальше.", p.text)
        assertEquals(listOf(NoteRef(8, "n1", "[1]")), p.notes)
        assertEquals(listOf("Текст сноски."), doc.notes["n1"]!!.map { it.text })
        assertEquals(p.text.length + 1, doc.length)
    }

    @Test fun noteRefMissingIgnored() {
        val doc = parse(fb2("""<body><section><p>Слово<a l:href="#n9" type="note">*</a>.</p></section></body>"""))
        assertEquals(listOf(NoteRef(6, "n9", "*")), doc.chapters[0].paras[0].notes)
        assertNull(doc.notes["n9"])
    }

    @Test fun cp1251Fb2() {
        val doc = parse(fb2("<body><section><p>Привет.</p></section></body>", enc = "windows-1251"), "windows-1251")
        assertEquals("Привет.", doc.chapters[0].paras.last().text)
    }

    @Test fun fb2WithoutSections() {
        val doc = parse(fb2("<body><p>А</p><p>Б</p></body>"))
        assertEquals(1, doc.chapters.size)
        assertEquals("", doc.chapters[0].title)
        assertEquals(listOf(ParaKind.TEXT, ParaKind.TEXT), doc.chapters[0].paras.map { it.kind })
    }

    @Test fun startOffsets() {
        fun p(t: String, s: Int) = Para(ParaKind.TEXT, t, emptyList(), emptyList(), s)
        val doc = BookDoc("", "", "ru", listOf(Chapter("", listOf(p("аб", 0), p("в", 3))), Chapter("", listOf(p("где", 5)))), emptyMap(), null)
        assertEquals(9, doc.length)
        assertEquals(0 to 1, doc.paraAt(4))
        assertEquals(1 to 0, doc.paraAt(5))
        assertEquals(0 to 0, doc.paraAt(0))
        val a = BookDoc("", "", "ru", emptyList(), emptyMap(), byteArrayOf(1))
        assertEquals(a, BookDoc("", "", "ru", emptyList(), emptyMap(), byteArrayOf(1)))
    }

    @Test fun langFromFb2() {
        assertEquals("uk", parse(fb2("<body><p>А</p></body>", "<lang>uk</lang>")).lang)
        assertEquals("ru", parse(fb2("<body><p>А</p></body>")).lang)
    }

    @Test fun hugeParagraphFb2() {
        val sentence = "Это предложение. "
        val first = sentence.repeat(130)           // 2210 символов
        val text = first + "<emphasis>курсив</emphasis> " + sentence.repeat(160)
        val doc = parse(fb2("<body><section><p>$text</p></section></body>"))
        val ps = doc.chapters[0].paras
        assertTrue(ps.size >= 3)
        assertTrue(ps.all { it.text.length <= 2000 })
        val sp = ps.first { it.styles.isNotEmpty() }
        val s = sp.styles.single()
        assertEquals("курсив", sp.text.substring(s.start, s.end))
        // сквозные смещения подряд
        assertEquals(ps.runningFold(0) { a, p -> a + p.text.length + 1 }.dropLast(1), ps.map { it.start })
    }

    @Test fun longChapterSplit() {
        val p = "а".repeat(500)
        val doc = parse(fb2("<body><section><title><p>Глава</p></title>" + "<p>$p</p>".repeat(299) + "</section></body>"))
        assertEquals(listOf("Глава", "Глава (2)", "Глава (3)"), doc.chapters.map { it.title })
        assertTrue(doc.chapters.all { c -> c.paras.sumOf { it.text.length } <= 60_000 })
        assertEquals(300, doc.chapters.sumOf { it.paras.size })
        val all = doc.chapters.flatMap { it.paras }
        assertEquals(all.runningFold(0) { a, q -> a + q.text.length + 1 }.dropLast(1), all.map { it.start })
    }

    @Test fun txtParagraphs() {
        val doc = BookParser.parse("Первый.\n\nВторой.\n".toByteArray(), "x.txt")
        assertEquals("x", doc.title)
        assertEquals(listOf("Первый.", "Второй."), doc.chapters.single().paras.map { it.text })
    }
}
