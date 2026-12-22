package ru.kost.ruvoice.book

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

class Fb3Test {
    private val rel = "http://www.fictionbook.org/FictionBook3/relationships"
    private fun rels(vararg r: Triple<String, String, String>) = r.joinToString("", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">", "</Relationships>") { (id, type, to) -> "<Relationship Id=\"$id\" Type=\"$type\" Target=\"$to\"/>" }
    private val desc = "<?xml version=\"1.0\"?><fb3-description><title><main>Книга &amp; <!-- нет -->проба</main><sub>учебник</sub></title><sequence><title><main>Серия</main></title></sequence>" +
        "<fb3-relations><subject link=\"translator\"><title><main>Чужой</main></title></subject><subject link=\"author\"><title><main>Иван Петров</main></title><first-name>Иван</first-name></subject><subject link=\"author\"><first-name>Анна</first-name><last-name>Ли</last-name></subject></fb3-relations>" +
        "<lang>ru</lang><annotation><p>нет</p></annotation></fb3-description>"

    /** [pad] - сколько мегабайт пробелов дописать к части: в памяти теста их нет. */
    private fun zip(files: Map<String, ByteArray>, pad: Map<String, Int> = emptyMap()): File {
        val o = ByteArrayOutputStream(); val mb = ByteArray(1 shl 20) { 32 }
        ZipOutputStream(o).use { z -> for ((n, b) in files) { z.putNextEntry(ZipEntry(n)); z.write(b); repeat(pad[n] ?: 0) { z.write(mb) }; z.closeEntry() } }
        return PdbMake.file(o.toByteArray(), "fb3")
    }
    private fun files(body: String, images: Map<String, ByteArray> = emptyMap(), bodyRels: String = rels()) = linkedMapOf(
        "_rels/.rels" to rels(Triple("c", "http://schemas.openxmlformats.org/package/2006/relationships/metadata/thumbnail", "/fb3/img/cover.png"), Triple("b", "$rel/Book", "fb3/description.xml")).toByteArray(),
        "fb3/description.xml" to desc.toByteArray(), "fb3/_rels/description.xml.rels" to rels(Triple("rId0", "$rel/body", "body.xml")).toByteArray(),
        "fb3/body.xml" to "<?xml version=\"1.0\" encoding=\"UTF-8\"?><fb3-body xmlns=\"b\" xmlns:xlink=\"x\" id=\"i\">$body</fb3-body>".toByteArray(), "fb3/_rels/body.xml.rels" to bodyRels.toByteArray()) + images
    private fun read(f: File) = Fb3(f).use { it.convert() }
    private fun body(s: String) = read(zip(files(s))).html.substringAfter("<body>\n").substringBefore("</body>")

    @Test fun structure() {
        val r = read(zip(files("<title><p>Книга</p></title><section id=\"a\"><title><p>Часть<br/>1</p><p>Начало</p></title><epigraph><p>Эпиграф</p><subscription><p>Автор</p></subscription></epigraph>" +
            "<section id=\"b\"><title><p>Глава <strong>1</strong><note href=\"нет\">*</note></p></title><p>Текст <em>курсив</em>, <underline>черта</underline>, м<sup>2</sup>.</p><subtitle>Подзаголовок</subtitle><poem><title><p>Стих</p></title><stanza><p>Раз</p><p>Два</p></stanza></poem><br/></section></section>" +
            "<section id=\"c\"><p>Без названия.</p><ul><li>п1</li><ul><li>п1.1</li></ul><li>п2</li></ul><table><tr><th><p>а</p></th><td><p>б</p><p>в</p></td></tr></table><pre><p>код</p></pre><clipped/></section>")))
        assertEquals("<h1>Книга</h1>\n<h2 id=\"s1\">Часть<br/>1</h2>\n<h2>Начало</h2>\n<blockquote><p>Эпиграф</p>\n<p>Автор</p>\n</blockquote>\n<h3 id=\"s2\">Глава <strong>1</strong>*</h3>\n<p>Текст <em>курсив</em>, черта, м<sup>2</sup>.</p>\n" +
            "<h6>Подзаголовок</h6>\n<h6>Стих</h6>\n<p>Раз</p>\n<p>Два</p>\n<p>Без названия.</p>\n<ul><li>п1</li>\n<ul><li>п1.1</li>\n</ul>\n<li>п2</li>\n</ul>\n<table><tr><th>а</th>\n<td>б<br/>в</td>\n</tr>\n</table>\n<p>код</p>\n",
            r.html.substringAfter("<body>\n").substringBefore("</body>"))
        assertEquals("<nav epub:type=\"toc\"><ol><li><a href=\"#s1\">Часть 1 Начало</a><ol><li><a href=\"#s2\">Глава 1</a></li></ol></li></ol></nav>", r.toc)
        assertEquals(listOf("Книга & проба", "Иван Петров, Анна Ли", "ru"), listOf(r.title, r.author, r.lang)); assertFalse(r.damaged)
    }

    @Test fun notesAndLinks() {
        val h = body("<section id=\"a\"><title><p>Г</p></title><p>Слово<note href=\"n_1\" xlink:role=\"footnote\">[1]</note> и<note href=\"n2\" autotext=\"1\"/> еще<note href=\"нет\">9</note>, <a xlink:href=\"#p7\">сюда</a>, <a xlink:href=\"#никуда\">туда</a>, <a xlink:href=\"http://ya.ru\">сайт</a>.</p><p id=\"p7\">Цель.</p></section>" +
            "<notes show=\"0\"><title><p>Примечания</p></title><notebody id=\"n_1\"><title><p>1</p></title><p>Первое.</p><p>Дальше.</p></notebody><notebody id=\"n2\"><title><p>О втором</p></title><p>Второе.</p></notebody></notes>")
        assertTrue(h, "<p>Слово<a epub:type=\"noteref\" href=\"#n_1\">[1]</a> и<a epub:type=\"noteref\" href=\"#n2\">2</a> еще9, <a href=\"#p7\">сюда</a>, туда, сайт.</p>\n<p id=\"p7\">Цель.</p>\n" in h)
        assertTrue(h, h.endsWith("<aside id=\"n_1\" epub:type=\"footnote\"><p>Первое.</p>\n<p>Дальше.</p>\n</aside>\n<aside id=\"n2\" epub:type=\"footnote\"><p>О втором</p>\n<p>Второе.</p>\n</aside>\n"))
        // на комментарий никто не ссылается: он остается в тексте
        assertTrue("<h2 id=\"s1\">Комментарии</h2>\n<p>Важное.</p>" in body("<section><p>т</p></section><notes show=\"1\"><title><p>Комментарии</p></title><notebody id=\"c1\"><p>Важное.</p></notebody></notes>"))
    }

    /** Потерянный закрывающий тег в сносках и заголовках не уводит за собой остаток книги. */
    @Test fun brokenNotesDoNotSwallowBook() {
        val main = "<section><p>Т<note href=\"n1\">1</note><note href=\"n2\">2</note></p></section>"; val one = "<notebody id=\"n1\"><p>Первое.</p>"; val two = "<notebody id=\"n2\"><p>Второе.</p></notebody>"; val next = "<section><title><p>Дальше</p></title><p>Глава цела.</p></section>"
        for (s in listOf("<notes>$one$two</notes>$next", "<notes>$one</notes>$next", "<notes>$one$next", "<notes>$one</notebody>$next", "<notes><title><p>Примечания</p>$one</notebody>$two</notes>$next")) {
            val h = body(main + s); assertTrue(h, Regex("<aside id=\"n1\"[^>]*><p>Первое.</p>\n</aside>").containsMatchIn(h)); assertTrue(h, h.endsWith("Дальше</h2>\n<p>Глава цела.</p>\n")); assertFalse(h, "Примечания" in h)
            if (two in s) assertTrue(h, "<p>Второе.</p>\n</aside>" in h)
        }
        val h = body("<section><title><p>Глава</p>" + (1..40).joinToString("") { "<p>Абзац $it.</p>" } + "</section>$next"); assertTrue(h, "<p>Абзац 1.</p>" in h && "Дальше</h2>" in h)
        assertTrue("<h2>Строка 30</h2>" in body("<section><title>" + (1..40).joinToString("") { "<p>Строка $it</p>" } + "</title><p>Текст.</p></section>"))   // длинный, но целый заголовок
        val list = body("<section><title><p>Имя</p><ol><title><p>Список</p></title><li>раз</li></ol><p>Хвост</p></title><p>Текст.</p></section>"); assertTrue(list, "<li>раз</li>" in list && "<h2>Хвост</h2>\n<p>Текст.</p>" in list)
    }

    @Test(timeout = 20_000) fun noRepeatedScan() {
        val r = read(zip(files("<section><p>Начало</p></section><notes><notebody id=\"n\">" + "<title><p>я</p>".repeat(100_000) + "</title></notebody></notes>"))); assertTrue("Начало" in r.html)
        val d = files("<section><p>т</p></section>") + ("fb3/description.xml" to ("<fb3-description><title>" + "<main> </main></title><title>".repeat(60_000) + "<main>Имя</main></title></fb3-description>").toByteArray())
        assertEquals("Имя", read(zip(d)).title)
    }

    /** Заголовок раздела сносок с тысячами кусков текста, все сноски со ссылками. */
    @Test(timeout = 20_000) fun manyNotes() {
        val n = 50_000; val h = read(zip(files("<section><p>" + (1..n).joinToString("") { "<note href=\"n$it\">$it</note>" } + "</p></section><notes><title><p>" + "a<br/>".repeat(500_000) + "</p></title>" + (1..n).joinToString("") { "<notebody id=\"n$it\"><p>т</p></notebody>" } + "</notes>"))).html
        assertEquals(n, Regex("<aside ").findAll(h).count())
    }

    /** Угловые скобки и проценты в именах: тег не рвется, ключ обложки тот же, что у картинки в тексте. */
    @Test fun namesWithSigns() {
        val h = body("<section><p><a href=\"#a>b\">сюда</a></p><p id=\"a>b\">Цель.</p></section>"); assertTrue(h, "<a href=\"#a&gt;b\">сюда</a></p>\n<p id=\"a&gt;b\">Цель." in h)
        val f = files("<section><p><img src=\"i\"/>т</p></section>", mapOf("fb3/img/%2541+.png" to MobiMake.png), rels(Triple("i", "$rel/image", "img/%2541+.png"))) + ("_rels/.rels" to rels(Triple("c", "x/thumbnail", "/fb3/img/%2541+.png"), Triple("b", "$rel/Book", "fb3/description.xml")).toByteArray())
        Fb3(zip(f)).use { b -> val r = b.convert(); assertEquals(Regex("src=\"([^\"]+)").find(r.html)!!.groupValues[1], r.coverKey); assertArrayEquals(MobiMake.png, b.image(r.coverKey!!)) }
    }

    /** id из книги совпадает с нашим id главы. */
    @Test fun chapterIdIsUnique() {
        val r = read(zip(files("<section><p id=\"s1\">Цель.</p><p><a href=\"#s1\">сюда</a></p></section><section><title><p>Глава</p></title><p>т</p></section>"))); val id = Regex("href=\"#([^\"]+)").find(r.toc)!!.groupValues[1]; assertTrue(r.html, "<h2 id=\"$id\">Глава" in r.html)
    }

    @Test fun picturesAndOddNames() {
        val to = "$rel/image"; val svg = "<svg><path/></svg>".toByteArray()
        val f = zip(linkedMapOf(
            "_RELS/.rels" to rels(Triple("t", "http://schemas.openxmlformats.org/package/2006/relationships/metadata/thumbnail", "/Pictures/../%D0%A4/%D1%8F%D0%B4%D1%80%D0%BE.PNG"), Triple("r", "$rel/Book", "%D1%84/foo/meta.xml")).toByteArray(),
            "%D1%84/FOO/meta.xml" to desc.toByteArray(), "%D1%84/foo/_RELS/META.XML.RELS" to rels(Triple("x", "$rel/body", "../../книга")).toByteArray(),
            "%D0%BA%D0%BD%D0%B8%D0%B3%D0%B0" to ("<fb3-body><section><p>До <img src=\"i1\" alt=\"Ядро \"/> после</p><p><img src=\"i2\"/><img src=\"i3\" alt=\"Рисунок\"/><img src=\"nope\"/><img src=\"Pictures/a+b.jpg\"/></p><div><marker><img src=\"i1\"/></marker><p>Вопрос</p></div></section></fb3-body>").toByteArray(),
            "_rels/%D0%BA%D0%BD%D0%B8%D0%B3%D0%B0.rels" to rels(Triple("i1", to, "./ф/ядро.png"), Triple("i2", to, "/Pictures/A+B.jpg"), Triple("i3", to, "x.svg")).toByteArray(),
            "ф/ядро.png" to MobiMake.png, "Pictures/a+b.jpg" to MobiMake.jpg, "x.svg" to svg))
        Fb3(f).use { b ->
            val r = b.convert(); val keys = Regex("src=\"([^\"]*)\"").findAll(r.html).map { it.groupValues[1] }.toList(); val (core, ab) = keys
            assertTrue(r.html, "<p>До <img src=\"$core\" alt=\"Ядро\"/> после</p>\n<p><img src=\"$ab\"/><img src=\"\" alt=\"Рисунок\"/><img src=\"$ab\"/></p>\n<p><img src=\"$core\" alt=\"\"/></p>\n<p>Вопрос</p>" in r.html)
            // разборщик epub раскодирует src и приводит путь к обычному виду
            fun key(s: String) = ru.kost.ruvoice.Book.normalize(java.net.URLDecoder.decode(s, "UTF-8"))
            assertArrayEquals(MobiMake.png, b.image(core)); assertArrayEquals(MobiMake.png, b.image(key(core))); assertArrayEquals(MobiMake.jpg, b.image(key(ab)))
            assertArrayEquals(MobiMake.png, b.image(r.coverKey!!)); assertNull(b.image("x.svg")); assertNull(b.image("нет")); assertNull(b.image(""))
        }
    }

    @Test fun noExternalEntities() {
        val f = files("<section><p>&a; &x;Текст</p></section>"); val b = String(f.getValue("fb3/body.xml")).replace("<fb3-body", "<!DOCTYPE b [<!ENTITY a \"РАСКРЫТО\"><!ENTITY x SYSTEM \"file:///etc/hostname\">]><fb3-body")
        val h = read(zip(f + ("fb3/body.xml" to b.toByteArray()))).html
        assertFalse(h, "РАСКРЫТО" in h); assertFalse(h, "]" in h || "ENTITY" in h); assertTrue("Текст" in h)
    }

    @Test fun encodings() {
        for (cs in listOf("UTF-16", "windows-1251", "UTF-8")) {
            val f = files("") + ("fb3/body.xml" to "<?xml version=\"1.0\" encoding=\"$cs\"?><fb3-body><section><p>Съешь ещё.</p></section></fb3-body>".toByteArray(charset(cs)))
            assertTrue(cs, "<p>Съешь ещё.</p>" in read(zip(f)).html)
        }
    }

    @Test(timeout = 60_000) fun bomb() {
        val f = files("") + ("fb3/body.xml" to "<fb3-body><section><p>Начало</p>".toByteArray())
        val r = read(zip(f, mapOf("fb3/body.xml" to 500))); assertTrue(r.damaged); assertTrue("Начало" in r.html); assertTrue(r.html.length < 1000)
        Fb3(zip(files("") + ("fb3/img/big.png" to MobiMake.png), mapOf("fb3/img/big.png" to 500))).use { assertNull(it.image("fb3/img/big.png")) }
    }

    /** Недокачанный файл: оглавления zip нет, части ищутся подряд до обрыва. */
    @Test(timeout = 60_000) fun truncated() {
        val pic = MobiMake.png + Random(1).nextBytes(40_000); val text = (1..3000).joinToString("") { "<p>Абзац $it, ${Random(it).nextInt()}.</p>" }
        val all = files("<section><title><p>Глава</p></title><p><img src=\"i\"/><img src=\"late\" alt=\"Рисунок\"/></p>$text</section>", bodyRels = rels(Triple("i", "$rel/image", "img/%D1%8F.png"), Triple("late", "$rel/image", "img/late.png")))
        // порядок частей: картинка с кириллицей в процентах, текст, вторая картинка
        val order = LinkedHashMap(all - "fb3/body.xml"); order["fb3/img/%D1%8F.png"] = pic; order["fb3/body.xml"] = all.getValue("fb3/body.xml"); order["fb3/img/late.png"] = pic
        val whole = zip(order).readBytes(); val late = String(whole, Charsets.ISO_8859_1).indexOf("fb3/img/late.png")
        // без оглавления, но текст цел: вторая картинка оборвана
        Fb3(PdbMake.file(whole.copyOf(late + 20_000), "fb3")).use { b ->
            val r = b.convert(); assertTrue(r.damaged); assertEquals("Книга & проба", r.title); assertTrue("Абзац 3000," in r.html); assertTrue(r.toc, "Глава" in r.toc)
            val key = Regex("src=\"([^\"]+)").find(r.html)!!.groupValues[1]; assertArrayEquals(pic, b.image(key)); assertNull(b.image("fb3/img/none.png"))
        }
        // обрыв посреди текста
        Fb3(PdbMake.file(whole.copyOf(late - 10_000), "fb3")).use { b ->
            val r = b.convert(); assertTrue(r.damaged); assertTrue("Абзац 1000," in r.html); assertFalse("Абзац 3000," in r.html); assertTrue(r.html, "<img src=\"\" alt=\"Рисунок\"/>" in r.html)
        }
    }

    /** Много картинок в обрезанном файле: виды картинок узнаются одним проходом, а не проходом на каждую. */
    @Test(timeout = 60_000) fun truncatedManyPictures() {
        val n = 400; val pic = MobiMake.png + ByteArray(1 shl 20)
        val all = files((0 until n).joinToString("", "<section>", "</section>") { "<p><img src=\"i$it\"/></p>" }, (0 until n).associate { "fb3/img/$it.png" to pic }, rels(*Array(n) { Triple("i$it", "$rel/image", "img/$it.png") }))
        val whole = zip(all).readBytes(); val r = read(PdbMake.file(whole.copyOf(whole.size - 30), "fb3"))
        assertTrue(r.damaged); assertTrue(Regex("<img src=\"fb3/img/").findAll(r.html).count() > 200)
    }

    @Test fun refusals() {
        val open: (File) -> HtmlConverter = { Fb3(it) }; val ok = files("<section><p>т</p></section>")
        assertEquals(BookError.Reason.EMPTY, reason(zip(files("<section><p> </p></section>")), open))
        assertEquals(BookError.Reason.DAMAGED, reason(zip(ok - "_rels/.rels" - "fb3/body.xml"), open)); assertEquals(BookError.Reason.DAMAGED, reason(zip(mapOf("a" to ByteArray(3))), open))
        assertEquals(BookError.Reason.DAMAGED, reason(PdbMake.file(ByteArray(100)), open)); assertEquals(BookError.Reason.DAMAGED, reason(zip(ok).let { PdbMake.file(it.readBytes().copyOf(300)) }, open))
        assertTrue("<p>т</p>" in read(zip(ok - "_rels/.rels" - "fb3/_rels/description.xml.rels")).html)   // связей нет, но body.xml на месте
    }

    @Test(timeout = 60_000) fun damage() {
        val src = zip(files((1..60).joinToString("") { "<section id=\"s$it\"><title><p>Глава $it</p></title><p>Текст<note href=\"n$it\">1</note> <img src=\"i\"/></p></section>" } + "<notes><notebody id=\"n1\"><p>п</p></notebody></notes>", mapOf("fb3/img/cover.png" to MobiMake.png), rels(Triple("i", "$rel/image", "img/cover.png")))).readBytes()
        val r = Random(3)
        repeat(200) {
            val b = src.copyOf(if (it % 5 == 0) r.nextInt(src.size) else src.size); repeat(1 + r.nextInt(8)) { if (b.isNotEmpty()) b[r.nextInt(b.size)] = r.nextInt().toByte() }
            try { Fb3(PdbMake.file(b)).use { c -> val h = c.convert(); h.coverKey?.let(c::image) } } catch (e: BookError) {} catch (e: Throwable) { fail("$it: $e ${e.stackTrace.take(5)}") }
        }
    }
}
