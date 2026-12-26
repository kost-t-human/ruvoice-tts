package ru.kost.ruvoice.book

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Docx, Odt, Rtf, Doc. Образцы ru.* делает tools/book_samples.py из одного документа, поэтому и ожидание у них общее. */
class OfficeTest {
    private val ru = """
        <h1>Парус</h1>
        <h1>Глава первая</h1>
        <p>Белеет парус одинокий<a epub:type="noteref" href="#n1">1</a> в тумане моря голубом. Это <strong>жирное</strong> слово и <em>курсив</em>, мягкий перенос, во-первых, H<sub>2</sub>O.</p>
        <p>До правки после правки.</p>
        <p>Белеет парус одинокий<br/>В тумане моря голубом!..<br/>Что ищет он в стране далёкой?<br/>Что кинул он в краю родном?</p>
        <p><img src="PNG" alt="Описание: Карта острова"/>Абзац с плавающей картинкой.</p>
        <p>Строка с <img src="PNG"/> картинкой внутри.</p>
        <p><img src="JPEG" alt="Описание: Лодка у берега"/></p>
        <h2>Раздел о таблицах</h2>
        <table><tr><td>Имя</td><td>Возраст</td></tr><tr><td>Иван</td><td>30 лет</td></tr><tr><td>Мария</td><td>25 лет</td></tr></table>
        <p>После таблицы<a epub:type="noteref" href="#e1">1</a>.</p>
        <h1>Глава вторая</h1>
        <ul><li>1. Первый пункт</li>
        <li>2. Второй пункт</li>
        <li>a) Вложенный раз</li>
        <li>b) Вложенный два</li>
        <li>3. Третий пункт</li>
        <li>Пункт с точкой</li>
        </ul>
        <p>Вторая сноска<a epub:type="noteref" href="#n2">2</a> в конце. Год 1832.</p>
        <aside epub:type="footnote" id="n1"><p>Сноска первая: стихотворение М. Ю. Лермонтова, 1832 год.</p>
        </aside>
        <aside epub:type="footnote" id="e1"><p>Примечание в конце книги.</p>
        </aside>
        <aside epub:type="footnote" id="n2"><p>Вторая сноска, второй текст.</p>
        </aside>""".trimIndent()

    private fun res(name: String) = File(javaClass.getResource("/book/$name")!!.toURI())
    private fun tmp(b: ByteArray, ext: String = "bin") = File.createTempFile("office", ".$ext").apply { deleteOnExit(); writeBytes(b) }
    private val srcRe = Regex("<img src=\"([^\"]*)\"")
    private fun body(h: HtmlBook) = h.html.removePrefix("<html><body>").removeSuffix("</body></html>").trim()
    /** Разбор с заменой ключей картинок на их тип, как его видит image(); "" - показать нечего. */
    private fun seen(c: HtmlConverter, h: HtmlBook = c.convert()): String = body(h).replace(srcRe) { m ->
        val b = c.image(m.groupValues[1])
        "<img src=\"" + (if (b == null) "" else if (b[1] == 'P'.code.toByte()) "PNG" else if (b[0] == 'B'.code.toByte()) "BMP" else "JPEG") + "\""
    }
    private fun reason(c: () -> HtmlConverter): BookError.Reason? = try { c().use { it.convert() }; null } catch (e: BookError) { e.reason }
    private fun zip(vararg e: Pair<String, Any>): File = ByteArrayOutputStream().also { o ->
        ZipOutputStream(o).use { z -> for ((n, d) in e) { z.putNextEntry(ZipEntry(n)); z.write(d as? ByteArray ?: (d as String).toByteArray()); z.closeEntry() } }
    }.let { tmp(it.toByteArray()) }
    private val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 1)

    // ---------- docx ----------

    private val w = """xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture" xmlns:v="urn:schemas-microsoft-com:vml" xmlns:o="urn:schemas-microsoft-com:office:office""""
    private fun docxFile(body: String, vararg more: Pair<String, Any>) = zip("word/document.xml" to "<w:document $w><w:body>$body</w:body></w:document>", *more)
    private fun docx(body: String, vararg more: Pair<String, Any>) = Docx(docxFile(body, *more)).use { seen(it) }
    private fun p(t: String, ppr: String = "") = "<w:p><w:pPr>$ppr</w:pPr><w:r><w:t>$t</w:t></w:r></w:p>"

    @Test fun docxSample() = Docx(res("ru.docx")).use { c ->
        val b = c.convert(); assertEquals(ru, seen(c, b))
        assertEquals("Парус", b.title); assertEquals("М. Ю. Лермонтов", b.author); assertEquals("ru", b.lang); assertFalse(b.damaged)
    }

    /** Формулы Word: дробь, степень, индекс. */
    @Test fun docxFormula() {
        fun r(t: String) = "<m:r><m:t>$t</m:t></m:r>"
        val f = "<m:oMath xmlns:m=\"http://schemas.openxmlformats.org/officeDocument/2006/math\">${r("y=")}<m:f><m:num>${r("a+b")}</m:num><m:den>${r("2")}</m:den></m:f>${r("+")}<m:sSup><m:e>${r("x")}</m:e><m:sup>${r("3")}</m:sup></m:sSup>${r("+")}<m:sSub><m:e>${r("c")}</m:e><m:sub>${r("i")}</m:sub></m:sSub></m:oMath>"
        assertTrue(docx("<w:p><w:r><w:t>Имеем </w:t></w:r>$f<w:r><w:t>.</w:t></w:r></w:p>").toString(), "Имеем y=(a+b)/2+x³+cᵢ." in docx("<w:p><w:r><w:t>Имеем </w:t></w:r>$f<w:r><w:t>.</w:t></w:r></w:p>").toString().replace(" = ", "=").replace(" + ", "+"))
    }

    @Test fun docxHeadingsByLocalizedStyles() {
        val styles = """<w:styles $w><w:style w:type="paragraph" w:styleId="1"><w:name w:val="heading 1"/></w:style>
            <w:style w:type="paragraph" w:styleId="a5"><w:name w:val="Мой"/><w:basedOn w:val="1"/><w:rPr><w:b/></w:rPr></w:style>
            <w:style w:type="paragraph" w:styleId="a6"><w:name w:val="Свой уровень"/><w:pPr><w:outlineLvl w:val="2"/></w:pPr></w:style>
            <w:style w:type="paragraph" w:styleId="a7"><w:name w:val="TOC Heading"/><w:basedOn w:val="1"/><w:pPr><w:outlineLvl w:val="9"/></w:pPr></w:style>
            <w:style w:type="paragraph" w:styleId="a3"><w:name w:val="Title"/></w:style></w:styles>"""
        fun s(id: String) = "<w:pStyle w:val=\"$id\"/>"
        assertEquals("<h1>Книга</h1>\n<h1>Один</h1>\n<h1>Два</h1>\n<h3>Три</h3>\n<p>Оглавление</p>\n<h2>Прямо</h2>\n<p>Текст</p>",
            docx(p("Книга", s("a3")) + p("Один", s("1")) + p("Два", s("a5")) + p("Три", s("a6")) + p("Оглавление", s("a7")) + p("Прямо", "<w:outlineLvl w:val=\"1\"/>") + p("Текст"), "word/styles.xml" to styles))
    }

    @Test fun docxSkipsDeletedFieldsCommentsHidden() {
        val f = { t: String -> "<w:r><w:fldChar w:fldCharType=\"$t\"/></w:r>" }
        assertEquals("<p>Стало 5 тут.</p>\n<p>Один абзац.</p>", docx(
            "<w:p><w:del><w:r><w:delText>было</w:delText></w:r></w:del><w:moveFrom><w:r><w:t>отсюда</w:t></w:r></w:moveFrom><w:ins><w:r><w:t>Стало </w:t></w:r></w:ins>" +
                f("begin") + "<w:r><w:instrText>PAGEREF x</w:instrText></w:r><w:r><w:t>код</w:t></w:r>" + f("separate") + "<w:r><w:t>5</w:t></w:r>" + f("end") +
                "<w:r><w:rPr><w:vanish/></w:rPr><w:t>скрыто</w:t></w:r><w:r><w:t xml:space=\"preserve\"> тут.</w:t></w:r></w:p>" +
                p("Один ", "<w:rPr><w:del/></w:rPr>") + p("абзац.") + "<w:sectPr><w:headerReference r:id=\"r9\"/></w:sectPr>"))
    }

    @Test fun docxPicturesOnceWithAlt() {
        val rels = """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r1" Type="x/image" Target="media/рис 1%2B.png"/>
            <Relationship Id="r2" Type="x/image" Target="/word/media/a.wmf"/><Relationship Id="r3" Type="x/image" TargetMode="External" Target="file:///C:/a.png"/></Relationships>"""
        fun d(id: String, attrs: String, ext: String = "") = "<w:drawing><wp:inline><wp:docPr id=\"1\" name=\"Рисунок 1\" $attrs>$ext</wp:docPr><a:graphic><a:graphicData><pic:pic><pic:blipFill><a:blip r:embed=\"$id\"/></pic:blipFill></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing>"
        val both = "<mc:AlternateContent><mc:Choice Requires=\"wps\">${d("r1", "descr=\"Карта &quot;А&quot;\"")}</mc:Choice><mc:Fallback><w:pict><v:shape><v:imagedata r:id=\"r1\"/></v:shape></w:pict></mc:Fallback></mc:AlternateContent>"
        val f = docxFile("<w:p><w:r><w:t>До </w:t></w:r><w:r>$both</w:r><w:r><w:t>после</w:t></w:r></w:p>" +
            "<w:p><w:r>${d("r2", "descr=\"C:\\Рис\\схема 1.png\"")}</w:r></w:p>" +
            "<w:p><w:r>${d("r3", "", "<a:extLst><a:ext><adec:decorative xmlns:adec=\"d\" val=\"1\"/></a:ext></a:extLst>")}</w:r></w:p>" +
            "<w:p><w:r><w:pict><v:shape alt=\"Старая\"><v:imagedata r:id=\"r1\"/></v:shape></w:pict></w:r></w:p>",
            "word/_rels/document.xml.rels" to rels, "word/media/рис 1+.png" to png, "word/media/a.wmf" to ByteArray(50))
        assertEquals("<p>До <img src=\"PNG\" alt=\"Карта &quot;А&quot;\"/>после</p>\n<p><img src=\"\"/></p>\n<p><img src=\"\" alt=\"\"/></p>\n<p><img src=\"PNG\" alt=\"Старая\"/></p>", Docx(f).use { seen(it) })
    }

    @Test fun docxNumbering() {
        val num = """<w:numbering $w><w:abstractNum w:abstractNumId="0"><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="Глава %1."/></w:lvl>
            <w:lvl w:ilvl="1"><w:start w:val="1"/><w:numFmt w:val="russianLower"/><w:lvlText w:val="%1.%2)"/></w:lvl></w:abstractNum>
            <w:num w:numId="5"><w:abstractNumId w:val="0"/></w:num><w:num w:numId="6"><w:abstractNumId w:val="0"/><w:lvlOverride w:ilvl="0"><w:startOverride w:val="7"/></w:lvlOverride></w:num></w:numbering>"""
        fun n(id: Int, l: Int) = "<w:numPr><w:ilvl w:val=\"$l\"/><w:numId w:val=\"$id\"/></w:numPr>"
        assertEquals("<h1>Глава 1. А</h1>\n<ul><li>1.а) Б</li>\n<li>1.б) В</li>\n<li>Глава 2. Г</li>\n<li>2.а) Д</li>\n<li>Глава 7. Е</li>\n</ul>",
            docx(p("А", "<w:outlineLvl w:val=\"0\"/>" + n(5, 0)) + p("Б", n(5, 1)) + p("В", n(5, 1)) + p("Г", n(5, 0)) + p("Д", n(5, 1)) + p("Е", n(6, 0)), "word/numbering.xml" to num))
    }

    @Test fun listCounterSkipsAndRestarts() {
        val lv = listOf(ListLevel(1, "decimal", "%1"), ListLevel(1, "lowerLetter", "%1.%2"), ListLevel(1, "upperRoman", "%1.%2.%3", after = 0), ListLevel(1, "decimal", "%1.%4", legal = true))
        val c = ListCounter(); fun n(l: Int) = c.next(l) { lv.getOrNull(it) }
        assertEquals(listOf("1", "1.a", "1.a.I", "1.b.II", "2", "2.a.III", "2.b", "2.1"), listOf(n(0), n(1), n(2), n(1).let { n(2) }, n(0), n(2), n(1), n(3)))
        assertEquals("я", ListCounter.number(28, "russianLower")); assertEquals("аа", ListCounter.number(29, "russianLower")); assertEquals("MCMXCIX", ListCounter.number(1999, "upperRoman"))
    }

    @Test fun docxTextBoxDropCapLayoutTable() {
        val box = "<w:pict><v:shape><v:textbox><w:txbxContent>${p("Надпись")}${p("вторая")}</w:txbxContent></v:textbox></v:shape></w:pict>"
        val long = "Длинный текст. ".repeat(30).trim()
        assertEquals("<p>Абзац целиком.</p>\n<p>Надпись</p>\n<p>вторая</p>\n<p>Чуть свет.</p>\n<h1>В таблице</h1>\n<p>$long</p>\n<p>$long</p>\n<table><tr><td>а<br/>б</td><td></td><td>в, г</td></tr></table>",
            docx("<w:p><w:r><w:t>Абзац </w:t></w:r><w:r>$box</w:r><w:r><w:t>целиком.</w:t></w:r></w:p>" + p("Ч", "<w:framePr w:dropCap=\"drop\"/>") + p("уть свет.") +
                "<w:tbl><w:tr><w:tc>${p("В таблице", "<w:outlineLvl w:val=\"0\"/>")}${p(long)}${p(long)}</w:tc></w:tr></w:tbl>" +
                "<w:tbl><w:tr><w:tc>${p("а")}${p("б")}</w:tc><w:tc><w:p/></w:tc><w:tc><w:tbl><w:tr><w:tc>${p("в")}</w:tc><w:tc>${p("г")}</w:tc></w:tr></w:tbl><w:p/></w:tc></w:tr></w:tbl>"))
    }

    /** Страница, скопированная из браузера: таблица в таблице, заголовок статьи во внутренней. Глава не должна потеряться. */
    @Test fun docxHeadingInNestedTable() {
        fun table(cell: String) = "<w:tbl><w:tr><w:tc>$cell<w:p/></w:tc></w:tr></w:tbl>"
        assertEquals("<p>До</p>\n<h2>Глава</h2>\n<p>текст</p>\n<p>После</p>",
            docx(p("До") + table(table(p("Глава", "<w:outlineLvl w:val=\"1\"/>") + p("текст"))) + p("После")))
    }

    /** Сломан файл сносок: тело цело, книга помечена. Пустая книга при этом DAMAGED, а не EMPTY. */
    @Test fun docxBrokenFootnotes() {
        val notes = "<w:footnotes $w><w:footnote w:id=\"2\">${p("Целая")}</w:footnote><w:footnote w:id=\"3\"><w:p><w:r><w:t>Обор\u0001"
        fun ref(id: Int) = "<w:r><w:footnoteReference w:id=\"$id\"/></w:r>"
        val f = docxFile("<w:p><w:r><w:t>Раз</w:t></w:r>${ref(2)}</w:p>" + p("Два"), "word/footnotes.xml" to notes)
        Docx(f).use { val b = it.convert(); assertTrue(b.damaged)
            assertEquals("<p>Раз<a epub:type=\"noteref\" href=\"#n1\">1</a></p>\n<p>Два</p>\n<aside epub:type=\"footnote\" id=\"n1\"><p>Целая</p>\n</aside>", body(b)) }
        assertEquals(BookError.Reason.DAMAGED, reason { Docx(docxFile("<w:p/>", "word/footnotes.xml" to notes)) })
    }

    /** Своя метка сноски стоит в тексте следом; если это значок (w:sym), следующее короткое слово остается. */
    @Test fun docxOwnNoteMark() {
        val notes = "<w:footnotes $w><w:footnote w:id=\"2\">${p("Сноска")}</w:footnote></w:footnotes>"
        fun body(mark: String) = docx("<w:p><w:r><w:t>Раз</w:t></w:r><w:r><w:footnoteReference w:customMarkFollows=\"1\" w:id=\"2\"/>$mark</w:r><w:r><w:t xml:space=\"preserve\"> и </w:t></w:r><w:r><w:t>два</w:t></w:r></w:p>", "word/footnotes.xml" to notes)
        val want = "<p>Раз<a epub:type=\"noteref\" href=\"#n1\">*</a> и два</p>\n<aside epub:type=\"footnote\" id=\"n1\"><p>Сноска</p>\n</aside>"
        assertEquals(want, body("<w:t>*</w:t>")); assertEquals(want, body("<w:sym w:font=\"Symbol\" w:char=\"F02A\"/>"))
    }

    @Test fun docxErrors() {
        assertEquals(BookError.Reason.PASSWORD, reason { Docx(res("ru-pass.docx")) })
        assertEquals(BookError.Reason.DAMAGED, reason { Docx(tmp(ByteArray(5000) { 7 })) })
        assertEquals(BookError.Reason.DAMAGED, reason { Docx(tmp(ByteArray(0))) })
        assertEquals(BookError.Reason.EMPTY, reason { Docx(docxFile("<w:p/>")) })
    }

    /** Обрезанный файл: читается начало, картинок и сносок может не быть. */
    @Test fun docxTruncated() {
        val words = (1..20000).joinToString("") { p("Абзац номер ${it * 7919 % 100003}.") }
        val whole = docxFile(words).readBytes()
        Docx(tmp(whole.copyOf(whole.size / 2))).use { c ->
            val b = c.convert(); assertTrue(b.damaged); val n = b.html.split("<p>").size
            assertTrue("$n", n in 8000..12500); assertTrue(b.html.endsWith("</p>\n</body></html>"))
        }
    }

    @Test fun docxHostileXml() {
        val dtd = "<!DOCTYPE x [<!ENTITY a \"ааааааааааааааа\"><!ENTITY b \"&a;&a;&a;&a;&a;&a;&a;&a;\"><!ENTITY f SYSTEM \"file:///etc/passwd\">]>"
        assertEquals(BookError.Reason.DAMAGED, reason { Docx(zip("word/document.xml" to "$dtd<w:document $w><w:body>${p("&b;&f;")}</w:body></w:document>")) })
        // Вложенность: начало остается.
        val deep = docx(p("Начало") + "<w:p>".repeat(100_000))
        assertEquals("<p>Начало</p>", deep)
        // Бомба: 1 ГБ пробелов в 1 МБ архива.
        val f = tmp(ByteArray(0)); ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("word/document.xml")); z.write("<w:document $w><w:body>${p("Начало")}<w:p><w:r><w:t>".toByteArray())
            val sp = ByteArray(1 shl 20) { ' '.code.toByte() }; repeat(1000) { z.write(sp) }
        }
        Docx(f).use { val b = it.convert(); assertTrue(b.damaged); assertTrue(b.html.startsWith("<html><body><p>Начало</p>")) }
    }

    /** Разметку понимает разборщик epub: абзацы, стили, сноски и картинки доходят до модели книги. */
    @Test fun htmlFitsEpubParser() = Docx(res("ru.docx")).use { c ->
        val opf = "<package><manifest><item id=\"a\" href=\"a.html\"/></manifest><spine><itemref idref=\"a\"/></spine></package>"
        val doc = BookParser.parse(zip("c.opf" to opf, "a.html" to c.convert().html).readBytes(), "a.epub")
        val ps = doc.chapters.flatMap { it.paras }; val first = ps.first { it.text.startsWith("Белеет") }
        assertEquals("Белеет парус одинокий1 в тумане моря голубом. Это жирное слово и курсив, мягкий перенос, во-первых, H2O.", first.text)
        assertEquals(listOf(Style.BOLD, Style.ITALIC), first.styles.map { it.style })
        assertEquals("Сноска первая: стихотворение М. Ю. Лермонтова, 1832 год.", doc.notes.getValue(first.notes.single().id).single().text)
        assertEquals(listOf("Парус", "Глава первая", "Раздел о таблицах", "Глава вторая"), ps.filter { it.kind == ParaKind.TITLE }.map { it.text })
        assertTrue(ps.any { it.text == "2. Второй пункт" }); assertTrue(doc.images.isNotEmpty())
    }

    // ---------- odt ----------

    private val ns = listOf("office", "style", "text", "table", "drawing" to "draw", "xsl-fo-compatible" to "fo", "svg-compatible" to "svg").joinToString(" ") { val (u, p) = it as? Pair<*, *> ?: (it to it); "xmlns:$p=\"urn:oasis:names:tc:opendocument:xmlns:$u:1.0\"" } + " xmlns:xlink=\"http://www.w3.org/1999/xlink\""
    private fun odt(body: String, auto: String = "", styles: String = "", vararg more: Pair<String, Any>) = Odt(zip(
        "styles.xml" to "<office:document-styles $ns><office:styles>$styles</office:styles><office:master-styles><style:header><text:p>КОЛОНТИТУЛ</text:p></style:header></office:master-styles></office:document-styles>",
        "content.xml" to "<office:document-content $ns><office:automatic-styles>$auto</office:automatic-styles><office:body><office:text>$body</office:text></office:body></office:document-content>", *more)).use { seen(it) }

    @Test fun odtSample() = Odt(res("ru.odt")).use { c ->
        val b = c.convert(); assertEquals(ru, seen(c, b))
        assertEquals("Парус", b.title); assertEquals("М. Ю. Лермонтов", b.author); assertFalse(b.damaged)
    }

    @Test fun odtHeadingsAndNumbers() {
        val styles = "<style:style style:name=\"Heading_20_3\" style:family=\"paragraph\" style:default-outline-level=\"3\"/>" +
            "<text:outline-style><text:outline-level-style text:level=\"1\" style:num-format=\"I\" style:num-prefix=\"Часть \" style:num-suffix=\".\"/><text:outline-level-style text:level=\"2\" style:num-format=\"1\" text:display-levels=\"2\"/></text:outline-style>"
        val auto = "<style:style style:name=\"P1\" style:family=\"paragraph\" style:parent-style-name=\"Heading_20_3\"/>" +
            "<text:list-style style:name=\"L\"><text:list-level-style-number text:level=\"1\" style:num-format=\"а, б, .., аа, аб, ...\" style:num-suffix=\")\"/></text:list-style>"
        fun li(t: String, x: String = "") = "<text:list-item $x><text:p>$t</text:p></text:list-item>"
        assertEquals("<h1>Часть I. Раз</h1>\n<h2>I.1 Два</h2>\n<h3>Три</h3>\n<h1>Часть II. Четыре</h1>\n<ul><li>а) П</li>\n<li>б) Р</li>\n</ul>\n<p>Перерыв</p>\n<ul><li>в) С</li>\n<li>ж) Т</li>\n</ul>",
            odt("<text:h text:outline-level=\"1\">Раз</text:h><text:h text:outline-level=\"2\">Два</text:h><text:p text:style-name=\"P1\">Три</text:p><text:h text:outline-level=\"1\">Четыре</text:h>" +
                "<text:list text:style-name=\"L\">${li("П")}${li("Р")}</text:list><text:p>Перерыв</text:p><text:list text:style-name=\"L\" text:continue-numbering=\"true\">${li("С")}${li("Т", "text:start-value=\"7\"")}</text:list>", auto, styles))
    }

    /** LibreOffice сохраняет html в odt без уровней: заголовок узнается только по имени стиля. */
    @Test fun odtHeadingByStyleName() {
        fun st(n: String, x: String) = "<style:style style:name=\"$n\" style:family=\"paragraph\" $x/>"
        assertEquals("<h1>Раз</h1>\n<h2>Два</h2>\n<p>Текст</p>", odt("<text:p text:style-name=\"Heading_20_1\">Раз</text:p><text:p text:style-name=\"P1\">Два</text:p><text:p>Текст</text:p>",
            st("P1", "style:parent-style-name=\"Heading_20_2\""), st("Heading_20_1", "") + st("Heading_20_2", "")))
    }

    @Test fun odtSkipsAndBoxes() {
        val auto = "<style:style style:name=\"H\" style:family=\"text\"><style:text-properties text:display=\"none\"/></style:style>"
        assertEquals("<p>Текст с хвостом.</p>\n<p><img src=\"PNG\" alt=\"Вид\"/>Рис. 1. Подпись</p>\n<p>Глава 1 5</p>\n<p><img src=\"\"/></p>", odt(
            "<text:tracked-changes><text:p>удалено</text:p></text:tracked-changes><text:p>Текст<office:annotation><text:p>прим</text:p></office:annotation><text:s text:c=\"3\"/>с<text:span text:style-name=\"H\">тайна</text:span>" +
                "<draw:frame><draw:text-box><text:p><draw:frame draw:name=\"Рис1\"><draw:image xlink:href=\"Pictures/a.svg\"/><draw:image xlink:href=\"Pictures/a.png\"/><svg:desc>Вид</svg:desc></draw:frame>Рис. 1. Подпись</text:p></draw:text-box></draw:frame> хвостом.</text:p>" +
                "<text:section text:display=\"none\"><text:p>скрытый раздел</text:p></text:section>" +
                "<text:table-of-content><text:table-of-content-source><text:index-title-template>Оглавление</text:index-title-template></text:table-of-content-source><text:index-body><text:p>Глава 1<text:tab/>5</text:p></text:index-body></text:table-of-content>" +
                "<draw:frame><draw:image xlink:href=\"http://x/a.png\"/></draw:frame>", auto, "", "Pictures/a.png" to png, "Pictures/a.svg" to "<svg/>"))
    }

    /** Введение без номера, главы с перезапуском счета. */
    @Test fun odtHeadingWithoutNumberAndRestart() {
        val styles = "<text:outline-style><text:outline-level-style text:level=\"1\" style:num-format=\"1\" style:num-suffix=\".\"/></text:outline-style>"
        fun h(t: String, x: String = "") = "<text:h text:outline-level=\"1\" $x>$t</text:h>"
        assertEquals("<h1>Введение</h1>\n<h1>1. Раз</h1>\n<h1>2. Два</h1>\n<h1>1. Снова</h1>\n<h1>7. Семь</h1>",
            odt(h("Введение", "text:is-list-header=\"true\"") + h("Раз") + h("Два") + h("Снова", "text:restart-numbering=\"true\"") + h("Семь", "text:restart-numbering=\"true\" text:start-value=\"7\""), "", styles))
    }

    @Test fun odtHiddenByCondition() = assertEquals("<p>Видно</p>\n<p>Раздел виден</p>\n<p>Абзац виден</p>", odt(
        "<text:p>Видно</text:p><text:section text:display=\"condition\" text:condition=\"ooow:x\" text:is-hidden=\"true\"><text:p>скрытый раздел</text:p></text:section>" +
            "<text:section text:display=\"condition\" text:condition=\"ooow:x\"><text:p>Раздел виден</text:p></text:section>" +
            "<text:p>скрытый абзац<text:hidden-paragraph text:condition=\"ooow:x\" text:is-hidden=\"true\"/> хвост</text:p><text:p>Абзац виден<text:hidden-paragraph text:is-hidden=\"false\"/></text:p>"))

    @Test fun odtErrors() {
        assertEquals(BookError.Reason.PASSWORD, reason { Odt(res("ru-pass.odt")) })
        // OpenOffice 2 ставил в manifest.xml DOCTYPE.
        assertEquals(BookError.Reason.PASSWORD, reason { Odt(zip("META-INF/manifest.xml" to "<?xml version=\"1.0\"?><!DOCTYPE manifest:manifest PUBLIC \"-//OpenOffice.org//DTD Manifest 1.0//EN\" \"Manifest.dtd\"><manifest:manifest xmlns:manifest=\"m\"><manifest:file-entry><manifest:encryption-data/></manifest:file-entry></manifest:manifest>", "content.xml" to ByteArray(500) { it.toByte() })) })
        assertEquals(BookError.Reason.DAMAGED, reason { Odt(tmp("текст".toByteArray())) })
        val whole = res("ru.odt").readBytes()
        assertEquals(BookError.Reason.DAMAGED, reason { Odt(tmp(whole.copyOf(300))) })
    }
    @Test fun odtFuzz() = fuzz("ru.odt") { Odt(it) }

    // ---------- rtf ----------

    private fun rtf(s: String, head: String = "\\ansi\\ansicpg1251\\deff0{\\fonttbl{\\f0\\fcharset204 Arial;}{\\f1\\fcharset0 Arial;}{\\f2\\fcharset2 Symbol;}{\\f3\\fcharset238 Arial;}}") =
        Rtf(tmp("{\\rtf1$head$s}".toByteArray(charset("windows-1251")), "rtf")).use { seen(it) }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun rtfSample() = Rtf(res("ru.rtf")).use { c ->
        val b = c.convert(); assertEquals(ru.replace("JPEG", "PNG"), seen(c, b))   // LibreOffice пишет в rtf все картинки как png
        assertEquals("Парус", b.title); assertEquals("М. Ю. Лермонтов", b.author); assertFalse(b.damaged)
    }

    @Test fun rtfCharsets() {
        assertEquals("<p>Привет мир</p>\n<p>Žluť «ёж» — да</p>\n<p>Ёж- 中😀 конец</p>\n<p>старый текст</p>", rtf(
            "\\pard \\'cf\\'f0\\'e8\\'e2\\'e5\\'f2 мир\\par{\\f3 \\'8elu\\'9d }{\\f1 \\'ab\\'b8\\'e6\\'bb \\emdash  да}{\\f2 \\'b7}\\par" +
                "\\u1025?\\u1078 \\'e6\\_ {\\uc2\\u20013\\'d6\\'d0}\\uc1\\u-10179?\\u-8704? кон\\-ец\\par старый\r\n текст"))
        assertEquals("<p>звездочка внутри</p>", rtf("{\\i0\\*\\cs7 звездочка внутри}"))
        assertEquals("<p>без кодировки</p>", rtf("\\deflang1049 без кодировки", ""))
        assertEquals("<p>dos</p>", rtf("dos", "\\pc "))
    }

    @Test fun rtfHeadingsListsSkips() {
        assertEquals("<h1>Книга</h1>\n<h2>Два</h2>\n<h1>Прямо</h1>\n<ul><li>1.1. Пункт</li>\n<li>Точка</li>\n</ul>\n<p>Поле 5 и <strong>жирно</strong></p>", rtf(
            "{\\stylesheet{\\ql Normal;}{\\s2\\b heading 2;}{\\s5 Title;}{\\*\\cs10 Default;}}{\\info{\\title T}}{\\header КОЛОНТИТУЛ\\par}{\\*\\generator Word;}" +
                "\\pard\\s5 Книга\\par\\pard\\s2 Два\\par\\pard\\outlinelevel0 Прямо\\par{\\listtext\\pard\\plain 1.1.\\tab}\\pard\\ls1 Пункт\\par{\\listtext\\f2\\'b7\\tab}Точка\\par" +
                "\\pard Поле {\\field{\\*\\fldinst PAGEREF x}{\\fldrslt 5}}{\\v скрыто}{\\deleted удалено}{\\*\\annotation прим} и {\\b жирно}\\par"))
    }

    /** Старый WordPad: язык стоит после таблицы шрифтов, кодировка шрифтов не указана. */
    @Test fun rtfLanguageAfterFonts() = assertEquals("<p>Привет</p>", rtf("{\\fonttbl{\\f0\\fnil MS Sans Serif;}{\\f3\\fnil Times New Roman;}}{\\colortbl;}\\deflang1049\\pard\\f3 \\'cf\\'f0\\'e8\\'e2\\'e5\\'f2\\par", "\\ansi\\deff0"))

    /** Маркеры Word: "o" шрифтом Courier New и буквы Wingdings - это точки, "a)" и "1" - номера. */
    @Test fun rtfBulletsAreNotLetters() = assertEquals("<ul><li>Раз</li>\n<li>Два</li>\n<li>Три</li>\n<li>o) Четыре</li>\n<li>1 Пять</li>\n</ul>", rtf(
        "{\\listtext\\f1 o\\tab}Раз\\par{\\listtext\\f2 v\\tab}Два\\par{\\listtext\\f2\\u113 q\\tab}Три\\par{\\listtext o)\\tab}Четыре\\par{\\listtext 1\\tab}Пять\\par"))

    @Test fun rtfSmallThings() {
        assertEquals("<p>А</p>", rtf("{\r\n\\*\\generator Word;}А"))
        assertEquals("<p>А — Б</p>\n<p>В</p>", rtf("А \\u8212\\emdash  Б\\par В"))
        assertEquals("<p>А ж</p>\n<p>Б</p>", rtf("А \\u1078\\par Б"))   // после \\u без замены идет настоящая команда
        fun shape(x: String) = "{\\shp{\\*\\shpinst $x{\\shptxt\\pard Надпись\\par}}}"
        assertEquals("<p>А Б</p>", rtf("А {\\v ${shape("")}}Б\\par")); assertEquals("<p>А Б</p>", rtf("А ${shape("{\\sp{\\sn fHidden}{\\sv 1}}")}Б\\par"))
        assertEquals("<p>А Б</p>\n<p>Надпись</p>", rtf("А ${shape("")}Б\\par"))
    }

    @Test fun rtfTable() = assertEquals("<p>До</p>\n<table><tr><td>а</td><td>б<br/>в</td></tr><tr><td></td><td>г</td></tr></table>\n<p>После</p>", rtf(
        "\\pard До\\par\\trowd\\cellx1\\cellx2\\pard\\intbl а\\cell б\\par в\\cell\\row\\trowd\\pard\\intbl\\cell г\\cell\\row\\pard После\\par"))

    @Test fun rtfNotes() = assertEquals("<p>Слово<a epub:type=\"noteref\" href=\"#n1\">1</a> и<a epub:type=\"noteref\" href=\"#e1\">1</a> всё</p>\n<aside epub:type=\"footnote\" id=\"n1\"><p>Раз</p>\n<p>два</p>\n</aside>\n<aside epub:type=\"footnote\" id=\"e1\"><p>Конец</p>\n</aside>", rtf(
        "Слово{\\super\\chftn{\\footnote\\pard\\plain{\\super\\chftn} Раз\\par два}} и{\\*\\footnote\\ftnalt\\pard Конец\\par} всё\\par"))

    @Test fun rtfPictures() {
        val dib = ByteArray(40 + 4); dib[0] = 40; dib[4] = 1; dib[8] = 1; dib[12] = 1; dib[14] = 24
        val shape = "{\\shp{\\*\\shpinst\\shpleft0{\\sp{\\sn pib}{\\sv {\\pict\\pngblip ${hex(png)}}}}{\\sp{\\sn wzDescription}{\\sv Остров}}{\\shptxt\\pard Надпись\\par}}{\\shprslt{\\pict\\wmetafile8 00}}}"
        assertEquals("<p>А <img src=\"PNG\" alt=\"Карта\"/> б<img src=\"PNG\" alt=\"Остров\"/> в</p>\n<p>Надпись</p>\n<p><img src=\"BMP\"/><img src=\"\"/></p>", rtf(
            "А {\\*\\shppict{\\pict{\\*\\picprop{\\sp{\\sn wzDescription}{\\sv Карта}}}\\pngblip\\picw1 \r\n${hex(png)}}}{\\nonshppict{\\pict\\wmetafile8 00}} б$shape в\\par{\\pict\\dibitmap0 ${hex(dib)}}{\\pict\\emfblip 0011}\\par"))
        val raw = "{\\rtf1 до{\\pict\\pngblip\\bin13 ".toByteArray() + png + "} после}".toByteArray()
        Rtf(tmp(raw)).use { c -> val k = srcRe.find(c.convert().html)!!.groupValues[1]; assertArrayEquals(png, c.image(k)); assertNull(c.image("pict/999999")); assertNull(c.image("чужой")) }
    }

    @Test fun rtfDamaged() {
        assertEquals(BookError.Reason.DAMAGED, reason { Rtf(tmp("просто текст".toByteArray())) })
        assertEquals(BookError.Reason.EMPTY, reason { Rtf(tmp("{\\rtf1\\ansi}".toByteArray())) })
        assertEquals("<p>начало конец</p>", rtf("начало }конец\\par"))
        assertEquals("<p>текст</p>", rtf("текст}\u0001мусор за концом файла"))
        val whole = res("ru.rtf").readBytes()
        Rtf(tmp(whole.copyOf(whole.size / 2))).use { val b = it.convert(); assertTrue(b.damaged); assertTrue("Белеет парус" in b.html) }
        assertEquals("<p>до</p>", rtf("до" + "{".repeat(500_000)))
        assertEquals("<p>до</p>", rtf("до{\\pict\\bin2147483647 00}"))
    }
    @Test fun rtfFuzz() = fuzz("ru.rtf") { Rtf(it) }

    // ---------- doc ----------

    @Test fun docSample() = Doc(res("ru.doc")).use { c ->
        val b = c.convert()
        assertEquals(ru.replace(Regex(" alt=\"[^\"]*\""), ""), seen(c, b))   // LibreOffice теряет описания в doc
        assertEquals("Парус", b.title); assertEquals("М. Ю. Лермонтов", b.author); assertFalse(b.damaged)
    }

    @Test fun docErrors() {
        assertEquals(BookError.Reason.PASSWORD, reason { Doc(res("ru-pass.doc")) })
        assertEquals(BookError.Reason.UNSUPPORTED, reason { Doc(res("ru-pass.docx")) })
        assertEquals(BookError.Reason.DAMAGED, reason { Doc(tmp("не doc".toByteArray())) })
        // Word 6/95: тот же контейнер, другой номер версии в начале потока WordDocument.
        val b = res("ru.doc").readBytes(); val at = (0 until b.size step 512).first { b[it] == 0xEC.toByte() && b[it + 1] == 0xA5.toByte() }; b[at + 2] = 101; b[at + 3] = 0
        assertEquals(BookError.Reason.UNSUPPORTED, reason { Doc(tmp(b)) })
    }
    @Test fun docFuzz() = fuzz("ru.doc") { Doc(it) }

    /** Ключ картинки действует и в новом разборщике, который текст не читал: книга из кеша открывается без разбора. */
    @Test fun imageWithoutConvert() {
        val make = listOf<() -> HtmlConverter>({ Docx(res("ru.docx")) }, { Odt(res("ru.odt")) }, { Rtf(res("ru.rtf")) }, { Doc(res("ru.doc")) })
        for (f in make) {
            val keys = f().use { c -> srcRe.findAll(c.convert().html).map { it.groupValues[1] }.toList().also { try { c.convert(); fail() } catch (e: IllegalStateException) {} } }
            assertEquals(3, keys.toSet().size); f().use { c -> keys.forEach { k -> val b = c.image(k)!!; assertEquals(k, ImageHead.size(b), ImageHead.size(c.image(k, 1000)!!)); assertTrue(k, c.image(k, 1000)!!.size <= 1000) } }
        }
    }

    /** Случайная порча: текст или BookError, без зависания и нехватки памяти. */
    private fun fuzz(name: String, make: (File) -> HtmlConverter) {
        val src = res(name).readBytes(); val rnd = java.util.Random(1)
        repeat(150) { i ->
            val b = src.copyOf(if (i % 3 == 0) 1 + rnd.nextInt(src.size) else src.size)
            repeat(1 + rnd.nextInt(30)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() }
            val f = tmp(b)
            try { make(f).use { c -> srcRe.findAll(c.convert().html).forEach { m -> c.image(m.groupValues[1]) } } } catch (e: BookError) {}
            f.delete()
        }
    }
    @Test fun docxFuzz() = fuzz("ru.docx") { Docx(it) }
}
