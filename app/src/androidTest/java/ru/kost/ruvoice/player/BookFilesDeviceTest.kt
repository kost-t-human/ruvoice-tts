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
import ru.kost.ruvoice.book.BookFormats
import ru.kost.ruvoice.errorText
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

    /** По uri лежит недокачанный файл той же книги: целая копия остается. Обрезок длиннее прежнего обрезка его заменяет. */
    @Test fun cutFileKeepsWholeCopy() {
        val all = book("Книга А", (1..400).joinToString("</p><p>") { "Абзац $it, длинный и ничем не занятый." }).toByteArray()
        fun put(n: Int): Uri { src.parentFile!!.mkdirs(); src.writeBytes(all.copyOf(n)); return uri() }
        val short = BookFiles.load(ctx, put(all.size / 3), null); assertTrue(short.damaged)
        val longer = BookFiles.load(ctx, put(all.size / 2), null); assertTrue(longer.doc.length > short.doc.length)
        val whole = BookFiles.load(ctx, put(all.size), null); assertFalse(whole.damaged)
        for (again in 0..1) assertEquals(ru.kost.ruvoice.book.BookError.Reason.DAMAGED, (failed { BookFiles.load(ctx, put(all.size / 2), null) } as ru.kost.ruvoice.book.BookError).reason)   // второй раз обрезок уже в кэше
        // обрезок с большой обложкой весит больше целой книги
        val art = String(all).replace("Книга А", "КНИГА  А").replace("</FictionBook>", "").replace("<body>", "<body><title><p>" + "\u00a0".repeat(all.size) + "</p></title>").toByteArray()
        src.writeBytes(art.copyOf(art.size - all.size / 2)); assertTrue(src.length() > all.size)
        for (forgot in listOf(false, true)) {   // кэш система может и стереть
            if (forgot) BookFiles.dropCache(ctx, whole.uri)
            assertEquals(ru.kost.ruvoice.book.BookError.Reason.DAMAGED, (failed { BookFiles.load(ctx, uri(), null) } as ru.kost.ruvoice.book.BookError).reason)
            assertArrayEquals(all, File(whole.uri.path!!).readBytes())
        }
        // а прежний обрезок и без кэша уступает тому, что длиннее
        BookFiles.delete(ctx, whole.uri); val cut = BookFiles.load(ctx, put(all.size / 3), null); BookFiles.dropCache(ctx, cut.uri)
        assertTrue(BookFiles.load(ctx, put(all.size / 2), null).doc.length > cut.doc.length); BookFiles.load(ctx, put(all.size), null)
        assertEquals(whole.doc.length, BookFiles.load(ctx, whole.uri, "Книга А").doc.length)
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

    private fun asset(name: String) = InstrumentationRegistry.getInstrumentation().context.assets.open("books/$name").use { it.readBytes() }
    private fun zip(vararg files: Pair<String, ByteArray>) = java.io.ByteArrayOutputStream().also { o ->
        java.util.zip.ZipOutputStream(o).use { z -> for ((n, b) in files) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(b); z.closeEntry() } }
    }.toByteArray()
    private fun failed(f: () -> Unit): Throwable = try { f(); throw AssertionError("открылась") } catch (e: Exception) { e }

    /** Другие форматы через тот же вход, второй раз из кэша тем же текстом. */
    @Test fun otherFormats() {
        for (n in listOf("kniga.txt", "kniga.epub", "kniga.docx", "kniga.mobi")) {
            val f = File(src.parentFile, n)
            try {
                f.parentFile!!.mkdirs(); f.writeBytes(asset(n))
                val b = BookFiles.load(ctx, FileProvider.getUriForFile(ctx, "ru.kost.ruvoice.debugfiles", f), null)
                assertTrue(n, b.doc.chapters.flatMap { it.paras }.any { it.text.startsWith("Старый дом стоял на самом краю деревни") })
                assertFalse(n, b.damaged)
                assertEquals(n, b.doc, BookFiles.load(ctx, b.uri, b.doc.title).also { it.close() }.doc)
                b.close()
            } finally { f.delete() }
        }
    }

    /** Архив с двумя книгами: вопрос, выбранная становится своей копией под своим именем, выбор второй раз ведет к ней же. */
    @Test fun pickFromArchive() {
        src.parentFile!!.mkdirs()
        val txt = "Старый дом стоял на самом краю деревни.\n".repeat(300).toByteArray()   // короткий txt рядом с книгой сошел бы за readme
        src.writeBytes(zip("Том/Первая.txt" to txt,"Вторая.fb2" to book("Книга Б", "Вторая.").toByteArray(), "pics.pdf" to "%PDF-1.4 ".toByteArray()))
        val e = failed { BookFiles.load(ctx, uri(), null) } as ru.kost.ruvoice.book.BookChoice
        val pdf = BookFormats.pdf
        assertEquals(listOf("Том/Первая.txt", "Вторая.fb2") + listOf("pics.pdf").filter { pdf }, e.books.items.map { it.path }); assertEquals(if (pdf) 0 else 1, e.books.skipped.size)
        assertEquals("после вопроса ничего не осталось", before, files())
        val a = BookFiles.load(ctx, uri(), null, "Том/Первая.txt"); val b = BookFiles.load(ctx, uri(), null, "Вторая.fb2")
        assertEquals("Книга Б", b.doc.title); assertNotEquals(a.uri, b.uri)
        assertArrayEquals(txt, File(a.uri.path!!).readBytes()); assertEquals("название из пути", "Первая", a.doc.title)
        val again = BookFiles.load(ctx, uri(), null, "Том/Первая.txt")
        assertEquals(a.uri, again.uri); assertEquals(a.content, again.content); assertEquals(a.doc, again.doc)
        src.delete()
        assertEquals("архив больше не нужен", a.doc, BookFiles.load(ctx, a.uri, a.doc.title).doc)
        assertEquals("две копии и два кэша, времянок нет", 4, (files() - before).size)
    }

    /** Архив скачался не весь: книга из него прежнюю копию не заменяет, даже если начало совпало с тем, что уже читали. */
    @Test fun cutArchiveKeepsWholeCopy() {
        src.parentFile!!.mkdirs(); val rnd = java.util.Random(7)
        val txt = (1..6000).joinToString("\n") { "Строка $it: " + (1..8).joinToString(" ") { "слово" + rnd.nextInt(100_000) } }.toByteArray()
        val z = zip("Первая.txt" to txt, "Вторая.fb2" to book("Книга Б", "Вторая.").toByteArray()); src.writeBytes(z)
        val a = BookFiles.load(ctx, uri(), null, "Первая.txt")
        src.writeBytes(z.copyOf(z.size / 2))
        val e = failed { BookFiles.load(ctx, uri(), null, "Первая.txt") }; assertTrue("$e", e is ru.kost.ruvoice.book.BookError)
        assertArrayEquals(txt, File(a.uri.path!!).readBytes())
    }

    /** Словари не загрузились, и книга прочлась черновиком: обрезок и тогда целую копию не заменяет, помнит ее кэш или нет, а целый файл заменяет. */
    @Test fun cutDraftKeepsWholeCopy() {
        val all = book("Книга А", (1..400).joinToString("</p><p>") { "Абзац $it, длинная по- весть." }).toByteArray()
        fun put(b: ByteArray): Uri { src.parentFile!!.mkdirs(); src.writeBytes(b); return uri() }
        val whole = BookFiles.load(ctx, put(all), null); assertFalse(whole.cut); val words = ru.kost.ruvoice.text.Normalizer.morph!!
        try {
            ru.kost.ruvoice.text.Normalizer.morph = null
            for (forgot in listOf(false, true)) {
                if (forgot) BookFiles.dropCache(ctx, whole.uri)
                val e = failed { BookFiles.load(ctx, put(all.copyOf(all.size / 2)), null) }
                assertEquals("$e", ru.kost.ruvoice.book.BookError.Reason.DAMAGED, (e as ru.kost.ruvoice.book.BookError).reason)
                assertArrayEquals(all, File(whole.uri.path!!).readBytes())
            }
            // прежнюю и вовсе не прочесть (процесс PDF умер, нет памяти): не нам решать, что она хуже обрезка
            val odd = "PK\u0003\u0004".toByteArray(); File(whole.uri.path!!).writeBytes(odd); BookFiles.dropCache(ctx, whole.uri)
            assertTrue(failed { BookFiles.load(ctx, put(all.copyOf(all.size / 2)), null) } is ru.kost.ruvoice.book.BookError); assertArrayEquals(odd, File(whole.uri.path!!).readBytes())
            val shorter = book("Книга А", "Новая короткая по- весть.").toByteArray()
            // целый файл прочелся черновиком, а место в книге за его концом: отказываем, пока прежняя копия на месте
            assertTrue(failed { BookFiles.load(ctx, put(shorter), null) { p -> assertEquals("${whole.uri}", p.uri); assertTrue(p.short && p.cut); true } } is ru.kost.ruvoice.book.BookError); assertArrayEquals(odd, File(whole.uri.path!!).readBytes())
            assertTrue(BookFiles.load(ctx, put(shorter), null).cut); assertArrayEquals(shorter, File(whole.uri.path!!).readBytes())
        } finally { ru.kost.ruvoice.text.Normalizer.morph = words }
        BookFiles.load(ctx, put(all), null) { throw AssertionError("прочлась вся") }.close()
    }

    /** У обрезанного epub названия нет (оно в конце архива): целую копию он все равно не заменяет, прочлась та или кэш ее забыл. */
    @Test fun cutEpubKeepsWholeCopy() {
        src.parentFile!!.mkdirs(); val rnd = java.util.Random(7); val epub = File(src.parentFile!!, "Книга.epub")
        fun chapter(n: Int) = ("<html><body>" + (1..400).joinToString("") { "<p>Глава $n, строка $it: ${rnd.nextInt()} ${rnd.nextInt()}</p>" } + "</body></html>").toByteArray()
        val opf = """<package xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>Тихая река</dc:title><dc:creator>А. Петров</dc:creator></metadata><manifest>${(1..6).joinToString("") { "<item id='c$it' href='c$it.xhtml' media-type='application/xhtml+xml'/>" }}</manifest>
            <spine>${(1..6).joinToString("") { "<itemref idref='c$it'/>" }}</spine></package>"""
        val z = zip("META-INF/container.xml" to "<container><rootfiles><rootfile full-path='content.opf'/></rootfiles></container>".toByteArray(),
            *(1..6).map { "c$it.xhtml" to chapter(it) }.toTypedArray(), "content.opf" to opf.toByteArray())
        try {
            epub.writeBytes(z); val a = BookFiles.load(ctx, Uri.fromFile(epub), null); assertEquals("Тихая река", a.doc.title); assertFalse(a.damaged)
            epub.writeBytes(z.copyOf(z.size * 2 / 3))
            for (forgot in listOf(false, true)) {
                if (forgot) BookFiles.dropCache(ctx, a.uri)
                val e = failed { BookFiles.load(ctx, Uri.fromFile(epub), null) }
                assertEquals("$e", ru.kost.ruvoice.book.BookError.Reason.DAMAGED, (e as ru.kost.ruvoice.book.BookError).reason)
                assertArrayEquals(z, File(a.uri.path!!).readBytes())
            }
        } finally { epub.delete() }
    }

    /** Обрезанный файл открывается, о порче сказано только в первый раз. Нечитаемый - причина словами. */
    @Test fun damagedAndRefused() {
        src.parentFile!!.mkdirs(); src.writeBytes(asset("krivoy.fb2"))
        val a = BookFiles.load(ctx, uri(), null); assertTrue(a.damaged); a.close()
        val b = BookFiles.load(ctx, a.uri, a.doc.title); b.close(); assertFalse("из кэша", b.damaged); assertTrue("а что не вся, помнит и кэш", b.doc.torn)
        for ((bytes, res) in listOf("%PDF-1.4 ".toByteArray() to (if (BookFormats.pdf) ctx.getString(ru.kost.ruvoice.R.string.book_err_damaged) else ctx.getString(ru.kost.ruvoice.R.string.book_err_pdf, "PDF")),
            "PK\u0003\u0004мусор".toByteArray() to ctx.getString(ru.kost.ruvoice.R.string.book_err_damaged))) {
            src.writeBytes(bytes)
            assertEquals(res, ctx.errorText(failed { BookFiles.load(ctx, uri(), null) }))
        }
    }

    @Test fun deleteRemovesCopyAndCache() {
        src.parentFile!!.mkdirs(); src.writeText(book("Книга А", "Первая."))
        val a = BookFiles.load(ctx, uri(), null)
        BookFiles.delete(ctx, a.uri)
        assertEquals(before, files())
        assertTrue("исходный файл цел", src.exists())
    }
}
