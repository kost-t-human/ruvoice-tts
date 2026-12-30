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
import java.io.IOException
import java.util.Base64
import java.util.Random
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Обложка для списка книг: та же, что у разобранной книги, но без разбора, и память о миниатюрах. */
class BookCoverTest {
    /** Файл из памяти: считает прочитанное; [bad] - с этого места не читается. */
    private class Tape(val b: ByteArray, val bad: Long = Long.MAX_VALUE) : BookBytes {
        var read = 0L; var onRead = {}
        override val length get() = b.size.toLong()
        override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int {
            onRead(); if (pos + len > bad) throw IOException("вынули карту")
            val n = minOf(len.toLong(), length - pos).coerceAtLeast(0).toInt(); System.arraycopy(this.b, pos.toInt(), b, off, n); read += n; return n
        }
        override fun close() {}
    }
    private fun cover(b: ByteArray) = BookCover.read(Tape(b))
    private fun noise(n: Int) = ByteArray(n).also { Random(n.toLong()).nextBytes(it) }
    private fun zip(vararg files: Pair<String, ByteArray>) = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> for ((n, b) in files) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } } }.toByteArray()
    private fun gz(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

    private val pic = MobiMake.png
    private fun fb2(cover: String? = "c.png", text: String = "Текст.", bins: List<Pair<String, ByteArray>> = listOf("a.png" to noise(3000), "c.png" to pic), p: String = "") =
        ("<?xml version=\"1.0\" encoding=\"utf-8\"?><${p}FictionBook><${p}description><${p}title-info><${p}book-title>К</${p}book-title>" + (if (cover == null) "" else "<${p}coverpage><${p}image l:href=\"#$cover\"/></${p}coverpage>") +
            "</${p}title-info></${p}description><${p}body><${p}section><${p}p>$text</${p}p></${p}section></${p}body>" + bins.joinToString("") { (n, b) -> "<binary id=\"$n\" content-type=\"image/png\">${Base64.getMimeEncoder().encodeToString(b)}</binary>" } + "</${p}FictionBook>").toByteArray()
    private fun epub(meta: String, item: String = "<item id=\"cov\" href=\"i/%D0%BE.png\"/>", vararg more: Pair<String, ByteArray>) = zip("mimetype" to "application/epub+zip".toByteArray(), "META-INF/container.xml" to "<container/>".toByteArray(),
        "O/t.xhtml" to "<html><body><p>Текст.</p></body></html>".toByteArray(), "O/b.opf" to "<package><metadata>$meta</metadata><manifest>$item<item id=\"t\" href=\"t.xhtml\"/></manifest><spine><itemref idref=\"t\"/></spine></package>".toByteArray(), "O/i/о.png" to pic, *more)

    @Test fun fb2Named() {
        for (b in listOf(fb2(), fb2(p = "fb:"), fb2(cover = "C.PNG"))) { assertArrayEquals(pic, cover(b)); assertArrayEquals("та же, что у книги", BookParser.parse(b, "a.fb2").cover, cover(b)) }
        assertNull("не названа", cover(fb2(cover = null))); assertNull("названа, а картинки нет", cover(fb2(cover = "нет.png")))
        assertArrayEquals("оборван на обложке", pic, cover(fb2().let { it.copyOf(it.size - "</binary></FictionBook>".length) }))
    }

    /** Обложка не названа: первая крупная картинка по порядку в тексте, мелкие пропускаются. */
    @Test fun firstPicture() {
        fun look(b: ByteArray) = BookCover.look(Tape(b))
        val small = pic.copyOf().also { for (i in 16..23) it[i] = 0; it[19] = 20; it[23] = 20 }; val other = pic + ByteArray(5)
        val b = fb2(cover = null, text = "Т</p><image l:href=\"#s.png\"/><image l:href=\"#C.png\"/><image l:href=\"#o.png\"/><p>.", bins = listOf("o.png" to other, "s.png" to small, "c.png" to pic))
        look(b)!!.run { assertArrayEquals(pic, bytes); assertFalse(named) }; look(fb2())!!.run { assertArrayEquals(pic, bytes); assertTrue(named) }; assertArrayEquals(pic, look(zip("a.fb2" to b))!!.bytes)
        assertNull("картинок нет", look(fb2(cover = null))); assertNull("одни мелкие", look(fb2(cover = null, text = "Т</p><image l:href=\"#s.png\"/><p>.", bins = listOf("s.png" to small))))
        val page = "<html><body><img src=\"i/s.png\"/><p>Т</p><img alt=\"a\" src=\"i/%D0%BE.png\"/></body></html>".toByteArray()
        fun book(vararg more: Pair<String, ByteArray>) = zip("mimetype" to "application/epub+zip".toByteArray(), "META-INF/container.xml" to "<container/>".toByteArray(), "O/b.opf" to "<package><manifest><item id=\"t\" href=\"t.xhtml\"/></manifest><spine><itemref idref=\"t\"/></spine></package>".toByteArray(), *more)
        look(book("O/t.xhtml" to page, "O/i/s.png" to small, "O/i/о.png" to pic))!!.run { assertArrayEquals(pic, bytes); assertFalse(named) }; assertNull(look(book("O/t.xhtml" to page)))
        look(MobiMake.mobi(MobiMake.Part("<html><body><p>Текст.</p></body></html>".toByteArray(), images = listOf(small, pic))))!!.run { assertArrayEquals(pic, bytes); assertFalse(named) }
    }

    /** Картинки после обложки не читаются. */
    @Test fun fb2StopsAtCover() {
        val t = Tape(fb2(bins = listOf("c.png" to pic, "a.png" to noise(4_000_000))))
        assertArrayEquals(pic, BookCover.read(t)); assertTrue("${t.read}", t.read < 400_000)
    }

    @Test fun epubNamed() {
        val meta = "<meta name=\"cover\" content=\"cov\"/>"
        assertArrayEquals(pic, cover(epub(meta))); assertArrayEquals(BookParser.parse(epub(meta), "a.epub").cover, cover(epub(meta)))
        assertArrayEquals("epub 3", pic, cover(epub("", "<item id=\"x\" properties=\"cover-image\" href=\"i/о.png\"/>")))
        assertNull("не названа", cover(epub(""))); assertNull("страница, а не картинка", cover(epub("<meta name=\"cover\" content=\"t\"/>")))
        val t = Tape(epub(meta, more = arrayOf("O/i/big.jpg" to noise(4_000_000)))); assertArrayEquals(pic, BookCover.read(t)); assertTrue("${t.read}", t.read < 400_000)
    }

    @Test fun mobiAndFb3() {
        val text = "<html><body><p>Текст.</p></body></html>".toByteArray()
        assertArrayEquals(pic, cover(MobiMake.mobi(MobiMake.Part(text, images = listOf(MobiMake.jpg, pic), cover = 1)))); assertNull(cover(MobiMake.mobi(MobiMake.Part(text, images = listOf(pic)))))
        fun rels(s: String) = "<Relationships>$s</Relationships>".toByteArray()
        val book = "<Relationship Id=\"b\" Type=\"x/Book\" Target=\"fb3/description.xml\"/>"; val body = arrayOf("fb3/body.xml" to "<fb3-body/>".toByteArray(), "fb3/img/cover.png" to pic)
        assertArrayEquals(pic, cover(zip("_rels/.rels" to rels("<Relationship Id=\"c\" Type=\"x/thumbnail\" Target=\"/fb3/img/cover.png\"/>$book"), *body)))
        assertArrayEquals("по картинке текста", pic, cover(zip("_rels/.rels" to rels(book), "fb3/_rels/body.xml.rels" to rels("<Relationship Id=\"i\" Type=\"x/image\" Target=\"img/cover.png\"/>"), *body)))
    }

    /** Обертки снимаются, времянок не остается. */
    @Test fun wrapped() {
        val dir = java.nio.file.Files.createTempDirectory("cover").toFile()
        try {
            for ((n, b) in listOf("fb2.zip" to zip("a.fb2" to fb2()), "gz" to gz(fb2()), "zip в zip" to zip("a.zip" to zip("a.fb2" to fb2())), "epub в zip" to zip("a.epub" to epub("<meta name=\"cover\" content=\"cov\"/>"))))
                assertArrayEquals(n, pic, BookCover.read(Tape(b), dir))
            assertNull("книг две", BookCover.read(Tape(zip("a.fb2" to fb2(), "b.fb2" to fb2())), dir))
            assertEquals(0, dir.list()!!.size)
        } finally { dir.deleteRecursively() }
    }

    @Test fun notBooks() {
        for (b in listOf(ByteArray(0), "Просто текст.".toByteArray(), noise(5000), epub("").copyOf(300), "{\\rtf1 текст}".toByteArray(), "%PDF-1.4".toByteArray())) assertNull(cover(b))
    }

    /** Файл не прочелся или чтение отменили - это не "обложки нет". */
    @Test fun brokenReadIsNotAnswer() {
        for (b in listOf(fb2(text = "Слово. ".repeat(20_000)), epub("<meta name=\"cover\" content=\"cov\"/>", more = arrayOf("O/i/big.jpg" to noise(400_000)))))
            try { BookCover.read(Tape(b, bad = 100_000)); fail() } catch (e: IOException) { }
        val t = Tape(fb2(text = "Слово. ".repeat(200_000))); t.onRead = { if (t.read > 100_000) Thread.currentThread().interrupt() }
        try { BookCover.read(t); fail() } catch (e: InterruptedException) { }
        assertFalse(Thread.interrupted()); assertTrue("${t.read}", t.read < 400_000)
    }

    private fun cached(limit: Long = 1 shl 20, test: (CoverCache, File) -> Unit) {
        val dir = java.nio.file.Files.createTempDirectory("cover").toFile()
        try { test(CoverCache(File(dir, "covers"), limit), File(dir, "covers")) } finally { dir.deleteRecursively() }
    }

    @Test fun cacheRemembers() = cached { c, dir ->
        var made = 0; fun get(key: String, b: ByteArray?) = c.get(key) { made++; b }
        assertArrayEquals(pic, get("а 10 1", pic)); assertArrayEquals(pic, get("а 10 1", null)); assertEquals(1, made)
        assertNull("файл заменили", get("а 10 2", null)); assertEquals(2, made)
        assertNull("обложки нет, и файл больше не читается", get("а 10 2", pic)); assertEquals(2, made)
        try { c.get("б") { throw IOException() }; fail() } catch (e: IOException) { }
        assertArrayEquals("сбой не запомнен", pic, get("б", pic))
        dir.listFiles()!!.forEach { it.writeBytes(ByteArray(0)) }
        assertArrayEquals("недописанный файл не в счет", pic, get("б", pic))
    }

    /** Давно не нужные уходят первыми, показанная снова остается. */
    @Test fun cacheIsLimited() = cached(limit = 60_000) { c, dir ->
        val b = noise(1000)
        for (i in 1..100) { c.get("$i") { b } }
        val old = System.currentTimeMillis() - 10 * 24 * 3600_000L
        dir.listFiles()!!.forEach { it.setLastModified(old) }
        c.get("1") { fail(); null }; c.get("101") { b }
        val n = dir.list()!!.size; assertTrue("$n", n in 20..40)
        c.get("1") { fail(); null }
    }
}
