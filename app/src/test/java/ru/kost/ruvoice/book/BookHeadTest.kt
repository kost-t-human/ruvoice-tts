package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.Random
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BookHeadTest {
    /** Поток без произвольного доступа, считает прочитанное; пропущенное через skip не в счет, как у файла на диске. */
    private class Tape(b: ByteArray) : InputStream() {
        private val s = ByteArrayInputStream(b); var read = 0L; var closed = false
        override fun read(): Int = s.read().also { if (it >= 0) read++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = s.read(b, off, minOf(len, 5000)).also { if (it > 0) read += it }
        override fun skip(n: Long): Long = s.skip(n)
        override fun close() { closed = true }
    }
    private var read = 0L
    private fun head(b: ByteArray, name: String): String? { val t = Tape(b); return BookHead.read({ t }, name).also { read = t.read; assertTrue(t.closed) }?.let { "${it.title}|${it.author}" } }

    private fun fb2(title: String = "Дом у реки", enc: String = "utf-8", p: String = "", body: String = "Текст.", info: String = ""): ByteArray =
        ("<?xml version=\"1.0\" encoding=\"$enc\"?><${p}FictionBook><${p}description><${p}title-info>$info<${p}author><${p}first-name>Анна</${p}first-name><${p}last-name>Белова</${p}last-name></${p}author>" +
            "<${p}book-title>$title</${p}book-title></${p}title-info></${p}description><${p}body><${p}section><${p}p>$body</${p}p></${p}section></${p}body></${p}FictionBook>").toByteArray(charset(enc))
    private fun noise(n: Int) = ByteArray(n).also { Random(n.toLong()).nextBytes(it) }
    /** [late] - размеры после данных, как пишут потоком; иначе они в заголовке. */
    private fun zip(vararg files: Pair<String, ByteArray>, late: Boolean = false): ByteArray = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> for ((n, b) in files) {
        val stored = !late && n.endsWith(".jpg")
        z.putNextEntry(ZipEntry(n).apply { if (stored) { method = ZipEntry.STORED; size = b.size.toLong(); crc = CRC32().also { it.update(b) }.value } }); z.write(b); z.closeEntry()
    } } }.toByteArray()
    private fun gz(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
    private fun opf(title: String = "Лес &amp; поле") = "<package><metadata><dc:title>$title</dc:title><dc:creator>И. Ким</dc:creator></metadata><manifest/></package>".toByteArray()
    private fun epub(vararg before: Pair<String, ByteArray>, after: List<Pair<String, ByteArray>> = emptyList(), late: Boolean = false) =
        zip("mimetype" to "application/epub+zip".toByteArray(), "META-INF/container.xml" to "<container/>".toByteArray(), *before, "OEBPS/content.opf" to opf(), *after.toTypedArray(), late = late)

    private val want = "Дом у реки|Анна Белова"

    @Test fun fb2Description() {
        for (e in listOf("utf-8", "windows-1251", "UTF-16LE", "KOI8-R")) assertEquals(e, want, head(fb2(enc = e), "a.fb2"))
        assertEquals(want, head(fb2(p = "fb:"), "a.fb2")); assertEquals("телеграм", want, head(fb2(), "a.txt"))
        assertEquals("длинная аннотация", want, head(fb2(info = "<annotation><p>${"Река текла. ".repeat(5000)}</p></annotation>"), "a.fb2"))
        assertNull(head(fb2(title = " "), "a.fb2"))
        assertEquals(want, head(fb2(body = "Текст. ".repeat(500_000)), "a.fb2")); assertTrue("$read", read <= 20_000)
    }

    @Test fun wrapped() {
        val b = fb2(body = noise(3_000_000).joinToString("") { "%02x".format(it) })
        assertEquals(want, head(gz(b), "a.fb2.gz")); assertTrue("$read", read <= 100_000)
        for (late in listOf(false, true)) {
            assertEquals("late $late", want, head(zip("Книга.fb2" to b, late = late), "a.fb2.zip"))
            assertEquals(want, head(zip("a.fb2" to b, "readme.nfo" to noise(100), late = late), "a.zip"))
            assertNull("вторая в конце", head(zip("a.fb2" to b, "b.fb2" to fb2(), late = late), "a.zip"))
        }
        // большая картинка рядом: ее содержимое не читается
        assertEquals(want, head(RawZip().add("a.fb2", String(fb2())).add("big.jpg".toByteArray(), noise(5_000_000), method = 0).build(), "a.zip")); assertTrue("$read", read < 100_000)
        assertNull(head(zip("a.fb2" to fb2(), "b.epub" to epub()), "a.zip")); assertNull(head(zip("a.fb2" to fb2(), "big.txt" to noise(9000)), "a.zip"))
        assertEquals(want, head(zip("a.fb2" to fb2(), "me.txt" to noise(90)), "a.zip")); assertEquals("Лес & поле|И. Ким", head(zip("Лес.epub" to epub()), "a.zip"))
        assertEquals(want, head(zip("in.zip" to zip("a.fb2" to fb2())), "a.zip")); assertNull(head(zip("a.txt" to "Просто текст.".toByteArray()), "a.zip"))
    }

    @Test fun epubOpf() {
        val pic = "OEBPS/a.jpg" to noise(3_000_000); val w = "Лес & поле|И. Ким"
        for (late in listOf(false, true)) {
            assertEquals(w, head(epub(late = late), "a.epub"))
            assertEquals(w, head(epub(after = listOf(pic), late = late), "a.epub")); assertTrue("$read", read <= 20_000)
            assertEquals(w, head(epub("OEBPS/b.jpg" to noise(900_000), after = listOf(pic), late = late), "a.epub"))
            assertNull("opf за картинками", head(epub(pic, late = late), "a.epub")); assertTrue("$read", read <= 2 shl 20)
        }
        assertNull(head(epub().let { it.copyOf(it.size / 4) }, "a.epub"))
    }

    private fun series(b: ByteArray, name: String) = BookHead.read({ b.inputStream() }, name)!!.let { it.series to it.number }

    /** Серия fb2 - первая с номером в описании самой книги; издательская не в счет. */
    @Test fun fb2Series() {
        fun seq(name: String, number: String) = "<sequence name=\"$name\" number=\"$number\"/>"
        assertEquals("Дронго" to 12.0, series(fb2(info = seq("Дронго", "12") + seq("Другая", "1")), "a.fb2"))
        assertEquals("цикл без номера", "Ровнин" to 1.0, series(fb2(info = "<sequence name=\"Вселенная мира Ночи\"/>" + seq("Ровнин", "1")), "a.fb2"))
        assertEquals("номеров нет", "Первая" to null, series(fb2(info = seq("Первая", "") + seq("Вторая", "-")), "a.fb2"))
        assertEquals("Лес & поле" to null, series(fb2(info = "<sequence name='Лес &amp;  поле '/>"), "a.fb2"))
        assertEquals("вложенная", "Мир" to 2.0, series(fb2(info = "<sequence number=\"2\" name=\"Мир\"><sequence name=\"Цикл\" number=\"3\"/></sequence>"), "a.fb2"))
        assertEquals("пустое имя пропущено", "Другая" to 1.0, series(fb2(info = seq(" ", "5") + seq("Другая", "1")), "a.fb2"))
        assertEquals("приставка", "Дронго" to 1.0, series(fb2(p = "fb:", info = "<fb:sequence name=\"Дронго\" number=\"1\"/>"), "a.fb2"))
        assertEquals("издательская", "" to null, series(String(fb2()).replace("</title-info>", "</title-info><publish-info>${seq("Классика", "3")}</publish-info>").toByteArray(), "a.fb2"))
        assertEquals("в архиве", "Дронго" to 1.0, series(zip("a.fb2" to fb2(info = seq("Дронго", "1"))), "a.fb2.zip"))
        for ((s, n) in listOf("" to null, "0" to 0.0, "0.5" to 0.5, "1" to 1.0, "2.0" to 2.0, "2,5" to 2.5, "10" to 10.0, " 07 " to 7.0, "том 3" to null, "-1" to null, "NaN" to null, "1e9" to null, "9".repeat(400) to null))
            assertEquals("'$s'", "С" to n, series(fb2(info = seq("С", s)), "a.fb2"))
    }

    @Test fun about() {
        fun fb2About(a: String) = BookHead.read({ fb2(info = "<annotation>$a</annotation>").inputStream() }, "a.fb2")!!.about
        assertEquals("Старый дом & река.\nСсылка внутри.", fb2About("<p>Старый  дом &amp; река.</p>\n<empty-line/><p><a l:href=\"#x\">Ссылка</a> <emphasis>внутри</emphasis>.</p>"))
        assertEquals("", fb2About("<p> </p>")); assertEquals("без описания", "", BookHead.read({ fb2().inputStream() }, "a.fb2")!!.about)
        assertEquals(BookHead.ABOUT, fb2About("<p>${"Слово ".repeat(1700)}</p>").length)
        fun epubAbout(d: String) = BookHead.read({ zip("mimetype" to "application/epub+zip".toByteArray(), "a.opf" to String(opf()).replace("</metadata>", "<dc:description>$d</dc:description></metadata>").toByteArray()).inputStream() }, "a.epub")!!.about
        assertEquals("разметка внутри текста", "Первый абзац.\nВторой & третий.", epubAbout("&lt;div&gt;&lt;p class=\"x\"&gt;Первый абзац.&lt;/p&gt;&lt;p&gt;Второй &amp;amp; третий.&lt;/p&gt;&lt;/div&gt;"))
        assertEquals("CDATA", "Раз.\nДва.", epubAbout("<![CDATA[<p>Раз.</p><p>Два.</p>]]>"))
        assertEquals("простой текст, и знак меньше - не разметка", "Раз. 2 < 3\nДва.", epubAbout("Раз. 2 &lt; 3\nДва."))
    }

    @Test fun epubSeries() {
        fun book(meta: String) = zip("mimetype" to "application/epub+zip".toByteArray(), "a.opf" to String(opf()).replace("</metadata>", "$meta</metadata>").toByteArray())
        assertEquals("Лес & поле" to 2.5, series(book("<meta name=\"calibre:series\" content=\"Лес &amp; поле\"/><meta content='2.5' name='calibre:series_index'/>"), "a.epub"))
        assertEquals("номера нет", "Дронго" to null, series(book("<meta name=\"calibre:series\" content=\"Дронго\"/>"), "a.epub"))
        fun three(id: String, name: String, type: String, at: String) = "<meta property=\"belongs-to-collection\" id=\"$id\">$name</meta><meta refines=\"#$id\" property=\"collection-type\">$type</meta><meta refines=\"#$id\" property=\"group-position\">$at</meta>"
        assertEquals("серия важнее набора", "Дронго" to 12.0, series(book(three("a", "Все романы", "set", "1") + three("b", "Дронго", "series", "12")), "a.epub"))
        assertEquals("цикл без номера", "Дронго" to 2.0, series(book(three("a", "Мир", "series", "") + three("b", "Дронго", "series", "2")), "a.epub"))
        assertEquals("вид не указан", "Мир" to null, series(book("<opf:meta property=\"belongs-to-collection\">Мир</opf:meta>"), "a.epub"))
        assertEquals("" to null, series(book("<meta name=\"cover\" content=\"c\"/>"), "a.epub"))
    }

    /** Названия те же, что у открытой книги. */
    @Test fun sameAsOpen() {
        for ((n, b) in listOf("a.fb2" to fb2(title = "Дом <b>у</b> реки &#8212; 2"), "b.fb2" to fb2(enc = "windows-1251"), "c.fb2.zip" to zip("c.fb2" to fb2()), "d.epub" to epub(after = listOf("OEBPS/a.html" to "<html><body><p>Текст.</p></body></html>".toByteArray()))))
            BookParser.parse(b, n).let { assertEquals(n, "${it.title}|${it.author}", head(b, n)) }
    }

    private fun sample(ext: String) = File("src/androidTest/assets/books/kniga.$ext").readBytes()

    @Test fun otherFormats() {
        for (e in listOf("fb2", "fb2.zip", "epub", "fb3", "mobi", "azw3", "docx", "odt")) {
            val b = sample(e); val d = BookParser.parse(b, "kniga.$e")
            assertEquals(e, "Дом у реки|${d.author}", head(b, "kniga.$e"))
        }
        assertEquals("Дом у реки|Анна Пробная", head(sample("azw3"), "a")); assertEquals("Дом у реки|Анна Пробная", head(sample("mobi"), "a"))
        for (e in listOf("txt", "md", "html", "rtf", "doc", "pdb")) assertNull(e, head(sample(e), "kniga.$e"))
        // читается только нулевая запись; описание docx и fb3 в начале архива, за ним мегабайты картинок
        assertEquals("Дом у реки", head(sample("mobi") + noise(3_000_000), "a.mobi")!!.substringBefore('|')); assertTrue("$read", read <= 20_000)
        val about = "<cp:coreProperties xmlns:cp=\"c\" xmlns:dc=\"d\"><dc:title>Лес</dc:title><dc:creator>И. Ким</dc:creator></cp:coreProperties>".toByteArray()
        val doc = "word/document.xml" to "<w/>".toByteArray(); val pic = "word/media/a.jpg" to noise(3_000_000)
        assertEquals("Лес|И. Ким", head(zip(doc, "docProps/core.xml" to about, pic, late = true), "a.docx")); assertNull(head(zip(doc, pic, "docProps/core.xml" to about, late = true), "a.docx"))
        assertEquals(emptyList<String>(), temps())
    }

    private fun temps() = File(System.getProperty("java.io.tmpdir")!!).list()!!.filter { it.startsWith(BookZip.MINE) }
    /** Текст, который почти не сжимается: [n] знаков - это примерно 0,8 [n] байтов архива. */
    private fun dense(n: Int): String { val r = Random(n.toLong()); return String(CharArray(n) { "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"[r.nextInt(64)] }) }
    private fun docx(core: String, vararg before: Pair<String, ByteArray>) = zip("word/document.xml" to "<w/>".toByteArray(), *before, "docProps/core.xml" to core.toByteArray())

    /** Начало файла кончается между названием и автором: половину описания не отдаем, читаем дальше или молчим. */
    @Test fun cutIsNotWhole() {
        fun books(n: Int) = dense(n).let { gap -> listOf(
            "docx" to docx("<c><title>Лес</title><x>$gap</x><creator>И. Ким</creator></c>"),
            "odt" to zip("mimetype" to "application/vnd.oasis.opendocument.text".toByteArray(), "meta.xml" to "<c><title>Лес</title><x>$gap</x><creator>И. Ким</creator></c>".toByteArray()),
            "fb3" to zip("fb3/body.xml" to "<b/>".toByteArray(), "fb3/description.xml" to "<d><title><main>Лес</main></title><x>$gap</x><fb3-relations><subject link=\"author\"><title><main>И. Ким</main></title></subject></fb3-relations></d>".toByteArray()),
            "epub" to zip("mimetype" to "application/epub+zip".toByteArray(), "a.opf" to "<package><metadata><dc:title>Лес</dc:title><x>$gap</x><dc:creator>И. Ким</dc:creator></metadata></package>".toByteArray())) }
        for (n in listOf(30_000, 300_000)) for ((e, b) in books(n)) {
            assertEquals("$e $n", "Лес|И. Ким", head(b, "a.$e")); assertEquals("$e $n в zip", "Лес|И. Ким", head(zip("a.$e" to b), "a.zip"))
            assertEquals("$e $n в двух zip", "Лес|И. Ким", head(zip("a.zip" to zip("a.$e" to b)), "a.zip"))
        }
        for ((e, b) in books(3_000_000)) { assertNull(e, head(b, "a.$e")); assertNull("$e в zip", head(zip("a.$e" to b), "a.zip")) }
        // заголовки вложенного архива видны в плохо сжатой записи, это не вторая книга
        val inside = zip("mimetype" to "application/epub+zip".toByteArray(), "a.opf" to opf(), "a.jpg" to noise(30_000), "1.html" to dense(20_000).toByteArray(), "2.html" to dense(20_000).toByteArray(), late = true)
        assertEquals("Лес & поле|И. Ким", head(zip("b.jpg" to noise(3000), "a.epub" to inside, late = true), "a.zip"))
        // нулевая запись mobi занимает байты 104-475: граница первых 16 КБ проходит по ней
        for (pad in 15_700..16_300 step 50) assertEquals("mobi $pad", "Дом у реки|Анна Пробная", head(RawZip().add("a.jpg".toByteArray(), noise(pad), method = 0).add("a.mobi".toByteArray(), sample("mobi"), method = 0).build(), "a.zip"))
        assertEquals(emptyList<String>(), temps())
    }

    /** Поток, где после [b] идет сколько угодно нулей, считает пропущенное. */
    private class Endless(val b: ByteArray, val onSkip: () -> Unit = {}) : InputStream() {
        var p = 0L; var most = 0L; var skips = 0
        override fun read(): Int = if (p < b.size) b[p++.toInt()].toInt() and 255 else { p++; 0 }
        override fun read(x: ByteArray, off: Int, len: Int): Int { for (i in 0 until len) x[off + i] = read().toByte(); return len }
        override fun skip(n: Long): Long { p += n; most = maxOf(most, n); skips++; onSkip(); return n }
    }

    /** Размер картинки в заголовке врет: дальше предела не идем, большое пропускаем частями и прерываемся. */
    @Test(timeout = 20_000) fun skipIsBounded() {
        fun start(packed: Long) = zip("a.fb2" to fb2()).let { z -> z.copyOf(z.size - 22 - 51) } + RawZip.le(0x04034b50, 4) + RawZip.le(20, 2) + RawZip.le(0, 12) + RawZip.le(packed, 4) + RawZip.le(packed, 4) + RawZip.le(5, 2) + RawZip.le(0, 2) + "a.jpg".toByteArray()
        Endless(start(0xFFFFFFF0L)).let { assertNull(BookHead.read({ it }, "a.zip")); assertTrue("${it.p}", it.p < 1 shl 20) }
        Endless(start(50L shl 20)).let { assertNull(BookHead.read({ it }, "a.zip")); assertTrue("${it.most}", it.skips > 1 && it.most <= 1 shl 20) }
        Endless(start(50L shl 20)) { Thread.currentThread().interrupt() }.let { assertNull(BookHead.read({ it }, "a.zip")); assertTrue(Thread.interrupted()); assertEquals(1, it.skips) }
    }

    /** Поток от чужого провайдера, который на запрос куска отвечает нулем, а по байту читает. */
    @Test(timeout = 20_000) fun zeroRead() {
        for ((n, b) in listOf("a.fb2" to fb2(), "a.fb2.gz" to gz(fb2()), "a.zip" to zip("a.fb2" to fb2()))) {
            val s = b.inputStream()
            assertEquals(n, "Дом у реки", BookHead.read({ object : InputStream() { override fun read() = s.read(); override fun read(b: ByteArray, off: Int, len: Int) = 0 } }, n)?.title)
        }
    }

    /** Прежние выражения разбора: на них же сверяется быстрый поиск. */
    @Test fun tagsAsBefore() {
        fun tag(s: String, n: String) = Regex("<$n\\b[^>]*>([\\s\\S]*?)</$n>").find(s)?.groupValues?.get(1)
        fun plain(s: String) = s.replace(Regex("<[^>]+>"), "").trim()
        val r = Random(3); val parts = listOf("<dc:title>", "<dc:title", "<dc:titles>", "<dc:title-x a='1'>", "<dc:title_>", "</dc:title>", "</dc:title >", "<", ">", "<>", "</", "а", "b ", "<dc:creator id=\"a\">", "</dc:creator>")
        var found = 0
        repeat(50_000) {
            val s = buildString { repeat(1 + r.nextInt(12)) { append(parts[r.nextInt(parts.size)]) } }
            val old = listOf("dc:title", "dc:creator").map { n -> tag(s, n)?.let(::plain) ?: "" }; if (old[0].isNotEmpty()) found++
            assertEquals(s, old, BookParser.epubNames(s).let { listOf(it.title, it.author) })
        }
        assertTrue("$found", found > 1000)
    }

    @Test(timeout = 5_000) fun unclosedTags() {
        for (x in listOf("<dc:title>", "<dc:title ", "<")) {
            val s = "<package><metadata><dc:title>" + x.repeat(600_000 / x.length) + (if (x == "<") "</dc:title>" else "") + "</metadata></package>"
            head(zip("mimetype" to "application/epub+zip".toByteArray(), "a.opf" to s.toByteArray()), "a.epub")
        }
        assertNull(head(("<FictionBook><description><title-info>" + "<author>".repeat(30_000) + "</title-info></description>").toByteArray(), "a.fb2"))
    }

    /** Для названия не разжимаем сотни мегабайт: описание docx за такой записью в обрезанном файле не ищем. */
    @Test fun bombIsNotUnpacked() {
        val mb = ByteArray(1 shl 20)
        fun bomb(n: Int) = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z ->
            z.putNextEntry(ZipEntry("word/document.xml")); z.write("<w/>".toByteArray()); z.putNextEntry(ZipEntry("a.bin")); repeat(n) { z.write(mb) }
            z.putNextEntry(ZipEntry("docProps/core.xml")); z.write("<c><title>Лес</title></c>".toByteArray())
        } }.toByteArray()
        assertEquals("Лес|", head(bomb(20) + noise(3_000_000), "a.docx")); assertNull(head(bomb(100) + noise(3_000_000), "a.docx"))
        assertNull(head(docx("<c><title>Лес</title>" + " ".repeat(5 shl 20) + "</c>"), "a.docx"))
        val f = File.createTempFile("bomb", ".docx")
        try { f.writeBytes(bomb(20).let { it.copyOf(it.size - 100) }); OfficeZip(f).use { z ->
            Thread.currentThread().interrupt(); try { z.open("docProps/core.xml"); org.junit.Assert.fail() } catch (e: InterruptedException) {} finally { Thread.interrupted() }
        } } finally { f.delete() }
    }

    @Test fun tooManyRels() {
        fun rel(i: Int, type: String, to: String) = "<Relationship Id=\"r$i\" Type=\"$type\" Target=\"$to\"/>"
        fun file(n: Int) = zip("_rels/.rels" to ("<R>" + (0 until n).joinToString("") { rel(it, "x", "y") } + rel(n, "core-properties", "b.xml") + "</R>").toByteArray(), "word/document.xml" to "<w/>".toByteArray(),
            "b.xml" to "<c><title>По связи</title></c>".toByteArray(), "docProps/core.xml" to "<c><title>На обычном месте</title></c>".toByteArray())
        assertEquals("По связи|", head(file(1000), "a.docx")); assertEquals("На обычном месте|", head(file(75_000), "a.docx"))
    }

    @Test fun brokenIsNull() {
        val r = Random(5)
        for (e in listOf("fb3", "mobi", "azw3", "docx", "odt")) sample(e).let { b -> repeat(60) {
            head(b.copyOf(r.nextInt(b.size)), "a.$e"); head(b.clone().also { x -> repeat(5) { x[r.nextInt(minOf(x.size, 9000))] = r.nextInt().toByte() } }, "a.$e")
        } }
        assertNull(head(ByteArray(0), "a.fb2")); assertNull(head("Просто текст.".toByteArray(), "a.txt")); assertNull(head(noise(50_000), "a.mobi"))
        assertNull(BookHead.read({ throw java.io.FileNotFoundException() }, "a.fb2")); assertNull(BookHead.read({ throw SecurityException() }, "a.fb2"))
        for (b in listOf(fb2(), gz(fb2()), zip("a.fb2" to fb2()), epub(late = true), epub(after = listOf("a.jpg" to noise(100_000))))) repeat(150) {
            head(b.copyOf(r.nextInt(b.size)), "a"); head(b.clone().also { x -> repeat(5) { x[r.nextInt(x.size)] = r.nextInt().toByte() } }, "a")
        }
        assertEquals("временные файлы", emptyList<String>(), temps())
    }

    @Test fun interruptKept() {
        for (b in listOf(epub(), fb2(), sample("docx"), sample("mobi"))) { Thread.currentThread().interrupt(); assertNull(head(b, "a")); assertTrue(Thread.interrupted()) }
    }
}
