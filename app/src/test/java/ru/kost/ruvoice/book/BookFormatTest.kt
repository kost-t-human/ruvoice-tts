package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.book.BookFormat.*
import java.io.File

/** Номера - грабли из docs/research/formats.md, разделы 4.2 и 4.3. */
class BookFormatTest {
    private val prose = "Вечером он вышел на крыльцо. Ветер стих, над рекой стоял туман.\n"
    private val fb2 = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<FictionBook xmlns=\"http://www.gribuser.ru/xml/fictionbook/2.0\"><body><section><p>$prose</p></section></body></FictionBook>"
    private val html = "<!DOCTYPE html><html><head><title>Х</title></head><body><p>$prose</p></body></html>"
    private fun f(b: ByteArray, name: String = "x") = BookFormats.detect(b, name)
    private fun f(s: String, name: String = "x") = f(s.toByteArray(), name).format
    private fun zip(vararg files: Pair<String, Any>) = RawZip().also { z -> for ((n, d) in files) z.add(n.toByteArray(), d as? ByteArray ?: (d as String).toByteArray(), flags = 0x800) }.build()
    private fun list(b: ByteArray) = BookZip(b).use { z -> BookFormats.list(z).map { it.path to it.format } }
    private fun reason(f: () -> Unit) = try { f(); null } catch (e: BookError) { e.reason to e.detail }
    private val epub = arrayOf<Pair<String, Any>>("mimetype" to "application/epub+zip", "META-INF/container.xml" to "<container/>", "content.opf" to "<package/>", "a.xhtml" to html)
    private fun types(main: String) = """<Types><Default Extension="xml" ContentType="application/xml"/><Override PartName="/x" ContentType="application/vnd.$main+xml"/></Types>"""
    private val docx = arrayOf<Pair<String, Any>>("[Content_Types].xml" to types("openxmlformats-officedocument.wordprocessingml.document.main"), "word/document.xml" to "<w:document/>")
    private val odt = arrayOf<Pair<String, Any>>("mimetype" to "application/vnd.oasis.opendocument.text", "content.xml" to "<x/>")
    private val fb3 = arrayOf<Pair<String, Any>>("[Content_Types].xml" to "<Types/>", "_rels/.rels" to """<Relationship Type="http://www.fictionbook.org/FictionBook3/relationships/Book" Target="b.xml"/>""", "b.xml" to "<x/>")

    @Test fun g10_contentBeatsName() {
        assertEquals(FB2, f(fb2, "книга.txt")); assertEquals(FB2, f(fb2.replace("<FictionBook", "<fb:FictionBook"), "a.html"))
        assertEquals(FB2, f("\uFEFF<?xml version=\"1.0\" encoding=\"utf-16\"?>$fb2".toByteArray(Charsets.UTF_16LE)).format)
        assertEquals(FB2, f("<?xml version=\"1.0\"?><!-- ${"x".repeat(5000)} -->$fb2")); assertEquals("корень потерян", FB2, f("<description><title-info><genre>a</genre></title-info></description><body><p>А</p></body>"))
        assertEquals(EPUB, f(zip(*epub), "a.zip").format); assertEquals(RTF, f("{\\rtf1\\ansi Привет}", "a.doc")); assertEquals(HTML, f(html, "a.doc"))
        assertEquals(TXT, f(prose, "a.fb2")); assertEquals(TXT, f(prose, "a.html")); assertEquals(MD, f("# $prose", "a.md")); assertEquals(TXT, f("# $prose", "a.txt"))
        assertEquals(DOCX, f(zip(*docx), "a.doc").format); assertEquals(ODT, f(zip(*odt), "a.docx").format); assertEquals(FB3, f(zip(*fb3)).format)
    }

    @Test fun textKinds() {
        assertEquals(HTML, f("<p>Абзац.</p>", "a.txt")); assertEquals(HTML, f("Заголовок\n" + "<p>$prose</p><br>".repeat(5), "a.txt"))
        assertEquals("курсив в txt - не html", TXT, f("$prose<i>слово</i> $prose".repeat(9), "a.txt")); assertEquals(TXT, f("<Мария> вошла. $prose")); assertEquals(TXT, f("a < b, c > d. $prose"))
        assertEquals(HTML, f("<?xml version=\"1.0\"?><doc><para>Текст</para></doc>")); assertEquals(TXT, f("")); assertEquals(TXT, f("да"))
        for (c in listOf("windows-1251", "KOI8-R", "IBM866", "UTF-16LE", "UTF-16BE")) assertEquals(c, TXT, f(prose.toByteArray(charset(c))).format)
        assertEquals("редкие управляющие знаки - текст", TXT, f(prose.repeat(5) + "\u0000\u0001\u000C" + prose))
    }

    @Test fun g11_refusedByName() {
        fun b(vararg x: Any) = x.fold(ByteArray(0)) { a, v -> a + if (v is Int) byteArrayOf(v.toByte()) else (v as String).toByteArray(Charsets.ISO_8859_1) } + ByteArray(300) { (it * 37).toByte() }
        val all = listOf("PDF" to b("%PDF-1.4\n"), "PDF" to b("\r\nмусор\n".take(2), "%PDF-1.7"), "DjVu" to b("AT&TFORM"), "RAR" to b("Rar!", 0x1A, 7, 0), "7z" to b("7z", 0xBC, 0xAF, 0x27, 0x1C), "CHM" to b("ITSF", 3, 0, 0, 0),
            "LIT" to b("ITOLITLS"), "KFX" to b("CONT", 2, 0), "LRF" to b("L", 0, "R", 0, "F", 0), "TCR" to b("!!8-Bit!!"), "bz2" to b("BZh91AY&SY"), "xz" to b(0xFD, "7zXZ", 0), "Topaz" to b("TPZ0"), "Plucker" to b("a".repeat(60), "DataPlkr"),
            "mp3" to b("ID3", 3, 0), "png" to b(0x89, "PNG\r\n"), "jpg" to b(0xFF, 0xD8, 0xFF, 0xE0))
        for ((name, bytes) in all) { val d = f(bytes, "книга.txt"); assertEquals(name, OTHER, d.format); assertEquals(name, d.title); assertEquals(BookError.Reason.UNSUPPORTED, d.refusal()!!.reason); assertEquals(name, d.refusal()!!.detail) }
        assertEquals(BookError.Reason.DRM, f(b(0xEA, "DRMION", 0xEE)).refusal()!!.reason)
        val junk = ByteArray(5000).also(java.util.Random(1)::nextBytes)
        assertEquals(OTHER to "dat", f(junk, "x.dat").let { it.format to it.title }); assertEquals(OTHER, f(ByteArray(5000)).format); assertEquals("", f(junk, "книга").title)
        assertEquals("слово CONTENTS - не KFX", TXT, f("CONTENTS\n\nChapter 1\n")); assertEquals(null, f(prose.toByteArray()).refusal())
        assertEquals("mht", f("From: <Saved by Blink>\r\nMIME-Version: 1.0\r\nContent-Type: multipart/related;\r\n\ttype=\"text/html\"\r\n".toByteArray()).title)
    }

    @Test fun palmAndWord() {
        fun pdb(t: String) = "Kniga".toByteArray().copyOf(60) + t.toByteArray() + ByteArray(200)
        assertEquals(MOBI, f(pdb("BOOKMOBI"), "a.azw3").format); assertEquals(PDB, f(pdb("TEXtREAd"), "a.txt").format); assertEquals("другой Palm", PDB, f(pdb("AbcdEfgh"), "a.prc").format)
        val cfb = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte()) + ByteArray(90000)
        fun with(n: String) = f(cfb + n.toByteArray(Charsets.UTF_16LE), "a.bin")
        assertEquals(DOC, with("WordDocument").format); assertEquals("docx под паролем", DOCX, with("EncryptedPackage").format); assertEquals("xls", with("Workbook").title); assertEquals("ppt", with("PowerPoint Document").title)
        assertEquals(DOC, f(cfb, "a.doc").format); assertEquals(OTHER, f(cfb, "a.msg").format); assertEquals(GZ, f(byteArrayOf(0x1F, 0x8B.toByte(), 8, 0)).format)
    }

    @Test fun g12_zipKinds() {
        assertEquals("cbz", f(zip("1.jpg" to "a", "2.png" to "b"), "a.zip").title); assertEquals(ZIP, f(zip("a.fb2" to fb2, "1.jpg" to "a")).format)
        assertEquals("xlsx", f(zip("[Content_Types].xml" to types("openxmlformats-officedocument.spreadsheetml.sheet.main"))).title)
        assertEquals("pptx", f(zip("[Content_Types].xml" to types("openxmlformats-officedocument.presentationml.presentation.main"))).title)
        assertEquals("ods", f(zip("mimetype" to "application/vnd.oasis.opendocument.spreadsheet", "content.xml" to "<x/>")).title)
        assertEquals("папка calibre: opf рядом с книгой", ZIP, f(zip("metadata.opf" to "<package/>", "b.epub" to zip(*epub))).format)
        assertEquals("без container.xml", EPUB, f(zip("content.opf" to "<package/>", "a.html" to html)).format)
        assertEquals("BOM перед архивом", EPUB, f(byteArrayOf(-17, -69, -65) + zip(*epub)).format)
        assertEquals("недокачан", EPUB, f(zip(*epub, "z.xhtml" to html).let { it.copyOf(it.size * 6 / 10) }).format)
    }

    @Test fun g23_listOfBooks() {
        assertEquals(listOf("a.fb2" to FB2, "папка/б.FB2" to FB2), list(zip("a.fb2" to fb2, "папка/б.FB2" to fb2, "__MACOSX/._a.fb2" to fb2, "cover.jpg" to "x", "file_id.diz" to prose, "readme.txt" to prose)))
        assertEquals("большой txt рядом - тоже книга", 2, list(zip("a.fb2" to fb2, "b.txt" to prose.repeat(200))).size)
        assertEquals(listOf("a.txt" to TXT), list(zip("a.txt" to prose))); assertEquals(listOf("a.doc" to RTF), list(zip("a.doc" to "{\\rtf1 А}")))
        assertEquals(BookError.Reason.NO_BOOK_IN_ARCHIVE to "", reason { list(zip("a.css" to "p{}", "b.bin" to ByteArray(500))) })
        assertEquals("в архиве только pdf", BookError.Reason.UNSUPPORTED to "PDF", reason { list(zip("a.pdf" to "%PDF-1.4 x", "a.jpg" to "x")) })
        assertEquals(BookError.Reason.PASSWORD, reason { list(RawZip().add("a.fb2".toByteArray(), ByteArray(50), flags = 1).build()) }!!.first)
        assertEquals(BookError.Reason.UNSUPPORTED to "zip BZip2", reason { list(RawZip().add("a.fb2".toByteArray(), ByteArray(50), method = 12).build()) })
        assertEquals("зашифрована одна", listOf("b.fb2" to FB2), list(RawZip().add("a.fb2".toByteArray(), ByteArray(50), flags = 1).add("b.fb2", fb2).build()))
        assertEquals(BookError.Reason.DAMAGED, reason { list("PK\u0003\u0004".toByteArray()) }!!.first)
    }

    @Test fun g24_nested() {
        val inner = zip("b.fb2" to fb2, "c.txt" to prose.repeat(200)); val two = zip("in.zip" to inner, "book.epub" to zip(*epub), "без имени" to zip(*docx))
        assertEquals(listOf("in.zip!/b.fb2" to FB2, "in.zip!/c.txt" to TXT, "book.epub" to EPUB, "без имени" to DOCX), list(two))
        assertEquals(listOf("two.zip!/in.zip!/b.fb2"), list(zip("two.zip" to two)).map { it.first }.take(1))
        assertEquals("глубже двух не идем", BookError.Reason.NO_BOOK_IN_ARCHIVE, reason { list(zip("3.zip" to zip("2.zip" to zip("1.zip" to inner)))) }!!.first)
        BookZip(zip("two.zip" to two)).use { z ->
            assertEquals(fb2, String(BookFormats.open(z, "two.zip!/in.zip!/b.fb2") { zip, e -> zip.read(e) }))
            assertEquals(BookError.Reason.NO_BOOK_IN_ARCHIVE, reason { BookFormats.open(z, "two.zip!/нет.fb2") { zip, e -> zip.read(e) } }!!.first)
        }
        assertEquals("имя с !/ внутри", fb2, BookZip(zip("a!/b.fb2" to fb2)).use { z -> String(BookFormats.open(z, "a!/b.fb2") { q, e -> q.read(e) }) })
    }

    @Test fun g13_epubDrm() {
        fun enc(alg: String, uri: String) = zip(*epub, "META-INF/encryption.xml" to """<encryption><enc:EncryptedData><enc:EncryptionMethod Algorithm="$alg"/><ds:KeyInfo/>
            <enc:CipherData><enc:CipherReference URI="$uri"/></enc:CipherData></enc:EncryptedData></encryption>""")
        fun drm(b: ByteArray) = BookZip(b).use(BookFormats::epubDrm)
        assertTrue(drm(enc("http://www.w3.org/2001/04/xmlenc#aes128-cbc", "OEBPS/ch1.xhtml"))); assertFalse(drm(zip(*epub)))
        assertFalse("запутанный шрифт", drm(enc("http://www.idpf.org/2008/embedding", "OEBPS/f.otf"))); assertFalse(drm(enc("http://ns.adobe.com/pdf/enc#RC", "OEBPS/f.otf")))
        assertFalse("зашифрована картинка: текст читается", drm(enc("http://www.w3.org/2001/04/xmlenc#aes128-cbc", "OEBPS/a.jpg")))
    }

    @Test fun fileAndBytesAgree() {
        val t = File.createTempFile("fmt", null)
        try { for (b in listOf(zip(*epub), fb2.toByteArray(), prose.toByteArray(), ByteArray(0))) { t.writeBytes(b); assertEquals(f(b).format, BookFormats.detect(t, "x").format) } } finally { t.delete() }
    }
}
