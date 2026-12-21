package ru.kost.ruvoice.player

import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BookFilesDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val src = File(ctx.cacheDir, "test-books/t.fb2")
    private val dirs = listOf(File(ctx.filesDir, "books"), File(ctx.cacheDir, "books"))
    private lateinit var before: Set<File>
    private fun files() = dirs.flatMap { it.listFiles().orEmpty().toList() }.toSet()

    @Before fun remember() { before = files() }
    @After fun cleanup() { src.delete(); (files() - before).forEach { it.delete() } }

    private fun uri(): Uri = FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", src)
    private fun book(title: String, text: String) =
        "<FictionBook><description><title-info><book-title>$title</book-title><lang>ru</lang></title-info></description><body><section><p>$text</p></section></body></FictionBook>"

    @Test fun copiesWithoutPermission() {
        src.parentFile!!.mkdirs(); src.writeBytes(ByteArray(1000) { (it * 7).toByte() })
        val r = BookFiles.persist(ctx, uri())
        assertEquals("file", r.scheme)
        assertEquals(File(ctx.filesDir, "books").canonicalPath, File(r.path!!).parentFile!!.canonicalPath)
        assertArrayEquals(src.readBytes(), File(r.path!!).readBytes())
    }

    @Test fun persistIdempotent() {
        val f = File(ctx.filesDir, "books/idem.txt"); f.parentFile!!.mkdirs(); f.writeText("x")
        val u = Uri.fromFile(f)
        assertEquals(u, BookFiles.persist(ctx, u))
        assertEquals(1, f.parentFile!!.listFiles { x -> x.name.startsWith("idem") }!!.size)
    }

    /** Другая книга той же длины по тому же uri (Telegram переиспользует путь): открыта она, кэш разобран заново, старого
     * кэша не осталось. */
    @Test fun otherBookAtSameUri() {
        src.parentFile!!.mkdirs()
        src.writeText(book("Книга А", "Первая."))
        val a = BookFiles.load(ctx, uri(), null)
        assertEquals("Книга А", a.doc.title)
        src.writeText(book("Книга Б", "Вторая."))
        val b = BookFiles.load(ctx, uri(), null)
        assertEquals("тот же файл копии", a.uri, b.uri)
        assertEquals("Книга Б", b.doc.title)
        assertEquals("Вторая.", b.doc.chapters.last().paras.last().text)
        assertEquals("копия и один кэш, времянок нет", 2, (files() - before).size)
    }

    /** Содержимое сменилось, а uri, размер и время файла те же: кэш по ним подмену не заметил бы. */
    @Test fun otherContentSameSizeAndTime() {
        src.parentFile!!.mkdirs(); src.writeText(book("Книга А", "Первая."))
        val a = BookFiles.load(ctx, uri(), null)
        val copy = File(a.uri.path!!); val size = copy.length()
        assertTrue(copy.setLastModified(1_700_000_000_000L))
        assertEquals("Книга А", BookFiles.load(ctx, a.uri, null).doc.title)   // кэш с этим временем
        copy.writeText(book("Книга Б", "Вторая."))
        assertTrue(copy.setLastModified(1_700_000_000_000L))
        assertEquals(size, copy.length()); assertEquals(1_700_000_000_000L, copy.lastModified())
        assertEquals("Книга Б", BookFiles.load(ctx, a.uri, null).doc.title)
        BookFiles.delete(ctx, a.uri)
        assertEquals("удалены и копия, и все кэши книги", before, files())
    }

    /** Из списка последних книг uri уже свой: копия та же, даже если по исходному uri лежит другое. */
    @Test fun recentDoesNotCopy() {
        src.parentFile!!.mkdirs()
        src.writeText(book("Книга А", "Первая."))
        val a = BookFiles.load(ctx, uri(), null)
        val at = File(a.uri.path!!).lastModified()
        src.writeText(book("Книга Б", "Вторая."))
        val again = BookFiles.load(ctx, a.uri, "Книга А")
        assertEquals(a.uri, again.uri)
        assertEquals("Книга А", again.doc.title)
        assertEquals(at, File(a.uri.path!!).lastModified())
    }

    /** txt без своего названия называется именем файла у отправителя, а не именем копии. */
    @Test fun txtTitleFromSenderName() {
        val txt = File(src.parentFile, "Моя книга.txt")
        try {
            txt.parentFile!!.mkdirs(); txt.writeText("Первая строка.")
            val r = BookFiles.load(ctx, FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", txt), null)
            assertEquals("Моя книга", r.doc.title)
            dirs[1].listFiles()!!.filter { it !in before }.forEach { it.delete() }   // система почистила кэш
            assertEquals("Моя книга", BookFiles.load(ctx, r.uri, "Моя книга").doc.title)
        } finally { txt.delete() }
    }

    @Test fun deleteRemovesCopyAndCache() {
        src.parentFile!!.mkdirs(); src.writeText(book("Книга А", "Первая."))
        val a = BookFiles.load(ctx, uri(), null)
        BookFiles.delete(ctx, a.uri)
        assertEquals(before, files())
        assertTrue("исходный файл цел", src.exists())
    }
}
