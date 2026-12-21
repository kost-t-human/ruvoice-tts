package ru.kost.ruvoice.player

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume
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
        src.parentFile!!.mkdirs(); src.writeText(book("Книга А", "Первая."))
        val r = BookFiles.load(ctx, uri(), null).uri
        assertEquals("file", r.scheme)
        assertEquals(File(ctx.filesDir, "books").canonicalPath, File(r.path!!).parentFile!!.canonicalPath)
        assertArrayEquals(src.readBytes(), File(r.path!!).readBytes())
    }

    /** По uri теперь битый файл или книга без текста: прежняя копия цела и открывается, времянок не осталось. */
    @Test fun brokenReplacementKeepsOldCopy() {
        src.parentFile!!.mkdirs(); src.writeText(book("Книга А", "Первая."))
        val a = BookFiles.load(ctx, uri(), null)
        val old = File(a.uri.path!!).readBytes(); val had = files()
        for (bad in listOf("PK\u0003\u0004мусор", book("Книга Б", ""))) {
            src.writeText(bad)
            try { BookFiles.load(ctx, uri(), null); fail("открылась: $bad") } catch (e: Exception) { }
            assertArrayEquals(old, File(a.uri.path!!).readBytes())
            assertEquals(had, files())
            assertEquals("Книга А", BookFiles.load(ctx, a.uri, "Книга А").doc.title)
        }
    }

    /** Провайдер на втором открытии отдает уже другой файл: хеш, разбор и копия все равно от одного содержимого. */
    @Test fun hashAndParseFromOneSnapshot() {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 29)
        src.parentFile!!.mkdirs()
        var opens = 0
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, v: ContentValues?): Uri? = null
            override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
            override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                src.writeText(book(if (opens++ == 0) "Книга А" else "Книга Б", "Первая."))
                return ParcelFileDescriptor.open(src, ParcelFileDescriptor.MODE_READ_ONLY)
            }
        }
        provider.attachInfo(ctx, ProviderInfo().apply { authority = "ru.kost.ruvoice.moving" })
        val resolver = ContentResolver.wrap(provider)
        val wrapped = object : ContextWrapper(ctx) { override fun getContentResolver() = resolver }
        val b = BookFiles.load(wrapped, Uri.parse("content://ru.kost.ruvoice.moving/book.fb2"), null)
        val again = BookFiles.load(ctx, b.uri, null)   // копия и ее кэш
        assertEquals(b.doc.title, again.doc.title); assertEquals(b.content, again.content)
        assertTrue("копия от той же книги", File(b.uri.path!!).readText().contains(b.doc.title))
        assertEquals("источник читается один раз", 1, opens)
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
