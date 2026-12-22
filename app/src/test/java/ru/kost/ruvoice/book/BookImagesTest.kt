package ru.kost.ruvoice.book

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BookImagesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val png = byteArrayOf(-119, 80, 78, 71, 1, 2, 3, 4)
    private fun b64(b: ByteArray) = java.util.Base64.getMimeEncoder().encodeToString(b)
    private fun fb2(n: Int = 2) = ("""<?xml version="1.0" encoding="utf-8"?><FictionBook xmlns:l="http://www.w3.org/1999/xlink"><description><title-info/></description>
        <body><section><p>А.</p><image l:href="#i2"/></section></body>""" +
        (1..n).joinToString("") { """<binary id="i$it" content-type="image/png">${b64(png + it.toByte())}</binary>""" } + "</FictionBook>").toByteArray()

    private fun file(b: ByteArray) = tmp.newFile().also { it.writeBytes(b) }
    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo).use { z -> for ((n, c) in files) { z.putNextEntry(ZipEntry(n)); z.write(c); z.closeEntry() } }
        return bo.toByteArray()
    }

    @Test fun bytesFromFb2() {
        BookImageSource(file(fb2())).use { s ->
            assertArrayEquals(png + 2.toByte(), s.bytes(ImageRef("#i2", "")))
            assertNull(s.bytes(ImageRef("#нет", ""))); assertNull(s.bytes(ImageRef("", "")))
        }
    }

    @Test fun fb2IndexBuiltOnce() {
        BookImageSource(file(fb2(50))).use { s ->
            repeat(100) { assertArrayEquals(png + (it % 50 + 1).toByte(), s.bytes(ImageRef("#i${it % 50 + 1}", ""))) }
            assertEquals(1, s.indexPasses)
        }
    }

    @Test fun fb2ZipUnzippedOnce() {
        BookImageSource(file(zip("a.fb2" to fb2(5))), tmp.newFolder()).use { s ->
            repeat(10) { assertArrayEquals(png + 3.toByte(), s.bytes(ImageRef("#i3", ""))) }
            assertEquals(1, s.unzips); assertEquals(1, s.indexPasses)
        }
    }

    @Test fun fb2ZipBigGoesToTempFile() {
        val big = fb2(1) + ByteArray(9 shl 20) { 32 }
        val dir = tmp.newFolder()
        BookImageSource(file(zip("a.fb2" to big)), dir).use { s ->
            assertArrayEquals(png + 1.toByte(), s.bytes(ImageRef("#i1", "")))
            assertEquals(1, dir.listFiles()!!.size)
        }
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun bytesFromEpub() {
        val opf = """<package><manifest><item id="c" href="c.xhtml"/></manifest><spine><itemref idref="c"/></spine></package>"""
        val e = zip("OEBPS/c.xhtml" to "<html><body><p>Т.</p></body></html>".toByteArray(), "OEBPS/img/a.png" to png, "OEBPS/img/b.png" to byteArrayOf(9), "content.opf" to opf.toByteArray())
        BookImageSource(file(e)).use { s ->
            assertArrayEquals(png, s.bytes(ImageRef("OEBPS/img/a.png", "")))
            assertArrayEquals(byteArrayOf(9), s.bytes(ImageRef("OEBPS/img/b.png", "")))
            assertNull(s.bytes(ImageRef("OEBPS/img/нет.png", "")))
        }
    }

    @Test fun epubRandomAccessCp866AndNul() {
        val bo = ByteArrayOutputStream()
        ZipOutputStream(bo, charset("CP866")).use { z ->
            z.putNextEntry(ZipEntry("Картинки/а.png\u0000")); z.write(png); z.closeEntry()
            z.putNextEntry(ZipEntry("x.png")); z.write(byteArrayOf(7)); z.closeEntry()
        }
        BookImageSource(file(bo.toByteArray())).use { s ->
            assertArrayEquals(byteArrayOf(7), s.bytes(ImageRef("x.png", "")))
            assertArrayEquals(png, s.bytes(ImageRef("Картинки/а.png", "")))
        }
    }

    @Test fun spokenAlt() {
        fun a(s: String) = ImageRef("#i", s).spokenAlt()
        assertEquals("", a("")); assertEquals("", a("image4.jpg")); assertEquals("", a("Cover.JPEG")); assertEquals("", a("img_12")); assertEquals("", a("fig3")); assertEquals("", a("cover"))
        assertEquals("Карта мира", a("Карта мира")); assertEquals("Схема", a("Схема")); assertEquals("рис 4.png подпись", a("рис 4.png подпись"))
        assertEquals("", a("Рис1")); assertEquals("", a("Рисунок 3")); assertEquals("", a("Picture 2")); assertEquals("", a("C:\\Мои рисунки\\карта мира.png")); assertEquals("Рисунок 3. Лев", a("Рисунок 3. Лев"))
    }

    @Test fun closedReturnsNullAndOpensNothing() {
        val dir = tmp.newFolder()
        val s = BookImageSource(file(zip("a.fb2" to fb2(1))), dir)
        s.close()
        assertNull(s.bytes(ImageRef("#i1", ""))); assertNull(s.size(ImageRef("#i1", "")))
        assertEquals(0, s.indexPasses); assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun negativeSizeCached() {
        BookImageSource(file(fb2(1))).use { s ->
            repeat(5) { s.size(ImageRef("#i1", "")); s.size(ImageRef("#нет", "")) }
            assertEquals(2, s.sizeComputes)
        }
    }

    /** Нехватка памяти в size() где угодно: не наружу, до forgetOoms ответ не меняется, после него новая попытка, всего три. */
    @Test fun sizeOomHeldUntilForget() {
        for (where in listOf("bytes", "index", "size")) BookImageSource(file(fb2(1))).use { s ->
            val r = ImageRef("#i1", "")
            s.fault = { if (it == where) throw OutOfMemoryError("test") }
            repeat(5) { assertNull(s.size(r)) }
            assertEquals("$where: повтор без forgetOoms", 1, s.sizeComputes)
            s.forgetOoms()
            repeat(5) { assertNull(s.size(r)) }
            assertEquals("$where: сбой не забыт", 2, s.sizeComputes)
            repeat(8) { s.forgetOoms(); assertNull(s.size(r)) }
            assertEquals("$where: попыток не три", 3, s.sizeComputes)
        }
    }

    /** Нехватка памяти на проходе по fb2 считается раз на источник: одна попытка на верстку, три всего, а не на картинку. */
    @Test fun indexOomCountedPerSource() {
        BookImageSource(file(fb2(5))).use { s ->
            s.fault = { if (it == "index") throw OutOfMemoryError("test") }
            for (i in 1..5) assertNull(s.size(ImageRef("#i$i", "")))
            assertEquals(1, s.indexPasses)
            repeat(8) { s.forgetOoms(); for (i in 1..5) assertNull(s.size(ImageRef("#i$i", ""))) }
            assertEquals(3, s.indexPasses)
        }
    }

    /** Повтор после нехватки памяти на индексе не разжимает архив заново и не плодит временные файлы. */
    @Test fun indexOomKeepsOneTempFile() {
        val dir = tmp.newFolder()
        BookImageSource(file(zip("a.fb2" to fb2(1) + ByteArray(9 shl 20) { 32 })), dir).use { s ->
            var left = 2
            s.fault = { if (it == "index" && left-- > 0) throw OutOfMemoryError("test") }
            repeat(2) { assertNull(s.bytes(ImageRef("#i1", ""))); s.forgetOoms() }
            assertArrayEquals(png + 1.toByte(), s.bytes(ImageRef("#i1", "")))
            assertEquals(1, s.unzips); assertEquals(1, dir.listFiles()!!.size)
        }
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun cleanupStale() {
        val dir = tmp.newFolder()
        File(dir, "book123.fb2").writeText("x"); File(dir, "other.txt").writeText("y")
        BookImageSource.cleanupStale(dir)
        assertEquals(listOf("other.txt"), dir.list()!!.toList())
    }
}
