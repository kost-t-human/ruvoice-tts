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
import java.util.zip.CRC32
import java.util.zip.Deflater

/** Архив, собранный по байтам: любые флаги, имена и поломки, которых ZipOutputStream не пишет. */
internal class RawZip {
    private val out = ByteArrayOutputStream(); private val central = ByteArrayOutputStream(); private var count = 0; private var base = 0
    fun prefix(b: ByteArray) = apply { out.write(b); base = b.size }
    /** tail - размеры только после данных (flag 8), zip64 - размеры в дополнительном поле. */
    fun add(name: ByteArray, data: ByteArray, flags: Int = 0, method: Int = 8, extra: ByteArray = ByteArray(0), tail: Boolean = false, zip64: Boolean = false, crc: Long? = null) = apply {
        val packed = if (method == 8) deflate(data) else data
        val sum = crc ?: CRC32().also { it.update(data) }.value; val at = out.size() - base; val f = flags or if (tail) 8 else 0
        val x64 = if (zip64) le(1, 2) + le(16, 2) + le(data.size.toLong(), 8) + le(packed.size.toLong(), 8) else ByteArray(0)
        fun sizes(inTail: Boolean) = if (inTail) le(0, 12) else le(sum, 4) + if (zip64) le(0xFFFFFFFFL, 4) + le(0xFFFFFFFFL, 4) else le(packed.size.toLong(), 4) + le(data.size.toLong(), 4)
        val x = extra + x64
        out.write(le(0x04034b50, 4) + le(20, 2) + le(f.toLong(), 2) + le(method.toLong(), 2) + le(0, 4) + sizes(tail) + le(name.size.toLong(), 2) + le(x.size.toLong(), 2) + name + x)
        out.write(packed)
        if (tail) out.write(le(0x08074b50, 4) + le(sum, 4) + le(packed.size.toLong(), 4) + le(data.size.toLong(), 4))
        central.write(le(0x02014b50, 4) + le(20, 2) + le(20, 2) + le(f.toLong(), 2) + le(method.toLong(), 2) + le(0, 4) + sizes(false) +
            le(name.size.toLong(), 2) + le(x.size.toLong(), 2) + le(0, 2) + le(0, 2) + le(0, 2) + le(0, 4) + le(at.toLong(), 4) + name + x)
        count++
    }
    fun add(name: String, data: String) = add(name.toByteArray(), data.toByteArray(), flags = 0x800)
    fun build(directory: Boolean = true): ByteArray {
        if (!directory) return out.toByteArray()
        val at = out.size() - base; val c = central.toByteArray()
        return out.toByteArray() + c + le(0x06054b50, 4) + le(0, 4) + le(count.toLong(), 2) + le(count.toLong(), 2) + le(c.size.toLong(), 4) + le(at.toLong(), 4) + le(0, 2)
    }
    companion object {
        fun le(v: Long, n: Int) = ByteArray(n) { if (it < 8) (v ushr 8 * it).toByte() else 0 }
        fun deflate(d: ByteArray): ByteArray { val z = Deflater(9, true); z.setInput(d); z.finish(); val o = ByteArrayOutputStream(); val b = ByteArray(8192); while (!z.finished()) o.write(b, 0, z.deflate(b)); return o.toByteArray() }
    }
}

/** Номера - грабли из docs/research/formats.md, раздел 4.3. */
class BookZipTest {
    private val long = (1..3000).joinToString(" ") { "слово$it" }
    private fun BookZip.text(name: String) = String(read(find(name)!!))
    private fun reason(f: () -> Unit) = try { f(); null } catch (e: BookError) { e.reason }

    @Test fun plain() {
        val b = RawZip().add("OEBPS/a.xhtml", "один").add("dir/", "").add("b.txt", long).build()
        val f = File.createTempFile("zip", null).also { it.writeBytes(b) }
        try {
            for (z in listOf(BookZip(b), BookZip(f))) z.use {
                assertEquals(listOf("OEBPS/a.xhtml", "b.txt"), it.entries.map { e -> e.name })
                assertEquals("один", it.text("OEBPS/a.xhtml")); assertEquals(long, it.text("b.txt")); assertFalse(it.damaged)
                assertEquals("один", it.text("OEBPS/text/../a.xhtml")); assertEquals("один", it.text("oebps/A.XHTML")); assertNull(it.find("c.txt"))
            }
        } finally { f.delete() }
    }

    @Test fun g17_names() {
        val cyr = "Книга Ёлка.fb2"; val dos = cyr.toByteArray(charset("IBM866"))
        val sum = CRC32().also { it.update(dos) }.value
        val unicode = RawZip.le(0x7075, 2) + RawZip.le(5L + cyr.toByteArray().size, 2) + byteArrayOf(1) + RawZip.le(sum, 4) + cyr.toByteArray()
        val stale = RawZip.le(0x7075, 2) + RawZip.le(6, 2) + byteArrayOf(1) + RawZip.le(sum + 1, 4) + "x".toByteArray()
        fun name(raw: ByteArray, flags: Int = 0, extra: ByteArray = ByteArray(0)) = BookZip(RawZip().add(raw, ByteArray(1), flags, extra = extra).build()).entries.single().name
        assertEquals(cyr, name(cyr.toByteArray(), 0x800))
        assertEquals(cyr, name(dos))
        assertEquals("поле важнее", cyr, name("?????.fb2".toByteArray().let { dos }, extra = unicode))
        assertEquals("чужая сумма: имя переписали, поле старое", cyr, name(dos, extra = stale))
        assertEquals("utf-8 без флага", cyr, name(cyr.toByteArray()))
        assertEquals(cyr, name(cyr.toByteArray(charset("windows-1251")))); assertEquals(cyr, name(cyr.toByteArray(charset("KOI8-R"))))
        for (s in listOf("книга.txt", "сборник.txt", "война и мир.fb2")) { assertEquals(s, name(s.toByteArray(charset("windows-1251")))); assertEquals(s, name(s.toByteArray(charset("IBM866")))) }
        assertEquals("a/b.fb2", name("a\\b.fb2\u0000".toByteArray()))
    }

    @Test fun g18_truncated() {
        for (tail in listOf(false, true)) {
            val b = RawZip().add("a.txt".toByteArray(), "целая".toByteArray(), tail = tail).add("b.fb2".toByteArray(), long.toByteArray(), tail = tail).build()
            BookZip(b.copyOf(b.size * 7 / 10)).use { z ->
                assertTrue(z.damaged); assertEquals("целая", z.text("a.txt"))
                val t = z.text("b.fb2"); assertTrue("${t.length}", t.length > long.length / 2 && long.startsWith(t.dropLast(1)))
            }
        }
    }

    @Test fun g19_badCrcAndGarbage() {
        val b = RawZip().add("a.txt".toByteArray(), long.toByteArray(), crc = 5).add("b.txt", "второй").build()
        BookZip(b).use { z -> assertFalse(z.damaged); assertEquals(long, z.text("a.txt")); assertTrue(z.damaged); assertEquals("второй", z.text("b.txt")) }
        // середина сжатых данных испорчена: остается то, что до порчи
        val c = RawZip().add("a.txt", long).add("b.txt", "второй").build(); for (i in 5000..5040) c[i] = -1
        BookZip(c).use { z -> val t = z.text("a.txt"); assertTrue(z.damaged); assertTrue(long.startsWith(t.take(1000)) && t.length > 1000); assertEquals("второй", z.text("b.txt")) }
    }

    @Test fun g20_junkBeforeAndAfter() {
        for (p in listOf(byteArrayOf(-17, -69, -65), ByteArray(3000) { 7 })) {
            val b = RawZip().prefix(p).add("a.txt", "один").add("b.txt", long).build()
            for (x in listOf(b, b + ByteArray(500))) BookZip(x).use { z -> assertFalse(z.damaged); assertEquals("один", z.text("a.txt")); assertEquals(long, z.text("b.txt")) }
        }
    }

    @Test fun g21_storedWithTailAndZip64() {
        val inner = RawZip().add("x.txt", "внутри").build()   // подписи PK внутри данных без сжатия
        val r = RawZip().add("in.zip".toByteArray(), inner, method = 0, tail = true).add("a.txt".toByteArray(), "один".toByteArray(), method = 0, tail = true).add("b.txt".toByteArray(), long.toByteArray(), zip64 = true)
        for (dir in listOf(true, false)) BookZip(r.build(dir)).use { z ->
            assertEquals(!dir, z.damaged); assertEquals(listOf("in.zip", "a.txt", "b.txt"), z.entries.map { it.name })
            assertArrayEquals(inner, z.read(z.find("in.zip")!!)); assertEquals("один", z.text("a.txt")); assertEquals(long, z.text("b.txt"))
            z.nested(z.find("in.zip")!!).use { assertEquals("внутри", it.text("x.txt")) }
        }
    }

    @Test fun noDirectory() {
        for (tail in listOf(true, false)) BookZip(RawZip().add("a.txt".toByteArray(), long.toByteArray(), tail = tail).add("b.txt".toByteArray(), "два".toByteArray(), tail = tail).build(false)).use { z ->
            assertTrue(z.damaged); assertEquals(long, z.text("a.txt")); assertEquals("два", z.text("b.txt"))
        }
        // каталог есть, но его середина испорчена
        val b = RawZip().add("a.txt", "один").add("b.txt", "два").build(); val cd = String(b, Charsets.ISO_8859_1).lastIndexOf("PK\u0001\u0002"); b[cd] = 0
        BookZip(b).use { z -> assertTrue(z.damaged); assertEquals("два", z.text("b.txt")) }
        // смещение записи в каталоге неверное
        val c = RawZip().add("a.txt", "один").add("b.txt", "два").build(); c[String(c, Charsets.ISO_8859_1).lastIndexOf("PK\u0001\u0002") + 42] = 5
        BookZip(c).use { z -> assertEquals("два", z.text("b.txt")); assertTrue(z.damaged) }
        for (x in listOf(ByteArray(0), ByteArray(100), "PK".toByteArray(), byteArrayOf(80, 75, 3, 4))) BookZip(x).use { assertTrue(it.entries.isEmpty()) }
    }

    @Test fun g15_encryptedAndForeignMethods() {
        val z = BookZip(RawZip().add("a.txt".toByteArray(), ByteArray(20), flags = 1).add("b.txt".toByteArray(), ByteArray(20), method = 12).add("c.txt".toByteArray(), ByteArray(20), flags = 1, method = 99).build())
        assertEquals(listOf(true, false, true), z.entries.map { it.encrypted })
        assertEquals(BookError.Reason.PASSWORD, reason { z.read(z.entries[0]) })
        assertEquals(BookError.Reason.UNSUPPORTED, reason { z.read(z.entries[1]) })
        assertNull("картинки без ошибок", z.head(z.entries[0], 100)); assertNull(z.head(z.entries[1], 100))
    }

    @Test fun g24_bomb() {
        val zeros = object : java.io.InputStream() { override fun read() = 0 }
        val o = ByteArrayOutputStream(); val d = java.util.zip.DeflaterOutputStream(o, Deflater(9, true)); val buf = ByteArray(1 shl 20)
        repeat(1024) { zeros.read(buf); d.write(buf) }; d.close()
        // метод 8, данные уже сжаты: собираем как метод 0 и меняем номер метода в обоих заголовках
        val b = RawZip().add("a.txt".toByteArray(), o.toByteArray(), method = 0).add("ok.txt", "живой").build(); b[8] = 8; b[String(b, Charsets.ISO_8859_1).indexOf("PK\u0001\u0002") + 10] = 8
        BookZip(b, limit = 10L shl 20).use { z ->
            assertEquals(BookError.Reason.TOO_BIG, reason { z.read(z.entries[0]) })
            assertEquals(100, z.head(z.entries[0], 100)!!.size); assertEquals("живой", z.text("ok.txt"))
        }
        // предел общий на все записи архива
        val many = RawZip(); repeat(5) { many.add("$it.txt".toByteArray(), ByteArray(1000)) }
        BookZip(many.build(), limit = 4500).use { z -> repeat(4) { z.read(z.entries[it]) }; assertEquals(BookError.Reason.TOO_BIG, reason { z.read(z.entries[4]) })
            assertEquals("повторное чтение предел не тратит", 1000, z.read(z.entries[0]).size) }
        // в память целиком идет не больше четверти кучи, остальное только потоком
        BookZip(b).use { z -> assertEquals(BookError.Reason.TOO_BIG, reason { z.read(z.entries[0]) }); assertEquals("живой", z.text("ok.txt")) }
    }

    @Test fun headReadsPrefix() {
        BookZip(RawZip().add("b.txt", long).build()).use { z ->
            val e = z.entries.single()
            assertArrayEquals(long.toByteArray().copyOf(100), z.head(e, 100)); assertArrayEquals(long.toByteArray(), z.head(e, 1 shl 20))
            val o = ByteArrayOutputStream(); assertEquals(long.toByteArray().size.toLong(), z.copy(e, o)); assertArrayEquals(long.toByteArray(), o.toByteArray())
        }
    }

    @Test fun gzip() {
        val o = ByteArrayOutputStream(); java.util.zip.GZIPOutputStream(o).use { it.write(long.toByteArray()) }; val b = o.toByteArray()
        val out = ByteArrayOutputStream(); assertFalse(BookZip.gunzip(b.inputStream(), out)); assertEquals(long, out.toString())
        val cut = ByteArrayOutputStream(); assertTrue(BookZip.gunzip(b.copyOf(b.size * 7 / 10).inputStream(), cut)); assertTrue(cut.size() > long.length / 2)
        assertEquals(BookError.Reason.TOO_BIG, reason { BookZip.gunzip(b.inputStream(), ByteArrayOutputStream(), 1000) })
        // разжиматель держит память вне кучи, поэтому поток закрывается при любом исходе
        for ((n, x) in listOf("целый" to b, "оборван" to b.copyOf(b.size / 2), "большой" to b)) {
            var closed = false; val i = object : java.io.ByteArrayInputStream(x) { override fun close() { closed = true } }
            try { BookZip.gunzip(i, ByteArrayOutputStream(), if (n == "большой") 1000 else BookZip.LIMIT) } catch (e: BookError) { assertEquals("большой", n) }
            assertTrue(n, closed)
        }
    }

    /** Сбой при закрытии файла не оставляет времянку и не мешает закрыть остальное. */
    @Test fun closeFailureStillCleans() {
        val f = File.createTempFile("zip", ".tmp"); f.writeBytes(RawZip().add("a.txt", long).build())
        val raf = object : java.io.RandomAccessFile(f, "r") { override fun close() { super.close(); throw java.io.IOException("close") } }
        val more = File.createTempFile("zip", ".tmp")
        BookPlace(BookFormat.TXT, f, "a.txt", BookZip(FileBytes(raf), null, BookZip.LIMIT, null, f)).also { it.temps += more }.close()
        assertFalse(f.exists()); assertFalse(more.exists())
    }

    /** Вложенный архив живет во временном файле со своим именем и уходит вместе с ним. */
    @Test fun nestedInTempFile() {
        val dir = java.nio.file.Files.createTempDirectory("zip").toFile()
        try {
            val inner = RawZip().add("b.txt", "внутри").build(); val b = RawZip().add("../../in.zip".toByteArray(), inner).add("big.txt", long).build()
            BookZip(b, tmp = dir).use { z ->
                z.nested(z.entries[0]).use { n -> assertEquals("внутри", n.text("b.txt")); assertTrue(dir.list()!!.single().let { it.startsWith("book") && it.endsWith(".fb2") }) }
                assertEquals(0, dir.list()!!.size)
                val t = z.temp(z.entries[1]); assertEquals(long, t.readText()); assertEquals(dir, t.parentFile); t.delete()
            }
            BookZip(b, 100, dir).use { z -> assertEquals(BookError.Reason.TOO_BIG, reason { z.temp(z.entries[1]) }) }
            assertEquals("недописанное убрано", 0, dir.list()!!.size)
        } finally { dir.deleteRecursively() }
    }

    /** Подписи без конца: время по размеру файла, а не по квадрату. */
    @Test(timeout = 20_000) fun hostileArchives() {
        fun local(flags: Int, method: Int) = RawZip.le(0x04034b50, 4) + RawZip.le(20, 2) + RawZip.le(flags.toLong(), 2) + RawZip.le(method.toLong(), 2) + ByteArray(16) + RawZip.le(1, 2) + RawZip.le(0, 2)
        fun fill(size: Int, piece: ByteArray) = ByteArray(size) { piece[it % piece.size] }
        // заголовок и битый поток, заголовок и пустые блоки без сжатия до самого конца, одни подписи
        val bad = local(8, 8) + "a".toByteArray() + byteArrayOf(-1, -1); val stored = local(8, 8) + "a".toByteArray() + byteArrayOf(0, 0, 0, -1, -1)
        for (p in listOf(bad, stored, RawZip.le(0x04034b50, 4), RawZip.le(0x08074b50, 4), local(8, 0) + "a".toByteArray())) BookZip(RawZip.le(0x04034b50, 4) + fill(5 shl 20, p)).use { z -> assertTrue(z.damaged); assertTrue("${z.entries.size}", z.entries.size <= 65_000) }
        // записей больше предела, у каждой заголовок не на месте
        val many = RawZip(); repeat(70_000) { many.add("$it".toByteArray(), ByteArray(0), method = 0) }
        val b = many.build(); val s = String(b, Charsets.ISO_8859_1); var at = s.indexOf("PK\u0001\u0002"); while (at >= 0) { b[at + 42] = 3; at = s.indexOf("PK\u0001\u0002", at + 4) }
        BookZip(b).use { z -> assertEquals(65_000, z.entries.size); assertTrue(z.damaged); z.entries.forEach { z.head(it, 10) } }
    }

    /** Имена, одинаковые только после приведения пути: каждая запись открывается своя. */
    @Test fun dotNames() = BookZip(RawZip().add("a.txt", "первая").add("./a.txt", "вторая").add("d/../a.txt", "третья").build()).use { z ->
        assertEquals(listOf("первая", "вторая", "третья"), z.entries.map { z.text(it.name) })
        for ((n, t) in listOf("a.txt" to "первая", "./a.txt" to "вторая")) assertEquals(t, BookFormats.open(z, n) { b, e -> String(b.read(e)) })
        assertEquals("третья", z.text("x/../a.txt"))
    }

    /** Две записи с одним именем: у каждой свое, поздняя держит имя. */
    @Test fun sameNames() = BookZip(RawZip().add("a.fb2", "старая").add("a.fb2", "новая").add("a.fb2", "третья").build()).use { z ->
        assertEquals(3, z.entries.map { it.name }.toSet().size); assertEquals("третья", z.text("a.fb2")); assertEquals(listOf("старая", "новая", "третья"), z.entries.map { z.text(it.name) })
    }

    /** Сто порч: текст или BookError, без других исключений и без зависаний. */
    @Test fun g53_randomDamage() {
        val src = RawZip().add("a.txt", long).add("b.txt".toByteArray(), "два".toByteArray(), tail = true).add("c.txt".toByteArray(), long.toByteArray(), method = 0, zip64 = true).build(); val r = java.util.Random(3)
        repeat(500) { i ->
            val b = src.copyOf(if (i % 3 == 0) r.nextInt(src.size) + 1 else src.size); repeat(1 + i % 7) { b[if (i % 2 == 0) r.nextInt(b.size) else maxOf(0, b.size - 1 - r.nextInt(300))] = r.nextInt(256).toByte() }
            try { BookZip(b, 1 shl 20).use { z -> z.entries.forEach { e -> z.head(e, 50); z.read(e) } } } catch (e: BookError) { } catch (e: Throwable) { fail("$i: $e ${e.stackTrace.take(4)}") }
        }
    }

    /** Место кончилось: к проверке его мог освободить кто то другой, поэтому верим и самой ошибке. */
    @Test fun noSpaceByMessage() {
        fun why(s: String) = try { BookZip.toTemp(null) { throw java.io.IOException(s) }; null } catch (e: BookError) { e.reason }
        assertEquals(BookError.Reason.NO_SPACE, why("write failed: ENOSPC (No space left on device)")); assertEquals(BookError.Reason.DAMAGED, why("read"))
    }
}
