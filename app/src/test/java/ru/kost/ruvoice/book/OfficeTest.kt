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
    private fun seen(c: HtmlConverter): String = body(c.convert()).replace(srcRe) { m ->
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
        assertEquals(ru, seen(c)); val b = c.convert()
        assertEquals("Парус", b.title); assertEquals("М. Ю. Лермонтов", b.author); assertEquals("ru", b.lang); assertFalse(b.damaged)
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

    @Test fun docxTextBoxDropCapLayoutTable() {
        val box = "<w:pict><v:shape><v:textbox><w:txbxContent>${p("Надпись")}${p("вторая")}</w:txbxContent></v:textbox></v:shape></w:pict>"
        val long = "Длинный текст. ".repeat(30).trim()
        assertEquals("<p>Абзац целиком.</p>\n<p>Надпись</p>\n<p>вторая</p>\n<p>Чуть свет.</p>\n<h1>В таблице</h1>\n<p>$long</p>\n<p>$long</p>\n<table><tr><td>а<br/>б</td><td></td><td>в, г</td></tr></table>",
            docx("<w:p><w:r><w:t>Абзац </w:t></w:r><w:r>$box</w:r><w:r><w:t>целиком.</w:t></w:r></w:p>" + p("Ч", "<w:framePr w:dropCap=\"drop\"/>") + p("уть свет.") +
                "<w:tbl><w:tr><w:tc>${p("В таблице", "<w:outlineLvl w:val=\"0\"/>")}${p(long)}${p(long)}</w:tc></w:tr></w:tbl>" +
                "<w:tbl><w:tr><w:tc>${p("а")}${p("б")}</w:tc><w:tc><w:p/></w:tc><w:tc><w:tbl><w:tr><w:tc>${p("в")}</w:tc><w:tc>${p("г")}</w:tc></w:tr></w:tbl><w:p/></w:tc></w:tr></w:tbl>"))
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
