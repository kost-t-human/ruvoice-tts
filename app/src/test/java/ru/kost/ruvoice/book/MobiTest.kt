package ru.kost.ruvoice.book

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import ru.kost.ruvoice.book.PdbMake.u16
import ru.kost.ruvoice.book.PdbMake.u32
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/** Сборщик mobi6 и KF8 для тестов. */
internal object MobiMake {
    val jpg = byteArrayOf(-1, 0xD8.toByte(), -1, 0xE0.toByte()) + ByteArray(40) { it.toByte() }
    val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) + ByteArray(40) { (it + 1).toByte() }
    val font = "FONT".toByteArray() + ByteArray(60)

    fun varint(v: Int): ByteArray { var x = v; val o = ArrayList<Byte>(); do { o.add(0, (x and 127).toByte()); x = x ushr 7 } while (x > 0); o[o.size - 1] = (o.last().toInt() or 128).toByte(); return o.toByteArray() }

    /** Указатель INDX: [tags] - тег, значений на раз, маска; запись - имя, байт флагов, числа. */
    class Entry(val label: String, val flags: Int, vararg val values: Int)
    fun index(tags: List<Triple<Int, Int, Int>>, entries: List<Entry>, strings: List<String> = emptyList()): List<ByteArray> {
        val tagx = "TAGX".toByteArray() + u32(12 + tags.size * 4 + 4) + u32(1) + tags.flatMap { (t, n, m) -> listOf(t.toByte(), n.toByte(), m.toByte(), 0) }.toByteArray() + byteArrayOf(0, 0, 0, 1)
        fun head(idxt: Int, count: Int, total: Int, cncx: Int) = ("INDX".toByteArray() + u32(192) + ByteArray(12) + u32(idxt) + u32(count) + u32(65001) + u32(0) + u32(total) + ByteArray(12) + u32(cncx)).copyOf(192)
        val bodies = entries.chunked(1000).map { part ->
            val data = ByteArrayOutputStream(); val at = ByteArrayOutputStream()
            for (e in part) { at.write(u16(192 + data.size())); data.write(e.label.length); data.write(e.label.toByteArray()); data.write(e.flags); e.values.forEach { data.write(varint(it)) } }
            head(192 + data.size(), part.size, 0, 0) + data.toByteArray() + "IDXT".toByteArray() + at.toByteArray()
        }
        val cncx = strings.fold(ByteArray(0)) { a, s -> val b = s.toByteArray(); a + varint(b.size) + b }
        return listOf(head(192 + tagx.size, bodies.size, entries.size, if (strings.isEmpty()) 0 else 1) + tagx) + bodies + if (strings.isEmpty()) emptyList() else listOf(cncx)
    }
    /** Смещения строк в CNCX. */
    fun offsets(strings: List<String>): List<Int> { var at = 0; return strings.map { s -> at.also { val n = s.toByteArray().size; at += n + varint(n).size } } }

    class Point(val title: String, val level: Int, vararg val at: Int)
    /** Оглавление: mobi6 - место в тексте (тег 1), KF8 - номер куска и смещение (тег 6). */
    fun ncx(points: List<Point>, kf8: Boolean): List<ByteArray> {
        val names = points.map { it.title }; val off = offsets(names)
        return if (kf8) index(listOf(Triple(3, 1, 1), Triple(4, 1, 2), Triple(6, 2, 4)), points.mapIndexed { i, p -> Entry("%02d".format(i), 7, off[i], p.level, p.at[0], p.at[1]) }, names)
        else index(listOf(Triple(1, 1, 1), Triple(3, 1, 2), Triple(4, 1, 4)), points.mapIndexed { i, p -> Entry("%02d".format(i), 7, p.at[0], off[i], p.level) }, names)
    }

    class Part(val text: ByteArray, val version: Int = 6, val cp: Int = 65001, val packed: Boolean = true, val images: List<ByteArray> = emptyList(), val cover: Int? = null,
               val ncx: List<ByteArray>? = null, val frag: List<ByteArray>? = null, val skel: List<ByteArray>? = null, val guide: List<ByteArray>? = null, val flows: List<Int>? = null,
               val title: String = "Книга", val author: String = "Автор", val lang: String = "ru", val multibyte: Boolean = false, val tbs: Boolean = false, val encryption: Int = 0, val fdst: ByteArray? = null, val boundary: Int? = null, val firstImage: Int? = null)

    /** Записи части: заголовок, текст, указатели, картинки. */
    fun part(p: Part): List<ByteArray> {
        val cs = if (p.cp == 65001) Charsets.UTF_8 else charset("windows-${p.cp}"); val recs = ArrayList<ByteArray>()
        var i = 0
        while (i < p.text.size) {
            val end = minOf(i + 4096, p.text.size); var tail = 0
            if (p.multibyte && end < p.text.size) while (p.text[end + tail].toInt() and 0xC0 == 0x80) tail++   // хвост буквы, начатой в этой записи
            var r = p.text.copyOfRange(i, end).let { if (p.packed) PdbMake.pack(it) else it }
            if (p.multibyte) r = r + p.text.copyOfRange(end, end + tail) + byteArrayOf(tail.toByte())
            if (p.tbs) r = r + byteArrayOf(9, 9, 9, 0x84.toByte())
            recs += r; i = end
        }
        val texts = recs.size
        fun add(x: List<ByteArray>?): Int = if (x == null) -1 else (recs.size + 1).also { recs += x }
        val nontext = recs.size + 1; val ncx = add(p.ncx); val frag = add(p.frag); val skel = add(p.skel); val guide = add(p.guide)
        val fdst = p.fdst?.let { add(listOf(it)) } ?: p.flows?.let { f -> add(listOf("FDST".toByteArray() + u32(12) + u32(f.size) + f.mapIndexed { k, s -> u32(s) + u32(f.getOrElse(k + 1) { p.text.size }) }.reduce(ByteArray::plus))) } ?: -1
        val img = p.firstImage ?: (recs.size + 1); recs += p.images
        fun ex(t: Int, b: ByteArray) = u32(t) + u32(b.size + 8) + b
        val items = listOfNotNull(ex(100, p.author.toByteArray(cs)), ex(503, p.title.toByteArray(cs)), ex(524, p.lang.toByteArray()), p.cover?.let { ex(201, u32(it)) }, p.boundary?.let { ex(121, u32(it)) })
        val exth = items.reduce(ByteArray::plus).let { "EXTH".toByteArray() + u32(12 + it.size) + u32(items.size) + it }
        val h = ByteArray(16 + 264); fun put(at: Int, b: ByteArray) = System.arraycopy(b, 0, h, at, b.size)
        put(0, u16(if (p.packed) 2 else 1)); put(4, u32(p.text.size)); put(8, u16(texts)); put(10, u16(4096)); put(12, u16(p.encryption)); put(16, "MOBI".toByteArray()); put(20, u32(264)); put(24, u32(2))
        put(28, u32(p.cp)); put(36, u32(p.version)); put(80, u32(nontext)); put(92, u32(25)); put(108, u32(img)); put(128, u32(0x40))
        put(192, u32(fdst)); put(196, u32(p.flows?.size ?: 0)); put(240, u32((if (p.multibyte) 1 else 0) or (if (p.tbs) 2 else 0))); put(244, u32(ncx)); put(248, u32(frag)); put(252, u32(skel)); put(260, u32(guide))
        return listOf(h + exth) + recs
    }
    fun mobi(vararg p: Part): ByteArray = PdbMake.pdb("BOOKMOBI", p.map(::part).reduceIndexed { _, a, b -> a + listOf("BOUNDARY".toByteArray()) + b })

    fun res(name: String): ByteArray = MobiMake::class.java.getResourceAsStream("/book/$name")!!.use { it.readBytes() }
    fun read(b: ByteArray): HtmlBook = PdbBook(PdbMake.file(b, "mobi")).use { it.convert() }
    fun reasonOf(b: ByteArray) = reason(PdbMake.file(b, "mobi"))

    /** Порча: ответ или BookError, быстро и без большой памяти. */
    fun damage(src: ByteArray, times: Int, seed: Int) {
        val r = Random(seed)
        repeat(times) {
            val b = src.copyOf(if (it % 4 == 0) r.nextInt(src.size) else src.size); val head = minOf(b.size, 1200)
            repeat(1 + r.nextInt(12)) { if (b.isNotEmpty()) b[r.nextInt(if (r.nextInt(3) > 0) head else b.size)] = if (r.nextBoolean()) -1 else r.nextInt().toByte() }
            try { read(b) } catch (e: BookError) {} catch (e: Throwable) { fail("$it: $e ${e.stackTrace.take(6)}") }
        }
    }
}

class MobiTest {
    private val words = (1..400).joinToString("") { "<p>Абзац $it, съешь ещё этих булок.</p>" }
    private fun page(s: String) = "<html><head><guide><reference type=\"toc\" title=\"НЕТ\" filepos=0000000001 /></guide></head><body>$s</body></html>"

    @Test fun textAndEncodings() {
        val want = (1..400).map { "Абзац $it, съешь ещё этих булок." }
        for (packed in listOf(true, false)) {
            // хвосты записей: буква на стыке повторена, указатели TBS выброшены
            val u = MobiMake.read(MobiMake.mobi(MobiMake.Part(page(words).toByteArray(), packed = packed, multibyte = true, tbs = true)))
            assertEquals(want, paras(u.html)); assertFalse(u.damaged); assertEquals(listOf("Книга", "Автор", "ru"), listOf(u.title, u.author, u.lang))
            val w = MobiMake.read(MobiMake.mobi(MobiMake.Part(page(words).toByteArray(charset("windows-1251")), cp = 1251, packed = packed)))
            assertEquals(want, paras(w.html)); assertEquals("Книга", w.title)
        }
        val latin = MobiMake.read(MobiMake.mobi(MobiMake.Part(page("<p>Le café était fermé à Noël, garçon.</p>").toByteArray(charset("windows-1252")), cp = 1252, title = "Été", lang = "fr")))
        assertEquals(listOf("Le café était fermé à Noël, garçon."), paras(latin.html)); assertEquals("Été", latin.title)
    }

    /** Старые русские prc: в заголовке 1252, внутри 1251. */
    @Test fun russianUnder1252() {
        val b = MobiMake.mobi(MobiMake.Part(page(words).toByteArray(charset("windows-1251")), cp = 1252))
        val at = String(b, Charsets.ISO_8859_1).indexOf("?????"); assertTrue(at > 0)   // название в 1252 русским быть не может, кладем байты 1251
        val fixed = b.copyOf(); "Книга".toByteArray(charset("windows-1251")).copyInto(fixed, String(b, Charsets.ISO_8859_1).lastIndexOf("?????"))
        val r = MobiMake.read(fixed); assertEquals("Абзац 1, съешь ещё этих булок.", paras(r.html)[0]); assertEquals("Книга", r.title)
    }

    @Test fun picturesByKey() {
        val f = PdbMake.file(MobiMake.mobi(MobiMake.Part(page("<p>До</p><img recindex=\"00001\" alt=\"Кот &quot;Вася&quot;\"><p>После <IMG RECINDEX=00003 alt=\"\"/></p><p><img recindex=\"00002\" alt=\"шрифт\"/><img recindex=\"00004\" alt=\"Схема\"/></p>").toByteArray(),
            images = listOf(MobiMake.jpg, MobiMake.font, MobiMake.png, "II*\u0000tiff-tiff-tiff".toByteArray()), cover = 2)))
        PdbBook(f).use { b ->
            val r = b.convert(); val keys = Regex("src=\"([^\"]*)\"").findAll(r.html).map { it.groupValues[1] }.toList()
            assertEquals(3, keys.size); assertEquals("", keys[2]); assertTrue(r.html, "<img src=\"\" alt=\"Схема\"/></p>" in r.html); assertFalse("шрифт" in r.html); assertFalse(r.damaged)   // шрифт не картинка, tiff показать нечем
            assertTrue(r.html, "<p>До</p>\n<p><img src=\"${keys[0]}\" alt=\"Кот &quot;Вася&quot;\"/></p>\n<p>После <img src=\"${keys[1]}\" alt=\"\"/></p>" in r.html)
            assertArrayEquals(MobiMake.jpg, b.image(keys[0])); assertArrayEquals(MobiMake.png, b.image(keys[1])); assertEquals(keys[1], r.coverKey)
        }
        PdbBook(f).use { b -> val k = "rec2"; assertNull(b.image("rec0")); assertNull(b.image("rec99999")); assertNull(b.image("")); assertNull(b.image(k + "x")) }
    }

    @Test fun chaptersFromNcx() {
        val s = page("<p>Обложка</p><mbp:pagebreak/><p><b>Часть первая</b></p><p>Начало пути</p><p>Текст один.</p><mbp:pagebreak/><h2>Глава 2</h2><p>Текст два.</p>")
        val a = s.toByteArray(); fun at(x: String) = s.substring(0, s.indexOf(x)).toByteArray().size
        val r = MobiMake.read(MobiMake.mobi(MobiMake.Part(a, ncx = MobiMake.ncx(listOf(MobiMake.Point("Часть первая. Начало пути", 0, at("<p><b>Ч")), MobiMake.Point("Глава 2 & конец", 1, at("<h2>"))), false))))
        val p1 = "m" + at("<p><b>Ч"); val p2 = "m" + at("<h2>")
        assertEquals("<nav epub:type=\"toc\"><ol><li><a href=\"#$p1\">Часть первая. Начало пути</a><ol><li><a href=\"#$p2\">Глава 2 &amp; конец</a></li></ol></li></ol></nav>", r.toc)
        assertTrue(r.html, "<h1 id=\"$p1\"><strong>Часть первая</strong></h1>\n<h1>Начало пути</h1>\n<p>Текст один.</p>\n<h2 id=\"$p2\">Глава 2</h2>" in r.html)
        assertFalse("НЕТ" in r.html); assertFalse("pagebreak" in r.html)
    }

    /** Без NCX: ссылки на странице, куда указывает guide. */
    @Test fun chaptersFromTocPage() {
        val f = "<html><head><guide><reference type=\"toc\" title=\"T\" filepos=%010d /></guide></head><body><p>Глава первая</p><p>Раз.</p><mbp:pagebreak/><p>Глава вторая</p><p>Два <a filepos=%010d>1</a>.</p><mbp:pagebreak/>" +
            "<p>Содержание</p><p><a filepos=%010d>Глава первая</a></p><p><a filepos=%010d><b>Глава</b> вторая</a></p></body></html>"
        fun at(x: String) = f.format(0, 0, 0, 0).let { s -> s.substring(0, s.indexOf(x)).toByteArray().size }
        val r = MobiMake.read(MobiMake.mobi(MobiMake.Part(f.format(at("<p>Содержание"), at("<p>Раз"), at("<p>Глава п"), at("<p>Глава в")).toByteArray())))
        assertEquals(listOf("Глава первая", "Глава вторая"), Regex("\">([^<]+)</a>").findAll(r.toc).map { it.groupValues[1] }.toList())
        assertTrue(r.html, "<h1 id=\"m${at("<p>Глава в")}\">Глава вторая</h1>" in r.html)
    }

    /** Ни оглавления, ни заголовков: главы по страницам. */
    @Test fun chaptersFromPages() {
        val r = MobiMake.read(MobiMake.mobi(MobiMake.Part(page("<p>Титул</p><mbp:pagebreak/><p>Глава 1</p><p>Раз.</p><mbp:pagebreak/><p>Глава 2</p><p>Два.</p><mbp:pagebreak/>").toByteArray())))
        assertEquals(listOf("Глава 1", "Глава 2"), Regex("\">([^<]+)</a>").findAll(r.toc).map { it.groupValues[1] }.toList())
        assertEquals(listOf("Титул", "Глава 1", "Раз.", "Глава 2", "Два."), paras(r.html).map { it.trim() })
    }

    @Test fun footnotesStayLinked() {
        val f = page("<p>Слово<a filepos=%010d><sup>[1]</sup></a> дальше.</p><mbp:pagebreak/><p>[1] Текст <a filepos=%010d>назад</a></p>")
        val s = f.format(0, 0); val note = s.substring(0, s.indexOf("<p>[1]")).toByteArray().size; val back = s.substring(0, s.indexOf("<p>Слово")).toByteArray().size
        val r = MobiMake.read(MobiMake.mobi(MobiMake.Part(f.format(note, back).toByteArray())))
        assertTrue(r.html, "<p id=\"m$back\">Слово<a href=\"#m$note\"><sup>[1]</sup></a> дальше.</p>" in r.html)
        assertTrue(r.html, "<p id=\"m$note\">[1] Текст <a href=\"#m$back\">назад</a></p>" in r.html)
    }

    @Test fun wildMarkup() {
        val r = MobiMake.read(MobiMake.mobi(MobiMake.Part(page("<P ALIGN=center><FONT size=5><B>Раз</FONT><P>Два < трех & <i>курсив<P>Три<br><br>Четыре<br/>Пять<blockquote><p>Цитата</blockquote>Шесть<hr><table><tr><td>а<td>б<tr><td>в</table><ul><li>п1<li>п2</ul><!-- нет --><script>нет</script>").toByteArray())))
        assertEquals("<p><strong>Раз</strong></p>\n<p>Два &lt; трех & <em>курсив</em></p>\n<p>Три</p>\n<p>Четыре<br/>Пять</p>\n<blockquote><p>Цитата</p>\n</blockquote>\n<p>Шесть</p>\n<hr/>\n" +
            "<table><tr><td>а</td>\n<td>б</td>\n</tr>\n<tr><td>в</td>\n</tr>\n</table>\n<ul><li>п1</li>\n<li>п2</li>\n</ul>\n", r.html.substringAfter("<body>\n").substringBefore("</body>"))
    }

    /** Абзацы только через br: длинные строки это абзацы, короткие - стихи. */
    @Test fun paragraphsByBr() {
        fun read(line: String) = paras(MobiMake.read(MobiMake.mobi(MobiMake.Part(page((1..50).joinToString("<br>") { "$line $it." }).toByteArray()))).html).size
        assertEquals(50, read("Длинный абзац, в котором хватает слов, чтобы не спутать его со строкой стихотворения или с жёстким переносом старого текста")); assertEquals(1, read("Буря мглою небо кроет"))
    }

    /** Разметка, на которой поиск пары для каждого тега шел бы до конца файла. */
    @Test(timeout = 20_000) fun noQuadraticScan() {
        val r = MobiMake.read(MobiMake.mobi(MobiMake.Part(page("<p>Начало</p>" + "<style>".repeat(150_000) + "<body>" + "<svg><head><!-- <a href=\"".repeat(50_000) + "</style><p>Конец</p>").toByteArray(), packed = false)))
        assertTrue("Начало" in r.html)
    }

    /** Тысячи тегов, у каждого из которых пары нет или она далеко: проход остается одним. */
    @Test(timeout = 20_000) fun noRepeatedScan() {
        fun html(s: String, more: (MobiMake.Part) -> MobiMake.Part = { it }) = MobiMake.read(MobiMake.mobi(more(MobiMake.Part(page("<p>Начало</p>$s<p>Конец</p>").toByteArray(), packed = false)))).html
        html((0 until 100_000).joinToString("") { "<x$it type=\"pagebreak\">" })
        html("<svg><title>" + "а</title>".repeat(300_000) + "</svg>")
        html("<a filepos=5>" + (100..200_000).joinToString("") { "<a filepos=$it></a>" })
        assertTrue("Конец" in html("<p>5 " + "< ".repeat(500_000)))
        val r = MobiMake.read(MobiMake.mobi(kf8Text("<img src=\"kindle:flow:0001?mime=image/svg+xml\"/>".repeat(100_000), "x".repeat(65_000)))); assertTrue("Конец" in r.html)
    }
    private fun kf8Text(body: String, flow: String): MobiMake.Part { val a = page("<p>Начало</p>$body<p>Конец</p>").toByteArray(); return MobiMake.Part(a + flow.toByteArray(), version = 8, packed = false, flows = listOf(0, a.size)) }

    /** Предел размера считает всю разметку и места ссылок, а не только текст. */
    @Test(timeout = 20_000) fun htmlLimitCountsMarkup() {
        val steps = mapOf<String, (HtmlOut, Int) -> Unit>("td" to { o, _ -> o.open("table"); o.open("tr"); o.open("td"); o.close("table") }, "li" to { o, _ -> o.open("li") }, "hr" to { o, _ -> o.hr() }, "id" to { o, i -> o.mark("m$i") },
            "p" to { o, i -> o.mark("m$i"); o.para("p") }, "alt" to { o, _ -> o.img("k", "а".repeat(5000)) }, "quot" to { o, _ -> o.img("k", "\"".repeat(90_000)) }, "lt" to { o, _ -> o.text("<".repeat(99_000)) }, "a" to { o, _ -> o.inline("a", " href=\"" + "x".repeat(5000) + "\""); o.text("т"); o.endInline("a") }, "text" to { o, _ -> o.text("слово ".repeat(100_000)) })
        for ((name, step) in steps) {
            val o = HtmlOut(0, limit = 100_000); var hit = false
            try { for (i in 0 until 200_000) step(o, i) } catch (e: HtmlLimit) { hit = true }
            assertTrue(name, hit); val h = o.finish(); assertTrue("$name ${h.length}", h.length < 150_000)
        }
    }

    /** Картинки оборвались вместе с файлом: описания читаются, книга помечена. */
    @Test fun missingPictures() {
        val whole = MobiMake.mobi(MobiMake.Part(page("<p>Текст.</p><img recindex=\"00001\" alt=\"Раз\"/><img hirecindex=\"00002\" lowrecindex=\"00001\" alt=\"Два\"/><img recindex=\"00009\" alt=\"Девять\"/>").toByteArray(), images = listOf(MobiMake.jpg, MobiMake.png), cover = 1))
        val r = MobiMake.read(whole); assertTrue(r.html, Regex("src=\"rec\\d+\" alt=\"Раз\"/><img src=\"rec\\d+\" alt=\"Два\"/><img src=\"\" alt=\"Девять\"/>").containsMatchIn(r.html)); assertTrue(r.damaged)
        val cut = MobiMake.read(whole.copyOf(whole.size - MobiMake.png.size)); assertTrue(cut.html, "<img src=\"\" alt=\"Два\"/>" in cut.html); assertTrue(cut.damaged); assertEquals(null, cut.coverKey)
    }

    /** Название книги в имени файла PalmDB похоже на подпись чужого формата. */
    @Test fun nameIsNotSignature() {
        for (name in listOf("CONTACT", "TPZ", "ITOLITLS")) assertTrue(name, "Абзац 7" in PdbBook(PdbMake.file(PdbMake.pdb("BOOKMOBI", MobiMake.part(MobiMake.Part(page(words).toByteArray())), name.toByteArray()))).use { it.convert() }.html)
    }

    /** Страница оглавления, которую дописал calibre: главы уже есть в NCX, вслух она не нужна. С пояснениями или без NCX остается. */
    @Test fun calibreContentsPage() {
        fun book(extra: String, ncx: Boolean, tail: String = "<mbp:pagebreak/><a ></a>"): Pair<HtmlBook, String> {
            val f = "<html><head><guide><reference type=\"toc\" title=\"T\" filepos=%010d /></guide></head><body><h1>Глава первая</h1><p>Раз, <a filepos=%010d>к оглавлению</a>.</p><mbp:pagebreak/><h1>Глава вторая</h1><p>Два.</p><mbp:pagebreak/>" +
                "<p><b>Table of Contents</b></p>$extra<p><a filepos=%010d>Глава первая</a></p><p><a filepos=%010d>Глава вторая</a></p>$tail</body></html>"
            fun at(x: String) = f.format(0, 0, 0, 0).let { s -> s.substring(0, s.indexOf(x)).toByteArray().size }
            val page = at("<p><b>Table"); val points = listOf(MobiMake.Point("Глава первая", 0, at("<h1>Глава п")), MobiMake.Point("Глава вторая", 0, at("<h1>Глава в")), MobiMake.Point("Table of Contents", 0, page))
            return MobiMake.read(MobiMake.mobi(MobiMake.Part(f.format(page, page, at("<h1>Глава п"), at("<h1>Глава в")).toByteArray(), ncx = if (ncx) MobiMake.ncx(points, false) else null))) to "m$page"
        }
        for (tail in listOf("<mbp:pagebreak/><a ></a>", "<mbp:pagebreak/><p>Послесловие.</p>", "")) {
            val (r, id) = book("", true, tail); assertFalse(r.html, "Table of" in r.html); assertFalse(r.toc, "Table of" in r.toc); assertEquals(1, Regex("Глава первая").findAll(r.html).count())
            assertTrue(r.html, "href=\"#$id\"" in r.html && "id=\"$id\"" in r.html); assertTrue(tail.length < 30 || "Послесловие." in r.html)
        }
        assertTrue("Table of" in book("", false).first.html); assertTrue("Table of" in book("<p>Здесь автор рассказывает, как читать эту книгу и чем главы отличаются друг от друга.</p>", true).first.html)
    }

    /** Оглавление в начале книги без разрыва страницы, у последней ссылки потерян закрывающий тег: вся книга это не "текст ссылки". */
    @Test fun openLinkInContentsPage() {
        val f = "<html><head><guide><reference type=\"toc\" title=\"T\" filepos=%010d /></guide></head><body><p>Содержание</p><p><a filepos=%010d>Глава первая</a></p><p><a filepos=0000000300>Середина</a></p><p><a filepos=%010d>Глава вторая</p>" +
            "<h1>Глава первая</h1>$words<h1>Глава вторая</h1><p>Конец.</p></body></html>"
        fun at(x: String) = f.format(0, 0, 0).let { s -> s.substring(0, s.indexOf(x)).toByteArray().size }
        val ncx = MobiMake.ncx(listOf(MobiMake.Point("Глава первая", 0, at("<h1>Глава п")), MobiMake.Point("Глава вторая", 0, at("<h1>Глава в"))), false)
        val r = MobiMake.read(MobiMake.mobi(MobiMake.Part(f.format(at("<p>Содержание"), at("<h1>Глава п"), at("<h1>Глава в")).toByteArray(), ncx = ncx)))
        assertTrue("Абзац 400, съешь" in r.html && "Конец." in r.html)
    }

    /** После ссылок оглавления без разрыва страницы идет текст книги: пропускаются только сами ссылки. */
    @Test fun textAfterContentsPage() {
        val long = "Глава с очень длинным названием, которое занимает больше ста букв и перевешивает короткий конец книги, номер"
        fun read(tail: String): HtmlBook {
            val f = "<html><head><guide><reference type=\"toc\" title=\"T\" filepos=%010d /></guide></head><body><h1>Первая</h1><p>Раз.</p><h1>Вторая</h1><p>Два.</p><mbp:pagebreak/><p>Содержание</p><p><a filepos=%010d>$long 1</a></p><p><a filepos=%010d>$long 2</a></p>$tail</body></html>"
            fun at(x: String) = f.format(0, 0, 0).let { s -> s.substring(0, s.indexOf(x)).toByteArray().size }
            return MobiMake.read(MobiMake.mobi(MobiMake.Part(f.format(at("<p>Содер"), at("<h1>Перв"), at("<h1>Втор")).toByteArray(), ncx = MobiMake.ncx(listOf(MobiMake.Point("Первая", 0, at("<h1>Перв")), MobiMake.Point("Вторая", 0, at("<h1>Втор"))), false))))
        }
        for ((tail, want) in listOf("<p>Эпилог. Конец.</p>" to "Эпилог. Конец.", "<h1>1</h1><p>Текст.</p>" to "1", "<p><img recindex=\"9\" alt=\"Карта\"/></p>" to "alt=\"Карта\"", "<p>* * *</p><p>Да.</p>" to "* * *", "Эпилог <a filepos=0000000200>1</a>" to "Эпилог"))
            read(tail).html.let { assertTrue(it, want in it); assertFalse(it, "номер" in it); assertFalse(it, "Содержание" in it) }
    }

    /** Кусков в указателе меньше, чем обещает заготовка: порядок остатка неизвестен, книга помечена. */
    @Test fun missingFragments() {
        val skel = "<html><body></body></html>"; val frag = listOf("<p>Раз</p>".toByteArray())
        for (n in 1..2) MobiMake.read(MobiMake.mobi(small(skel, skel.indexOf("</body>"), frag, promised = n))).let { assertEquals(listOf("Раз"), paras(it.html)); assertEquals("$n", n > 1, it.damaged) }
    }

    private fun clean(s: String, tocPage: String, vararg files: String): HtmlCleaner.Result {
        val b = s.toByteArray(); fun at(x: String) = s.substring(0, s.indexOf(x)).toByteArray().size
        return HtmlCleaner(b, b.size, { x, y -> String(b, x, y - x) }, { t -> t["href"]?.takeIf { it.startsWith("@") }?.let { at("<p>" + it.substring(1)) } ?: -1 }, { "" }, emptyList(), at(tocPage), files.map(::at)).run()
    }
    /** В KF8 страница оглавления кончается вместе со своим файлом: ссылки на сноски дальше это не главы. */
    @Test fun contentsPageEndsWithFile() {
        val r = clean("<body><p>Содержание</p><p><a href=\"@Раз\">Глава раз</a></p><p><a href=\"@Два\">Глава два</a></p></body><body><p>Раз</p><p>Два <a href=\"@Прим\">12</a></p><p>Прим</p></body>", "<p>Содержание", "<body><p>Содержание", "<body><p>Раз")
        assertEquals(listOf("Глава раз", "Глава два"), Regex("\">([^<]+)</a>").findAll(r.toc).map { it.groupValues[1] }.toList())
    }

    /** Кусок вставляется в середину тега (так бывает у kindlegen): место сдвигается к концу тега. */
    private fun small(skel: String, at: Int, frags: List<ByteArray>, repeat: Int = 1, version: Int = 8, promised: Int = frags.size): MobiMake.Part {
        val s = skel.toByteArray(); val one = frags.fold(s) { a, b -> a + b }; var p = at
        return MobiMake.Part(one, version = version, skel = MobiMake.index(listOf(Triple(1, 1, 1), Triple(6, 2, 4)), List(repeat) { MobiMake.Entry("SKEL%010d".format(it), 5, promised, 0, s.size) }),
            frag = MobiMake.index(listOf(Triple(3, 1, 2), Triple(4, 1, 4), Triple(6, 2, 8)), List(repeat) { frags }.flatten().mapIndexed { i, b -> MobiMake.Entry("%010d".format(p), 14, 0, i, 0, b.size).also { if (repeat == 1) p += b.size } }))
    }
    @Test fun fragmentInsideTag() {
        val skel = "<html><body><div class=\"abc\"></div></body></html>"
        for (shift in 0..5) assertEquals("$shift", listOf("Раз", "Два"), paras(MobiMake.read(MobiMake.mobi(small(skel, skel.indexOf("></div>") - shift + 1, listOf("<p>Раз</p><p>Два</p>".toByteArray())))).html))
    }

    /** Тысячи заготовок с одного места, каждая с куском во всю книгу; тысячи потоков друг на друге. */
    @Test(timeout = 20_000) fun overlappingKf8() {
        val r = MobiMake.read(MobiMake.mobi(small("", 0, listOf(("<p>Начало</p>" + "а".repeat(3_000_000)).toByteArray()), 90_000).let { MobiMake.Part(it.text, version = 8, packed = false, skel = it.skel, frag = it.frag) })); assertTrue("Начало" in r.html); assertTrue(r.damaged)
        val n = 100_000; val imgs = (1 until n).joinToString("") { "<img src=\"kindle:flow:${it.toString(32)}?mime=image/svg+xml\"/>" }; val a = page("<p>Начало</p>$imgs").toByteArray(); val fdst = java.io.ByteArrayOutputStream()
        fdst.write("FDST".toByteArray() + u32(12) + u32(n) + u32(0) + u32(a.size)); val pair = u32(a.size) + u32(a.size + 65_536); repeat(n - 1) { fdst.write(pair) }
        assertTrue("Начало" in MobiMake.read(MobiMake.mobi(MobiMake.Part(a + ByteArray(70_000) { 'x'.code.toByte() }, version = 8, packed = false, fdst = fdst.toByteArray()))).html)
    }

    /** Тысячи пунктов на одну длинную строку и длинные атрибуты: в памяти и в html они короткие. */
    @Test fun longTitlesAndAttributes() {
        val one = "Ж".repeat(900); val text = page("<p>x</p>".repeat(6000)).toByteArray(); val from = String(text).indexOf("<p>x")
        val ncx = MobiMake.index(listOf(Triple(1, 1, 1), Triple(3, 1, 2), Triple(4, 1, 4)), (0 until 6000).map { MobiMake.Entry("%04d".format(it), 7, from + it * 8, 0, 0) }, listOf(one))
        val r = MobiMake.read(MobiMake.mobi(MobiMake.Part(text, ncx = ncx))); assertTrue("${r.toc.length}", r.toc.length in 1_000_000..3_000_000); assertEquals(300, Regex("\">([^<]+)</a>").find(r.toc)!!.groupValues[1].length)
        val long = "y".repeat(100_000); val h = MobiMake.read(MobiMake.mobi(MobiMake.Part(page("<aside epub:type=\"$long\"><p>Раз</p></aside><p><a href=\"#$long\">Два</a> <img alt=\"$long\"/></p>").toByteArray(), version = 8, packed = false))).html
        assertTrue("${h.length}", h.length < 30_000); assertTrue("Раз" in h && "Два" in h)
    }

    /** Код 1252, а внутри что угодно: русский не должен стать "Ïðè", западные языки кириллицей. */
    @Test fun codePage1252() {
        fun read(s: String, cs: String) = MobiMake.read(PdbMake.pdb("BOOKMOBI", MobiMake.part(MobiMake.Part(page(s).toByteArray(charset(cs)), cp = 1252)))).html
        val font = "<p height=\"0pt\" width=\"1em\" align=\"justify\"><font size=\"3\" face=\"Times New Roman\">%s</font></p>"
        val ru = listOf(listOf("- Нет.", "- Да, я не о том.", "- Он и ты?").joinToString("") { font.format(it) }, (1..60).joinToString("") { "<p>The word house means дом, and a cat is кошка in Russian, lesson $it.</p>" })
        for (s in ru) assertTrue(paras(read(s, "windows-1251")).joinToString(), if ("дом" in s) "дом, and a cat is кошка" in read(s, "windows-1251") else "- Да, я не о том." in read(s, "windows-1251"))
        for (s in listOf("Le garçon créé à Noël a été gêné, où ça ?", "Größe, Äpfel, Übermut, süß und schön.", "A nação, as ações e as orações não são razões; põe, mãe, pães.", "Það er bæði síðan og víða æði.", "Hän lähti pöydästä yöllä.", "A naïve café."))
            assertEquals(s, paras(read("<p>$s</p>", "windows-1252"))[0])
        for (s in listOf("ação ação ação", "é à")) assertEquals(listOf(s), paras(MobiMake.read(MobiMake.mobi(MobiMake.Part("<p>$s</p>".toByteArray(charset("windows-1252")), cp = 1252))).html))   // без обертки таких букв почти столько же, сколько латинских
    }

    /** Поля заголовка обещают меньше записей, чем есть текста, или хвост длиннее записи: книга помечена. */
    @Test fun lostRecordsAreReported() {
        val b = MobiMake.mobi(MobiMake.Part(page(words).toByteArray(), packed = false)); val h = 78 + 8 * (((b[76].toInt() and 255) shl 8) or (b[77].toInt() and 255)) + 2; assertFalse(MobiMake.read(b).damaged)
        assertTrue(MobiMake.read(b.copyOf().also { u32(3).copyInto(it, h + 80) }).damaged); assertTrue(MobiMake.read(b.copyOf().also { u16(200).copyInto(it, h + 8) }).damaged)
        val t = MobiMake.mobi(MobiMake.Part(page(words).toByteArray(), packed = false, tbs = true)); val at = String(t, Charsets.ISO_8859_1).indexOf("\u0009\u0009\u0009\u0084"); assertFalse(MobiMake.read(t).damaged)
        assertTrue(MobiMake.read(t.copyOf().also { byteArrayOf(-1, 127, 127, 127).copyInto(it, at) }).damaged)
        assertTrue(PdbBook(PdbMake.file(PdbMake.palmDoc(words.toByteArray(), false).also { val z = 78 + 8 * (((it[76].toInt() and 255) shl 8) or (it[77].toInt() and 255)) + 2; u16(200).copyInto(it, z + 8) })).use { it.convert() }.damaged)
    }

    /** Обе половины комбинированного файла испорчены: берется та, где уцелело больше. */
    @Test fun hybridKeepsLonger() {
        val old = MobiMake.Part(page("<p>Старый.</p>").toByteArray(), images = listOf(MobiMake.jpg, MobiMake.png), boundary = 0); val n = MobiMake.part(old).size + 1
        val b = MobiMake.mobi(MobiMake.Part(old.text, images = old.images, boundary = n), kf8(emptyList(), 1)); fun rec(i: Int) = ((b[78 + i * 8 + 1].toInt() and 255) shl 16) or ((b[79 + i * 8 + 1].toInt() and 255) shl 8) or (b[80 + i * 8 + 1].toInt() and 255)
        u16(300).copyInto(b, rec(0) + 8); u16(300).copyInto(b, rec(n) + 8)
        val r = MobiMake.read(b); assertTrue(r.html, "Глава первая" in r.html); assertTrue(r.damaged)
    }

    /** Без оглавления и заголовков страниц бывает тысячи (словарь): соседние складываются, места ссылок и порядок целы. */
    @Test fun manyPagesBecomeFewChapters() {
        val f = page("<p>Смотри <a filepos=%010d>слово</a>.</p><mbp:pagebreak/>" + (1..5000).joinToString("<mbp:pagebreak/>") { "<p>Слово $it</p><p>Толкование $it.</p>" }); val at = f.format(0).let { s -> s.substring(0, s.indexOf("<p>Слово 4321<")).toByteArray().size }
        val r = MobiMake.read(MobiMake.mobi(MobiMake.Part(f.format(at).toByteArray(), packed = false))); val n = Regex("<li>").findAll(r.toc).count(); assertTrue("$n", n in 100..300)
        assertTrue("id=\"m$at\">Слово 4321</" in r.html); assertEquals((1..5000).map { "Слово $it" }, paras(r.html).filter { it.startsWith("Слово") })
    }

    /** Пустая скобка в DOCTYPE, "]" есть только в тексте. */
    @Test fun doctypeWithBrackets() {
        for (d in listOf("<!DOCTYPE html PUBLIC \"-//W3C\" \"x.dtd\"[]>", "<!DOCTYPE html [<!ENTITY a \"ТАЙНА\">]>")) { val r = MobiMake.read(MobiMake.mobi(MobiMake.Part((d + page("<p>Начало {а}</p><p>Конец [1].</p>")).toByteArray()))).html; assertTrue(r, "<p>Начало {а}</p>\n<p>Конец [1].</p>" in r); assertFalse("ТАЙНА" in r) }
    }

    /** Записи указателя, которые накладываются друг на друга, и куча правил: чтение остается в пределах размера файла. */
    @Test(timeout = 20_000) fun indexIsBounded() {
        val rules = (1..1000).fold(ByteArray(0)) { a, _ -> a + byteArrayOf(9, 100, 1, 0) }; val tagx = "TAGX".toByteArray() + u32(12 + rules.size + 4) + u32(1) + rules + byteArrayOf(0, 0, 0, 1)
        fun rec(next: Int, n: Int, parts: Int) = ("INDX".toByteArray() + ByteArray(188)).also { u32(next).copyInto(it, 20); u32(n).copyInto(it, 24); u32(192).copyInto(it, 4); u32(parts).copyInto(it, 24) }
        val body = ("INDX".toByteArray() + ByteArray(60_000) { 1 }).also { u32(60_004).copyInto(it, 20); u32(30_000).copyInto(it, 24) } + "IDXT".toByteArray() + ByteArray(60_000) { i -> u16(if (i / 2 % 2 == 0) 200 else 50_000)[i % 2] }
        val b = PdbMake.pdb("BOOKMOBI", listOf(ByteArray(16), rec(0, 0, 20) + tagx) + List(20) { body })
        Pdb(PdbMake.file(b)).use { assertTrue(Indx(it, 1).entries.size < 1000) }
    }

    /** Сумма записей словаря известна до чтения. */
    @Test fun huffDictionaryBudget() {
        fun load(sizes: List<Int>) = Pdb(PdbMake.file(PdbMake.pdb("BOOKMOBI", sizes.map { ByteArray(it) }))).use { p -> try { Huff.load(p, 0, sizes.size); "" } catch (e: BookError) { e.detail } }
        val mb = 1 shl 20
        assertEquals("HUFF", load(listOf(mb, mb, mb, HUFF_MAX - 3 * mb)))       // помещается, дальше отказ уже по содержимому
        assertEquals("HUFF размер", load(listOf(mb, mb, mb, HUFF_MAX - 3 * mb + 1)))
    }

    /** Место чужого указателя за концом текста, перевернутые потоки FDST: книга читается. */
    @Test fun brokenFlows() {
        val whole = MobiMake.mobi(kf8()); val at = String(whole, Charsets.ISO_8859_1).indexOf("FDST")
        for (v in listOf(0, -1, 1, Int.MAX_VALUE)) for (k in 0 until 6) assertTrue("$v $k", "Глава первая" in MobiMake.read(whole.copyOf().also { u32(v).copyInto(it, at + 12 + k * 4) }).html)
    }

    /** Незакрытая сноска не уводит в себя остаток книги. */
    @Test fun openFootnoteEnds() {
        val h = MobiMake.read(MobiMake.mobi(MobiMake.Part(page("<aside epub:type=\"footnote\" id=\"a\"><p>Первая</p><aside epub:type=\"footnote\" id=\"b\"><p>Вторая</p><h1>Глава</h1><p>Текст.</p>").toByteArray(), version = 8))).html
        assertTrue(h, "<p>Первая</p>\n</aside>" in h); assertTrue(h, "<p>Вторая</p>\n</aside>\n<h1>Глава" in h)
        val whole = MobiMake.read(MobiMake.mobi(MobiMake.Part(page("<aside epub:type=\"footnote\"><h2>Примечание</h2><p>Текст.</p></aside><p>Дальше.</p>").toByteArray(), version = 8))).html
        assertTrue(whole, "<h2>Примечание</h2>\n<p>Текст.</p>\n</aside>\n<p>Дальше.</p>" in whole)   // целая сноска со своим заголовком
    }

    @Test fun printReplicaIsPdf() = assertEquals(BookError.Reason.UNSUPPORTED, MobiMake.reasonOf(MobiMake.mobi(MobiMake.Part("%MOP\u0000\u0000%PDF-1.4 <p>x</p>".toByteArray(), version = 8))))

    /** Файлы tika-*: тестовые книги Apache Tika (Apache License 2.0), tika-parser-miscoffice-module/src/test/resources/test-documents. */
    @Test fun samples() {
        val a = MobiMake.read(MobiMake.res("tika-testMOBI.mobi")); val h = MobiMake.read(MobiMake.res("tika-testMOBI_huffcdic.mobi"))
        assertTrue("<h1>Chapter One</h1>\n<p>The café opened at dawn." in a.html); assertEquals("The Test Book", a.title); assertEquals("Ada Example, Bob Example", a.author); assertEquals("en", a.lang)
        assertFalse(h.damaged); assertTrue(h.html.length > 11_000); assertTrue(paras(h.html).isNotEmpty()); assertFalse('\uFFFD' in h.html)
        assertEquals(BookError.Reason.DRM, MobiMake.reasonOf(MobiMake.res("tika-testMOBI_encrypted.mobi")))
        assertEquals(BookError.Reason.DAMAGED, MobiMake.reasonOf(MobiMake.res("tika-testMOBI_huffcdic_broken.mobi")))
        assertEquals(BookError.Reason.UNSUPPORTED, MobiMake.reasonOf(MobiMake.res("tika-testMOBI_unknown_compression.mobi")))
        assertEquals(BookError.Reason.DRM, MobiMake.reasonOf(MobiMake.mobi(MobiMake.Part(page(words).toByteArray(), encryption = 1))))
    }

    /** Фразы словаря ссылаются друг на друга по кругу и растут вдвое на каждом шаге. */
    @Test(timeout = 20_000) fun huffRecursion() {
        fun huff(phrases: List<ByteArray>, memo: Int = Huff.MEMO): Boolean {
            val h = "HUFF".toByteArray() + u32(24) + u32(24) + u32(24 + 1024) + ByteArray(8) + ByteArray(1024).also { a -> for (i in 0..255) u32((255 shl 8) or 0x80 or 8).copyInto(a, i * 4) } + ByteArray(256)
            var at = phrases.size * 2; val off = phrases.fold(ByteArray(0)) { a, p -> (a + u16(at)).also { at += p.size + 2 } }
            val c = "CDIC".toByteArray() + u32(16) + u32(phrases.size) + u32(8) + off + phrases.fold(ByteArray(0)) { a, p -> a + u16(p.size) + p }
            val out = Bytes(); return Huff(listOf(h, c), memo).unpack(byteArrayOf(-1), out).also { assertTrue(out.n < 1 shl 20) }
        }
        fun code(i: Int) = (255 - i).toByte()
        fun slow(phrases: List<ByteArray>) = huff(phrases, 0)   // без памяти разобранных фраз пустые фразы ветвятся 4 в степени 60
        assertFalse(huff(listOf(byteArrayOf(code(1)), byteArrayOf(code(0)))))
        assertFalse(huff((0 until 60).map { byteArrayOf(code(it + 1), code(it + 1)) } + listOf(byteArrayOf(code(0)))))
        for (f in listOf({ p: List<ByteArray> -> huff(p) }, ::slow)) assertFalse(f((0 until 60).map { byteArrayOf(code(it + 1), code(it + 1), code(it + 1), code(it + 1)) } + listOf(ByteArray(0))))
        assertFalse(slow((0 until 20).map { byteArrayOf(code(it + 1), code(it + 1), code(it + 1), code(it + 1)) } + listOf(ByteArray(0))))
    }

    /** Скелет файла и куски, которые вставляются внутрь него: файл первый с обложкой, второй с двумя кусками, третий с примечаниями. */
    private fun kf8(images: List<ByteArray> = listOf(MobiMake.jpg, MobiMake.png), first: Int? = null, table: Boolean = true): MobiMake.Part {
        val css = ".x{color:red}"; val svg = "<svg viewBox=\"0 0 1 1\"><title>Обложка книги</title><image xlink:href=\"kindle:embed:0002?mime=image/png\"/></svg>"
        val head = "<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>HIDDEN</title><link href=\"kindle:flow:0001?mime=text/css\"/></head><body aid=\"0\">"; val tail = "</body></html>"
        val files = listOf(
            listOf("<div><img src=\"kindle:flow:0002?mime=image/svg+xml\" alt=\"Обложка\"/></div>"),
            listOf("<h1>Глава первая</h1><p>Начало<a epub:type=\"noteref\" href=\"kindle:pos:fid:0003:off:0000000000\">1</a> фразы и ", "<img alt=\"Карта\" src=\"kindle:embed:0001?mime=image/jpeg\"/> конец фразы.</p><p class=\"t\">Глава вторая</p><p>Текст.</p>"),
            listOf("<aside epub:type=\"footnote\" id=\"n\"><p>Примечание.</p></aside>"))
        val raw = java.io.ByteArrayOutputStream(); val skel = ArrayList<MobiMake.Entry>(); val frag = ArrayList<MobiMake.Entry>()
        for ((i, f) in files.withIndex()) {
            val at = raw.size(); raw.write((head + tail).toByteArray()); skel += MobiMake.Entry("SKEL%010d".format(i), 5, f.size, at, (head + tail).length)
            var ins = at + head.length; var pos = 0
            for (x in f) { val b = x.toByteArray(); frag += MobiMake.Entry("%010d".format(ins), 15, 0, i, frag.size, pos, b.size); raw.write(b); ins += b.size; pos += b.size }
        }
        val a = raw.size(); raw.write(css.toByteArray()); val b = raw.size(); raw.write(svg.toByteArray())
        val second = files[1][1].substringBefore("<p class").toByteArray().size
        return MobiMake.Part(raw.toByteArray(), version = 8, images = images, cover = 1, flows = if (table) listOf(0, a, b) else null, firstImage = first,
            skel = MobiMake.index(listOf(Triple(1, 1, 1), Triple(6, 2, 4)), skel), frag = MobiMake.index(listOf(Triple(2, 1, 1), Triple(3, 1, 2), Triple(4, 1, 4), Triple(6, 2, 8)), frag, listOf("P-//*[@aid='0']")),
            ncx = MobiMake.ncx(listOf(MobiMake.Point("Глава первая", 0, 1, 0), MobiMake.Point("Глава вторая", 0, 2, second)), true))
    }

    @Test fun kf8Assembly() {
        val f = PdbMake.file(MobiMake.mobi(kf8()), "azw3")
        PdbBook(f).use { b ->
            val r = b.convert(); val body = r.html.substringAfter("<body>\n").substringBefore("</body>").replace(Regex("m\\d+"), "m")
            val (cover, map) = Regex("src=\"([^\"]+)\"").findAll(r.html).map { it.groupValues[1] }.toList()
            assertEquals("<p><img src=\"$cover\" alt=\"Обложка\"/></p>\n<h1 id=\"m\">Глава первая</h1>\n<p>Начало<a epub:type=\"noteref\" href=\"#m\">1</a> фразы и <img src=\"$map\" alt=\"Карта\"/> конец фразы.</p>\n" +
                "<h1 id=\"m\">Глава вторая</h1>\n<p>Текст.</p>\n<aside id=\"m\" epub:type=\"footnote\"><p>Примечание.</p>\n</aside>\n", body)
            assertArrayEquals(MobiMake.jpg, b.image(map)); assertArrayEquals(MobiMake.png, b.image(cover)); assertEquals(cover, r.coverKey)
            assertEquals(Regex("href=\"#(m\\d+)").find(r.html)!!.groupValues[1], Regex("aside [^>]*id=\"(m\\d+)").find(r.html)!!.groupValues[1])
            assertEquals(listOf("Глава первая", "Глава вторая"), Regex("\">([^<]+)</a>").findAll(r.toc).map { it.groupValues[1] }.toList())
            // Kindlegen пишет FDST не всегда: конец текста виден по кускам, хотя последний </html> стоит раньше.
            val bare = MobiMake.read(MobiMake.mobi(kf8(table = false))).html; assertTrue(bare, "Примечание." in bare); assertFalse("color" in bare)
            for (x in listOf("HIDDEN", "color", "Обложка книги")) assertFalse(x, x in r.html); assertFalse(r.damaged)
        }
    }

    /** Комбинированный файл: часть KF8, картинки у обеих частей общие и лежат в первой. Испорчена вторая - читается первая. */
    @Test fun hybridPrefersKf8() {
        val old = MobiMake.Part(page("<h1>Старая</h1><p>Старый текст.</p>").toByteArray(), images = listOf(MobiMake.jpg, MobiMake.png), boundary = 0)
        val n = MobiMake.part(old).size + 1   // запись после BOUNDARY
        val whole = MobiMake.mobi(MobiMake.Part(old.text, images = old.images, boundary = n), kf8(emptyList(), 1))
        val f = PdbMake.file(whole)
        PdbBook(f).use { b -> val r = b.convert(); assertTrue("Глава первая" in r.html); assertFalse("Старая" in r.html); assertArrayEquals(MobiMake.png, b.image(r.coverKey!!)) }
        val at = String(whole, Charsets.ISO_8859_1).indexOf("BOUNDARY") + 8
        val r = MobiMake.read(whole.copyOf().also { it[at] = 0; it[at + 1] = 77 })   // неизвестное сжатие второй части
        assertTrue("Старый текст." in r.html); assertTrue(MobiMake.read(whole.copyOf(at)).html.contains("Старый текст."))
        val t = MobiMake.read(MobiMake.res("tika-testMOBI_hybrid.mobi")); assertTrue(t.html, "<h1>Erstes Kapitel</h1>\n<p>Die neue Hälfte." in t.html); assertFalse("calibre" in t.html); assertEquals("de", t.lang)
    }

    @Test fun kf8Sample() = PdbBook(PdbMake.file(MobiMake.res("tika-testMOBI_kf8.azw3"))).use { b ->
        val r = b.convert(); assertTrue(r.html, "<h1>Erstes Kapitel</h1>\n<p>Zwölf Bögen, grüne Türen." in r.html); assertFalse("margin" in r.html)
        val key = Regex("src=\"([^\"]+)").find(r.html)!!.groupValues[1]; assertTrue(MobiPart.isPicture(b.image(key)!!)); assertEquals(key, r.coverKey)
    }

    @Test(timeout = 120_000) fun damageKf8() {
        MobiMake.damage(MobiMake.mobi(kf8()), 300, 3); MobiMake.damage(MobiMake.res("tika-testMOBI_hybrid.mobi"), 150, 4); MobiMake.damage(MobiMake.res("tika-testMOBI_kf8.azw3"), 150, 5)
    }

    @Test(timeout = 120_000) fun damage() {
        MobiMake.damage(MobiMake.mobi(MobiMake.Part(page(words).toByteArray(), images = listOf(MobiMake.jpg), cover = 0, multibyte = true, ncx = MobiMake.ncx((0..30).map { MobiMake.Point("Гл $it", 0, 200 + it * 90) }, false))), 150, 1)
        MobiMake.damage(MobiMake.res("tika-testMOBI_huffcdic.mobi"), 150, 2)
    }
}
