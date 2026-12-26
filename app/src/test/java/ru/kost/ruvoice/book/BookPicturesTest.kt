package ru.kost.ruvoice.book

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Картинки fb2 и epub в разборе: место в тексте, подписи, украшения, обложка. */
class BookPicturesTest {
    private fun zip(files: Map<String, ByteArray>): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z -> for ((n, c) in files) { z.putNextEntry(ZipEntry(n)); z.write(c); z.closeEntry() } }
        return bo.toByteArray()
    }
    private fun png(w: Int, h: Int) = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82) + java.nio.ByteBuffer.allocate(8).putInt(w).putInt(h).array()
    private val big = png(600, 800); private val small = png(40, 40); private val line = png(300, 60)
    private fun epubBytes(body: String, imgs: Map<String, ByteArray>, meta: String) = zip(mapOf(
        "O/content.opf" to """<package><metadata><dc:title>К</dc:title>$meta</metadata><manifest><item id="c" href="t/c.xhtml"/><item id="cov" href="i/cover.png"/></manifest><spine><itemref idref="c"/></spine></package>""".toByteArray(),
        "O/t/c.xhtml" to "<html><body>$body</body></html>".toByteArray()) + imgs.mapKeys { "O/i/${it.key}" })
    private fun epub(body: String, imgs: Map<String, ByteArray> = mapOf("a.png" to big, "s.png" to small), meta: String = "") = BookParser.parse(epubBytes(body, imgs, meta), "b.epub")
    private fun fb2Text(body: String, imgs: Map<String, ByteArray>, cover: String) =
        """<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns:l="http://www.w3.org/1999/xlink"><description><title-info><book-title>К</book-title>$cover</title-info></description><body>$body</body>""" +
            imgs.entries.joinToString("") { (n, b) -> """<binary id="$n" content-type="image/png">${java.util.Base64.getMimeEncoder().encodeToString(b)}</binary>""" } + "</FictionBook>"
    private fun fb2(body: String, imgs: Map<String, ByteArray> = mapOf("a" to big, "s" to small), cover: String = "") = BookParser.parse(fb2Text(body, imgs, cover).toByteArray(), "a.fb2")

    /** Абзацы строкой: текст как есть, картинка - "[ключ|alt]", молчаливая - "(ключ|alt)". Заодно сверяет смещения. */
    private fun BookDoc.flow(): List<String> {
        val all = chapters.flatMap { it.paras }
        assertEquals(all.runningFold(0) { a, q -> a + q.text.length + 1 }.dropLast(1), all.map { it.start })
        assertEquals(all.filter { it.kind == ParaKind.IMAGE }.map { it.start }, images.keys.toList())
        return all.map { p -> if (p.kind != ParaKind.IMAGE) p.text else images.getValue(p.start).let { val s = "${it.key.substringAfterLast('/').removePrefix("#")}|${it.alt}"; if (it.decorative) "($s)" else "[$s]" } }
    }

    @Test fun insidePhraseGoesAfterWholeParagraph() {
        val want = listOf("[a.png|]", "До и после.", "[a.png|]", "[b.png|Карта]", "Конец.")
        val d = epub("""<p><img src="../i/a.png"/>До <i>и <img src="../i/a.png"/>пос</i>ле<img alt="Карта" src="../i/b.png"/>.</p><p>Конец.</p>""", mapOf("a.png" to big, "b.png" to big))
        assertEquals(want, d.flow())
        assertEquals(listOf("и пос"), d.chapters[0].paras[1].let { p -> p.styles.map { p.text.substring(it.start, it.end) } })
        assertEquals(want.map { it.replace(".png", "") }, fb2("""<section><p><image l:href="#a"/>До <emphasis>и <image l:href="#a"/>пос</emphasis>ле<image alt="Карта" l:href="#b"/>.</p><p>Конец.</p></section>""", mapOf("a" to big, "b" to big)).flow())
    }

    @Test fun fb2EveryPlace() {
        val d = fb2("""<title><p>Имя <image l:href="#a"/></p></title><section><title><p><image l:href="#b"/></p></title><poem><stanza><v>Стих<image l:href="#c"/></v></stanza></poem>
            <table><tr><td>1</td><td><image l:href="#d"/></td><td>2</td></tr></table><p><strong><image l:href="#e"/></strong></p><subtitle><image l:href="#f"/>Под</subtitle><p>${"Слово. ".repeat(600)}<image l:href="#g"/></p><p>Хвост<image l:href="#h"/></section>""",
            ('a'..'h').associate { "$it" to big })
        assertEquals(listOf("Имя", "[a|]", "[b|]", "Стих", "[c|]", "1,\t\t2", "[d|]", "[e|]", "[f|]", "Под", "[g|]", "Хвост", "[h|]"), d.flow().filter { !it.startsWith("Слово.") })
        assertEquals("Имя", d.chapters[0].title)
    }

    /** Старый html: абзацы разделены <br>, картинка своей строкой делит текст, а не уезжает в конец главы. */
    @Test fun ownLineBetweenBr() {
        val d = epub("""<div><b>Раз.<br/><br/><img src="../i/a.png"/><br/>Два</b> и <img src="../i/a.png"/> три.<br/>Еще</div>""")
        assertEquals(listOf("Раз.", "[a.png|]", "Два и три. Еще", "[a.png|]"), d.flow())
        assertEquals(listOf("Раз.", "Два"), d.chapters[0].paras.flatMap { p -> p.styles.map { p.text.substring(it.start, it.end) } })
    }

    /** <br> только с одной стороны: картинка начинает строку или кончает ее, до конца главы не уезжает. Заголовок не делится. */
    @Test fun brOnOneSide() {
        assertEquals(listOf("Абзац 1.", "[a.png|]", "Рис. 1. Кот Абзац 2."), epub("""<div>Абзац 1.<br/><img src="../i/a.png"/>Рис. 1. Кот<br/>Абзац 2.</div>""").flow())
        assertEquals(listOf("Абзац 1.", "[a.png|]", "Абзац 2."), epub("""<div>Абзац 1.<img src="../i/a.png"/><br/>Абзац 2.</div>""").flow())
        // <br> после svg и object со словами внутри
        assertEquals(listOf("А", "[|Кот]", "Б", "[a.png|Пес]", "В"), epub("""<div>А<svg><title>Кот</title><path/></svg><br/>Б<object data="../i/a.png">Пес</object><br/>В</div>""").flow())
        assertEquals(listOf("Глава 1 Имя", "[a.png|]"), epub("""<h1>Глава 1<br/><img src="../i/a.png"/>Имя</h1>""").flow())
    }

    /** Слова рисунка читаются, <embed>, незакрытый <object> и ссылка с "#" не теряются. */
    @Test fun svgTextAndEmbed() {
        assertEquals(listOf("[|]", "Глава 1", "А 10 б", "[|]", "В"), epub("""<svg><text x="1"><tspan x="0">Глава</tspan><tspan x="0" dy="20">1</tspan></text><rect/></svg><p>А <svg><text>10</text></svg> б</p>В""").flow())
        assertEquals("подпись одна на рисунок, пустая не мешает", listOf("[a.png|Герб]", "[s.png|]"), epub("""<svg aria-label=" "><title/><title></title><desc>Герб</desc><image href="../i/a.png"/><image href="../i/s.png"/></svg>""").flow().map { it.replace("(s.png|)", "[s.png|]") })
        assertEquals(listOf("[e.svg|]", "[v.svg|]", "[a.png|]", "Хвост"), epub("""<embed src="e.svg"/><object data="v.svg#x"></object><p><object data="../i/a.png">Хвост</p>""").flow())
    }

    @Test fun svgAndObject() {
        val d = epub("""<svg viewBox="0 0 6 8"><title>Обложка книги</title><image width="6" xlink:href="../i/a.png"/></svg><p>А.</p>
            <p><svg:svg><svg:image href="../i/a.png"></svg:image></svg:svg></p><svg aria-label="Схема"><text>10</text><path d="M0"/></svg><svg width="16" height="16"><path/></svg>
            <object data="../i/a.png" type="image/png">Карта мира</object><object data="v.svg" type="image/svg+xml"><img src="../i/s.png" alt="Запас"/></object><object data="v.svg">Вектор</object>
            <object data="x.html" type="text/html"><p>Б.</p></object><picture><source srcset="q.webp"/><img src="../i/a.png"/></picture>""")
        assertEquals(listOf("[a.png|Обложка книги]", "А.", "[a.png|]", "[|Схема]", "10", "(|)", "[a.png|Карта мира]", "[s.png|Запас]", "[v.svg|Вектор]", "Б.", "[a.png|]"), d.flow())
    }

    @Test fun paths() {
        val data = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(big)
        val b = epubBytes("""<img src="../i/a+b.png"/><img src="../i/%D1%8F%20'1.PNG#x"/><img src="../i/q&amp;w.png"/><img src="$data"/><img src="../i/Don't.png" alt="Don't"/>""",
            mapOf("a+b.png" to big, "я '1.png" to big, "q&w.png" to big, "Don't.png" to big), "")
        val d = BookParser.parse(b, "b.epub"); val f = File.createTempFile("pic", ".epub")
        try {
            f.writeBytes(b)
            BookImageSource(f).use { s -> for (r in d.images.values) assertArrayEquals(r.key.take(40), big, s.bytes(r)) }
        } finally { f.delete() }
        assertEquals(5, d.images.size); assertEquals("Don't", d.images.values.last().alt)
    }

    /** Картинка fb2 отдельным файлом в архиве и id в другом регистре. */
    @Test fun fb2ImageBesideInZip() {
        val f = File.createTempFile("pic", ".fb2.zip")
        try {
            f.writeBytes(zip(mapOf("a.fb2" to fb2Text("""<section><image l:href="#pic.png"/><image l:href="#A"/><image l:href="#нет"/></section>""", mapOf("a" to small), "").toByteArray(), "pic.png" to big)))
            val refs = BookParser.parse(f.readBytes(), "a.fb2.zip").images.values.toList()
            BookImageSource(f).use { s -> assertArrayEquals(big, s.bytes(refs[0])); assertArrayEquals(small, s.bytes(refs[1])); assertNull(s.bytes(refs[2])) }
            assertEquals(listOf(false, true, false), refs.map { it.decorative })
        } finally { f.delete() }
    }

    @Test fun decorative() {
        val rep = """<img src="../i/l.png" alt="узор"/>"""
        val d = epub("""<img src="../i/s.png"/><img src="../i/s.png" alt="Ключ"/><img src="../i/a.png" alt="" role="presentation"/><img src="../i/a.png" aria-hidden="true"/><img src="../i/a.png" alt=""/><p>А</p>""" + rep.repeat(6),
            mapOf("s.png" to small, "a.png" to big, "l.png" to line))
        assertEquals(listOf("(s.png|)", "[s.png|Ключ]", "(a.png|)", "(a.png|)", "[a.png|]", "А") + List(6) { "(l.png|узор)" }, d.flow())
        assertEquals("пять раз - еще не узор", List(5) { "[l|]" }, fb2("<section>" + """<image l:href="#l"/>""".repeat(5) + "</section>", mapOf("l" to line)).flow())
        assertEquals("частая без подписи молчит и крупной", List(6) { "(a|)" }, fb2("<section>" + """<image l:href="#a"/>""".repeat(6) + "</section>").flow())
    }

    @Test fun captionReadOnce() {
        val d = epub("""<figure><img src="../i/a.png" alt="Карта острова"/><figcaption>Карта острова.</figcaption></figure><figure><figcaption>Вид</figcaption><img src="../i/a.png" alt="вид"/></figure>
            <figure><img src="../i/a.png" alt="Схема"/><figcaption>Рис. 2</figcaption>Текст</figure>""")
        assertEquals(listOf("[a.png|]", "Карта острова.", "Вид", "[a.png|]", "[a.png|Схема]", "Рис. 2", "Текст"), d.flow())
    }

    @Test fun cover() {
        val meta = """<meta name="cover" content="cov"/>"""; val imgs = mapOf("cover.png" to big, "a.png" to png(500, 700), "s.png" to small)
        val d = epub("""<div><img src="../i/cover.png" alt="Cover"/></div><h1>Имя</h1><p>А.</p><img src="../i/cover.png"/>""", imgs, meta)
        assertArrayEquals(big, d.cover); assertEquals(listOf("(cover.png|Cover)", "Имя", "А.", "[cover.png|]"), d.flow())
        // обложки нет: первая большая картинка до текста
        val e = epub("""<img src="../i/s.png"/><h1>Имя</h1><img src="../i/a.png"/><p>А.</p>""", imgs)
        assertArrayEquals(imgs["a.png"], e.cover); assertEquals(listOf("(s.png|)", "Имя", "[a.png|]", "А."), e.flow())
        assertNull(epub("""<p>А.</p><img src="../i/a.png"/>""", imgs).cover)
        val f = fb2("""<section><p><image l:href="#a"/></p><p>А.</p></section>""", cover = """<coverpage><image l:href="#a"/></coverpage>""")
        assertArrayEquals(big, f.cover); assertEquals(listOf("(a|)", "А."), f.flow())
        assertArrayEquals(big, fb2("""<section><image l:href="#a"/><p>А.</p></section>""", cover = """<coverpage><image l:href="#нет"/></coverpage>""").cover)
    }

    /** Обложка из текста - только из начала книги: не после стихов и не картинка под "Глава 1". */
    @Test fun coverOnlyFromStart() {
        assertNull(fb2("""<section><poem><stanza><v>Стих</v></stanza></poem><image l:href="#a"/></section>""").cover)
        assertNull(epub("""<h1>Глава 1</h1><img src="../i/a.png"/><p>А.</p>""").cover)
        // <meta name="cover"> ведет на страницу, а не на картинку
        val d = epub("""<img src="../i/a.png"/><p>А.</p>""", meta = """<meta name="cover" content="c"/>""")
        assertArrayEquals(big, d.cover)
        // регистр в манифесте другой, картинки нет в тексте; обложка прямо в тексте
        assertArrayEquals(big, epub("<p>А.</p>", mapOf("COVER.png" to big), """<meta name="cover" content="cov"/>""").cover)
        assertArrayEquals(big, epub("""<img src="data:image/png;base64,${java.util.Base64.getEncoder().encodeToString(big)}"/><p>А.</p>""").cover)
        val z = zip(mapOf("a.fb2" to fb2Text("<section><p>А.</p></section>", emptyMap(), """<coverpage><image l:href="#pic.png"/></coverpage>""").toByteArray(), "pic.png" to big))
        assertArrayEquals(big, BookParser.parse(z, "a.fb2.zip").cover)
        // то же без <coverpage>; у бинарника "ic.png" похожий id, но картинка чужая
        val y = zip(mapOf("a.fb2" to fb2Text("""<section><image l:href="#pic.png"/><p>А.</p></section>""", mapOf("ic.png" to small), "").toByteArray(), "pic.png" to big))
        assertArrayEquals(big, BookParser.parse(y, "a.fb2.zip").cover)
    }

    /** Огромная обложка книгу не роняет и память не занимает: книга без обложки. */
    @Test fun hugeCoverSkipped() {
        val huge = big + ByteArray(9 shl 20)
        val d = epub("""<img src="../i/a.png"/><p>А.</p>""", mapOf("a.png" to huge))
        assertNull(d.cover); assertEquals(listOf("[a.png|]", "А."), d.flow())
        assertNull(fb2("""<section><image l:href="#a"/><p>А.</p></section>""", mapOf("a" to huge)).cover)
        assertNull(BookParser.parse(zip(mapOf("a.fb2" to fb2Text("""<section><image l:href="#p.png"/><p>А.</p></section>""", emptyMap(), "").toByteArray(), "p.png" to huge)), "a.fb2.zip").cover)
    }

    /** Галерея в десятки тысяч картинок с одной подписью разбирается за линейное время. */
    @Test(timeout = 20_000) fun bigGallery() {
        val d = epub("<p>${"Слово. ".repeat(250)}</p>" + """<img src="../i/a.png" alt="Вид"/>""".repeat(40_000) + "<p>Вид</p>")
        assertEquals(40_000, d.images.size); assertTrue(d.images.values.last().alt.isEmpty())
    }

    /** Кириллица в id бинарника в обеих кодировках, размер картинки прямо в тексте. */
    @Test fun binaryIdAndDataSize() {
        val s = fb2Text("""<section><p>А.</p><image l:href="#рис1.png"/></section>""", mapOf("рис1.png" to small), "")
        assertEquals(listOf("А.", "(рис1.png|)"), BookParser.parse(s.toByteArray(), "a.fb2").flow())
        assertEquals(listOf("А.", "(рис1.png|)"), BookParser.parse(s.replace("utf-8", "windows-1251").toByteArray(charset("windows-1251")), "a.fb2").flow())
        val data = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(small)
        assertTrue(epub("""<p>А.</p><img src="$data"/>""").images.values.single().decorative)
    }

    /** Размер из заголовка файла: PNG, GIF, BMP, три вида WebP, JPEG с длинным EXIF впереди. */
    @Test fun sizeFromHeader() {
        fun b(vararg x: Int) = ByteArray(x.size) { x[it].toByte() }
        assertEquals(600 to 800, ImageHead.size(big))
        assertEquals(258 to 3, ImageHead.size("GIF89a".toByteArray() + b(2, 1, 3, 0)))
        assertEquals(5 to 7, ImageHead.size("BM".toByteArray() + ByteArray(12) + b(40, 0, 0, 0, 5, 0, 0, 0, -7, -1, -1, -1)))
        fun webp(t: String, vararg x: Int) = "RIFF0000WEBP$t".toByteArray() + ByteArray(4) + b(*x)
        assertEquals(320 to 200, ImageHead.size(webp("VP8 ", 0, 0, 0, 0x9d, 1, 0x2a, 0x40, 1, 200, 0)))
        assertEquals(320 to 200, ImageHead.size(webp("VP8L", 0x2f, 0x3f, 0xC1, 0x31, 0, 0, 0, 0, 0, 0)))
        assertEquals(320 to 200, ImageHead.size(webp("VP8X", 0, 0, 0, 0, 0x3f, 1, 0, 199, 0, 0)))
        val exif = b(0xFF, 0xE1, 0xEA, 0x62) + ByteArray(0xEA60)
        val jpeg = b(0xFF, 0xD8) + exif + b(0xFF, 0xC2, 0, 17, 8, 0, 200, 1, 0x40, 4)
        assertEquals(320 to 200, ImageHead.size(jpeg))
        for (n in 0..60) for (x in listOf(big, jpeg, webp("VP8X"), "<svg/>".toByteArray())) ImageHead.size(x.copyOf(minOf(n, x.size)))   // обрывки не роняют
        assertNull(ImageHead.size("<svg width='5'/>".toByteArray())); assertNull(ImageHead.size(ByteArray(0)))
    }

    /** Картинка в сноске: подпись остается словами, картинке там места нет. */
    @Test fun pictureInNote() {
        val d = epub("""<p>А<a epub:type="noteref" href="#n">1</a>.</p><aside epub:type="footnote" id="n"><p>Герб <img src="../i/a.png" alt="Лев"/> рода.</p></aside>""")
        assertEquals(listOf("Герб Лев рода."), d.notes.values.single().map { it.text }); assertTrue(d.images.isEmpty())
        // без подписи остается слово, в том числе когда в сноске только картинка
        val e = epub("""<p>А<a epub:type="noteref" href="#n">1</a>.</p><aside epub:type="footnote" id="n"><p>Герб: <img src="../i/a.png"/></p></aside>""")
        assertEquals(listOf("Герб: Иллюстрация"), e.notes.values.single().map { it.text })
        // стрелка возврата картинкой молчит
        val g = epub("""<p id="r">А<a epub:type="noteref" href="#n">1</a>.</p><aside epub:type="footnote" id="n"><p>Герб. <a href="#r"><img src="../i/s.png"/></a></p></aside>""")
        assertEquals(listOf("Герб."), g.notes.values.single().map { it.text })
        // ссылка на большую картинку - не стрелка
        val h = epub("""<p>А<a epub:type="noteref" href="#n">1</a>.</p><aside epub:type="footnote" id="n"><p>Герб. <a href="../i/big.png"><img src="../i/s.png"/></a></p></aside>""")
        assertEquals(listOf("Герб. Иллюстрация"), h.notes.values.single().map { it.text })
        val f = fb2("""<section><p>А<a type="note" l:href="#n">1</a></p></section></body><body name="notes"><section id="n"><title><p>1</p></title><image l:href="#a"/></section><section id="m"><p>Вот <image l:href="#a"/> герб</p></section>""")
        assertEquals(mapOf("n" to listOf("Иллюстрация"), "m" to listOf("Вот Иллюстрация герб")), f.notes.mapValues { (_, v) -> v.map { it.text } })
    }
}
