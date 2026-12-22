package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Deflater
import kotlin.random.Random

/** Сборщик файлов PalmDB для тестов. */
internal object PdbMake {
    fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    fun u32(v: Int) = u16(v ushr 16) + u16(v)
    fun pdb(type: String, records: List<ByteArray>, name: ByteArray = "Book".toByteArray()): ByteArray {
        val o = ByteArrayOutputStream(); o.write(name.copyOf(32)); o.write(ByteArray(28)); o.write(type.toByteArray(Charsets.ISO_8859_1)); o.write(ByteArray(8)); o.write(u16(records.size))
        var at = 78 + records.size * 8 + 2
        for (r in records) { o.write(u32(at)); o.write(u32(0)); at += r.size }
        o.write(ByteArray(2)); records.forEach(o::write)
        return o.toByteArray()
    }
    fun file(b: ByteArray, ext: String = "pdb"): File = File.createTempFile("mobi", ".$ext").apply { deleteOnExit(); writeBytes(b) }

    /** Сжатие PalmDoc: пробел со следующей буквой, повторы, байты с кодом 128 и выше блоками до восьми. */
    fun pack(d: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(); var i = 0
        while (i < d.size) {
            var best = 0; var back = 0
            for (m in 1..minOf(i, 2047)) { var k = 0; while (k < 10 && i + k < d.size && d[i + k] == d[i - m + k]) k++; if (k > best) { best = k; back = m } }
            val c = d[i].toInt() and 255
            when {
                best >= 3 -> { o.write(u16(0x8000 or (back shl 3) or (best - 3))); i += best }
                c == 32 && i + 1 < d.size && d[i + 1] in 0x40..0x7F -> { o.write((d[i + 1].toInt() or 0x80)); i += 2 }
                c in 9..0x7F || c == 0 -> { o.write(c); i++ }
                else -> { var k = 1; while (k < 8 && i + k < d.size && d[i + k] < 0) k++; o.write(k); o.write(d, i, k); i += k }
            }
        }
        return o.toByteArray()
    }
    fun palmDoc(text: ByteArray, packed: Boolean, position: Int = 0, type: String = "TEXtREAd"): ByteArray {
        val parts = text.toList().chunked(4096).map { it.toByteArray() }
        return pdb(type, listOf(u16(if (packed) 2 else 1) + u16(0) + u32(text.size) + u16(parts.size) + u16(4096) + u32(position)) + parts.map { if (packed) pack(it) else it }, "Книга".toByteArray(charset("windows-1251")))
    }
    fun ztxt(text: ByteArray, fullFlush: Boolean = true): ByteArray {
        val z = Deflater(); val recs = ArrayList<ByteArray>(); val buf = ByteArray(200_000)
        for (c in text.toList().chunked(8192)) { z.setInput(c.toByteArray()); recs += buf.copyOf(z.deflate(buf, 0, buf.size, if (fullFlush) Deflater.FULL_FLUSH else Deflater.SYNC_FLUSH)) }
        z.finish(); recs[recs.size - 1] = recs.last() + buf.copyOf(z.deflate(buf)); z.end()
        return pdb("zTXTGPlm", listOf(u16(0x12C) + u16(recs.size) + u32(text.size) + u16(8192) + ByteArray(22)) + recs)
    }
}

internal fun paras(html: String) = Regex("<(p|h\\d|li)\\b[^>]*>(.*?)</\\1>", RegexOption.DOT_MATCHES_ALL).findAll(html).map { it.groupValues[2] }.filter { it.isNotBlank() }.toList()
internal fun reason(f: File, open: (File) -> HtmlConverter = { PdbBook(it) }): BookError.Reason? = try { open(f).use { it.convert() }; null } catch (e: BookError) { e.reason }

class PdbTest {
    private val war = (1..300).joinToString("\n") { "Абзац номер $it: съешь ещё этих мягких французских булок, да выпей чаю, и ещё немного слов, чтобы строка не была похожа на жёсткий перенос." }

    private fun read(b: ByteArray, decode: ((ByteArray) -> String)? = null): HtmlBook = PdbMake.file(b).let { f -> (if (decode == null) PdbBook(f) else PdbBook(f, decode)).use { it.convert() } }

    @Test fun palmDocText() {
        for (cs in listOf("windows-1251", "UTF-8")) for (packed in listOf(true, false)) {
            val b = read(PdbMake.palmDoc(war.toByteArray(charset(cs)), packed))
            assertEquals("$cs $packed", war.lines(), paras(b.html))   // буквы UTF-8 на стыке записей не рвутся
            assertEquals("Книга", b.title); assertFalse(b.damaged)
        }
    }

    @Test fun decoderIsReplaceable() {
        val b = read(PdbMake.palmDoc(war.toByteArray(charset("KOI8-R")), true)) { String(it, charset("KOI8-R")) }
        assertEquals(war.lines(), paras(b.html))
    }

    @Test fun zTxt() {
        val text = List(20) { war }.joinToString("\n")
        val b = read(PdbMake.ztxt(text.toByteArray(charset("windows-1251"))))
        assertEquals(text.lines(), paras(b.html)); assertFalse(b.damaged)
    }

    @Test fun zTxtCutKeepsBeginning() {
        val text = List(20) { war }.joinToString("\n").toByteArray(charset("windows-1251")); val whole = PdbMake.ztxt(text)
        val b = read(whole.copyOf(whole.size * 2 / 3))
        assertTrue(b.damaged); assertEquals(war.lines().take(100), paras(b.html).take(100))
    }

    @Test fun htmlInsidePalmDoc() {
        val head = "<HTML><HEAD><TITLE>нет</TITLE><GUIDE><REFERENCE TYPE=\"text\" filepos=\"0000000010\"></GUIDE></HEAD><BODY>"
        val body = "<H1>Глава 1</H1><P>Раз &amp; два<P>Три <B>жирный</B>, <a filepos=%06d>см.</a><BR><BR>четыре"
        val at = head.length + body.length + 2; val b = read(PdbMake.palmDoc((head + body.format(at) + "<P>цель</BODY></HTML>").toByteArray(charset("windows-1251")), true))
        assertTrue(b.html, "<p>Три <strong>жирный</strong>, <a href=\"#m$at\">см.</a></p>\n<p>четыре</p>\n<p id=\"m$at\">цель</p>" in b.html.replace(Regex("\\s*</p>"), "</p>"))
        assertTrue("<h1>Глава 1</h1>\n<p>Раз &amp; два</p>" in b.html); assertFalse("нет" in b.html)
    }

    @Test fun positionIsNotEncryption() = assertEquals(war.lines(), paras(read(PdbMake.palmDoc(war.toByteArray(charset("windows-1251")), true, position = 0x10005)).html))

    @Test fun refusals() {
        val noise = Random(1).nextBytes(9000)
        assertEquals(BookError.Reason.DRM, reason(PdbMake.file(PdbMake.palmDoc(noise, false, position = 0x10000))))
        assertEquals(BookError.Reason.UNSUPPORTED, reason(PdbMake.file(PdbMake.palmDoc("a".toByteArray(), true, type = "DataPlkr"))))
        for (s in listOf("ITOLITLS", "CONT\u0002\u0000", "TPZ0")) assertEquals(s, BookError.Reason.UNSUPPORTED, reason(PdbMake.file(s.toByteArray() + ByteArray(200))))
        assertEquals(BookError.Reason.DRM, reason(PdbMake.file("\u00EADRMION\u00EE".toByteArray(Charsets.ISO_8859_1) + ByteArray(200))))
        for (n in listOf(0, 10, 77, 80)) assertEquals(BookError.Reason.DAMAGED, reason(PdbMake.file(PdbMake.palmDoc(war.toByteArray(), true).copyOf(n))))
        assertEquals(BookError.Reason.EMPTY, reason(PdbMake.file(PdbMake.palmDoc("  \n ".toByteArray(), false))))
    }

    /** Предел размера проверяется до записи: массив не больше предела, и ровно полный текст это еще не порча. */
    @Test fun textLimit() {
        val b = Bytes(100_000); b.put(ByteArray(99_999), 0, 99_999); b.put(1); assertFalse(b.full); assertEquals(100_000, b.n)
        b.put(1); assertTrue(b.full); assertEquals(100_000, b.a.size); b.put(ByteArray(500), 0, 500); assertEquals(100_000, b.n)
        val c = Bytes(70_000); c.put(ByteArray(80_000), 0, 80_000); assertEquals(70_000, c.n); assertEquals(70_000, c.a.size); assertTrue(c.full)
        val text = ByteArray(12_288) { 'a'.code.toByte() }
        fun palm(max: Int) = Pdb(PdbMake.file(PdbMake.palmDoc(text, true))).use { it.text(1, 3, 0, max) { d, o -> palmDoc(d, d.size, o) } }
        fun zip(max: Int) = Pdb(PdbMake.file(PdbMake.ztxt(text))).use { it.zText(max) }
        for (read in listOf(::palm, ::zip)) {
            read(12_288).let { assertEquals(12_288, it.n); assertFalse(it.damaged) }
            for (max in listOf(12_287, 8192, 8191, 100)) read(max).let { assertEquals(max, it.n); assertTrue(it.damaged) }
        }
    }

    /** Пустые строки и строки в одну букву: миллионы строк не превращаются в миллионы объектов. */
    @Test(timeout = 30_000) fun manyLines() {
        val r = read(PdbMake.ztxt(("Начало\n" + "\n".repeat(3_000_000) + "Конец").toByteArray())); assertTrue("Конец" in r.html); assertFalse(r.damaged)
        assertTrue("a</p>" in read(PdbMake.ztxt("a\n".repeat(1_000_000).toByteArray())).html)
    }

    /** Испорченная таблица: каждая вторая запись начинается с начала текста. Файл в 300 КБ не должен стать десятками мегабайт. */
    @Test(timeout = 60_000) fun overlappingRecords() {
        for (type in listOf("TEXtREAd", "BOOKMOBI")) {
            val n = 5000; val o = java.io.ByteArrayOutputStream(); val at = 78 + 8 * (n + 1); val text = war.repeat(3).toByteArray()
            val h = PdbMake.u16(1) + PdbMake.u16(0) + PdbMake.u32(text.size) + PdbMake.u16(n) + PdbMake.u16(4096) + PdbMake.u32(0) + (if (type == "BOOKMOBI") "MOBI".toByteArray() + PdbMake.u32(16) + PdbMake.u32(2) + PdbMake.u32(65001) else ByteArray(0))
            o.write(ByteArray(60)); o.write(type.toByteArray()); o.write(ByteArray(8)); o.write(PdbMake.u16(n + 1)); o.write(PdbMake.u32(at) + PdbMake.u32(0))
            for (i in 0 until n) o.write(PdbMake.u32(if (i % 2 == 0) at + h.size else at + h.size + text.size) + PdbMake.u32(0))
            o.write(h); o.write(text)
            val r = read(o.toByteArray())
            assertTrue(r.damaged); assertTrue("$type ${r.html.length} из ${o.size()}", r.html.length < 2 * o.size()); assertTrue(war.lines()[5] in r.html)
        }
    }

    /** Сто случайных порч: текст или наше исключение, без зависаний и без огромной памяти. */
    @Test(timeout = 60_000) fun damage() {
        val r = Random(7)
        for (src in listOf(PdbMake.palmDoc(war.toByteArray(), true), PdbMake.ztxt(war.toByteArray()))) repeat(100) {
            val b = src.copyOf(if (it % 4 == 0) r.nextInt(src.size) else src.size)
            repeat(1 + r.nextInt(20)) { if (b.isNotEmpty()) b[r.nextInt(if (r.nextBoolean()) minOf(b.size, 200) else b.size)] = r.nextInt().toByte() }
            try { read(b) } catch (e: BookError) {} catch (e: Throwable) { fail("$it: $e ${e.stackTrace.take(4)}") }
        }
    }
}
