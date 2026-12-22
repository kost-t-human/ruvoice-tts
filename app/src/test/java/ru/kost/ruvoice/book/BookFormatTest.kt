package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.book.BookFormat.*
import java.io.ByteArrayOutputStream
import java.io.File

/** Запись архива по пути, вложенные архивы закрываются после [f]. */
internal fun <T> BookFormats.open(zip: BookZip, path: String, f: (BookZip, BookZip.Entry) -> T): T =
    find(zip, path).let { (zips, e) -> try { f(zips.last(), e) } finally { zips.drop(1).forEach { it.close() } } }

/** Номера - грабли из docs/research/formats.md, разделы 4.2 и 4.3. */
class BookFormatTest {
    private val prose = "Вечером он вышел на крыльцо. Ветер стих, над рекой стоял туман.\n"
    private val fb2 = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<FictionBook xmlns=\"http://www.gribuser.ru/xml/fictionbook/2.0\"><body><section><p>$prose</p></section></body></FictionBook>"
    private val html = "<!DOCTYPE html><html><head><title>Х</title></head><body><p>$prose</p></body></html>"
    private fun f(b: ByteArray, name: String = "x") = BookFormats.detect(b, name)
    private fun f(s: String, name: String = "x") = f(s.toByteArray(), name).format
    private fun zip(vararg files: Pair<String, Any>) = RawZip().also { z -> for ((n, d) in files) z.add(n.toByteArray(), d as? ByteArray ?: (d as String).toByteArray(), flags = 0x800) }.build()
    private fun list(b: ByteArray) = BookZip(b).use { z -> BookFormats.list(z).items.map { it.path to it.format } }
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
        assertEquals(HTML, f("<?xml version=\"1.0\"?><!DOCTYPE html [<!ENTITY a \"<b>\">]><!-- <x> --><html xmlns=\"a\"><p>А</p></html>")); assertEquals("кусок html", HTML, f("<?xml version=\"1.0\"?><div><p>Текст</p></div>")); assertEquals(TXT, f("")); assertEquals(TXT, f("да"))
        for (c in listOf("windows-1251", "KOI8-R", "IBM866", "UTF-16LE", "UTF-16BE")) assertEquals(c, TXT, f(prose.toByteArray(charset(c))).format)
        assertEquals("редкие управляющие знаки - текст", TXT, f(prose.repeat(5) + "\u0000\u0001\u000C" + prose))
    }

    @Test fun g11_refusedByName() {
        fun b(vararg x: Any) = x.fold(ByteArray(0)) { a, v -> a + if (v is Int) byteArrayOf(v.toByte()) else (v as String).toByteArray(Charsets.ISO_8859_1) } + ByteArray(300) { (it * 37).toByte() }
        val all = listOf("PDF" to b("%PDF-1.4\n"), "PDF" to b("\r\nмусор\n".take(2), "%PDF-1.7"), "DjVu" to b("AT&TFORM"), "RAR" to b("Rar!", 0x1A, 7, 0), "7z" to b("7z", 0xBC, 0xAF, 0x27, 0x1C), "CHM" to b("ITSF", 3, 0, 0, 0),
            "LIT" to b("ITOLITLS"), "KFX" to b("CONT", 2, 0), "LRF" to b("L", 0, "R", 0, "F", 0), "TCR" to b("!!8-Bit!!"), "bz2" to b("BZh91AY&SY"), "xz" to b(0xFD, "7zXZ", 0), "Topaz" to b("TPZ0"), "Plucker" to b("a".repeat(60), "DataPlkr"),
            "fodt" to b("<?xml version='1.0'?>\n<office:document xmlns:office=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\" office:mimetype=\"application/vnd.oasis.opendocument.text\"><office:meta/>"),
            "Word 2003 XML" to b("<?xml version=\"1.0\"?><?mso-application progid=\"Word.Document\"?><w:wordDocument xmlns:w=\"a\"><w:p/>"), "Word XML" to b("<pkg:package xmlns:pkg=\"a\"><pkg:part/>"),
            "svg" to b("<?xml version=\"1.0\"?><!DOCTYPE svg><svg xmlns=\"a\"><p/></svg>"), "XML opml" to b("<?xml version=\"1.0\"?><opml><body/></opml>"),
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
        assertEquals(MOBI, f(pdb("BOOKMOBI"), "a.azw3").format); assertEquals(PDB, f(pdb("TEXtREAd"), "a.txt").format); assertEquals(PDB, f(pdb("zTXTGPlm"), "a.txt").format); assertEquals("другой Palm", PDB, f(pdb("AbcdEfgh"), "a.prc").format)
        for (name in listOf("GIF89a", "%PDF-1.4", "ID3\u0004", "OggS")) for ((t, want) in listOf("BOOKMOBI" to MOBI, "TEXtREAd" to PDB)) assertEquals("название книги $name", want, f((name.toByteArray().copyOf(60) + t.toByteArray() + ByteArray(200)), "a").format)
        val cfb = ole("Data")
        fun with(vararg n: String) = f(ole(*n), "a.bin")
        assertEquals(DOC, with("WordDocument").format); assertEquals("docx под паролем", DOCX, with("EncryptedPackage").format); assertEquals("xls", with("Workbook").title); assertEquals("в таблицу вложен документ", "xls", with("Workbook", ">WordDocument").title); assertEquals("ppt", with("PowerPoint Document").title)
        assertEquals(DOC, f(cfb, "a.doc").format); assertEquals(OTHER, f(cfb, "a.msg").format); assertEquals(GZ, f(byteArrayOf(0x1F, 0x8B.toByte(), 8, 0)).format)
    }

    /** Контейнер OLE: заголовок, таблица секторов, каталог. Имя с ">" лежит во вложенном хранилище. */
    private fun ole(vararg names: String): ByteArray {
        val top = names.filter { it[0] != '>' }; val deep = names.filter { it[0] == '>' }.map { it.drop(1) }
        fun rec(n: String, type: Int, right: Int, child: Int) = n.toByteArray(Charsets.UTF_16LE).copyOf(64) + RawZip.le(n.length * 2L + 2, 2) + byteArrayOf(type.toByte(), 1) + RawZip.le(-1, 4) + RawZip.le(right.toLong(), 4) + RawZip.le(child.toLong(), 4) + ByteArray(48)
        var dir = rec("Root Entry", 5, -1, 1); val all = top + "ObjectPool"
        all.forEachIndexed { i, n -> dir += rec(n, if (n == "ObjectPool") 1 else 2, if (i + 1 < all.size) i + 2 else -1, if (n == "ObjectPool" && deep.isNotEmpty()) all.size + 1 else -1) }
        deep.forEachIndexed { i, n -> dir += rec(n, 2, if (i + 1 < deep.size) all.size + i + 2 else -1, -1) }
        return oleHead(1, 0) + (RawZip.le(0xFFFFFFFDL, 4) + (1..127).flatMap { RawZip.le(if (it * 512 < dir.size) it + 1L else 0xFFFFFFFEL, 4).toList() }) + dir.copyOf((dir.size + 511) / 512 * 512)
    }
    private fun oleHead(dir: Long, fat: Long, difat: Long = 0xFFFFFFFEL) = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte()) + ByteArray(22) + RawZip.le(9, 2) + ByteArray(16) + RawZip.le(dir, 4) + ByteArray(16) + RawZip.le(difat, 4) + ByteArray(4) + RawZip.le(fat, 4) + ByteArray(432) { -1 }

    /** Файл на 700 МБ (дырявый): каталог в конце, его второй сектор виден только через цепочку DIFAT. Целиком в память не влез бы. */
    @Test fun bigDoc() {
        val t = File.createTempFile("ole", null); val at = 1_300_000; val k = at / 128   // сектор каталога и номер куска таблицы для него
        try {
            java.io.RandomAccessFile(t, "rw").use { f ->
                fun put(sector: Int, pos: Int, b: ByteArray) { f.seek((sector + 1L) * 512 + pos); f.write(b) }
                f.write(oleHead(at.toLong(), 0, 1000)); val hop = (k - 109) / 127; for (i in 0 until hop) put(1000 + i, 508, RawZip.le(1001L + i, 4))
                put(1000 + hop, (k - 109) % 127 * 4, RawZip.le(5000, 4)); put(5000, at % 128 * 4, RawZip.le(at + 7L, 4)); put(5000, (at + 7) % 128 * 4, RawZip.le(0xFFFFFFFEL, 4))
                val dir = ole("a", "b", "c", "WordDocument").let { it.copyOfRange(1024, it.size) }; put(at, 0, dir.copyOf(512)); put(at + 7, 0, dir.copyOfRange(512, 1024)); f.setLength(700L shl 20)
            }
            assertEquals(DOC, BookFormats.detect(t, "x").format)
        } finally { t.delete() }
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

    @Test fun skippedIsTold() {
        val gz = ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(fb2.toByteArray()) } }.toByteArray(); val bad = zip("x.fb2" to fb2).let { it.copyOf(it.size * 6 / 10) }
        val b = RawZip().add("a.fb2".toByteArray(), ByteArray(50), flags = 1).add("b.fb2", fb2).add("c.fb2.gz".toByteArray(), gz).add("d.pdf", "%PDF-1.4").add("e.zip".toByteArray(), bad).add("f.bin".toByteArray(), ByteArray(99)).add("g.xls".toByteArray(), ole("Workbook")).add("h.doc".toByteArray(), ole("WordDocument")).build()
        val l = BookZip(b).use(BookFormats::list)
        assertEquals(listOf("b.fb2" to FB2, "e.zip!/x.fb2" to FB2, "h.doc" to DOC), l.items.map { it.path to it.format })
        assertEquals(listOf(BookError.Reason.PASSWORD to "zip", BookError.Reason.UNSUPPORTED to "gz", BookError.Reason.UNSUPPORTED to "PDF", BookError.Reason.DAMAGED to "e.zip", BookError.Reason.UNSUPPORTED to "xls"), l.skipped.map { it.reason to it.detail })
        assertEquals("без каталога размер не известен, но это книга", 2, list(RawZip().add("a.fb2".toByteArray(), fb2.toByteArray(), tail = true).add("b.txt".toByteArray(), prose.repeat(200).toByteArray(), tail = true).build(false)).size)
    }

    /** Предел распаковки на одну книгу, а не на весь обход: в библиотеке из мелких архивов видны все. */
    @Test fun libraryLargerThanLimit() {
        val r = java.util.Random(1); val lib = zip(*Array(12) { i -> "$i.zip" to zip("$i.fb2" to fb2, "$i.bin" to ByteArray(50_000).also(r::nextBytes)) })
        BookZip(lib, limit = 100_000).use { z ->
            val l = BookFormats.list(z); assertEquals(12, l.items.size); assertEquals(0, l.skipped.size)
            for (x in l.items) assertEquals(fb2, String(BookFormats.open(z, x.path) { q, e -> q.read(e) }))
        }
        // каждая бомба - это распакованные до предела 300 МБ: после нескольких обход кончается
        val bombs = zip("a.fb2" to fb2, *Array(40) { i -> "$i.zip" to zip("x.bin" to ByteArray(5000).also(r::nextBytes)) })
        BookZip(bombs, limit = 1000).use { z -> val l = BookFormats.list(z); assertEquals(1, l.items.size); assertTrue("${l.skipped.size}", l.skipped.size in 5..10 && l.skipped.all { it.reason == BookError.Reason.TOO_BIG }) }
        BookZip(lib, limit = 1000).use { z -> assertEquals(BookError.Reason.TOO_BIG, reason { BookFormats.list(z) }!!.first) }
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

    @Test(timeout = 10_000) fun longEncryptionXml() = assertFalse(BookZip(zip(*epub, "META-INF/encryption.xml" to "<EncryptionMethod ".repeat(200_000))).use(BookFormats::epubDrm))

    @Test fun fileAndBytesAgree() {
        val t = File.createTempFile("fmt", null)
        try { for (b in listOf(zip(*epub), fb2.toByteArray(), prose.toByteArray(), ByteArray(0))) { t.writeBytes(b); assertEquals(f(b).format, BookFormats.detect(t, "x").format) } } finally { t.delete() }
    }
}
