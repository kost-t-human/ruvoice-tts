package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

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

    @Test fun fb2Comment() {
        val doc = parse(fb2("<body><section><p>До <!-- a > b --> после.</p></section></body>"))
        assertEquals("До после.", doc.chapters[0].paras[0].text)
    }

    /** Лишние пробелы самой книги разбор не трогает: их прячет настройка (Spaces). */
    @Test fun spaceBeforeSignKept() {
        val s = "Собака , а потом « кот » ."
        assertEquals(s, parse(fb2("<body><section><p>$s</p></section></body>")).chapters[0].paras[0].text)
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

    /** Книга одним абзацем: куски до 2000 знаков, ничего не потеряно, и время растет с длиной, а не с ее квадратом (4 МБ шли 7 с). */
    @Test(timeout = 20_000) fun hugeParagraph() {
        for (word in listOf("слово ", "Слово за словом. ", "слово")) {
            val text = word.repeat(4_000_000 / word.length).trim()
            val parts = BookParser.splitPara(ParaKind.TEXT, text, emptyList(), emptyList())
            assertTrue(word, parts.all { it.text.length in 1..2000 })
            assertEquals(word, text.replace(" ", ""), parts.joinToString("") { it.text }.replace(" ", ""))
            if ('.' in word) assertTrue("по предложениям", parts.all { it.text.endsWith(".") })
        }
    }

    /** Незакрытый тег или комментарий в конце тела не уводит разбор в следующее. */
    @Test fun brokenTailStaysInBody() {
        for (tail in listOf("<p", "<!-- обрыв", "хвост")) {
            val doc = parse(fb2("""<body><section><p>Слово<a l:href="#n1" type="note">1</a>.</p></section>$tail</body><body name="notes"><section id="n1"><p>Сноска.</p></section></body>"""))
            assertEquals(tail, listOf("Слово1."), doc.chapters.flatMap { it.paras }.map { it.text }.filter { it != "хвост" })
            assertEquals(tail, listOf("Сноска."), doc.notes["n1"]!!.map { it.text })
        }
    }

    /** Порча и вольности настоящих файлов: скобка в тексте и в атрибуте, незакрытый заголовок, текст без <p>, язык с регионом. */
    @Test fun looseFb2() {
        fun texts(body: String) = parse(fb2("<body>$body</body>")).chapters.map { c -> c.title to c.paras.filter { it.kind != ParaKind.IMAGE }.map { it.text } }
        assertEquals(listOf("" to listOf("Если x < 5, то <<Мир>> сказал.", "Дальше.")), texts("<section><p>Если x < 5, то <<Мир>> сказал.</p><p>Дальше.</p></section>"))
        assertEquals(listOf("" to listOf("До. После.")), texts("<section><p>До. <a l:href=\"#a\" title=\"Цена > 100\"></a>После.</p></section>"))
        texts("<section><title><p>Глава 1</p>" + "<p>Шел дождь, и никто не вышел.</p>".repeat(200) + "</section>").single().let { (t, p) -> assertTrue("название ${t.length}", t.startsWith("Глава 1") && t.length < 400); assertEquals(201, p.size) }
        assertEquals("кавычка без пары", listOf("" to listOf("Он \"сказал\".")), texts("<section><p id=\"a>Он \"сказал\".</p></section>"))
        assertEquals(listOf("Первая", "Вторая"), texts("<section><title><p>Первая</p><p>А.</p></section><section><title><p>Вторая</p></title><p>Б.</p><p>В.</p></section>").map { it.first.substringBefore(" ") })
        assertEquals(listOf(ParaKind.TITLE, ParaKind.TEXT, ParaKind.TEXT), parse(fb2("<body><section><title><p>Первая</p></section><section><title><p>Вторая</p></title><p>Б.</p><p>В.</p></section></body>")).chapters.last().paras.map { it.kind })
        assertEquals(listOf("Глава 1" to listOf("Глава 1", "Текст раз.", "Текст два.", "Абзац.")), texts("<section><title>Глава 1</title>Текст раз.<empty-line/>Текст два.<p>Абзац.</p></section>"))
    }

    /** Язык записывают по-разному, а код нужен один, в любом формате. */
    @Test fun langCodes() {
        for ((l, want) in listOf("ru-RU" to "ru", "uk_UA" to "uk", " RU " to "ru", "be_BY" to "be", "ukr" to "uk", "bel" to "be", "rus" to "ru", "eng-US" to "en", "de" to "de", "" to "ru", "und" to "ru", "mul" to "ru")) {
            assertEquals("fb2 $l", want, parse(fb2("<body><section><p>А.</p></section></body>", "<lang>$l</lang>")).lang)
            assertEquals("epub $l", want, BookParser.parse(zip("c.xhtml" to xhtml("<p>А.</p>"), "content.opf" to opf("c").replace("<metadata>", "<metadata><dc:language>$l</dc:language>")), "b.epub").lang)
            assertEquals("html $l", want, BookParser.parse("<html lang=\"$l\"><body><p>River.</p></body></html>".toByteArray(), "a.html").lang)
        }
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
        assertEquals(listOf("Глава", "Глава", "Глава"), doc.chapters.map { it.title })
        assertEquals(listOf(false, true, true), doc.chapters.map { it.part })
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

    private fun zip(vararg files: Pair<String, String>): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z -> for ((n, c) in files) { z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        return bo.toByteArray()
    }
    private fun xhtml(body: String) = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>X</title></head><body>$body</body></html>"""
    private fun opf(vararg ids: String) = """<package><metadata><dc:title>Книга</dc:title><dc:creator>Автор</dc:creator></metadata><manifest>""" +
        ids.joinToString("") { """<item id="$it" href="$it.xhtml" media-type="application/xhtml+xml"/>""" } +
        """</manifest><spine>""" + ids.joinToString("") { """<itemref idref="$it"/>""" } + "</spine></package>"

    private fun glossary(body: String) = BookParser.parse(zip("c.xhtml" to xhtml("<h1>Г</h1><p>А.</p>$body"), "content.opf" to opf("c")), "b.epub")

    @Test fun glossaryList() {
        val doc = glossary("""<section epub:type="backmatter glossary" role="doc-glossary"><h2>Словарик</h2><dl epub:type="glossary">
            <dt><dfn>Аз</dfn></dt><dd><p>Первая
            &amp; главная.</p><p>Буква.</p></dd>
            <dt>Веди</dt><dt>Ве&#173;дение</dt><dd>Знание.</dd><dd>Буква.</dd><dt>Пусто</dt></dl></section>""")
        assertEquals(listOf(Term("Аз", "Первая & главная. Буква."), Term("Веди", "Знание.\nБуква."), Term("Ведение", "Знание.\nБуква.")), doc.glossary)
        assertTrue("раздел остался в книге", doc.chapters.flatMap { it.paras }.any { "главная" in it.text })
    }

    /** Много слов с одним длинным объяснением: оно обрезано и в памяти одно. */
    @Test fun glossaryManyWordsOneText() {
        val got = glossary("<dl epub:type=\"glossary\">" + (1..200).joinToString("") { "<dt>Слово $it</dt>" } + "<dd>" + "Объяснение. ".repeat(20_000) + "</dd></dl>").glossary
        assertEquals(200, got.size); assertEquals(4000, got[0].text.length); assertTrue(got.all { it.text === got[0].text })
    }

    @Test fun glossaryUnclosedTags() = assertEquals(listOf(Term("Аз", "Первая."), Term("Буки", "Вторая.")),
        glossary("""<dl epub:type="glossary"><dt>Аз<dd>Первая.<dt>Буки<dd>Вторая.</dl>""").glossary)

    @Test fun glossaryByDfn() = assertEquals(listOf(Term("Аз", "первая буква."), Term("Буки", "Дальше буки."), Term("веди", "Есть и веди.")),
        glossary("""<div role="doc-glossary"><p><dfn>Аз</dfn> — первая буква.</p><p><b><dfn>Буки</dfn></b></p><p>Дальше буки.</p><p>Есть и <dfn>веди</dfn>.</p><p><dfn>Глаголь</dfn></p></div>""").glossary)

    @Test fun noGlossary() {
        assertEquals(emptyList<Term>(), glossary("<dl><dt>Имя</dt><dd>Не словарик.</dd></dl>").glossary)
        assertEquals("ссылка и отсылка", emptyList<Term>(), glossary("""<p><a epub:type="glossary" href="x.xhtml">Словарик</a> <a epub:type="glossref">аз</a> glossary</p>""").glossary)
        val long = List(3) { Term("$it", "х".repeat(400_000)) }
        assertEquals("повторы и общая длина", long.take(2), Glossary.fit(long.flatMap { listOf(it, it) }))
    }

    @Test fun epubSpineOrder() {
        val e = zip("c1.xhtml" to xhtml("<h1>Глава 1</h1><p>Один.</p>"), "c2.xhtml" to xhtml("<h1>Глава 2</h1><p>Два.</p>"), "content.opf" to opf("c2", "c1"))
        val doc = BookParser.parse(e, "b.epub")
        assertEquals(listOf("Глава 2", "Глава 1"), doc.chapters.map { it.title })
        assertEquals("Книга", doc.title); assertEquals("Автор", doc.author)
    }

    /** Глава находится, как бы ее имя ни записали в opf: плюс, амперсанд, голый процент, чужой регистр, расширение xml. */
    @Test fun epubChapterNames() {
        for ((href, file) in listOf("b+c.xhtml" to "b+c.xhtml", "b&amp;c.xhtml" to "b&c.xhtml", "100%.xhtml" to "100%.xhtml", "b%20c.xhtml" to "b c.xhtml", "Text/B.xhtml" to "text/b.xhtml", "b.xml" to "b.xml")) {
            val opf = opf("a", "b").replace("href=\"b.xhtml\"", "href=\"$href\"")
            val doc = BookParser.parse(zip("a.xhtml" to xhtml("<h1>Один</h1><p>Первая.</p>"), file to xhtml("<h1>Два</h1><p>Вторая.</p>"), "content.opf" to opf), "b.epub")
            assertEquals(href, listOf("Один", "Два"), doc.chapters.map { it.title })
        }
    }

    /** Проценты бывают и в самих именах файлов архива: главы, оглавление, сноски и картинки на месте. */
    @Test fun epubPercentInEntryNames() {
        val opf = """<package><metadata><dc:title>Книга</dc:title><meta name="cover" content="p"/></metadata><manifest><item id="a" href="ch%201.xhtml"/><item id="b" href="ch%202.xhtml"/><item id="n" href="no%20tes.xhtml"/>
            <item id="p" href="p%201.png"/><item id="ncx" href="to%20c.ncx" media-type="application/x-dtbncx+xml"/></manifest><spine><itemref idref="a"/><itemref idref="b"/><itemref idref="n"/></spine></package>"""
        val ncx = "<ncx><navMap>" + listOf("Первая" to "ch%201.xhtml", "Вторая" to "ch%202.xhtml#x").joinToString("") { (t, s) -> "<navPoint><navLabel><text>$t</text></navLabel><content src=\"$s\"/></navPoint>" } + "</navMap></ncx>"
        val b = zip("O%20E/ch%201.xhtml" to xhtml("<p>Один<a epub:type=\"noteref\" href=\"no%20tes.xhtml#n1\">1</a>.</p><p><img src=\"p%201.png\" alt=\"Дом\"/></p>"), "O%20E/ch%202.xhtml" to xhtml("<p id=\"x\">Два.</p>"),
            "O%20E/no%20tes.xhtml" to xhtml("<aside epub:type=\"footnote\" id=\"n1\"><p>Сноска.</p></aside>"), "O%20E/p%201.png" to "картинка", "O%20E/to%20c.ncx" to ncx, "O%20E/content.opf" to opf)
        val doc = BookParser.parse(b, "b.epub")
        assertEquals(listOf("Первая", "Вторая"), doc.chapters.map { it.title }); assertEquals("картинка", doc.cover?.let { String(it) })
        assertEquals(listOf("Сноска."), doc.notes[doc.chapters[0].paras[0].notes.single().id]!!.map { it.text })
        BookZip(b).use { z -> assertEquals("картинка", String(z.read(z.find(doc.images.values.single().key)!!))) }
        assertEquals("тот же текст без разметки", listOf("Один1.", "Два."), ru.kost.ruvoice.Book.text(b).lines().map { it.trim() }.filter { it.endsWith(".") }.take(2))
        // лежат и "a b", и "a%20b" - каждое имя ведет к своему
        BookZip(zip("a b" to "1", "a%20b" to "2")).use { z -> assertEquals(listOf("a b", "a%20b"), listOf("a b", "a%20b").map { z.find(it)?.name }) }
    }

    @Test fun cdataAndOpenParagraphs() {
        fun fb2(body: String) = BookParser.parse("<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook><body><section>$body</section></body></FictionBook>".toByteArray(), "b.fb2").chapters.flatMap { it.paras }.map { it.text }
        assertEquals(listOf("До Два < слова после"), fb2("<p>До <![CDATA[Два < слова]]> после</p>"))
        assertEquals(listOf("один", "два"), fb2("<p>один<p>два</p>"))
        assertEquals(listOf("один два три"), fb2("<p>один<p>два</p>три</p>"))
        assertEquals(listOf("один два"), fb2("<p>один<br/>два</p>"))
    }

    @Test fun epubMarkup() {
        val c = xhtml("""<h2>Заг</h2><p>Текст <em>а</em><i>б</i><strong>в</strong><b>г</b>.<a epub:type="noteref" href="notes.xhtml#n1">1</a></p>
            <blockquote><p>Цит.</p></blockquote><img src="x.png"/><p>Конец.</p>""")
        val n = xhtml("""<aside epub:type="footnote" id="n1"><p>Сн.</p></aside>""")
        val doc = BookParser.parse(zip("c.xhtml" to c, "notes.xhtml" to n, "content.opf" to opf("c", "notes")), "b.epub")
        val ps = doc.chapters.single().paras
        assertEquals(listOf(ParaKind.TITLE, ParaKind.TEXT, ParaKind.CITE, ParaKind.IMAGE, ParaKind.TEXT), ps.map { it.kind })
        assertEquals(listOf(StyleSpan(6, 7, Style.ITALIC), StyleSpan(7, 8, Style.ITALIC), StyleSpan(8, 9, Style.BOLD), StyleSpan(9, 10, Style.BOLD)), ps[1].styles.sortedBy { it.start })
        assertEquals(listOf(NoteRef(ps[1].text.length, "notes.xhtml#n1", "1")), ps[1].notes)
        assertEquals(listOf("Сн."), doc.notes["notes.xhtml#n1"]!!.map { it.text })
    }

    @Test fun deletedTextIsNotInBook() {
        val body = """<p>Встреча <del>не </del>состоится.</p><p>Цена <del>15</del><ins>17</ins> рублей.</p><p><del datetime="2020">Весь <b>абзац</b> вычеркнут.</del></p>
            <p>Он <s>дурак</s> <strike>хам</strike> не прав.</p><p>Два <del>раз<del>а</del>, три</del> дома.</p><p>Без пары <del>и дальше.</p><p>Конец.</p>"""
        val want = listOf("Встреча состоится.", "Цена 17 рублей.", "Он дурак хам не прав.", "Два дома.", "Без пары и дальше.", "Конец.")
        fun check(doc: BookDoc) {
            val ps = doc.chapters.flatMap { it.paras }
            assertEquals(want, ps.map { it.text })
            for ((a, b) in ps.zipWithNext()) assertEquals(a.start + a.text.length + 1, b.start)
        }
        check(BookParser.parse(zip("c.xhtml" to xhtml(body), "content.opf" to opf("c")), "b.epub"))
        check(BookParser.parse("<html><body>$body</body></html>".toByteArray(), "a.html"))
        check(parse(fb2("<body><section>$body</section></body>")))
    }

    @Test fun deletedNoteRefTakesNothingElse() {
        val c = xhtml("""<p>Слово<del> лишнее<a epub:type="noteref" href="#n1">1</a></del> и другое<a epub:type="noteref" href="#n2">2</a>.</p>
            <aside epub:type="footnote" id="n1"><p>Первая.</p></aside><aside epub:type="footnote" id="n2"><p>Вторая <del>старая </del>сноска.</p></aside>""")
        val doc = BookParser.parse(zip("c.xhtml" to c, "content.opf" to opf("c")), "b.epub")
        val p = doc.chapters.single().paras.single()
        assertEquals("Слово и другое2.", p.text)
        assertEquals(listOf(NoteRef("Слово и другое2".length, "c.xhtml#n2", "2")), p.notes)
        assertEquals("Вторая сноска.", doc.notes["c.xhtml#n2"]!!.single().text)
    }

    @Test fun fb2Zip() {
        val f = fb2("<body><section><title><p>Г</p></title><p>Текст.</p></section></body>", "<book-title>Т</book-title>")
        assertEquals(parse(f), BookParser.parse(zip("a.fb2" to f), "a.fb2.zip"))
    }

    @Test fun formatByContentNotName() {
        val f = fb2("<body><section><p>Текст.</p></section></body>")
        assertEquals("Текст.", BookParser.parse(f.toByteArray(), "x.txt").chapters.single().paras.single().text)
        assertEquals("Просто.", BookParser.parse("Просто.".toByteArray(), "x.fb2").chapters.single().paras.single().text)
    }

    @Test fun txtThreeParagraphs() {
        val doc = BookParser.parse("А.\n\nБ.\nВ.".toByteArray(), "x.txt")
        assertEquals(listOf("А.", "Б.", "В."), doc.chapters.single().paras.map { it.text })
        assertTrue(doc.chapters.single().paras.all { it.kind == ParaKind.TEXT })
    }

    @Test fun hugeSingleLineTxt() {
        val src = "Слово слово слово. ".repeat(105_264).trim()   // ~2 000 000 символов
        val ps = BookParser.parse(src.toByteArray(), "x.txt").chapters.flatMap { it.paras }
        assertTrue(ps.all { it.text.length <= 2000 })
        assertTrue(ps.all { it.text.endsWith(".") })
        assertEquals(src.length, ps.sumOf { it.text.length } + ps.size - 1)
    }

    @Test fun fb2Cover() {
        val bytes = byteArrayOf(1, 2, 3, -6, 77)
        val b64 = java.util.Base64.getEncoder().encodeToString(bytes)
        val doc = parse(fb2("""<body><section><p>А</p></section></body><binary id="c" content-type="image/png">$b64</binary>""",
            """<coverpage><image l:href="#c"/></coverpage>"""))
        assertTrue(bytes contentEquals doc.cover)
    }

    @Test fun noteRefShiftedOnSplit() {
        val s = "Это предложение. "
        val doc = parse(fb2("""<body><section><p>${s.repeat(150)}Слово<a l:href="#n1" type="note">[1]</a> дальше. ${s.repeat(150)}</p></section></body>"""))
        val ps = doc.chapters[0].paras
        val part = ps.single { it.notes.isNotEmpty() }
        assertTrue(ps.size > 1)
        val at = part.notes.single().at
        assertEquals("[1]", part.text.substring(at - 3, at))
    }

    @Test fun epubCover() {
        val png = byteArrayOf(-119, 80, 78, 71, 1, 2, 3)
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z ->
            fun put(n: String, b: ByteArray) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() }
            put("OEBPS/c.xhtml", xhtml("<h1>Г</h1><p>Т.</p>").toByteArray())
            put("OEBPS/img/cover.png", png)
            put("OEBPS/content.opf", """<package><metadata><meta name="cover" content="cv"/></metadata><manifest><item id="cv" href="img/cover.png" media-type="image/png"/><item id="c" href="c.xhtml"/></manifest><spine><itemref idref="c"/></spine></package>""".toByteArray())
        }
        assertTrue(png contentEquals BookParser.parse(bo.toByteArray(), "b.epub").cover)
    }

    @Test fun fb2NamedFirstBody() {
        val doc = parse(fb2("""<body name="Восстание ангелов"><section><title><p>Г</p></title><p>Текст<a l:href="#n1" type="note">1</a>.</p></section></body>
            <body name="notes"><section id="n1"><p>Сн.</p></section></body>"""))
        assertEquals(listOf("Г"), doc.chapters.map { it.title })
        assertEquals("Текст1.", doc.chapters[0].paras.last().text)
        assertEquals(listOf("Сн."), doc.notes["n1"]!!.map { it.text })
    }

    @Test fun fb2SeveralUnnamedBodies() {
        val doc = parse(fb2("""<body><section><title><p>Г1</p></title><p>А.</p></section></body>
            <body><section><title><p>Г2</p></title><p>Б.</p></section></body><body name="notes"><section id="n1"><p>Сн.</p></section></body>"""))
        assertEquals(listOf("Г1", "Г2"), doc.chapters.map { it.title })
        assertEquals(listOf("Сн."), doc.notes["n1"]!!.map { it.text })
    }

    @Test fun fb2Table() {
        val doc = parse(fb2("<body><section><p>До.</p><table><tr><th>Имя</th><th>Год</th></tr><tr><td>Петр</td><td>1700</td></tr></table><p>После.</p></section></body>"))
        assertEquals(listOf("До.", "Имя,\tГод", "Петр,\t1700", "После."), doc.chapters.single().paras.map { it.text })
    }

    @Test fun epubInDesignFootnotes() {
        val c = xhtml("""<h1>Г</h1><p>Текст<sup><a role="doc-noteref" epub:type="noteref" id="fn1-back" href="links.xhtml#footnote-1">[1]</a></sup> и<a epub:type="noteref" href="links.xhtml#li2">[2]</a>.</p>""")
        val n = xhtml("""<h1>Примечания редакции</h1><div id="footnote-1" class="_idFootnote"><p class="Snoska"><a role="doc-backlink" href="c.xhtml#fn1-back">[1]</a> Сноска <i>один</i>.</p><div class="x">еще</div></div>
            <ol><li id="li2">Сноска два.</li></ol>""")
        val doc = BookParser.parse(zip("c.xhtml" to c, "links.xhtml" to n, "content.opf" to opf("c", "links")), "b.epub")
        assertEquals(listOf("Г"), doc.chapters.map { it.title })
        assertEquals(listOf("[1] Сноска один.", "еще"), doc.notes["links.xhtml#footnote-1"]!!.map { it.text })
        assertEquals(listOf("Сноска два."), doc.notes["links.xhtml#li2"]!!.map { it.text })
        assertEquals(listOf("links.xhtml#footnote-1", "links.xhtml#li2"), doc.chapters[0].paras[1].notes.map { it.id })
    }

    @Test fun epubSameNoteIdInTwoFiles() {
        fun ch(n: String) = xhtml("""<h1>Г$n</h1><p>Раз<a epub:type="noteref" href="#fn1">1</a>.</p><aside epub:type="footnote" id="fn1"><p>Сноска $n.</p></aside>""")
        val doc = BookParser.parse(zip("t/c1.xhtml" to ch("1"), "t/c2.xhtml" to ch("2"), "content.opf" to opf("t/c1", "t/c2")), "b.epub")
        assertEquals(listOf("Сноска 1."), doc.notes["t/c1.xhtml#fn1"]!!.map { it.text })
        assertEquals(listOf("Сноска 2."), doc.notes["t/c2.xhtml#fn1"]!!.map { it.text })
        assertEquals(listOf("t/c1.xhtml#fn1", "t/c2.xhtml#fn1"), doc.chapters.map { it.paras[1].notes.single().id })
    }

    @Test fun epubInlineImg() {
        val c = xhtml("""<h1>Г</h1><p><em>Курсив <img src="s.png"/> дальше</em> конец.</p><div class="pic"><img src="p.png"/></div><p>После.</p>""")
        val ps = BookParser.parse(zip("c.xhtml" to c, "content.opf" to opf("c")), "b.epub").chapters.single().paras
        assertEquals(listOf(ParaKind.TITLE, ParaKind.TEXT, ParaKind.IMAGE, ParaKind.IMAGE, ParaKind.TEXT), ps.map { it.kind })
        assertEquals("Курсив дальше конец.", ps[1].text)
        assertEquals(listOf(StyleSpan(0, 13, Style.ITALIC)), ps[1].styles)
    }

    @Test fun epubNavSkipped() {
        val nav = xhtml("""<nav epub:type="toc"><h1>Содержание</h1><ol><li><a href="c1.xhtml">Глава 1</a></li></ol></nav>""")
        val opf = """<package><metadata><dc:title>К</dc:title></metadata><manifest><item id="nav" href="nav.xhtml" properties="scripted nav"/><item id="toc" href="toc.xhtml"/><item id="c1" href="c1.xhtml"/></manifest>""" +
            """<spine><itemref idref="nav"/><itemref idref="toc"/><itemref idref="c1"/></spine></package>"""
        val doc = BookParser.parse(zip("nav.xhtml" to nav, "toc.xhtml" to xhtml("<h1>Оглавление</h1><p>Глава 1</p>"), "c1.xhtml" to xhtml("<h1>Глава 1</h1><p>А.</p>"), "content.opf" to opf), "b.epub")
        assertEquals(listOf("Оглавление", "Глава 1"), doc.chapters.map { it.title })
    }

    @Test fun zipCp866Names() {
        val f = fb2("<body><section><p>Текст.</p></section></body>")
        val bo = ByteArrayOutputStream()
        // как у Дрюона из библиотеки: имя в CP866 и NUL в конце
        ZipOutputStream(bo, charset("CP866")).use { z -> z.putNextEntry(ZipEntry("Французская волчица.fb2\u0000")); z.write(f.toByteArray()); z.closeEntry() }
        assertEquals("Текст.", BookParser.parse(bo.toByteArray(), "a.fb2.zip").chapters.single().paras.single().text)
        assertTrue("Текст." in ru.kost.ruvoice.Book.text(bo.toByteArray()))
    }

    @Test fun txtDoubleSpacesSplit() {
        val src = "Слово слово.  ".repeat(400).trim()
        val ps = BookParser.parse(src.toByteArray(), "x.txt").chapters.flatMap { it.paras }
        assertTrue(ps.size > 1)
        assertTrue(ps.all { it.text.length <= 2000 && !it.text.startsWith(" ") })
        assertEquals(src, ps.joinToString("  ") { it.text })
        assertEquals(ps.runningFold(0) { a, p -> a + p.text.length + 1 }.dropLast(1), ps.map { it.start })
    }

    private fun txtParas(s: String) = BookParser.parse(s.toByteArray(), "x.txt").chapters.flatMap { it.paras }

    @Test fun txtHardWrapsJoined() {
        val a = "Это длинный абзац текста, который кто то перенес жестко каждые семьдесят символов,\nпотому что так выгружает lib.ru, и продолжение идет со строчной буквы,\nпока не кончится предложением."
        val b = "Второй абзац тоже длиннее сорока символов, склеился\nпереносится."
        val ps = txtParas("$a\n\n$b\n")
        assertEquals(listOf(a.replace("\n", " "), b.replace("\n", " ")), ps.map { it.text })
        assertEquals(ps.runningFold(0) { x, q -> x + q.text.length + 1 }.dropLast(1), ps.map { it.start })
    }

    @Test fun txtDialogLinesKept() {
        val ps = txtParas("— Привет, сказал он, и долго смотрел в окно, потом\nушел.\n— Пока.\n- Еще\n– И еще")
        assertEquals(listOf("— Привет, сказал он, и долго смотрел в окно, потом ушел.", "— Пока.", "- Еще", "– И еще"), ps.map { it.text })
    }

    @Test fun txtShortLinesKept() {
        assertEquals(listOf("Идет бычок,", "Качается,", "Вздыхает на ходу"), txtParas("Идет бычок,\nКачается,\nВздыхает на ходу").map { it.text })
    }

    @Test fun txtJoinedHugeStillSplit() {
        val src = "слово слово слово\n".repeat(400)
        val ps = txtParas("Начало\n" + src)
        assertTrue(ps.all { it.text.length <= 2000 })
        assertEquals(ps.runningFold(0) { x, q -> x + q.text.length + 1 }.dropLast(1), ps.map { it.start })
    }

    @Test fun epubNoterefToChapterParagraphKept() {
        val c = xhtml("""<h1>Глава 5</h1><p id="p5">Настоящий текст главы.</p><p>Другой.</p>""")
        val d = xhtml("""<h1>Г6</h1><p>См. главу<a epub:type="noteref" href="c.xhtml#p5">5</a>.</p>""")
        val doc = BookParser.parse(zip("c.xhtml" to c, "d.xhtml" to d, "content.opf" to opf("c", "d")), "b.epub")
        assertEquals(listOf("Глава 5", "Настоящий текст главы.", "Другой."), doc.chapters[0].paras.map { it.text })
    }

    @Test fun epubNoterefToSectionKept() {
        val c = xhtml("""<section id="s1"><h1>Глава</h1><p>Текст секции.</p></section>""")
        val d = xhtml("""<h1>Г6</h1><p>Назад<a epub:type="noteref" href="c.xhtml#s1">к главе</a>.</p>""")
        val doc = BookParser.parse(zip("c.xhtml" to c, "d.xhtml" to d, "content.opf" to opf("c", "d")), "b.epub")
        assertEquals(listOf("Глава", "Текст секции."), doc.chapters[0].paras.map { it.text })
    }

    @Test fun epubFootnotesWrapperSplit() {
        val c = xhtml("""<h1>Г</h1><p>А<a epub:type="noteref" href="n.xhtml#fn1">1</a> б<a epub:type="noteref" href="n.xhtml#fn2">2</a>.</p>""")
        val n = xhtml("""<h1>Примечания</h1><aside epub:type="footnotes" id="fns"><ol><li id="fn1">Один.</li><li id="fn2">Два.</li></ol></aside>""")
        val doc = BookParser.parse(zip("c.xhtml" to c, "n.xhtml" to n, "content.opf" to opf("c", "n")), "b.epub")
        assertEquals(listOf("Один."), doc.notes["n.xhtml#fn1"]!!.map { it.text })
        assertEquals(listOf("Два."), doc.notes["n.xhtml#fn2"]!!.map { it.text })
    }

    private fun wrap70(t: String): String {
        val out = ArrayList<String>(); var cur = ""
        for (w in t.split(' ')) { if (cur.isNotEmpty() && cur.length + 1 + w.length > 70) { out += cur; cur = w } else cur = if (cur.isEmpty()) w else "$cur $w" }
        return (out + cur).joinToString("\n")
    }
    private fun novel(): List<String> {
        val words = "дорога вела через лес и поле мимо старой мельницы где никто давно не жил".split(' ')
        val r = java.util.Random(7)
        return (0 until 80).map { i ->
            var t: String
            do { t = (0 until 25 + r.nextInt(40)).joinToString(" ") { words[r.nextInt(words.size)] }.replaceFirstChar { it.uppercase() } + (if (i % 5 == 0) "." else ".") }
            while (wrap70(t).lines().last().length >= 55)
            t
        }
    }

    @Test fun txtWrapProfileNovel() {
        val src = novel()
        assertEquals(src, txtParas(src.joinToString("\n\n") { wrap70(it) }).map { it.text })
    }

    @Test fun txtNoBlankLinesShortLastLine() {
        val src = novel()
        assertEquals(src, txtParas(src.joinToString("\n") { wrap70(it) }).map { it.text })
    }

    @Test fun txtPoemLowercaseLinesKept() {
        val poem = "Идет бычок,\nкачается,\nвздыхает на ходу,\nо, доска кончается,\nсейчас я упаду."
        assertEquals(5, txtParas(poem).size)
    }

    @Test fun txtHyphenNumberNotDialog() {
        val l = "слово ".repeat(9).trim()
        val src = (List(32) { l } + listOf("-5 $l".take(54).trim(), "конец.")).joinToString("\n")
        assertEquals(1, txtParas(src).size)
    }

    @Test fun epubTrailingFootnotesInChapterFileKeptAsNotes() {
        val c = xhtml("""<h1>Г</h1><p>Текст главы<a epub:type="noteref" href="#fn1">1</a>.</p><p>Еще текст.</p><div id="fn1"><p>Сноска один.</p></div>""")
        val doc = BookParser.parse(zip("c.xhtml" to c, "content.opf" to opf("c")), "b.epub")
        assertEquals(listOf("Сноска один."), doc.notes["c.xhtml#fn1"]!!.map { it.text })
        assertTrue(doc.chapters.single().paras.none { "Сноска" in it.text })
    }

    @Test fun fb2ImageRefs() {
        val doc = parse(fb2("""<body><section><p>А.</p><image l:href="#i1" alt="Карта &amp; путь"/><p>Б.</p><image l:href="#i2" title="Т"/><image l:href="#i3"/></section></body>
            <binary id="i1" content-type="image/png">AQID</binary>"""))
        val ps = doc.chapters.single().paras
        val im = ps.filter { it.kind == ParaKind.IMAGE }
        assertEquals(3, im.size)
        assertEquals(mapOf(im[0].start to ImageRef("#i1", "Карта & путь"), im[1].start to ImageRef("#i2", "Т"), im[2].start to ImageRef("#i3", "")), doc.images)
    }

    @Test fun epubImageRefs() {
        val c = xhtml("""<h1>Г</h1><p>А.</p><div><img src="../img/a%20b.png" alt="Рис"/></div><p><img src="x.jpg" title="Заг"/></p><p>Текст <img src="inline.png"/> дальше.</p>""")
        val doc = BookParser.parse(zip("t/c.xhtml" to c, "content.opf" to opf("t/c")), "b.epub")
        val im = doc.chapters.single().paras.filter { it.kind == ParaKind.IMAGE }
        assertEquals(mapOf(im[0].start to ImageRef("img/a b.png", "Рис"), im[1].start to ImageRef("t/x.jpg", "Заг"), im[2].start to ImageRef("t/inline.png", "")), doc.images)
    }
}
