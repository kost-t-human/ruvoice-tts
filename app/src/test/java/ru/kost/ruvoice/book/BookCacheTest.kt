package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun doc(text: String = "Слово[1] дальше.") = BookDoc(
        "Т", "А Б", "ru",
        listOf(Chapter("Г1", listOf(
            Para(ParaKind.TEXT, text, listOf(StyleSpan(0, 3, Style.ITALIC), StyleSpan(4, 6, Style.BOLD)), listOf(NoteRef(8, "n1", "[1]")), 0),
            Para(ParaKind.IMAGE, "", emptyList(), emptyList(), text.length + 1))),
            Chapter("Г2", listOf(Para(ParaKind.POEM, "стих", emptyList(), emptyList(), text.length + 2)), level = 2, part = true)),
        mapOf("n1" to listOf(Para(ParaKind.TEXT, "Сноска.", emptyList(), emptyList(), 0))),
        byteArrayOf(1, 2, 3, -1), printed = listOf(PrintPage("vi", 0), PrintPage("1", 7)), glossary = listOf(Term("аз", "Буква."), Term("буки", "Вторая\nбуква.")),
    )

    @Test fun roundTrip() {
        val f = tmp.newFile(); val d = doc()
        BookCache.write(d, f)
        assertEquals(d, BookCache.read(f))
        assertFalse(BookCache.read(f)!!.chess); d.chessKnown = null
        val party = doc().also { it.chessKnown = true }; BookCache.write(party, f); assertTrue("из файла, а не заново", BookCache.read(f)!!.chess)
        assertFalse(BookCache.read(f)!!.torn); BookCache.write(doc().also { it.torn = true }, f); assertTrue("обрезок помнится", BookCache.read(f)!!.torn)
    }

    @Test fun concurrentWritesSameKey() {
        val f = tmp.newFile("book.bin"); val a = doc(); val b = doc("ж".repeat(200_000))
        val errs = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val ts = listOf(a, b).map { d -> Thread { try { repeat(50) {
            BookCache.write(d, f)
            val r = BookCache.read(f)
            if (r != a && r != b) throw AssertionError("null or mix")
        } } catch (e: Throwable) { errs.add(e) } } }
        ts.forEach { it.start() }; ts.forEach { it.join() }
        assertEquals(emptyList<Throwable>(), errs.toList())
        assertEquals(listOf("book.bin"), tmp.root.list()!!.toList())
    }

    @Test fun noCoverRoundTrip() {
        val f = tmp.newFile(); val d = doc().copy(cover = null)
        BookCache.write(d, f)
        assertEquals(d, BookCache.read(f))
    }

    @Test fun longStringRoundTrip() {
        val f = tmp.newFile(); val d = doc("ж".repeat(70_000))
        BookCache.write(d, f)
        assertEquals(d, BookCache.read(f))
    }

    @Test fun wrongVersionGivesNull() {
        val f = tmp.newFile(); BookCache.write(doc(), f)
        val b = f.readBytes(); b[3] = (b[3] + 1).toByte(); f.writeBytes(b)
        assertNull(BookCache.read(f))
    }

    @Test fun truncatedGivesNull() {
        val f = tmp.newFile(); BookCache.write(doc(), f)
        val b = f.readBytes(); f.writeBytes(b.copyOf(b.size / 2))
        assertNull(BookCache.read(f))
    }

    @Test fun staleParserVersionGivesNull() {
        val f = tmp.newFile(); BookCache.write(doc(), f, BookParser.VERSION + 1)
        assertNull(BookCache.read(f))
    }

    @Test fun badLengthGivesNull() {
        val f = tmp.newFile(); BookCache.write(doc(), f)
        val b = f.readBytes()
        // после двух int версий идет длина заголовка title
        b[8] = 0x7F; b[9] = -1; b[10] = -1; b[11] = -1
        f.writeBytes(b)
        assertNull(BookCache.read(f))
    }

    @Test fun noTmpLeftAfterWrite() {
        val f = tmp.newFile(); BookCache.write(doc(), f)
        assertEquals(false, java.io.File(f.path + ".tmp").exists())
    }

    @Test fun missingFileGivesNull() = assertNull(BookCache.read(java.io.File(tmp.root, "none.bin")))

    /** Один кэш на книгу: файл с другим содержимым вытесняет старый, чужих не трогает. */
    @Test fun oneCacheFilePerUri() {
        val dir = tmp.newFolder()
        val a = BookCache.file(dir, "u", "aa"); val b = BookCache.file(dir, "u", "bb"); val other = BookCache.file(dir, "v", "aa")
        assertEquals(3, setOf(a, b, other).size)
        for (f in listOf(a, other, b)) BookCache.put(f, doc())
        assertEquals(setOf(b, other), dir.listFiles()!!.toSet())
        assertEquals(doc(), BookCache.read(b))
        BookCache.delete(dir, "u")
        assertEquals(setOf(other), dir.listFiles()!!.toSet())
    }

    /** Картинка карточки у каждой книги своя: новый кэш ее не вытесняет, с книгой она уходит. */
    @Test fun artLivesWithBook() {
        val dir = tmp.newFolder(); val a = BookCache.art(dir, "u"); val other = BookCache.art(dir, "v")
        for (f in listOf(a, other)) f.writeText("jpeg")
        BookCache.put(BookCache.file(dir, "u", "aa"), doc()); assertEquals(true, a.exists())
        BookCache.delete(dir, "u")
        assertEquals(setOf(other), dir.listFiles()!!.toSet())
    }

    @Test fun imagesSurviveCache() {
        val f = tmp.newFile(); val d = doc().copy(images = mapOf(9 to ImageRef("#i1", "Рис", decorative = true), 20 to ImageRef("OEBPS/a.png", "Он сказал: \"да\"\nи ушел \uD83D\uDE00")))
        BookCache.write(d, f)
        assertEquals(d.images, BookCache.read(f)!!.images)
        assertNotEquals(d, d.copy(images = emptyMap()))
    }
}
