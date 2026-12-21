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
    private fun epub(vararg files: Pair<String, String>, nav: String? = null, ncx: String? = null): BookDoc {
        val items = files.joinToString("") { """<item id="${it.first}" href="${it.first}.xhtml" media-type="application/xhtml+xml"/>""" } +
            (if (nav != null) """<item id="nav" href="nav.xhtml" properties="nav"/>""" else "") +
            (if (ncx != null) """<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>""" else "")
        val opf = """<package><metadata><dc:title>Книга</dc:title></metadata><manifest>$items</manifest><spine toc="ncx">""" +
            files.joinToString("") { """<itemref idref="${it.first}"/>""" } + "</spine></package>"
        val all = files.map { "OEBPS/${it.first}.xhtml" to xhtml(it.second) } + ("OEBPS/content.opf" to opf) +
            listOfNotNull(nav?.let { "OEBPS/nav.xhtml" to xhtml(it) }, ncx?.let { "OEBPS/toc.ncx" to """<?xml version="1.0"?><ncx><docTitle><text>Не глава</text></docTitle><navMap>$it</navMap></ncx>""" })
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

    @Test fun epub2NotesBySameNumber() {
        val d = epub("c" to """<h1>Г</h1><p>Слово<a href="n.xhtml#n1">[1]</a>, дело<a href="n.xhtml#n2">2</a>, тело<a href="n.xhtml#n3">*</a>.</p>""",
            "n" to """<h2>Примечания</h2><p id="n1">1. Первая.</p><h4 id="n2">2</h4><p>Вторая.</p><div id="n3"><div class="title"><p>*</p></div><p>Третья.</p><p>Еще.</p></div>""")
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

    // ---------- чистый текст ----------

    @Test fun supNumbers() {
        assertEquals(listOf("слово и дело, он. Да", "x² 5 м², 3 км³ 10⁶ 1st", "В 1941 году", "1 Сам абзац"),
            texts("""<p>слово<sup>17</sup> и дело <sup>[2]</sup>, он.<sup>*</sup> Да<sup><a href="#zz">5</a></sup></p>
                <p>x<sup>2</sup> 5 м<sup><i>2</i></sup>, 3 км<sup>3</sup> 10<sup>6</sup> 1<sup>st</sup></p><p>В 1941<sup>5</sup> году</p><p><sup>1</sup> Сам абзац</p>""").map { it.replace("Да5", "Да") })
        assertEquals(listOf("со «своими». Он", "в 6 1/2 часа и 1/3, 10⁻²⁶ и ¹⁸O, (6371 км)² (Исх.)"), texts("""<p>со «своими» <sup>22</sup> . Он</p>
            <p>в 6<sup>1</sup>/<sub>2</sub> часа и <sup>1</sup>/3, 10<sup>–26</sup> и <sup>18</sup>O, (6371 км)<sup>2</sup> (Исх.)<sup>*</sup></p>""").map { it.replace(" 18O", " ¹⁸O") })
        assertEquals("слово, м²", fb2("<section><p>слово<sup>17</sup>, м<sup>2</sup></p></section>").chapters[0].paras[0].text)
        val p = fb2("""<section><p>Слово<a l:href="#n1" type="note"><sup>1</sup></a> и<sup><a l:href="#n2" type="note">2</a></sup>.</p></section>""").chapters[0].paras[0]
        assertEquals("Слово1 и2.", p.text); assertEquals(listOf("1", "2"), p.notes.map { it.label })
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
