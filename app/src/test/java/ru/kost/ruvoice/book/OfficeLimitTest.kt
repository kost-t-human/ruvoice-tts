package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Враждебные docx, odt и rtf: маленький файл не должен съесть память или повесить чтение. */
class OfficeLimitTest {
    private val w = "xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" xmlns:r=\"r\" xmlns:wp=\"wp\" xmlns:a=\"a\" xmlns:pic=\"pic\""
    private fun tmp(ext: String) = File.createTempFile("limit", ".$ext").apply { deleteOnExit() }
    private fun zip(vararg parts: Pair<String, OutputStream.() -> Unit>) = tmp("zip").also { f ->
        ZipOutputStream(f.outputStream().buffered()).use { z -> for ((n, d) in parts) { z.putNextEntry(ZipEntry(n)); z.d(); z.closeEntry() } }
    }
    private fun OutputStream.put(s: String) = write(s.toByteArray())
    private fun OutputStream.many(s: String, n: Int) { val k = 1000; val b = s.repeat(k).toByteArray(); repeat(n / k) { write(b) } }
    private fun document(d: OutputStream.() -> Unit): Pair<String, OutputStream.() -> Unit> = "word/document.xml" to { put("<w:document $w><w:body><w:p><w:r><w:t>Начало</w:t></w:r></w:p>"); d(); put("</w:body></w:document>") }
    private val start = "<html><body><p>Начало</p>"

    /** Предел сработал, начало книги осталось. */
    private fun cut(f: File, make: (File) -> HtmlConverter = ::Docx) = make(f).use { c ->
        val b = c.convert(); assertTrue(b.html.take(60), b.html.startsWith(start)); assertTrue("${b.html.length}", b.damaged); b
    }

    // ---------- память ----------

    @Test(timeout = 60_000) fun emptyCells() { cut(zip(document { put("<w:tbl><w:tr>"); many("<w:tc/>", 3_000_000); put("</w:tr></w:tbl>") })) }

    @Test(timeout = 60_000) fun emptyCellsOdt() {
        val ns = listOf("office", "text", "table").joinToString(" ") { "xmlns:$it=\"urn:oasis:names:tc:opendocument:xmlns:$it:1.0\"" }
        cut(zip("content.xml" to { put("<office:document-content $ns><office:body><office:text><text:p>Начало</text:p><table:table><table:table-row>"); many("<table:table-cell/>", 3_000_000)
            put("</table:table-row></table:table></office:text></office:body></office:document-content>") }), ::Odt)
    }

    @Test(timeout = 60_000) fun blocksInOneCell() {
        cut(zip(document { put("<w:tbl><w:tr><w:tc>"); many("<w:p><w:r><w:t>а</w:t></w:r></w:p>", 1_500_000); put("</w:tc></w:tr></w:tbl>") }))
    }

    @Test(timeout = 60_000) fun escapesAreCounted() { cut(zip(document { put("<w:p><w:r><w:t>"); many("&lt;", 9_000_000); put("</w:t></w:r></w:p>") })) }

    /** Подпись уровня в мегабайт: режется, пункты остаются. */
    @Test(timeout = 60_000) fun longLabels() {
        val numbering: OutputStream.() -> Unit = { put("<w:numbering $w><w:abstractNum w:abstractNumId=\"0\"><w:lvl w:ilvl=\"0\"><w:numFmt w:val=\"decimal\"/><w:lvlText w:val=\"%1"); many("я", 1_000_000)
            put("\"/></w:lvl></w:abstractNum><w:num w:numId=\"1\"><w:abstractNumId w:val=\"0\"/></w:num></w:numbering>") }
        val f = zip("word/numbering.xml" to numbering, document { many("<w:p><w:pPr><w:numPr><w:numId w:val=\"1\"/></w:numPr></w:pPr><w:r><w:t>а</w:t></w:r></w:p>", 5000) })
        Docx(f).use { val b = it.convert(); assertEquals(5001, b.html.split(" а</li>").size); assertTrue("${b.html.length}", b.html.length in 500_000..3_000_000) }
    }

    /** Описание и путь в мегабайт на многих картинках. */
    @Test(timeout = 60_000) fun longAltAndKey() {
        val rels: OutputStream.() -> Unit = { put("<Relationships><Relationship Id=\"r1\" Type=\"x/image\" Target=\"media/a.png\"/><Relationship Id=\"r2\" Type=\"x/image\" Target=\"media/"); many("%", 1_000_000); put(".png\"/></Relationships>") }
        fun pics(id: String, alt: OutputStream.() -> Unit): OutputStream.() -> Unit = { put("<w:p><w:r><w:drawing><wp:docPr/><pic:cNvPr descr=\""); alt(); put("\"/>"); many("<a:blip r:embed=\"$id\"/>", 3000); put("</w:drawing></w:r></w:p>") }
        val a = zip("word/_rels/document.xml.rels" to rels, document { pics("r1") { many("вид ", 250_000) }() })
        Docx(a).use { val b = it.convert(); assertEquals(3001, b.html.split("<img src=\"word/media/a.png\" alt=\"вид").size); assertTrue("${b.html.length}", b.html.length < 7_000_000) }
        val k = zip("word/_rels/document.xml.rels" to rels, document(pics("r2") { put("вид") }))
        Docx(k).use { val b = it.convert(); assertEquals(3001, b.html.split("<img src=\"\" alt=\"вид\"").size) }
    }

    /** Описание в 800 знаков звучит целиком во всех форматах, слишком длинное кончается целым словом. */
    @Test fun longAltIsNotTorn() {
        val alt = "Парусная лодка у берега. ".repeat(32).trim(); assertEquals(799, alt.length)
        fun shown(c: HtmlConverter) = c.use { Regex("alt=\"([^\"]*)\"").find(it.convert().html)?.groupValues?.get(1) }
        fun docx(a: String) = shown(Docx(zip(document { put("<w:p><w:r><w:drawing><wp:docPr descr=\"$a\"/><a:blip/></w:drawing></w:r></w:p>") })))
        fun odt(a: String) = shown(Odt(zip("content.xml" to { put("<o:d xmlns:o=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\" xmlns:t=\"urn:oasis:names:tc:opendocument:xmlns:text:1.0\" xmlns:s=\"urn:x:svg-compatible:1.0\"><o:text><t:p>а<t:frame><t:image/><s:desc>$a</s:desc></t:frame></t:p></o:text></o:d>") })))
        fun rtf(a: String) = shown(Rtf(tmp("rtf").also { it.writeText("{\\rtf1\\ansicpg65001 {\\pict{\\*\\picprop{\\sp{\\sn wzDescription}{\\sv $a}}}\\pngblip 00}\\par}") }))
        for (f in listOf(::docx, ::odt, ::rtf)) {
            assertEquals(alt, f(alt))
            val long = f(alt + " $alt".repeat(4))!!
            assertTrue("${long.length}", long.length in 1950..2000); assertTrue(long.takeLast(30), long.substringAfterLast(' ') in setOf("Парусная", "лодка", "у", "берега."))
        }
        assertEquals(2000, docx("я".repeat(5000))!!.length)   // одно слово без пробелов
    }

    /** Теги выделения списываются по настоящей длине. */
    @Test fun styleTagsAreCounted() {
        val out = HtmlWriter(Budget(1000)); val both = HtmlWriter.BOLD or HtmlWriter.ITALIC; var n = 0
        try { while (n < 1000) { out.text("а", both or if (n % 2 == 0) HtmlWriter.SUP else HtmlWriter.SUB); n++ } } catch (e: OfficeLimit) {}
        assertEquals(1000 / 38, n)   // знак, strong 17, em 9, sup или sub 11
    }

    /** Много мелких записей в стилях: память уходит до первого слова книги. */
    @Test(timeout = 60_000) fun manyStyles() {
        val f = zip("word/styles.xml" to { put("<w:styles $w>"); for (i in 0 until 600_000) put("<w:style w:type=\"paragraph\" w:styleId=\"s$i\"/>"); put("</w:styles>") }, document {})
        assertEquals(BookError.Reason.DAMAGED, try { Docx(f).use { it.convert() }; null } catch (e: BookError) { e.reason })
    }

    /** Один атрибут или примечание xml на десятки мегабайт: разборщик xml держит их целиком. */
    @Test(timeout = 60_000) fun hugeXmlToken() {
        for ((a, b) in listOf("<w:p w:x=\"" to "\"/>", "<!--><" to "-->", "<?x <" to "?>")) cut(zip(document { put(a); repeat(40) { many("a", 1_000_000); if (a[1] != 'w') put("<") }; put(b) }))
    }

    /** Байты больше 127 подряд: буфер текста rtf не растет без конца. */
    @Test(timeout = 60_000) fun rtfSolidBytes() {
        val f = tmp("rtf"); f.outputStream().buffered().use { o -> o.put("{\\rtf1\\ansi\\ansicpg1251 "); val b = ByteArray(1 shl 20) { 0xE0.toByte() }; repeat(30) { o.write(b) }; o.put("}") }
        Rtf(f).use { val b = it.convert(); assertTrue(b.damaged); assertTrue(b.html.length > 20_000_000) }
    }

    /** Предел картинки общий: на двоичный кусок, на несколько кусков и на шестнадцатеричный хвост. */
    @Test(timeout = 60_000) fun rtfImageLimitIsTotal() {
        val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13); val max = OfficeZip.MAX_IMAGE
        fun image(parts: List<Int>, hex: String): ByteArray? {
            val f = tmp("rtf")
            RandomAccessFile(f, "rw").use { o ->
                o.write("{\\rtf1 a{\\pict\\pngblip ".toByteArray())
                parts.forEachIndexed { i, n -> o.write("\\bin$n ".toByteArray()); val at = o.filePointer; if (i == 0) o.write(png); o.setLength(at + n); o.seek(at + n) }
                o.write("$hex}}".toByteArray())
            }
            return Rtf(f).use { c -> c.image("pict/8") }.also { f.delete() }
        }
        assertEquals(max, image(listOf(max - 1), "ff")?.size)
        assertNull(image(listOf(max), "ff"))
        assertNull(image(listOf(max / 2, max / 2, 1), ""))
        assertNotNull(image(listOf(100), "ff"))
    }

    // ---------- время ----------

    @Test(timeout = 60_000) fun rtfSurplusBraces() {
        val f = tmp("rtf"); f.outputStream().buffered().use { it.put("{\\rtf1\\ansicpg65001 Начало\\par}"); it.many("}", 500_000); it.put("конец\\par") }
        Rtf(f).use { assertEquals("$start\n<p>конец</p>\n</body></html>", it.convert().html) }
    }

    @Test(timeout = 60_000) fun openFieldsDocx() {
        val f = zip(document { many("<w:p><w:r><w:fldChar w:fldCharType=\"begin\"/></w:r></w:p>", 300_000); put("<w:p><w:r><w:t>Конец</w:t></w:r></w:p>") })
        Docx(f).use { assertEquals("$start\n<p>Конец</p>\n</body></html>", it.convert().html) }
    }

    @Test(timeout = 60_000) fun spacesInAlt() {
        val f = zip(document { put("<w:p><w:r><w:drawing><wp:docPr descr=\"вид "); many("&#32;", 1_000_000); put(" я\"/><a:blip/></w:drawing></w:r></w:p>") })
        Docx(f).use { assertTrue("<img src=\"\" alt=\"вид" in it.convert().html) }
    }

    @Test(timeout = 60_000) fun nestedSpansOdt() {
        val ns = listOf("office", "text").joinToString(" ") { "xmlns:$it=\"urn:oasis:names:tc:opendocument:xmlns:$it:1.0\"" }
        cut(zip("content.xml" to { put("<office:document-content $ns><office:body><office:text><text:p>Начало</text:p><text:p>"); many("<text:span>", 1000); many("<text:s/>", 2_000_000) }), ::Odt)
    }

    /** Обрезанный архив с бомбой впереди: пропуск чужих записей тоже имеет предел. */
    @Test(timeout = 60_000) fun truncatedZipSkipsBomb() {
        val whole = zip("junk.bin" to { val b = ByteArray(1 shl 20); repeat(3000) { write(b) } }, document { many("<w:p/>", 1000) }).readBytes()
        val f = tmp("docx"); f.writeBytes(whole.copyOf(whole.size - 30)); val t = System.nanoTime()
        assertEquals(BookError.Reason.DAMAGED, try { Docx(f).use { it.convert() }; null } catch (e: BookError) { e.reason })
        assertTrue("${(System.nanoTime() - t) / 1_000_000} мс", System.nanoTime() - t < 8_000_000_000)
    }
}
