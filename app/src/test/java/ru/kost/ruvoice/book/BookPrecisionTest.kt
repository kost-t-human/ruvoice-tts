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

    @Test fun epub2NotesWithBackLinks() {
        val d = epub("c" to """<h1>Г</h1><p>Он сказал<a href="#n1" id="r1"><sup>[1]</sup></a> и ушел<a id="r2"></a><a href="n.xhtml#n2">2</a>.</p>
            <p class="footnote"><a id="n1"/> <a href="#r1">[1]</a> Первая. ↩</p><p>Текст дальше.</p>""",
            "n" to """<h3>Примечания</h3><p><a id="n2" href="c.xhtml#r2">2</a> Вторая <a href="c.xhtml#r2">↑</a></p>""")
        assertEquals(listOf("Г" to listOf("Г", "Он сказал[1] и ушел2.", "Текст дальше.")), d.shape())
        assertEquals(listOf("OEBPS/c.xhtml#n1" to "[1]", "OEBPS/n.xhtml#n2" to "2"), d.chapters[0].paras[1].notes.map { it.id to it.label })
        assertEquals(listOf("[1] Первая."), d.notes["OEBPS/c.xhtml#n1"]!!.map { it.text })
        assertEquals(listOf("2 Вторая"), d.notes["OEBPS/n.xhtml#n2"]!!.map { it.text })
    }

    /** Метка первой в абзаце: абзац и сноска начинаются одинаково и ссылаются друг на друга, сноска - вторая. */
    @Test fun epub2NoteMarkFirstInParagraph() {
        val d = epub("c" to """<h1>Г</h1><p>До:—<a href="#n0" id="r0">*</a></p><p><a href="#n1" id="r1">[1]</a> Утром.</p><p><a id="n0"/><a href="#r0">*</a> Ноль.</p><p><a id="n1"/><a href="#r1">[1]</a> Сноска.</p><p>Потом.</p>""")
        assertEquals(listOf("Г", "До:—*", "[1] Утром.", "Потом."), d.chapters.single().paras.map { it.text })
        assertEquals(listOf(listOf("* Ноль."), listOf("[1] Сноска.")), d.notes.values.map { n -> n.map { it.text } })
    }

    /** Номер через пробел от слова - сноска, только если так названа цель (Gutenberg). */
    @Test fun epub2NoteMarkApart() {
        val d = epub("c" to """<p>В Льеж <a href="n.xhtml#linknote-2" id="r2">2</a> за пробками.</p>""", "n" to """<p><a id="linknote-2"></a></p><p>2 (<a href="c.xhtml#r2">return</a>)<br/> [Льеж.]</p>""")
        assertEquals(listOf("В Льеж 2 за пробками."), d.chapters.flatMap { it.paras }.map { it.text }); assertEquals(1, d.notes.size)
    }

    @Test fun epub2NotesBySameNumber() {
        val d = epub("c" to """<h1>Г</h1><p>Слово<a href="n.xhtml#n1">[1]</a>, дело<a href="n.xhtml#n2">2</a>, тело<a href="n.xhtml#n3">*</a>.</p>""",
            "n" to """<h2>Примечания</h2><p id="n1">1. Первая.</p><div id="n2"><h4>2</h4><p>Вторая.</p></div><div id="n3"><div class="title"><p>*</p></div><p>Третья.</p><p>Еще.</p></div>""")
        assertEquals(listOf("Г"), d.chapters.map { it.title })
        assertEquals(mapOf("OEBPS/n.xhtml#n1" to listOf("1. Первая."), "OEBPS/n.xhtml#n2" to listOf("Вторая."), "OEBPS/n.xhtml#n3" to listOf("Третья.", "Еще.")),
            d.notes.mapValues { (_, v) -> v.map { it.text } })
        assertEquals(3, d.chapters[0].paras[1].notes.size)
    }

    /** Ссылка не сноска: цель начинается не с номера и не ссылается обратно; номера страниц, оглавление, "F1", "H2O". */
    @Test fun ordinaryLinksAreNotNotes() {
        val d = epub("t" to """<h1>Содержание</h1><p>Глава <a id="t1" href="c.xhtml#c1">1</a></p><p>Глава <a id="t2" href="c.xhtml#c2">2</a></p><p>Иванов, <a href="c.xhtml#p45">45</a></p>""",
            "c" to """<h2 id="c1"><a href="t.xhtml#t1">1</a></h2><p>Нажмите F<a href="#f">1</a>, выпейте H<sub>2</sub>O.</p><p id="f">Справка.</p><h2 id="c2">2</h2><p>Два.</p><p><a id="p45"/>45 лет спустя.</p><p>Конец.</p>""",
            ncx = point("Содержание", "t.xhtml") + point("1", "c.xhtml#c1") + point("2", "c.xhtml#c2"))
        assertEquals(emptyMap<String, List<Para>>(), d.notes)
        assertEquals(listOf("1", "Нажмите F1, выпейте H2O.", "Справка."), d.chapters[1].paras.map { it.text })
        assertEquals(listOf("2", "Два.", "45 лет спустя.", "Конец."), d.chapters[2].paras.map { it.text })
        assertTrue(d.chapters.all { c -> c.paras.all { it.notes.isEmpty() } })
    }

    private fun noNotes(d: BookDoc, vararg want: String) {
        assertEquals(emptyMap<String, List<Para>>(), d.notes); assertEquals(want.toList(), d.chapters.flatMap { it.paras }.map { it.text })
    }

    /** Номер главы со ссылкой назад в содержание и первый абзац главы - не сноска. */
    @Test fun contentsLinksAreNotNotes() {
        val t = "t" to """<p>Глава <a id="t1" href="c.xhtml#c1">1</a></p>"""
        val c = "c" to """<p class="title" id="c1"><a href="t.xhtml#t1">1</a></p><p>Первый абзац.</p>"""
        val want = arrayOf("Глава 1", "1", "Первый абзац.")
        noNotes(epub(t, c, ncx = point("С", "t.xhtml") + point("1", "c.xhtml#c1")), *want)
        noNotes(epub(t, c), *want)
        noNotes(epub("t" to """<p>Глава<sup><a id="t1" href="c.xhtml#c1">1</a></sup></p>""", "c" to """<p id="c1"><a href="t.xhtml#t1">1. Название</a></p><p>Абзац.</p>"""), "Глава", "1. Название", "Абзац.")
        noNotes(epub("c" to """<p>См<a href="#c">2</a></p><section id="c"><h2>2</h2><p>Финал</p></section>"""), "См2", "2", "Финал")
        noNotes(epub("c" to """<p>См<a href="#c">2</a></p><p>а</p><section id="c"><p id="x">2</p><p>Финал</p></section>""", ncx = point("С", "c.xhtml") + point("2", "c.xhtml#x")), "См2", "а", "2", "Финал")
    }

    /** Книга-игра и указатель: нумерованный текст, на который ссылаются по номеру, остается в книге. */
    @Test fun numberedTextIsNotNotes() {
        noNotes(epub("c" to """<h3 id="p45">45</h3><p>Дверь, идите на <a href="#p46">46</a>.</p><h3 id="p46">46</h3><p>Стена, вернитесь на <a href="#p45">45</a>.</p>"""),
            "45", "Дверь, идите на 46.", "46", "Стена, вернитесь на 45.")
        noNotes(epub("c" to """<h3 id="p1">1</h3><p>Идите (<a href="#p3">3</a>) или (<a href="#p2">2</a>).</p><h3 id="p2">2</h3><p>Конец.</p><h3 id="p3">3</h3><p>Дальше.</p>"""),
            "1", "Идите (3) или (2).", "2", "Конец.", "3", "Дальше.")
        noNotes(epub("a" to """<p id="n12">12. Афоризм.</p><p id="n13">13. Еще.</p>""", "i" to """<p>Иванов, <a href="a.xhtml#n12">12</a>, <a href="a.xhtml#n13">13</a></p><p>Петров,<a href="a.xhtml#n12">12</a>,<a href="a.xhtml#n13">13</a></p>"""),
            "12. Афоризм.", "13. Еще.", "Иванов, 12, 13", "Петров,12,13")
    }

    private fun notesOf(d: BookDoc) = d.notes.map { (k, v) -> k.substringAfter('#') to v.map { it.text } }.toMap()

    /** Номер сноски заголовком внутри ее блока: так выходит из fb2, где у сноски свой title. */
    @Test fun noteWithNumberHeading() {
        fun c(id: String) = "c" to """<h1>Г</h1><p>Слово<a href="n.xhtml#${id}1">1</a> и<sup><a href="n.xhtml#${id}2">2</a></sup>, да<a href="n.xhtml#${id}3">[3]</a>.</p>"""
        val texts = listOf(listOf("Первая.", "Еще."), listOf("Вторая."), listOf("Третья."))
        fun div(h: (Int) -> String) = "n" to "<h1>Примечания</h1>" + texts.withIndex().joinToString("") { (i, t) -> "<div id=\"n${i + 1}\"><h4>${h(i + 1)}</h4>${t.joinToString("") { "<p>$it</p>" }}</div>" }
        val a = epub(c("n"), div { "$it" })
        assertEquals(texts, notesOf(a).values.toList()); assertEquals(listOf("Г", "Слово1 и2, да[3]."), a.chapters.flatMap { it.paras }.map { it.text })
        assertEquals("заголовок из слов - глава", 0, epub(c("n"), div { "$it. Начало" }).notes.size)
        // Блок-заголовок с текстом следом: сноска, только если так названа.
        fun flat(id: String) = "n" to "<h1>Примечания</h1>" + texts.withIndex().joinToString("") { (i, t) -> "<h4 id=\"$id${i + 1}\">${i + 1}</h4>${t.joinToString("") { "<p>$it</p>" }}" }
        assertEquals(texts, notesOf(epub(c("fn"), flat("fn"))).values.toList()); assertEquals(0, epub(c("n"), flat("n")).notes.size)
    }

    /** Одна сноска не по порядку или ссылка из сноски на сноску не отключает остальные. */
    @Test fun oneOddNoteKeepsOthers() {
        assertEquals(mapOf("a1" to listOf("* Прим."), "k1" to listOf("1. Комм."), "k2" to listOf("2. Еще.")),
            notesOf(epub("c" to """<p>слово<a href="n.xhtml#k1">1</a> и дело<a href="n.xhtml#a1">*</a>, да<a href="n.xhtml#k2">2</a></p>""", "n" to """<p id="a1">* Прим.</p><p id="k1">1. Комм.</p><p id="k2">2. Еще.</p>""")))
        val order = (1..30).toMutableList().apply { remove(7); add(20, 7) }
        val d = epub("c" to order.joinToString("") { "<p>слово<a href=\"n.xhtml#n$it\">[$it]</a> и дело</p>" },
            "n" to (1..30).joinToString("") { "<p id=\"n$it\">$it. Сноска${if (it == 9) ", см. прим.<a href=\"#n4\">4</a>" else ""}.</p>" })
        assertEquals((1..30).map { "n$it" }, d.notes.keys.map { it.substringAfter('#') }.sortedBy { it.drop(1).toInt() })
    }

    /** "&#160;" перед ссылкой - пробел: "идите на 46" и указатель сносками не становятся. */
    @Test fun nbspEntityIsSpace() {
        noNotes(epub("s1" to """<h3 id="p1">1</h3><p>Идите на&#160;<a href="s2.xhtml#p2">2</a></p>""", "s2" to """<h3 id="p2">2</h3><p>Стена.</p>""", ncx = point("1", "s1.xhtml") + point("2", "s2.xhtml")),
            "1", "Идите на 2", "2", "Стена.")
        noNotes(epub("a" to """<p id="n12">12. Афоризм.</p><p id="n13">13. Еще.</p>""", "i" to """<p>Иванов,&#160;<a href="a.xhtml#n12">12</a>,&#160;<a href="a.xhtml#n13">13</a></p>"""), "12. Афоризм.", "13. Еще.", "Иванов, 12, 13")
    }

    /** Пустой якорь пункта оглавления перед абзацем и метка "1." первой в абзаце содержания. */
    @Test fun contentsAnchorBeforeParagraph() {
        noNotes(epub("c" to """<p id="one">См.<a href="#two">[2]</a></p><a id="two"></a><p>2. Финал.</p>""",
            nav = """<nav epub:type="toc"><ol><li><a href="c.xhtml#one">Один</a></li><li><a href="c.xhtml#two">Два</a></li></ol></nav>"""), "См.[2]", "2. Финал.")
        noNotes(epub("t" to """<p id="t1"><a href="c.xhtml#c1">1.</a></p>""", "c" to """<p id="c1"><a href="t.xhtml#t1">1.</a></p><p>Вся глава.</p>"""), "1.", "1.", "Вся глава.")
    }

    /** Пункт оглавления между двумя сносками: абзацы продолжения берутся только до него, и только у названных сносками. */
    @Test fun contentsAnchorBetweenNotes() {
        fun d(id: String) = epub("c" to """<p id="a">А<a href="#${id}1">[1]</a> Б<a href="#${id}2">[2]</a></p><p id="${id}1">1. Сноска.</p><p>Еще строка.</p><p id="b">Финал.</p><p id="${id}2">2. Сноска.</p>""",
            nav = """<nav epub:type="toc"><ol><li><a href="c.xhtml#a">Начало</a></li><li><a href="c.xhtml#b">Конец</a></li></ol></nav>""")
        assertEquals(listOf("Начало" to listOf("А[1] Б[2]"), "Конец" to listOf("Финал.")), d("fn").shape())
        assertEquals(mapOf("fn1" to listOf("1. Сноска.", "Еще строка."), "fn2" to listOf("2. Сноска.")), notesOf(d("fn")))
        assertEquals(listOf("Начало" to listOf("А[1] Б[2]", "1. Сноска.", "Еще строка."), "Конец" to listOf("Финал.", "2. Сноска.")), d("n").shape())
        // пустые якоря подряд: оглавление ведет на один, ссылка на другой
        noNotes(epub("c" to """<p>См.<a href="#fn2">[2]</a></p><a id="ch2"></a><a id="fn2"></a><p>2. Финал.</p>""", ncx = point("1", "c.xhtml") + point("2", "c.xhtml#ch2")), "См.[2]", "2. Финал.")
    }

    /** По одному номеру уходит только сам блок: глава и абзацы после формулы остаются в книге. */
    @Test fun numberAloneTakesNoText() {
        noNotes(epub("c" to """<p>См. главу <a href="c5.xhtml#c5">[5]</a>.</p>""", "c5" to """<h2 id="c5">5</h2><p>Первый.</p><p>Второй.</p>""", ncx = point("1", "c.xhtml") + point("5", "c5.xhtml")),
            "См. главу [5].", "5", "Первый.", "Второй.")
        val f = epub("c" to """<p>Из <a href="c1.xhtml#f5">(5)</a> следует</p>""", "c1" to """<p id="f5"><img src="f5.png"/> (5)</p><p>где m - масса.</p><p>Далее.</p><h2>Параграф 2</h2>""")
        assertEquals(0, f.notes.size); assertEquals(1, f.images.size)
        assertEquals(listOf("Из (5) следует", "", "(5)", "где m - масса.", "Далее.", "Параграф 2"), f.chapters.flatMap { it.paras }.map { it.text })
        val refs = (1..4).joinToString(" ") { "слово<a href=\"n.xhtml#n$it\">[$it]</a>" }
        val d = epub("c" to "<p>$refs</p>", "n" to "<h2>Примечания</h2>" + (1..4).joinToString("") { "<p id=\"n$it\">$it. Сноска.</p>" + if (it == 2) "<p>Продолжение.</p>" else "" })
        assertEquals(List(4) { listOf("${it + 1}. Сноска.") }, d.notes.values.map { v -> v.map { it.text } })
        assertEquals(listOf("Примечания", "Продолжение."), d.chapters.flatMap { it.paras }.map { it.text }.drop(1))
    }

    /** Настоящие сноски не прикрывают задачник: порядок проверяется и в каждом файле. Сборник афоризмов целиком не сноски. */
    @Test fun notesDoNotCoverNumberedText() {
        val calls = (1..100).joinToString("") { i -> "<p>Слово<a href=\"n.xhtml#n$i\">[$i]</a>" + (if (i % 5 == 0) ", см. задачу<a href=\"z.xhtml#z${i / 5 * 7 % 20 + 1}\">[${i / 5 * 7 % 20 + 1}]</a>" else "") + " и дальше обычный текст книги.</p>" }
        val d = epub("c" to calls, "n" to "<h2>Примечания</h2>" + (1..100).joinToString("") { "<p id=\"n$it\">$it. Сноска.</p>" }, "z" to "<h2>Задачи</h2>" + (1..20).joinToString("") { "<p id=\"z$it\">$it. Условие.</p>" })
        assertEquals(100, d.notes.size); assertTrue(d.notes.keys.all { "n.xhtml" in it })
        assertEquals((1..20).map { "$it. Условие." }, d.chapters.last().paras.drop(1).map { it.text })
        val a = (1..30).joinToString("") { "<p id=\"c$it\"><a href=\"t.xhtml#t$it\">$it</a>. ${"Мысль. ".repeat(20)}</p>" }
        assertEquals(0, epub("t" to (1..30).joinToString("") { "<p>Афоризм <a id=\"t$it\" href=\"c.xhtml#c$it\">$it</a></p>" }, "c" to a).notes.size)
    }

    @Test fun shyNotesFound() {
        assertEquals("две метки рядом", 3, epub("c" to """<p>слово<sup><a href="n.xhtml#n1">1</a>,<a href="n.xhtml#n2">2</a></sup>, да<a href="n.xhtml#n3">3</a></p>""", "n" to """<p id="n1">1. А.</p><p id="n2">2. Б.</p><p id="n3">3. В.</p>""").notes.size)
        assertEquals("номер через пробел, ссылка назад", 1, epub("c" to """<p>слово <a href="n.xhtml#n1" id="r1">1</a></p>""", "n" to """<p id="n1"><a href="c.xhtml#r1">1</a> Текст</p>""").notes.size)
        assertEquals("Word", mapOf("_ftn1" to listOf("1 Текст")), notesOf(epub("c" to """<p>слово <a href="#_ftn1" name="_ftnref1">1</a></p><div id="ftn1"><p><a href="#_ftnref1" name="_ftn1">1</a> Текст</p></div>""")))
        assertEquals("знак перед меткой любой, метка до [9999]", 4,
            epub("c" to """<p>на 15&#160;%<a href="n.xhtml#n1">1</a>, «слово*<a href="n.xhtml#n2">2</a>»<a href="n.xhtml#n3">3</a>, дело<a href="n.xhtml#n4">[1004]</a></p>""",
                "n" to """<p id="n1">1. А.</p><p id="n2">2. Б.</p><p id="n3">3. В.</p><p id="n4">1004. Г.</p>""").notes.size)
        assertEquals("номер отдельным абзацем", mapOf("n1" to listOf("Первый.", "Второй.")),
            notesOf(epub("c" to """<p>слово<a href="n.xhtml#n1" id="r1">[1]</a></p>""", "n" to """<p id="n1"><a href="c.xhtml#r1">1</a></p><p>Первый.</p><p>Второй.</p>""")))
        assertEquals("продолжение у class=footnote", mapOf("n1" to listOf("1. А.", "Еще А."), "n2" to listOf("2. Б.")),
            notesOf(epub("c" to """<p>слово<a href="n.xhtml#n1">[1]</a>, дело<a href="n.xhtml#n2">[2]</a></p>""", "n" to """<p class="footnote" id="n1">1. А.</p><p>Еще А.</p><p class="footnote" id="n2">2. Б.</p>""")))
    }

    /** Задачник: ответ и условие ссылаются друг на друга, оба остаются в книге. */
    @Test fun tasksAndAnswersAreNotNotes() {
        noNotes(epub("z" to """<p id="z1">1. Дверь. <a href="o.xhtml#o1">Ответ</a></p><p id="z2"><a href="o.xhtml#o2">2</a>. Окно.</p><p>Решите №<a href="#z2">2</a>.</p>""",
            "o" to """<p id="o1">Задача <a href="z.xhtml#z1">1</a>: да</p><p id="o2">Задача <a href="z.xhtml#z2">2</a>: нет</p>"""),
            "1. Дверь. Ответ", "2. Окно.", "Решите №2.", "Задача 1: да", "Задача 2: нет")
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
        assertEquals(listOf("Иван, 25", "Итого: 7", "Конец."), texts("<table><tr><td>Иван</td><td> </td><td>25</td></tr><tr><th>Итого:</th><td><b>7</b></td></tr></table><p>Конец.</p>"))
        assertEquals(listOf("До.", "Имя, Год", "Петр, 1700", "После."),
            fb2("<section><p>До.</p><table><tr><th>Имя</th><th>Год</th></tr><tr><td>Петр</td><td/><td>1700</td></tr></table><p>После.</p></section>").chapters[0].paras.map { it.text })
    }

    /** Незакрытая строка таблицы не уносит остаток книги. */
    @Test fun fb2RowWithoutEndTag() {
        fun t(b: String) = fb2(b).chapters.flatMap { it.paras }.map { it.text }
        assertEquals(listOf("A", "Дальше.", "Глава", "Б."), t("<section><table><tr><td>A</td></table><p>Дальше.</p></section><section><title><p>Глава</p></title><p>Б.</p></section>"))
        assertEquals(listOf("A, B", "C", "Б."), t("<section><table><tr><td>A</td><td>B</td><tr><td>C</td></section><section><p>Б.</p></section>"))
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
