package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Главы, сноски и чистый текст: то, что слышно ушами. Образцы собираются здесь же из строк. */
class BookPrecisionTest {
    private fun zip(vararg files: Pair<String, String>): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z -> for ((n, c) in files) { z.putNextEntry(ZipEntry(n)); z.write(c.toByteArray()); z.closeEntry() } }
        return bo.toByteArray()
    }
    private fun xhtml(body: String) = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>X</title></head><body>$body</body></html>"""

    /** Книга из файлов (имя без расширения - тело); [nav] - содержимое nav.xhtml, [ncx] - navMap. */
    private fun epub(vararg files: Pair<String, String>, nav: String? = null, ncx: String? = null, raw: Pair<String, String>? = null): BookDoc {
        val names = files.map { it.first } + listOfNotNull(raw?.first)
        val items = names.joinToString("") { """<item id="$it" href="$it.xhtml" media-type="application/xhtml+xml"/>""" } +
            (if (nav != null) """<item id="nav" href="nav.xhtml" properties="nav"/>""" else "") +
            (if (ncx != null) """<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""" else "")
        val opf = """<package><metadata><dc:title>Книга</dc:title></metadata><manifest>$items</manifest><spine toc="ncx">""" +
            names.joinToString("") { """<itemref idref="$it"/>""" } + "</spine></package>"
        val all = files.map { "OEBPS/${it.first}.xhtml" to xhtml(it.second) } + ("OEBPS/content.opf" to opf) +
            listOfNotNull(raw?.let { "OEBPS/${it.first}.xhtml" to it.second }, nav?.let { "OEBPS/nav.xhtml" to xhtml(it) }, ncx?.let { "OEBPS/toc.ncx" to """<?xml version="1.0"?><ncx><docTitle><text>Не глава</text></docTitle><navMap>$it</navMap></ncx>""" })
        return BookParser.parse(zip(*all.toTypedArray()), "b.epub")
    }
    private fun paras(body: String) = epub("c" to body).chapters.flatMap { it.paras }
    private fun texts(body: String) = paras(body).map { it.text }
    private fun point(title: String, src: String, inner: String = "") = """<navPoint id="x"><navLabel><text>$title</text></navLabel><content src="$src"/>$inner</navPoint>"""
    private fun fb2(body: String) = BookParser.parse("""<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns:l="http://www.w3.org/1999/xlink"><description><title-info><book-title>К</book-title></title-info></description><body>$body</body></FictionBook>""".toByteArray(), "a.fb2")
    private fun txt(s: String) = BookParser.parse(s.toByteArray(), "роман.txt")
    private fun BookDoc.shape() = chapters.map { c -> c.title to c.paras.map { it.text } }
    private fun offsetsOk(d: BookDoc) { val all = d.chapters.flatMap { it.paras }; assertEquals(all.runningFold(0) { a, q -> a + q.text.length + 1 }.dropLast(1), all.map { it.start }) }

    // ---------- оглавление ----------

    @Test fun navSplitsFileByAnchors() {
        val d = epub("c" to """<p>Обложка.</p><h2 id="a">Раз</h2><p>Один.</p><section id="b"><p class="title1">Два</p><p>Второй.</p></section><p><a id="v"/>Три</p><p>Третий.</p>""",
            nav = """<nav epub:type="landmarks"><ol><li><a href="c.xhtml">Начало</a></li><li><a href="c.xhtml#a">Текст</a></li><li><a href="c.xhtml#b">Текст</a></li></ol></nav>
                <nav epub:type="toc"><h1>Содержание</h1><ol><li><a href="c.xhtml#a">Глава <i>раз</i></a><ol><li><a href="c.xhtml#b">Глава&#160;два</a></li></ol></li><li><a href="c.xhtml#v">Глава три</a></li></ol></nav>""")
        assertEquals(listOf("Книга" to listOf("Обложка."), "Глава раз" to listOf("Раз", "Один."), "Глава два" to listOf("Два", "Второй."), "Глава три" to listOf("Три", "Третий.")),
            d.shape().map { (t, p) -> t.replace('\u00A0', ' ') to p })
        assertEquals(listOf(0, 0, 1, 0), d.chapters.map { it.level })
        offsetsOk(d)
    }

    @Test fun ncxWhenNavMissingOrShort() {
        val files = arrayOf("a" to "<p>А.</p>", "b" to "<p>Б.</p>", "c" to """<p>В.</p><p id="g">Г.</p>""")
        val ncx = point("Часть", "a.xhtml", point("Один", "b.xhtml") + point("Два", "c.xhtml#g"))
        for (d in listOf(epub(*files, ncx = ncx), epub(*files, ncx = ncx, nav = """<nav epub:type="toc"><ol><li><a href="a.xhtml">Все</a></li></ol></nav>"""))) {
            assertEquals(listOf("Часть" to listOf("А."), "Один" to listOf("Б.", "В."), "Два" to listOf("Г.")), d.shape())
            assertEquals(listOf(0, 1, 1), d.chapters.map { it.level })
        }
    }

    @Test fun deadTocPointsDropped() {
        val d = epub("a" to "<h1>А</h1><p>а.</p>", "b" to "<h1>Б</h1><p>б.</p>",
            ncx = point("Нет файла", "zz.xhtml") + point("А", "a.xhtml") + point("Нет якоря", "a.xhtml#zz") + point("Б", "b.xhtml") + point("", ""))
        assertEquals(listOf("А", "Б"), d.chapters.map { it.title })
    }

    @Test fun shortTocFallsBackToFiles() {
        val d = epub("a" to "<h1>А</h1><p>а.</p>", "b" to "<h1>Б</h1><p>б.</p>", ncx = point("Все", "a.xhtml") + point("Мимо", "zz.xhtml"))
        assertEquals(listOf("А", "Б"), d.chapters.map { it.title })
    }

    /** Якорь в хвосте прошлого абзаца или в пустом абзаце относится к следующему, в середине абзаца - к нему самому. */
    @Test fun anchorBelongsToParagraph() {
        val d = epub("c" to """<p>Раз.<a id="x"/></p><h2>Два</h2><p>два.</p><p><a name="y"></a></p><p>Три.</p><div id="z"><img src="p.png"/></div><p>Конец <span id="w">слова</span>.</p>""",
            ncx = point("0", "c.xhtml") + point("x", "c.xhtml#x") + point("y", "c.xhtml#y") + point("z", "c.xhtml#z") + point("w", "c.xhtml#w"))
        assertEquals(listOf("0" to listOf("Раз."), "x" to listOf("Два", "два."), "y" to listOf("Три."), "z" to listOf(""), "w" to listOf("Конец слова.")), d.shape())
        assertEquals(setOf(d.chapters[3].start), d.images.keys)
    }

    /** Часть и ее первая глава на одном абзаце: ни одно название не теряется. */
    @Test fun twoPointsOnOneParagraph() {
        val d = epub("a" to """<h1 id="p">Глава 1</h1><p>а.</p>""", "b" to "<p>б.</p>",
            ncx = point("Часть первая", "a.xhtml", point("Глава 1", "a.xhtml#p")) + point("Глава 2", "b.xhtml"))
        assertEquals(listOf("Часть первая. Глава 1", "Глава 2"), d.chapters.map { it.title })
    }

    /** Пункты одного уровня на одном абзаце склеиваются, повтор имени - нет. */
    @Test fun samePlaceTitlesJoined() {
        val d = epub("a" to """<h1 id="p">Глава 1</h1><p>а.</p>""", "b" to "<p>б.</p>",
            ncx = point("Часть первая", "a.xhtml") + point("Глава 1", "a.xhtml#p") + point("Глава 2", "b.xhtml") + point("Глава 2", "b.xhtml"))
        assertEquals(listOf("Часть первая. Глава 1", "Глава 2"), d.chapters.map { it.title })
    }

    @Test fun anchorOnBodyAndInHeadingTail() {
        val d = epub("c" to "<p>х</p>", ncx = point("Глава 1", "d.xhtml#ch1") + point("1.1", "d.xhtml#s1") + point("Глава 2", "d.xhtml#c2"), raw = "d" to
            """<html><body id="ch1"><h1>Глава 1</h1><p>а.</p><h2 id="s1">1.1</h2><p>б.</p><h2>Глава 2<a id="c2"/></h2><p>в.</p></body></html>""")
        assertEquals(listOf("Книга" to listOf("х"), "Глава 1" to listOf("Глава 1", "а."), "1.1" to listOf("1.1", "б."), "Глава 2" to listOf("Глава 2", "в.")), d.shape())
    }

    /** Якорь за последним абзацем файла не ведет в следующий файл. */
    @Test fun anchorAfterLastParagraphIsDead() {
        val d = epub("a" to """<p id="start">Раз.</p><p>Конец<a id="end"></a></p>""", "b" to "<p>Два.</p>",
            ncx = point("start", "a.xhtml#start") + point("end", "a.xhtml#end") + point("B", "b.xhtml"))
        assertEquals(listOf("start" to listOf("Раз.", "Конец"), "B" to listOf("Два.")), d.shape())
    }

    /** Два пункта на книгу из многих файлов с заголовками: главы по файлам. */
    @Test fun poorTocFallsBackToFiles() {
        val files = (1..12).map { "f$it" to "<h1>Глава $it</h1><p>т.</p>" }.toTypedArray()
        val d = epub(*files, ncx = point("Начало", "f1.xhtml") + point("Конец", "f12.xhtml"))
        assertEquals((1..12).map { "Глава $it" }, d.chapters.map { it.title })
    }

    @Test fun fb2SectionLevels() {
        val d = fb2("""<title><p>К</p></title><section><title><p>Часть</p></title><section><title><p>Гл</p></title><p>а.</p></section></section><section><title><p>Эпилог</p></title><p>б.</p></section>""")
        assertEquals(listOf("К" to 0, "Часть" to 0, "Гл" to 1, "Эпилог" to 0), d.chapters.map { it.title to it.level })
    }

    @Test fun longChapterParts() {
        val d = fb2("<section><title><p>Глава</p></title>" + "<p>${"а".repeat(500)}</p>".repeat(299) + "</section><section><title><p>Вторая</p></title><p>б.</p></section>")
        assertEquals(listOf("Глава", "Глава", "Глава", "Вторая"), d.chapters.map { it.title })
        assertEquals(listOf(false, true, true, false), d.chapters.map { it.part })
        assertEquals(listOf("Глава", "Вторая"), d.toc.map { it.title })
        val second = d.chapters[3].start
        assertEquals(0, d.chapterStart(d.chapters[2].start + 5)); assertEquals(second, d.nextChapterStart(d.chapters[1].start))
        assertEquals(second, d.chapterStart(second)); assertEquals(second, d.chapterStart(d.length)); assertNull(d.nextChapterStart(second))
        assertEquals(second, d.nextChapterStart(0))
        assertEquals(0, BookDoc("", "", "ru", listOf(Chapter("", emptyList())), emptyMap(), null).chapterStart(3))
    }

    @Test fun txtChapters() {
        val d = txt("Предисловие издателя.\n\nПролог\n\nБыло.\n\nЧасть первая\n\nГлава 1. Начало\nТекст.\nГлава помогла ему.\nXIV\nРимская.\nГЛАВА 2\nЕще.\nЭпилог.\nВсе.\nChapter 3\nEnd.")
        assertEquals(listOf("роман" to listOf("Предисловие издателя."), "Пролог" to listOf("Пролог", "Было."), "Часть первая" to listOf("Часть первая"),
            "Глава 1. Начало" to listOf("Глава 1. Начало", "Текст.", "Глава помогла ему."), "XIV" to listOf("XIV", "Римская."), "ГЛАВА 2" to listOf("ГЛАВА 2", "Еще."),
            "Эпилог" to listOf("Эпилог.", "Все."), "Chapter 3" to listOf("Chapter 3", "End.")), d.shape())
        assertTrue(d.chapters.drop(1).all { it.paras[0].kind == ParaKind.TITLE })
        offsetsOk(d)
    }

    @Test fun txtOneHeadingIsNotChapters() {
        val d = txt("Глава 1\n\nТекст.\n\nГлава 2 солдат ушла в лес.")
        assertEquals(listOf("" to listOf("Глава 1", "Текст.", "Глава 2 солдат ушла в лес.")), d.shape())
        assertEquals(ParaKind.TEXT, d.chapters[0].paras[0].kind)
    }

    /** Оглавление в начале txt главами не становится. */
    @Test fun txtContentsListIsText() {
        val d = txt("Содержание\nГлава 1\nГлава 2\nГлава 3\n\nГлава 1\nОдин.\nГлава 2\nДва.\nГлава 3\nТри.")
        assertEquals(listOf("роман", "Глава 1", "Глава 2", "Глава 3"), d.chapters.map { it.title })
        assertEquals(4, d.chapters[0].paras.size)
    }

    @Test fun txtContentsWithParts() {
        val toc = "Часть первая\nГлава 1\nГлава 2\nЧасть вторая\nГлава 3\n"
        val d = txt("Содержание\n${toc}\nЧасть первая\nГлава 1\nОдин.\nГлава 2\nДва.\nЧасть вторая\nГлава 3\nТри.")
        assertEquals(listOf("роман", "Часть первая", "Глава 1", "Глава 2", "Часть вторая", "Глава 3"), d.chapters.map { it.title })
        assertEquals(6, d.chapters[0].paras.size)
    }

    /** Три заголовка подряд с текстом за ними - не оглавление, хотя "Часть первая" и "I" потом повторяются. */
    @Test fun txtNestedHeadings() {
        val b = "ТОМ ПЕРВЫЙ\nЧАСТЬ ПЕРВАЯ\nI\nТекст.\nII\nТекст.\nЧАСТЬ ВТОРАЯ\nI\nТекст.\nТОМ ВТОРОЙ\nЧАСТЬ ПЕРВАЯ\nI\nТекст."
        val want = b.lines().filter { it != "Текст." }
        assertEquals(want, txt(b).chapters.map { it.title })
        assertEquals(listOf("роман") + want, txt("Содержание\n${want.joinToString("\n")}\n\n$b").chapters.map { it.title })
    }

    @Test fun txtRomansAndSentences() {
        val d = txt("\u0425\nДесять.\nXCIX\nМного.\nCXII\nЕще.\nГлава 3 \u2014 самая скучная в романе.\nТекст.\nГлава 4 \u2014 Побег\nТекст.")
        assertEquals(listOf("\u0425", "XCIX", "CXII", "Глава 4 \u2014 Побег"), d.chapters.map { it.title })
    }

    // ---------- сноски ----------

    private val filler = "Дальше идет обычный текст книги. ".repeat(400).trim()
    /** Книга, где сносок заведомо меньше четверти: лишняя глава обычного текста в конце, из ответа она вынута. */
    private fun noted(vararg files: Pair<String, String>, nav: String? = null, ncx: String? = null): BookDoc =
        epub(*files, "zz" to filler.chunked(1500).joinToString("") { "<p>$it</p>" }, nav = nav, ncx = ncx).let { d ->
            d.copy(chapters = d.chapters.map { c -> c.copy(paras = c.paras.filter { "Дальше идет обычный текст" !in it.text }) }.filter { it.paras.isNotEmpty() }) }
    /** Ключ сноски без файла -> ее абзацы. */
    private fun notesOf(d: BookDoc) = d.notes.map { (k, v) -> k.substringAfter('#') to v.map { it.text } }.toMap()
    private fun BookDoc.all() = chapters.flatMap { it.paras }.map { it.text }
    private fun noNotes(d: BookDoc, vararg want: String) {
        assertEquals(emptyMap<String, List<Para>>(), d.notes); assertEquals(want.toList(), d.all())
        assertTrue(d.chapters.all { c -> c.paras.all { it.notes.isEmpty() } })
    }
    private val say = "Он долго рассказывал об этом"   // больше 20 букв: метка стоит внутри текста
    /** Глава с метками [n], по одной на абзац. */
    private fun calls(href: String, ns: Iterable<Int>) = ns.joinToString("") { "<p>$say<a href=\"$href$it\">[$it]</a>.</p>" }

    @Test fun epub2NotesWithBackLinks() {
        val d = noted("c" to """<h1>Г</h1><p>Он сказал все, что думал<a href="#n1" id="r1"><sup>[1]</sup></a> и ушел<a id="r2"></a><a href="n.xhtml#n2">2</a>.</p>
            <p class="footnote"><a id="n1"/> <a href="#r1">[1]</a> Первая. ↩</p><p>Текст дальше.</p>""",
            "n" to """<h3>Примечания</h3><p><a id="n2" href="c.xhtml#r2">2</a> Вторая <a href="c.xhtml#r2">↑</a></p>""")
        assertEquals(listOf("Г" to listOf("Г", "Он сказал все, что думал[1] и ушел2.", "Текст дальше.")), d.shape())
        assertEquals(listOf("OEBPS/c.xhtml#n1" to "[1]", "OEBPS/n.xhtml#n2" to "2"), d.chapters[0].paras[1].notes.map { it.id to it.label })
        assertEquals(mapOf("n1" to listOf("[1] Первая."), "n2" to listOf("2 Вторая")), notesOf(d))
    }

    /** Метка первой в абзаце: абзац и сноска начинаются одинаково и ссылаются друг на друга, сноска - вторая. */
    @Test fun epub2NoteMarkFirstInParagraph() {
        val d = noted("c" to """<h1>Г</h1><p>До войны все было совсем иначе:—<a href="#n0" id="r0">*</a></p><p><a href="#n1" id="r1">[1]</a> Утром все ушли на работу.</p><p><a id="n0"/><a href="#r0">*</a> Ноль.</p><p><a id="n1"/><a href="#r1">[1]</a> Сноска.</p><p>Потом.</p>""")
        assertEquals(listOf("Г", "До войны все было совсем иначе:—*", "[1] Утром все ушли на работу.", "Потом."), d.all())
        assertEquals(mapOf("n0" to listOf("* Ноль."), "n1" to listOf("[1] Сноска.")), notesOf(d))
    }

    /** Голый номер через пробел от слова - сноска, только если она ссылается обратно (Gutenberg). */
    @Test fun epub2NoteMarkApart() {
        val d = noted("c" to """<p>На другой день он поехал в Льеж <a href="n.xhtml#linknote-2" id="r2">2</a> за пробками.</p>""", "n" to """<p><a id="linknote-2"></a></p><p>2 (<a href="c.xhtml#r2">return</a>)<br/> [Льеж.]</p>""")
        assertEquals(listOf("На другой день он поехал в Льеж 2 за пробками."), d.all()); assertEquals(1, d.notes.size)
        noNotes(noted("c" to """<p>На другой день он поехал в Льеж <a href="n.xhtml#linknote-2" id="r2">2</a> за пробками.</p>""", "n" to """<p id="linknote-2">2 Льеж.</p>"""), "На другой день он поехал в Льеж 2 за пробками.", "2 Льеж.")
    }

    /** Размеченной сноске верим без номера и порядка, берем ее элемент целиком. */
    @Test fun typedNotesTrusted() {
        val d = noted("n" to """<h2>Примечания</h2><ol><li role="doc-endnote" id="e1"><p>Первая.</p><p>Еще.</p></li></ol><aside role="doc-footnote" id="s"><p>Вторая.</p></aside><p>Текст.</p>""",
            "c" to """<p>Да<a href="n.xhtml#e1">1</a>, нет<a href="n.xhtml#s">*</a>.</p>""")
        assertEquals(mapOf("e1" to listOf("Первая.", "Еще."), "s" to listOf("Вторая.")), notesOf(d)); assertEquals(listOf("Примечания", "Текст.", "Да1, нет*."), d.all())
    }

    /** Врезка и пример учебника: aside без разметки сноски - обычный блок. */
    @Test fun sidebarIsNotNote() {
        noNotes(noted("c" to """<p>$say, см. врезку <a href="#b3">3</a>.</p><aside epub:type="sidebar" id="b3"><p>Врезка.</p></aside><p>Текст.</p>"""), "$say, см. врезку 3.", "Врезка.", "Текст.")
        noNotes(noted("c" to """<p>См. разбор в примере <a href="#ex3">3</a>.</p><aside role="complementary" id="ex3"><h3>Пример 3</h3><p>Полное решение задачи.</p></aside>"""), "См. разбор в примере 3.", "Пример 3", "Полное решение задачи.")
        noNotes(noted("c" to """<p>$say<a href="#b3">[3]</a>.</p><aside id="b3"><p>Врезка.</p></aside><p>Текст.</p>"""), "$say[3].", "Врезка.", "Текст.")
    }

    /** MediaWiki (Викитека, Википедия): сноска начинается стрелкой или рядом ссылок на свои метки, номера в тексте нет. */
    @Test fun wikiNotes() {
        fun call(n: Int, ref: String) = """<p>$say<sup id="cite_ref-$ref"><a href="#cite_note-$n"><span><span>[</span>$n<span>]</span></span></a></sup>.</p>"""
        fun back(ref: String, label: String) = """<a href="#cite_ref-$ref"><span class="mw-linkback-text">$label</span></a>"""
        fun li(n: Int, back: String) = """<li id="cite_note-$n"><span class="mw-cite-backlink">$back</span> <span class="reference-text">Сноска $n.</span></li>"""
        val calls = listOf("1", "2_0", "2_1", "3_0", "3_1", "4_0", "4_1", "4_2", "5").joinToString("") { call(it[0] - '0', it) }
        val d = noted("c" to calls + "<h2>Примечания</h2><ol>" + li(1, back("1", "↑")) + li(2, "↑ <sup>${back("2_0", "2,0")}</sup> <sup>${back("2_1", "2,1")}</sup>") +
            li(3, "^ <sup><b>${back("3_0", "a")}</b></sup> <sup><b>${back("3_1", "b")}</b></sup>") + li(4, back("4_0", "1 ") + back("4_1", "2 ") + back("4_2", "3 ")) + li(5, "<b>${back("5", "^")}</b>") + "</ol>")
        assertEquals((1..5).associate { "cite_note-$it" to listOf("Сноска $it.") }, notesOf(d))
        assertEquals(listOf(1, 2, 2, 3, 3, 4, 4, 4, 5).map { "$say[$it]." } + "Примечания", d.all()); assertEquals(9, d.chapters[0].paras.sumOf { it.notes.size })
        val ru = noted("c" to call(1, "a") + call(1, "b") + "<ol>" + li(1, "↑ ${back("a", "а")} ${back("b", "б")}") + "</ol>")
        assertEquals(mapOf("cite_note-1" to listOf("Сноска 1.")), notesOf(ru))
    }

    /** Стрелка ведет не к метке или сама не ссылка, ссылка в начале словами, глава со стрелкой к содержанию. */
    @Test fun arrowWithoutBackLinkIsNotNote() {
        val c = """<p id="top">$say<a id="r1" href="#n1">[1]</a>.</p><p>Текст.</p>"""
        noNotes(noted("c" to """<p id="up">Верх.</p>$c<p id="n1"><a href="#up">↑</a> Абзац.</p>"""), "Верх.", "$say[1].", "Текст.", "↑ Абзац.")
        noNotes(noted("c" to """$c<p id="n1">↑ Абзац.</p>"""), "$say[1].", "Текст.", "↑ Абзац.")
        noNotes(noted("c" to """$c<p id="n1">↑ <a href="#r1">Выше</a> сказано.</p>"""), "$say[1].", "Текст.", "↑ Выше сказано.")
        noNotes(noted("t" to """<p>Глава <a id="t1" href="c.xhtml#c1">[1]</a></p>""", "c" to """<p id="c1"><a href="t.xhtml#t1">↑</a> Название</p><p>Текст главы.</p>"""), "Глава [1]", "↑ Название", "Текст главы.")
    }

    /** Ссылка не сноска: номера страниц, оглавление, "F1", "H2O". */
    @Test fun ordinaryLinksAreNotNotes() {
        val d = noted("t" to """<h1>Содержание</h1><p>Глава <a id="t1" href="c.xhtml#c1">1</a></p><p>Глава <a id="t2" href="c.xhtml#c2">2</a></p><p>Иванов, <a href="c.xhtml#p45">45</a></p>""",
            "c" to """<h2 id="c1"><a href="t.xhtml#t1">1</a></h2><p>Нажмите F<a href="#f">1</a>, выпейте H<sub>2</sub>O.</p><p id="f">Справка.</p><h2 id="c2">2</h2><p>Два.</p><p><a id="p45"/>45 лет спустя.</p><p>Конец.</p>""",
            ncx = point("Содержание", "t.xhtml") + point("1", "c.xhtml#c1") + point("2", "c.xhtml#c2"))
        noNotes(d, "Содержание", "Глава 1", "Глава 2", "Иванов, 45", "1", "Нажмите F1, выпейте H2O.", "Справка.", "2", "Два.", "45 лет спустя.", "Конец.")
    }

    /** Содержание и главы ссылаются друг на друга: ни номер главы, ни ее первый абзац не сноска. */
    @Test fun contentsLinksAreNotNotes() {
        val t = "t" to """<p>Глава <a id="t1" href="c.xhtml#c1">1</a></p>"""
        val c = "c" to """<p class="title" id="c1"><a href="t.xhtml#t1">1</a></p><p>Первый абзац.</p>"""
        val want = arrayOf("Глава 1", "1", "Первый абзац.")
        noNotes(noted(t, c, ncx = point("С", "t.xhtml") + point("1", "c.xhtml#c1")), *want)
        noNotes(noted(t, c), *want)
        noNotes(noted("t" to """<p>Глава<sup><a id="t1" href="c.xhtml#c1">1</a></sup></p>""", "c" to """<p id="c1"><a href="t.xhtml#t1">1. Название</a></p><p>Абзац.</p>"""), "Глава", "1. Название", "Абзац.")
        noNotes(noted("c" to """<p>$say<a href="#c">2</a></p><section id="c"><h2>2</h2><p>Финал</p></section>"""), say + "2", "2", "Финал")
        noNotes(noted("c" to """<p>$say<a href="#c">2</a></p><p>а</p><section id="c"><p id="x">2</p><p>Финал</p></section>""", ncx = point("С", "c.xhtml") + point("2", "c.xhtml#x")), say + "2", "а", "2", "Финал")
        // метки в скобках и "1." первой в абзаце, каждая глава в своем файле, оглавление без id
        fun ch(n: Int) = "c$n" to """<p id="c$n"><a href="t.xhtml#t$n">[$n]</a></p><p>Начало главы $n.</p><p>${"Текст. ".repeat(600).trim()}</p>"""
        val d = noted("t" to (1..3).joinToString("") { """<p>Глава <a id="t$it" href="c$it.xhtml#c$it">[$it]</a></p>""" }, ch(1), ch(2), ch(3), ncx = (1..3).joinToString("") { point("Глава $it", "c$it.xhtml") })
        assertEquals(0, d.notes.size); assertTrue(d.all().containsAll((1..3).map { "Начало главы $it." }))
        // глава в одном блоке, о ней говорят в тексте: первый блок файла из оглавления
        noNotes(noted("c" to """<p>$say<a id="r" href="c5.xhtml#note5">[5]</a>.</p>""", "c5" to """<p id="note5"><a href="c.xhtml#r">5</a>. Вся глава.</p>""", ncx = point("1", "c.xhtml") + point("5", "c5.xhtml")), "$say[5].", "5. Вся глава.")
        noNotes(noted("t" to """<p id="t1"><a href="c.xhtml#c1">1.</a></p>""", "c" to """<p id="c1"><a href="t.xhtml#t1">1.</a></p><p>Вся глава.</p>"""), "1.", "1.", "Вся глава.")
        noNotes(noted("c" to """<p>$say<a href="c5.xhtml#note5">[5]</a>.</p>""", "c5" to """<p>&#160;</p><p id="note5">5. Вся глава.</p>""", ncx = point("1", "c.xhtml") + point("5", "c5.xhtml")), "$say[5].", "5. Вся глава.")
        // пустой якорь пункта оглавления перед абзацем; два якоря подряд, оглавление ведет на один, ссылка на другой
        noNotes(noted("c" to """<p id="one">$say<a href="#two">[2]</a></p><a id="two"></a><p>2. Финал.</p>""",
            nav = """<nav epub:type="toc"><ol><li><a href="c.xhtml#one">Один</a></li><li><a href="c.xhtml#two">Два</a></li></ol></nav>"""), "$say[2]", "2. Финал.")
        noNotes(noted("c" to """<p>$say<a href="#fn2">[2]</a></p><a id="ch2"></a><a id="fn2"></a><p>2. Финал.</p>""", ncx = point("1", "c.xhtml") + point("2", "c.xhtml#ch2")), "$say[2]", "2. Финал.")
    }

    /** Голый номер первым в абзаце - не метка и с обратной ссылкой: задачник с ответами, строки содержания. */
    @Test fun numberFirstInParagraphIsNotMark() {
        val z = (1..5).joinToString("") { """<p id="z$it"><a href="o.xhtml#o$it">$it</a>. Поезд вышел из города в шесть часов утра.</p>""" }
        val a = noted("z" to z, "o" to (1..5).joinToString("") { """<p id="o$it"><a href="z.xhtml#z$it">$it</a>. 60 км/ч.</p>""" })
        assertEquals(0, a.notes.size); assertEquals(5, a.all().count { "60 км/ч." in it }); assertTrue(a.chapters.all { c -> c.paras.all { it.notes.isEmpty() } })
        // перед номером одно слово или "№"
        for (w in listOf("№ ", "№", "Задача ", "Упражнение&#160;")) {
            val q = (1..5).joinToString("") { """<p id="z$it">$w<a href="o.xhtml#o$it">$it</a>. Поезд вышел из города в шесть часов утра.</p>""" }
            val b = noted("z" to q, "o" to "<h2>Ответы</h2>" + (1..5).joinToString("") { """<p id="o$it"><a href="z.xhtml#z$it">$it</a>. 60 км/ч.</p>""" })
            assertEquals(w, 0, b.notes.size); assertTrue(w, "Ответы" in b.all()); assertEquals(w, 5, b.all().count { "60 км/ч." in it })
        }
        val name = "Путешествие в далекую страну"
        val c = (1..4).joinToString("") { """<p id="c$it"><a href="t.xhtml#t$it">$it</a>. $name</p><p>Текст главы $it.</p>""" }
        val want = (1..4).flatMap { listOf("$it. $name", "Текст главы $it.") }
        noNotes(noted("t" to (1..4).joinToString("") { """<p><a id="t$it" href="c.xhtml#c$it">$it</a>. $name</p>""" }, "c" to c), *((1..4).map { "$it. $name" } + want).toTypedArray())
        noNotes(noted("t" to (1..4).joinToString("") { """<p>$name <a id="t$it" href="c.xhtml#c$it">$it</a></p>""" }, "c" to c), *((1..4).map { "$name $it" } + want).toTypedArray())
    }

    /** Двадцать настоящих сносок в том же файле не прикрывают ни названия глав из содержания, ни пункт перед заголовком. */
    @Test fun notesDoNotCoverWeakMarks() {
        val name = "Путешествие в далекую страну"; val want = (1..4).flatMap { listOf("$it. $name", "Текст главы $it.") }
        val c = (1..4).joinToString("") { """<p id="c$it"><a href="t.xhtml#t$it">$it</a>. $name</p><p>Текст главы $it.</p>""" }
        val item = """<p>Подробнее в пункте <a href="#p2">2</a>, там все написано.</p><p id="p2">2. Билеты покупают заранее.</p><h2>Примечания</h2>"""
        val e = noted("t" to (1..4).joinToString("") { """<p>$name <a id="t$it" href="c.xhtml#c$it">$it</a></p>""" }, "c" to c + calls("#n", 1..20) + item + (1..20).joinToString("") { "<p id=\"n$it\">$it. Сноска.</p>" })
        assertEquals((1..20).map { "n$it" }, notesOf(e).keys.toList()); assertTrue(e.all().containsAll(want + "2. Билеты покупают заранее."))
    }

    /** Книга-игра, указатель, сборник афоризмов, задачник: нумерованный текст, на который ссылаются по номеру, остается в книге. */
    @Test fun numberedTextIsNotNotes() {
        noNotes(noted("c" to """<h3 id="p45">45</h3><p>За дверью темно и тихо, идите на <a href="#p46">46</a>.</p><h3 id="p46">46</h3><p>Стена, вернитесь на <a href="#p45">45</a>.</p>"""),
            "45", "За дверью темно и тихо, идите на 46.", "46", "Стена, вернитесь на 45.")
        noNotes(noted("c" to """<h3 id="p1">1</h3><p>Темно и тихо, идите дальше (<a href="#p3">3</a>) или (<a href="#p2">2</a>).</p><h3 id="p2">2</h3><p>Конец.</p><h3 id="p3">3</h3><p>Дальше.</p>"""),
            "1", "Темно и тихо, идите дальше (3) или (2).", "2", "Конец.", "3", "Дальше.")
        noNotes(noted("s1" to """<h3 id="p1">1</h3><p>За дверью темно и тихо, идите на&#160;<a href="s2.xhtml#p2">2</a></p>""", "s2" to """<h3 id="p2">2</h3><p>Стена.</p>""", ncx = point("1", "s1.xhtml") + point("2", "s2.xhtml")),
            "1", "За дверью темно и тихо, идите на 2", "2", "Стена.")
        noNotes(noted("a" to """<p id="n12">12. Афоризм.</p><p id="n13">13. Еще.</p>""", "i" to """<p>Иванов, <a href="a.xhtml#n12">12</a>, <a href="a.xhtml#n13">13</a></p><p>Петров,<a href="a.xhtml#n12">12</a>,<a href="a.xhtml#n13">13</a></p>"""),
            "12. Афоризм.", "13. Еще.", "Иванов, 12, 13", "Петров,12,13")
        noNotes(noted("z" to """<p id="z1">1. Дверь. <a href="o.xhtml#o1">Ответ</a></p><p id="z2"><a href="o.xhtml#o2">2</a>. Окно.</p><p>Решите задачу про окно и дверь №<a href="#z2">2</a>.</p>""",
            "o" to """<p id="o1">Задача <a href="z.xhtml#z1">1</a>: да</p><p id="o2">Задача <a href="z.xhtml#z2">2</a>: нет</p>"""),
            "1. Дверь. Ответ", "2. Окно.", "Решите задачу про окно и дверь №2.", "Задача 1: да", "Задача 2: нет")
        // план с разделами: за номером идут абзацы
        val plan = (1..4).flatMap { listOf("$it. Раздел", "Первый абзац $it.", "Второй абзац $it.") }
        noNotes(noted("c" to calls("#s", 1..4) + (1..4).joinToString("") { "<p id=\"s$it\">$it. Раздел</p><p>Первый абзац $it.</p><p>Второй абзац $it.</p>" }), *((1..4).map { "$say[$it]." } + plan).toTypedArray())
        // афоризмы calibre: разметки вчетверо больше, чем текста; вся книга из них, без лишней главы
        fun aph(text: String) = epub("t" to (1..30).joinToString("") { """<p class="calibre5">$text <a class="calibre3" id="t$it" href="c.xhtml#c$it">$it</a></p>""" },
            "c" to (1..30).joinToString("") { """<p class="calibre5" id="c$it"><a class="calibre3" href="t.xhtml#t$it">$it</a><span class="calibre7">. Короткая мысль на пять десятков знаков.</span></p>""" })
        for (t in listOf("Афоризм", "Афоризм о жизни и смерти")) aph(t).let { assertEquals(0, it.notes.size); assertEquals("1. Короткая мысль на пять десятков знаков.", it.all()[30]) }
    }

    private val texts = listOf(listOf("Первая.", "Еще."), listOf("Вторая."), listOf("Третья."))
    private fun numbered(item: (Int, List<String>) -> String) = texts.withIndex().joinToString("") { (i, t) -> item(i + 1, t.map { "<p>$it</p>" }) }

    /** Файл сносок: номер заголовком или абзацем, в обертке и без, продолжение до следующего номера. */
    @Test fun noteFileTakesContinuation() {
        val c = "c" to """<h1>Г</h1><p>$say<a href="n.xhtml#n1">1</a> и<sup><a href="n.xhtml#n2">2</a></sup>, да<a href="n.xhtml#n3">[3]</a>.</p>"""
        fun check(what: String, n: String, want: List<List<String>> = texts, left: List<String> = emptyList()) {
            val d = noted(c, "n" to "<h1>Примечания</h1>$n")
            assertEquals(what, want, d.notes.values.map { v -> v.map { it.text } }); assertEquals(what, listOf("Г", "${say}1 и2, да[3].") + left, d.all())
        }
        check("обертка", numbered { i, t -> "<div id=\"n$i\"><h4>$i</h4>${t.joinToString("")}</div>" })
        check("h4 и абзацы", numbered { i, t -> "<h4 id=\"n$i\">$i</h4>${t.joinToString("")}" })
        check("номер абзацем", numbered { i, t -> "<p id=\"n$i\">$i</p>${t.joinToString("")}" })
        check("плоские", numbered { i, t -> "<p id=\"n$i\">$i. ${t[0].drop(3)}${t.drop(1).joinToString("")}" }, listOf(listOf("1. Первая.", "Еще."), listOf("2. Вторая."), listOf("3. Третья.")))
        val h4 = numbered { i, t -> "<h4 id=\"n$i\">$i</h4>${t.joinToString("")}" }; val bio = listOf("Об авторе", "Иванов родился.", "Умер.")
        check("дальше заголовок", "$h4<h2>Об авторе</h2><p>Иванов родился.</p><p>Умер.</p>", texts, listOf("Примечания") + bio)
        // без заголовка последняя берет только свой блок, хотя у первой есть продолжение
        val last = numbered { i, t -> "<p id=\"n$i\">$i. ${t[0].drop(3)}${t.drop(1).joinToString("")}" }
        check("дальше абзац, номер в блоке", last + bio.joinToString("") { "<p>$it</p>" }, listOf(listOf("1. Первая.", "Еще."), listOf("2. Вторая."), listOf("3. Третья.")), listOf("Примечания") + bio)
        val two = numbered { i, t -> "<p id=\"n$i\">$i</p>${t.take(1).joinToString("")}" }
        check("дальше абзац", two + bio.joinToString("") { "<p>$it</p>" }, texts.map { it.take(1) }, listOf("Примечания") + bio)
        // короткая реплика среди обычных меток: ряд номеров не рвется
        assertEquals(4, noted("c" to calls("n.xhtml#n", 1..2) + "<p>- Да<a href=\"n.xhtml#n3\">[3]</a>.</p>" + calls("n.xhtml#n", 4..4), "n" to (1..4).joinToString("") { "<h4 id=\"n$it\">$it</h4><p>Сноска.</p>" }).notes.size)
        // "см. прим. 2" звучит, метка 2 нет; ссылка на место внутри сноски - ее же метка
        val p = noted("c" to calls("n.xhtml#n", 1..3) + "<p>$say, см. прим. <a href=\"n.xhtml#n2\">2</a> и дальше<a href=\"n.xhtml#in\">[3]</a>.</p>", "n" to "<p id=\"n1\">1. А.</p><p id=\"n2\">2. Б.</p><div id=\"n3\"><p id=\"in\">3. В.</p></div>").chapters[0].paras
        assertEquals(listOf("n1", "n2", "n3", "n3"), p.flatMap { q -> q.notes.map { it.id.substringAfter('#') } }); assertEquals("$say, см. прим. 2 и дальше[3].", p[3].text)
        // звездочки в том же файле нумерации не мешают
        assertEquals(mapOf("a1" to listOf("* Прим."), "n1" to listOf("1. Комм.", "Еще."), "n2" to listOf("2. Да."), "n3" to listOf("3. Нет.")),
            notesOf(noted("c" to """<p>$say<a href="n.xhtml#n1">1</a> и дело<a href="n.xhtml#a1">*</a>, да<a href="n.xhtml#n2">2</a>, нет<a href="n.xhtml#n3">3</a></p>""", "n" to """<p id="a1">* Прим.</p><p id="n1">1. Комм.</p><p>Еще.</p><p id="n2">2. Да.</p><p id="n3">3. Нет.</p>""")))
        // второй файл продолжает нумерацию первого
        val d = noted("c" to calls("n.xhtml#n", 1..3) + calls("m.xhtml#n", 4..5), "n" to h4, "m" to "<h4 id=\"n4\">4</h4><p>Раз.</p><p>Два.</p><h4 id=\"n5\">5</h4><p>Три.</p>")
        assertEquals(texts + listOf(listOf("Раз.", "Два."), listOf("Три.")), d.notes.values.map { v -> v.map { it.text } })
    }

    /** Не файл сносок: заголовки со словами, пропущенный номер, длинные главы, метка вне текста. Текст весь в книге. */
    @Test fun notNoteFile() {
        fun c(ns: Iterable<Int>) = "c" to calls("n.xhtml#n", ns)
        fun zero(n: String, cc: Pair<String, String> = c(1..3)) = noted(cc, "n" to n).let { assertEquals(emptyMap<String, List<String>>(), notesOf(it)); it.all() }
        assertTrue("Первая." in zero(numbered { i, t -> "<div id=\"n$i\"><h4>$i. Начало</h4>${t.joinToString("")}</div>" }))
        assertTrue("Еще." in zero("<h4 id=\"n1\">1</h4><p>Первая.</p><h4 id=\"n2\">2</h4><p>Еще.</p><h4 id=\"n4\">4</h4><p>Да.</p>", c(listOf(1, 2, 4))))
        assertTrue("Да." in zero(numbered { i, _ -> "<h4 id=\"n$i\">$i</h4><p>${"Глава. ".repeat(400)}</p><p>Да.</p>" }))
        assertTrue("разделы", "Два." in zero((1..3).joinToString("") { "<p id=\"n$it\">$it. Раздел</p><p>Раз.</p><p>Два.</p>" }))
        assertTrue("Первая." in zero(numbered { i, t -> "<h4 id=\"n$i\">$i</h4>${t.joinToString("")}" }, "c" to (1..3).joinToString("") { "<p>Глава <a href=\"n.xhtml#n$it\">[$it]</a></p>" }))
    }

    /** Одна сноска не по порядку или ссылка из сноски на сноску не отключает остальные. */
    @Test fun oneOddNoteKeepsOthers() {
        val order = (1..30).toMutableList().apply { remove(7); add(20, 7) }
        val d = noted("c" to calls("n.xhtml#n", order),
            "n" to (1..30).joinToString("") { "<p id=\"n$it\">$it. Сноска${if (it == 9) ", см. прим.<a href=\"#n4\">4</a>" else ""}.</p>" })
        assertEquals((1..30).map { "n$it" }, d.notes.keys.map { it.substringAfter('#') }.sortedBy { it.drop(1).toInt() })
    }

    /** Вне файла сносок уходит только сам блок: абзац между сносками, пункт оглавления и глава остаются в книге. */
    @Test fun onlyOwnBlockOutsideNoteFile() {
        val nav = """<nav epub:type="toc"><ol><li><a href="c.xhtml#a">Начало</a></li><li><a href="c.xhtml#b">Конец</a></li></ol></nav>"""
        val d = noted("c" to """<p id="a">$say<a href="#fn1">[1]</a> Б<a href="#fn2">[2]</a></p><p id="fn1">1. Сноска.</p><p>Еще строка.</p><p id="b">Финал.</p><p id="fn2">2. Сноска.</p>""", nav = nav)
        assertEquals("за первой обычный текст", listOf("$say[1] Б[2]", "1. Сноска.", "Еще строка.", "Финал."), d.all()); assertEquals(mapOf("fn2" to listOf("2. Сноска.")), notesOf(d))
        // пункт главы среди настоящих сносок того же файла; пустой абзац между сносками - не текст
        val g = noted("c" to calls("#n", 1..3) + """<p>Подробнее в пункте <a href="#p2">2</a> и в пункте<a href="#p2">[2]</a>, там все написано.</p><p id="p2">2. Билеты покупают заранее.</p><p>Текст.</p>""" +
            (1..3).joinToString("<p>&#160;</p>") { "<p id=\"n$it\">$it. Сноска.</p>" })
        assertEquals(setOf("n1", "n2", "n3"), notesOf(g).keys); assertTrue("2. Билеты покупают заранее." in g.all())
        // сноска перед своей меткой: сомнение, все в тексте
        noNotes(noted("c" to """<p id="n1"><a href="#r1">1</a> Сноска.</p><p>$say<a id="r1" href="#n1">1</a>.</p><p>Еще текст.</p><p id="n2"><a href="#r2">2</a> Сноска.</p><p>$say<a id="r2" href="#n2">2</a>.</p>"""),
            "1 Сноска.", "${say}1.", "Еще текст.", "2 Сноска.", "${say}2.")
        val e = noted("c" to """<p>$say<a id="r1" href="#n1">1</a> и<a id="r2" href="#n2">2</a>.</p><p id="n1"><a href="#r1">1</a> Сноска.</p><p>Абзац главы.</p><p id="n2"><a href="#r2">2</a> Сноска.</p>""")
        assertEquals(listOf("${say}1 и2.", "Абзац главы."), e.all()); assertEquals(2, e.notes.size)
        // глава с номером, формула с картинкой, раздел с похожим именем
        noNotes(noted("c" to """<p>$say<a href="c5.xhtml#c5">[5]</a>.</p>""", "c5" to """<h2 id="c5">5</h2><p>Первый.</p><p>Второй.</p>""", ncx = point("1", "c.xhtml") + point("5", "c5.xhtml")),
            "$say[5].", "5", "Первый.", "Второй.")
        val f = noted("c" to """<p>$say<a href="c1.xhtml#f5">(5)</a> следует</p>""", "c1" to """<p id="f5"><img src="f5.png"/> (5)</p><p>где m - масса.</p><p>Далее.</p><h2>Параграф 2</h2>""")
        assertEquals(0, f.notes.size); assertEquals(1, f.images.size); assertEquals(listOf("$say(5) следует", "", "(5)", "где m - масса.", "Далее.", "Параграф 2"), f.all())
        noNotes(noted("c" to """<p>$say в тетради <a href="t.xhtml#notebook3">3</a></p>""", "t" to """<h2 id="notebook3">3</h2><p>А.</p><p>Б.</p><h2 id="notebook4">4</h2><p>В.</p>"""), "$say в тетради 3", "3", "А.", "Б.", "4", "В.")
        noNotes(noted("c" to """<p>$say<a href="t.xhtml#notebook3">[3]</a></p>""", "t" to """<p id="notebook3">3. Вся тетрадь.</p>"""), "$say[3]", "3. Вся тетрадь.")
        assertEquals("название целым словом", 1, noted("c" to """<p>$say<a href="t.xhtml#a3">[3]</a></p>""", "t" to """<p>Текст.</p><p class="MsoFootnoteText" id="a3">3. Сноска.</p>""").notes.size)
    }

    /** Настоящие сноски не прикрывают задачник: порядок проверяется в каждом файле. */
    @Test fun notesDoNotCoverNumberedText() {
        val calls = (1..100).joinToString("") { i -> "<p>$say<a href=\"n.xhtml#n$i\">[$i]</a>" + (if (i % 5 == 0) ", см. задачу<a href=\"z.xhtml#z${i / 5 * 7 % 20 + 1}\">[${i / 5 * 7 % 20 + 1}]</a>" else "") + " и дальше обычный текст книги.</p>" }
        for (z in listOf<(Int) -> String>({ "<p id=\"z$it\">$it. Условие.</p>" }, { "<h4 id=\"z$it\">$it</h4><p>Условие.</p>" })) {
            val d = noted("c" to calls, "n" to "<h2>Примечания</h2>" + (1..100).joinToString("") { "<p id=\"n$it\">$it. Сноска.</p>" }, "z" to "<h2>Задачи</h2>" + (1..20).joinToString("", transform = z))
            assertEquals(100, d.notes.size); assertTrue(d.notes.keys.all { "n.xhtml" in it }); assertEquals(20, d.all().count { "Условие." in it })
        }
    }

    @Test fun shyNotesFound() {
        assertEquals("две метки рядом", 3, noted("c" to """<p>$say<sup><a href="n.xhtml#n1">1</a>,<a href="n.xhtml#n2">2</a></sup>, да<a href="n.xhtml#n3">3</a></p>""", "n" to """<p id="n1">1. А.</p><p id="n2">2. Б.</p><p id="n3">3. В.</p>""").notes.size)
        assertEquals("номер через пробел, ссылка назад", 1, noted("c" to """<p>$say <a href="n.xhtml#n1" id="r1">1</a></p>""", "n" to """<p id="n1"><a href="c.xhtml#r1">1</a> Текст</p>""").notes.size)
        assertEquals("Word", mapOf("_ftn1" to listOf("1 Текст")), notesOf(noted("c" to """<p>$say <a href="#_ftn1" name="_ftnref1">1</a></p><div id="ftn1"><p><a href="#_ftnref1" name="_ftn1">1</a> Текст</p></div>""")))
        assertEquals("знак перед меткой любой, метка до [9999]", 4,
            noted("c" to """<p>$say на 15&#160;%<a href="n.xhtml#n1">1</a>, «слово*<a href="n.xhtml#n2">2</a>»<a href="n.xhtml#n3">3</a>, дело<a href="n.xhtml#n4">[1004]</a></p>""",
                "n" to """<p id="n1">1. А.</p><p id="n2">2. Б.</p><p id="n3">3. В.</p><p id="n4">1004. Г.</p>""").notes.size)
    }

    // ---------- чистый текст ----------

    @Test fun supNumbers() {
        assertEquals(listOf("слово и дело, он. Да", "x² 5 м², 3 км³ 10⁶ 1st", "В 1941 году", "1 Сам абзац"),
            texts("""<p>слово<sup>17</sup> и дело <sup>[2]</sup>, он.<sup>*</sup> Да<sup><a href="#zz">5</a></sup></p>
                <p>x<sup>2</sup> 5 м<sup><i>2</i></sup>, 3 км<sup>3</sup> 10<sup>6</sup> 1<sup>st</sup></p><p>В 1941<sup>5</sup> году</p><p><sup>1</sup> Сам абзац</p>"""))
        assertEquals(listOf("со «своими». Он", "в 6 1/2 часа и 1/3, 10⁻²⁶ и ¹⁸O, (6371 км)² (Исх.)"), texts("""<p>со «своими» <sup>22</sup> . Он</p>
            <p>в 6<sup>1</sup>/<sub>2</sub> часа и <sup>1</sup>/3, 10<sup>–26</sup> и <sup>18</sup>O, (6371 км)<sup>2</sup> (Исх.)<sup>*</sup></p>""").map { it.replace(" 18O", " ¹⁸O") })
        assertEquals("слово, м²", fb2("<section><p>слово<sup>17</sup>, м<sup>2</sup></p></section>").chapters[0].paras[0].text)
        val p = fb2("""<section><p>Слово<a l:href="#n1" type="note"><sup>1</sup></a> и<sup><a l:href="#n2" type="note">2</a></sup>.</p></section>""").chapters[0].paras[0]
        assertEquals("Слово1 и2.", p.text); assertEquals(listOf("1", "2"), p.notes.map { it.label })
    }

    /** Степени единиц, скобок и круглых чисел; степени 1 не бывает; "9<sup>30</sup>" - время; чужие цифры разбор не роняют. */
    @Test fun supPowersAndTime() {
        assertEquals(listOf("5 см⁴, (1+x)¹⁰, 1000², 5000³, в 1941 году", "25 лет, ст. 264¹ и 110¹ УК, фильм 8 1∕2, В6¹⁵", "в 9:30 утра и в 12:00, 10³⁰ и 2¹⁰", "x٢"),
            texts("""<p>5 см<sup>4</sup>, (1+x)<sup>10</sup>, 1000<sup>2</sup>, 5000<sup>3</sup>, в 1941<sup>2</sup> году</p><p>25<sup>1</sup> лет, ст. 264<sup>1</sup> и 110<sup>1</sup> УК, фильм 8<sup>1</sup>∕2, В6<sup>15</sup></p>
                <p>в 9<sup>30</sup> утра и в 12<sup>00</sup>, 10<sup>30</sup> и 2<sup>10</sup></p><p>x<sup>٢</sup></p>"""))
    }

    /** Степень без <sup>: стилем, говорящим классом, в MathML; показатель буквой. Раньше выходило 53 (форум 26.12.2026). */
    @Test fun supWithoutTag() = assertEquals(listOf("5³ и 7², слово и дело", "2ⁿ и xⁿ⁺¹, 1st", "x² + (a + b)³ дальше", "10⁻³"),
        texts("""<p>5<span style="font-size:70%; vertical-align: super;">3</span> и 7<span class="sup">2</span>, слово<span class="sup">4</span> и дело</p>
            <p>2<sup>n</sup> и x<sup>n+1</sup>, 1<sup>st</sup></p>
            <p><math><msup>
              <mi>x</mi>
              <mn>2</mn>
            </msup><mo>+</mo><msup><mrow><mo>(</mo><mi>a</mi><mo>+</mo><mi>b</mi><mo>)</mo></mrow><mn>3</mn></msup></math> дальше</p>
            <p><math><msup><mn>10</mn><mrow><mo>-</mo><mn>3</mn></mrow></msup></math></p>"""))

    /** Степень классом из файла стилей, как пишут InDesign и Calibre: "52 = 25" вместо 5² (форум 26.12.2026). */
    @Test fun supFromCss() {
        val high = HashSet<String>()
        BookParser.raisedClasses("""@charset "utf-8"; /* .no { vertical-align: super } */ .calibre1 { vertical-align: baseline } p.t span.char-style-override-5, .calibre7 { font-size: 58%; vertical-align: super; }
            .up { position: relative; top: -0.4em } .em { vertical-align: 0.35em } .low { vertical-align: -0.2em } .zero { vertical-align: 0 } .margin { margin-top: -5px } .calibre8 a { vertical-align: super }""", high)
        assertEquals(setOf("char-style-override-5", "calibre7", "up", "em"), high)
        val css = "span.c5 { vertical-align:super; font-size:58.3% }"; val page = """<p>Запишем так: 5<span class="c5">2</span> = 25, 5<span class="b c5">3</span> = 125 и до 5<span class="c5"><i>10</i></span> = 9 765 625, слово<span class="c5">4</span>.</p>"""
        val z = java.io.ByteArrayOutputStream().also { b -> java.util.zip.ZipOutputStream(b).use { o -> for ((n, x) in listOf("a.opf" to """<package><manifest><item id="c" href="c.xhtml" media-type="application/xhtml+xml"/><item id="s" href="s.css"/></manifest><spine><itemref idref="c"/></spine></package>""",
            "s.css" to css, "c.xhtml" to "<html><body>$page</body></html>")) { o.putNextEntry(java.util.zip.ZipEntry(n)); o.write(x.toByteArray()); o.closeEntry() } } }.toByteArray()
        assertEquals("Запишем так: 5² = 25, 5³ = 125 и до 5¹⁰ = 9 765 625, слово.", BookParser.parse(z, "a.epub").chapters.flatMap { it.paras }.single().text)
    }

    @Test fun supAfterDatesAndSmallNumbers() {
        assertEquals(listOf("Иванов (1901-1945) часто, украл в 25 лет, СТАТЬЯ 105¹", "3¹⁰ и 5²⁰, но в 3:10 и к 9:15, 7:30, до 10²⁰ эВ"),
            texts("""<p>Иванов (1901-1945)<sup>15</sup> часто, украл в 25<sup>1</sup> лет, СТАТЬЯ 105<sup>1</sup></p><p>3<sup>10</sup> и 5<sup>20</sup>, но в 3<sup>10</sup> и к 9<sup>15</sup>, 7<sup>30</sup>, до 10<sup>20</sup> эВ</p>"""))
    }

    @Test fun supKeepsStyles() {
        val p = paras("<p><i>курсив<sup>1</sup></i> дальше <b>жир</b></p>")[0]
        assertEquals("курсив дальше жир", p.text)
        assertEquals(listOf("курсив", "жир"), p.styles.map { p.text.substring(it.start, it.end) })
    }

    @Test fun pageBreaksAndHiddenNotRead() {
        assertEquals(listOf("Он шел домой.", "Дальше.", "a hidden b"), texts("""<p>Он шел <span epub:type="pagebreak" id="p1">123</span>домой.</p>
            <div role="doc-pagebreak" id="p2"><p>124</p></div><p hidden="hidden">Нет</p><div hidden><p>Нет</p><div>Нет</div><img src="x.png"/></div><p>Дальше<span hidden="">!!</span>.</p>
            <p class="a hidden b">a hidden b</p><hr hidden=""/>"""))
        // спрятанная всплывающая сноска остается сноской
        val d = epub("c" to """<h1>Г</h1><p>А<a epub:type="noteref" href="#f">1</a>.</p><section hidden="hidden"><p>Нет</p><aside epub:type="footnote" id="f"><p>Сн.</p></aside></section>""")
        assertEquals(listOf("Г", "А1."), d.chapters.single().paras.map { it.text })
        assertEquals(listOf("Сн."), d.notes.values.single().map { it.text })
    }

    @Test fun dropCaps() {
        assertEquals(listOf("Однажды утром.", "— Ну вот", "", "Начало"), texts("""<p><span class="cap"><img src="o.png" alt="О"/></span>днажды утром.</p>
            <p>— <img src="n.png" alt="Н"/>у вот</p><p><img src="k.png" alt="К"/>Начало</p>"""))
        assertEquals(listOf("Однажды"), texts("""<p><span class="dropcap"><b>О</b></span>днажды</p>"""))
        assertTrue(epub("c" to """<p><img src="o.png" alt="О"/>днажды</p>""").images.isEmpty())
    }

    @Test fun tableCells() {
        assertEquals(listOf("Иван,\t\t25", "Итого:\t7", "Конец."), texts("<table><tr><td>Иван</td><td> </td><td>25</td></tr><tr><th>Итого:</th><td><b>7</b></td></tr></table><p>Конец.</p>"))
        assertEquals(listOf("До.", "Имя,\tГод", "Петр,\t\t1700", "После."),
            fb2("<section><p>До.</p><table><tr><th>Имя</th><th>Год</th></tr><tr><td>Петр</td><td/><td>1700</td></tr></table><p>После.</p></section>").chapters[0].paras.map { it.text })
    }

    /** Абзацы внутри ячеек - один ряд, а не список; верстка таблицей (глава, список, картинка в ячейке) не склеивается. */
    @Test fun tableCellParagraphs() {
        assertEquals(listOf("Уровень,\tОпыт", "1,\t100 очков", "2,\t200, а затем еще", "Конец."), texts("""<table><thead><tr><th><p class="h">Уровень</p></th><th><p>Опыт</p></th></tr></thead>
            <tbody><tr><td>
                <p>1</p>
            </td><td><div><p>100 очков</p></div></td></tr><tr><td><p>2</p></td><td><p>200,</p><p>а затем еще</p></td></tr></tbody></table><p>Конец.</p>"""))
        assertEquals(listOf("Слева.", "Справа первый.", "Справа второй."), texts("<table><tr><td><p>Слева.</p></td><td><p>Справа первый.</p><ul><li>Справа второй.</li></ul></td></tr></table>"))
        val long = "Это глава, сверстанная таблицей. ".repeat(20).trim()
        assertEquals(listOf("1", long), texts("<table><tr><td><p>1</p></td><td><p>$long</p></td></tr></table>"))
    }

    /** MathML и индексы классами InDesign - строкой, из которой голос прочтет формулу. */
    @Test fun formulas() {
        assertEquals(listOf("Корни x = (−b ± √(b² − 4ac))/(2a), конец."), texts("""<p>Корни <math><mi>x</mi><mo>=</mo><mfrac><mrow><mo>−</mo><mi>b</mi><mo>±</mo><msqrt><mrow><msup><mi>b</mi><mn>2</mn></msup><mo>−</mo><mn>4</mn><mi>a</mi><mi>c</mi></mrow></msqrt></mrow><mrow><mn>2</mn><mi>a</mi></mrow></mfrac></math>, конец.</p>"""))
        assertEquals(listOf("Раундов log₂ N, итого R_нов."), texts("""<p>Раундов log<span class="Subscript _idGenCharOverride-2">2</span> <em>N</em>, итого R<span class="Subscript">нов</span>.</p>"""))
    }

    /** Карточки таблицей: карта - абзац, а не строка списка на каждое слово; точка за формулой картинкой не строка. */
    @Test fun tableCards() {
        fun card(vararg p: String) = "<td>" + p.joinToString("\n") { "<p class=\"c\">$it</p>" } + "</td>"
        assertEquals(listOf("Мощность, +1 Биология (Колода A)", "Булава с шипами, Стоимость: 2G + 2X, Вытягивание 1, Урон 2 (Колода C)", "Конец."),
            texts("<table><tr>${card("Мощность", "+1 Биология", "(Колода A)")}${card("Булава", "с шипами", "Стоимость:", "2G + 2X", "Вытягивание 1,", "Урон 2", "(Колода C)")}</tr></table><p>Конец.</p>"))
        assertEquals(listOf("Равно:", "", "Дальше."), texts("""<p>Равно:</p><p><img src="e.png"/>.</p><p>Дальше.</p>"""))
    }

    /** Табуляций между ячейками столько, на сколько столбцов правее следующая: пустые и объединенные ячейки столбцы не сдвигают. */
    @Test fun tableSpans() {
        assertEquals(listOf("Карты,\tИздержки,\t\tБаланс", "\tБиология,\tМагия,\t0", "Удар,\t–1,\t\t2", "\tкамень,\tножницы", "Конец."), texts("""<table>
            <tr><td rowspan="2"><p>Карты</p></td><td colspan="2"><p>Издержки</p></td><td><p>Баланс</p></td></tr><tr><td><p>Биология</p></td><td><p>Магия</p></td><td>0</td></tr>
            <tr><td>Удар</td><td>–1</td><td/><td>2</td></tr></table><table><tr><td></td><td>камень</td><td>ножницы</td></tr></table><p>Конец.</p>"""))
    }

    /** Незакрытая строка таблицы не уносит остаток книги. */
    @Test fun fb2RowWithoutEndTag() {
        fun t(b: String) = fb2(b).chapters.flatMap { it.paras }.map { it.text }
        assertEquals(listOf("A", "Дальше.", "Глава", "Б."), t("<section><table><tr><td>A</td></table><p>Дальше.</p></section><section><title><p>Глава</p></title><p>Б.</p></section>"))
        assertEquals(listOf("A,\tB", "C", "Б."), t("<section><table><tr><td>A</td><td>B</td><tr><td>C</td></section><section><p>Б.</p></section>"))
        assertEquals(listOf("А.", "Хвост"), t("<section><p>А.</p><p>Хвост"))
    }

    @Test fun sceneBreaks() {
        fun kinds(d: BookDoc) = d.chapters.flatMap { it.paras }.map { it.kind to it.text }
        val want = listOf(ParaKind.TEXT to "А.", ParaKind.SCENE to "", ParaKind.TEXT to "Б.")
        assertEquals(want, kinds(epub("c" to "<p>А.</p><hr/><p>Б.</p>")))
        assertEquals(want, kinds(epub("c" to "<p>А.</p><p>* * *</p><hr/><p>Б.</p><hr class='end'/>")))
        assertEquals(want, kinds(fb2("<section><p>А.</p><subtitle>* * *</subtitle><p>Б.</p></section>")))
        assertEquals(want, kinds(fb2("<section><p>А.</p><p>— — —</p><p>Б.</p></section>")))
        assertEquals(want, kinds(txt("А.\n***\nБ.")))
        val d = fb2("<section><p>А.</p><p>⁂</p><p>Б.</p></section>")
        assertEquals(d.chapters[0].paras[1].start + 1, d.chapters[0].paras[2].start); offsetsOk(d)
        // линия перед заголовком в середине файла тоже
        assertEquals(listOf(ParaKind.TEXT, ParaKind.TITLE, ParaKind.TEXT), kinds(epub("c" to "<p>А.</p><hr/><h2>Г</h2><p>Б.</p>")).map { it.first })
        val e = epub("c" to """<h1>1</h1><p>А.</p><hr id="g"/><h2 id="h">Г</h2><p>Б.</p>""", ncx = point("1", "c.xhtml") + point("Г", "c.xhtml#h"))
        assertEquals(listOf("1" to listOf("1", "А."), "Г" to listOf("Г", "Б.")), e.shape())
        // линия под заголовком - украшение, а не смена сцены
        assertEquals(listOf(ParaKind.TITLE, ParaKind.TEXT), kinds(epub("c" to "<h1>Г</h1><hr/><p>А.</p>")).map { it.first })
    }

    // ---------- страницы бумажного издания ----------

    /** Страница и что стоит в книге на ее начале. */
    private fun BookDoc.printed(n: Int = 6) = chapters.flatMap { it.paras }.joinToString("\n") { it.text }.let { t -> printed.map { it.label to t.substring(it.offset).take(n) } }
    private fun list(vararg p: Pair<String, String>) = """<nav epub:type="toc"><ol><li><a href="a.xhtml">А</a></li><li><a href="b.xhtml">Б</a></li></ol></nav><nav epub:type="page-list" hidden=""><ol>""" +
        p.joinToString("") { (l, h) -> """<li><a href="$h">$l</a></li>""" } + "</ol></nav>"

    /** Список страниц: римские, посреди абзаца, между абзацами, начало файла; страница без места в книге пропадает. Глав больше не стало. */
    @Test fun pageListOfNav() {
        val d = epub("a" to """<span epub:type="pagebreak" id="pvi" title="vi"/><p>Вступление.</p><p>Долго шел <span id="p1" epub:type="pagebreak">1</span>он домой.</p>""",
            "b" to """<p>Текст.</p><div epub:type="pagebreak" id="p3">3</div><p>  </p><p>Конец.</p>""",
            nav = list("vi" to "a.xhtml#pvi", "Стр. 1" to "a.xhtml#p1", "2" to "b.xhtml", "3" to "b.xhtml#p3", "4" to "b.xhtml#нет", "5" to "c.xhtml"))
        assertEquals(listOf("vi" to "Вступл", "1" to "он дом", "2" to "Текст.", "3" to "Конец."), d.printed())
        assertEquals(listOf("А" to listOf("Вступление.", "Долго шел он домой."), "Б" to listOf("Текст.", "Конец.")), d.shape()); offsetsOk(d)
    }

    /** toc.ncx: pageList рядом с navMap; список страниц важнее меток в тексте, а без списков хватает меток. */
    @Test fun pageListOfNcxAndBreaks() {
        fun target(l: String, src: String) = """<pageTarget type="normal" value="$l"><navLabel><text>$l</text></navLabel><content src="$src"/></pageTarget>"""
        val body = arrayOf("a" to """<p>Раз <a id="p1" epub:type="pagebreak" title="11"></a>два.</p>""", "b" to """<p>Три.</p><p role="doc-pagebreak" aria-label=" page 12. ">12</p><p>Четыре.</p><p>Пять <b epub:type="pagebreak">13</b>шесть.</p>""")
        val toc = point("А", "a.xhtml") + point("Б", "b.xhtml")
        val d = epub(*body, ncx = "$toc</navMap><pageList>${target("1", "a.xhtml#p1")}${target("2", "b.xhtml")}</pageList><navMap>")
        assertEquals(listOf("1" to "два.\nТ", "2" to "Три.\nЧ"), d.printed()); assertEquals(listOf("А", "Б"), d.chapters.map { it.title })
        assertEquals(listOf("11" to "два.", "12" to "Четы", "13" to "шест"), epub(*body, ncx = toc).printed(4))
        assertEquals("мертвый список не в счет", 3, epub(*body, nav = list("1" to "x.xhtml")).printed.size)
        assertEquals("нет страниц", 0, epub("a" to "<p>А.</p>").printed.size)
    }

    /** Номер без epub:type, на который ведет список, не звучит и не виден; заголовок "5" и слова на том же месте остаются. */
    @Test fun visibleNumberOfListedPage() {
        val d = epub("a" to """<p>Сло<a id="p5">[Pg 5]</a>во.</p><h2 id="p6">6</h2><p id="p7">7 ноября.</p><p>Он <span id="p8">8 раз</span> мок.</p>""", "b" to "<p>Б.</p>",
            nav = list("5" to "a.xhtml#p5", "6" to "a.xhtml#p6", "7" to "a.xhtml#p7", "8" to "a.xhtml#p8"))
        assertEquals(listOf("Слово.", "6", "7 ноября.", "Он 8 раз мок."), d.chapters[0].paras.map { it.text })
        assertEquals(listOf("5" to "во", "6" to "6\n", "7" to "7 ", "8" to "8 "), d.printed(2))
    }

    /** Длинный абзац режется, главы тоже: место страницы идет за своим словом. Линия перед заголовком и сноска его не сбивают. */
    @Test fun pagePlaceSurvivesCuts() {
        val long = (1..900).joinToString(" ") { if (it % 50 == 0) """<i epub:type="pagebreak" title="$it"></i>слово$it.""" else "слово$it" }
        val d = epub("a" to "<p>$long</p>", "b" to """<p>Эта по- вести <i epub:type="pagebreak" title="999"></i>тут: повести.</p><p>Б<a epub:type="noteref" href="#f">1</a>.</p><hr/><i epub:type="pagebreak" title="1000"></i><h2>Глава</h2><p>В.</p><aside epub:type="footnote" id="f"><p>С<i epub:type="pagebreak" title="1001"></i>н.</p></aside>""")
        assertTrue(d.chapters[0].paras.size > 2); assertEquals((50..900 step 50).map { "$it" to "слово$it" } + ("999" to "тут: пов") + ("1000" to "Глава\nВ"), d.printed(8).map { (l, t) -> l to t.trimEnd('.', ' ') })
        offsetsOk(d)
    }

    @Test fun wideDigitsAndLetters() {
        assertEquals(listOf("В 1945 году, ABz：да"), texts("<p>В １９４５ году, ＡＢｚ：да</p>"))
        assertEquals("В 1945", fb2("<section><p>В １９４５</p></section>").chapters[0].paras[0].text)
        assertEquals(listOf("В 1945"), txt("В １９４５").chapters[0].paras.map { it.text })
    }

    @Test fun emptyParagraphsAndPictureChapter() {
        val d = epub("a" to "<p></p>".repeat(5000) + "<p>А.</p>" + "<p> </p>".repeat(5000), "b" to """<div><img src="p.png"/></div>""", "c" to "<p>В.</p>")
        assertEquals(listOf(listOf("А."), listOf(""), listOf("В.")), d.chapters.map { c -> c.paras.map { it.text } })
        assertEquals(ParaKind.IMAGE, d.chapters[1].paras.single().kind)
        offsetsOk(d)
    }
}
