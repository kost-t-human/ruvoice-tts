package ru.kost.ruvoice.library

import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.book.BookFormats
import ru.kost.ruvoice.player.BookFiles
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Обход, хранение и права. Папки дает [TestDocs] из тестового пакета. */
@RunWith(AndroidJUnit4::class)
class LibraryDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val docs = Docs(ctx)
    @Volatile private var scans = 0
    private var unwatch: (() -> Unit)? = null

    @Before fun setUp() {
        docs.start()
        ins.runOnMainSync { unwatch = Library.watch(object : Library.Watcher { override fun onIndex() {}; override fun onScanned(news: Boolean) { scans++ } }) }
    }
    @After fun tearDown() { ins.runOnMainSync { unwatch?.invoke(); Library.stop() }; docs.finish() }

    private fun waitFor(what: String, ms: Long = 20_000, ok: () -> Boolean) { val t = SystemClock.elapsedRealtime(); while (!ok()) { if (SystemClock.elapsedRealtime() - t > ms) fail(what); Thread.sleep(10) } }
    private fun scan(start: () -> Unit) { val n = scans; ins.runOnMainSync(start); waitFor("обход") { scans > n } }
    private fun refresh() = scan { Library.refresh(ctx, byUser = true) }
    private fun add(id: String): String? {
        val uri = docs.pick(id); val done = CountDownLatch(1); var r: Result<String?>? = null
        scan { Library.add(ctx, uri) { r = it; done.countDown() } }
        assertTrue(done.await(1, TimeUnit.SECONDS)); return r!!.getOrThrow()
    }
    private fun titled() = waitFor("названия") { Library.index.books.all { it.read } }
    private val books get() = Library.index.books.map { listOf(it.dir, it.name, it.title).joinToString("|") }.sorted()

    @Test fun scansNestedAndReadsTitles() {
        docs.write("Books/.nomedia", ""); docs.write("Books/Лем/1/a.fb2", Docs.fb2("Солярис", "Лем")); docs.write("Books/б.txt", "Просто текст."); docs.write("Books/пусто.txt", "")
        docs.write("Books/.trash/c.fb2", Docs.fb2("Удаленная")); docs.write("Books/d.pdf", "%PDF"); docs.write("Рядом/e.fb2", Docs.fb2("Чужая"))
        val want = listOf("|d.pdf|").filter { BookFormats.pdf } + listOf("|б.txt|", "Лем/1|a.fb2|Солярис")
        assertNull(add("mem:Books")); titled()
        assertEquals(want, books); assertEquals("Books", Library.index.folders.single().name)
        docs.restart(); assertTrue(Library.index.books.isEmpty())
        ins.runOnMainSync { Library.load(ctx) }; waitFor("с диска") { Library.loaded }
        assertEquals(want, books); assertTrue(Library.index.books.all { it.read })
    }

    /** Имена папок с точкой, буквами разных языков и пробелами обходятся; одна не читается - остальные на месте, о ней известно. */
    @Test fun oddNamesAndShutFolder() {
        for ((i, d) in listOf("12.05", "Фантастика", "ABC/где/то", "а-я (1)", "Ё %20 #1").withIndex()) docs.write("Books/$d/$i.fb2", Docs.fb2("Книга $i"))
        add("mem:Books"); assertEquals(5, books.size); assertTrue(Library.failed.isEmpty())
        docs.write("Books/12.05/new.fb2", Docs.fb2("Новая")); docs.shut("ABC"); refresh()
        assertEquals("прежние книги непрочитанной папки остаются", 6, books.size); assertEquals(listOf("Books/ABC"), Library.failed)
        docs.shut(null); refresh(); assertTrue(Library.failed.isEmpty()); assertEquals(6, books.size)
    }

    /** Описание ищется вместе с книгой и уходит вместе с ней. */
    @Test fun aboutFollowsBook() {
        docs.write("Books/a.fb2", Docs.fb2("Первая", about = "<p>Планета и ОКЕАН.</p>")); docs.write("Books/b.fb2", Docs.fb2("Вторая", about = "<p>Ёлка</p>"))
        add("mem:Books"); titled(); fun with(w: String) = Library.about(ctx).with(w).map { it.substringAfterLast('/') }
        assertEquals(listOf("a.fb2"), with("океан")); assertEquals(listOf("b.fb2"), with("елка"))
        docs.delete("Books/a.fb2"); refresh(); assertEquals(emptyList<String>(), with("океан"))
        docs.restart(); assertEquals("после перезапуска", listOf("b.fb2"), with("елка"))
        ins.runOnMainSync { Library.load(ctx) }; waitFor("с диска") { Library.loaded }; ins.runOnMainSync { Library.remove(ctx, Library.index.folders.single().tree) }; waitFor("убрана") { Library.index.folders.isEmpty() && with("елка").isEmpty() }
    }

    /** Карту вынули - книги и названия остаются; вернули - пропавшее ушло, новое и измененное прочлось. */
    @Test fun cardOutKeepsIndex() {
        docs.write("Books/a.fb2", Docs.fb2("Первая")); docs.write("Books/b.fb2", Docs.fb2("Вторая"))
        add("mem:Books"); titled(); val was = books
        docs.card(there = false); refresh()
        assertEquals(was, books); assertTrue(Library.index.folders.single().lost)
        docs.card(there = true); docs.delete("Books/a.fb2"); docs.write("Books/b.fb2", Docs.fb2("Вторая, исправленная")); docs.write("Books/x/c.fb2", Docs.fb2("Третья"))
        refresh(); titled()
        assertEquals(listOf("x|c.fb2|Третья", "|b.fb2|Вторая, исправленная"), books); assertFalse(Library.index.folders.single().lost)
    }

    @Test fun revokedRightKeepsIndex() {
        docs.write("Books/a.fb2", Docs.fb2("Первая")); add("mem:Books"); titled()
        docs.revoke("mem:Books"); refresh()
        assertEquals(1, Library.index.books.size); assertTrue(Library.index.folders.single().lost)
        assertNull("выбрали снова", add("mem:Books"))
        assertEquals(1, Library.index.folders.size); assertFalse(Library.index.folders.single().lost)
    }

    /** Право на внешнюю папку отозвали: вложенная добавляется сама. Внешнюю вернули - снова одна. */
    @Test fun nestedInRevokedIsAdded() {
        docs.write("Books/Лем/a.fb2", Docs.fb2("Солярис")); add("mem:Books"); titled(); docs.revoke("mem:Books")
        assertNull(add("mem:Books/Лем")); assertEquals(2, Library.index.folders.size)
        assertNull(add("mem:Books")); assertEquals(listOf("mem:Books"), Library.index.folders.map { it.id }); assertEquals(listOf("Лем|a.fb2|Солярис"), books)
    }

    /** Внешнюю, на которую права уже нет, убрали: у вложенной, добавленной отдельно, право свое. */
    @Test fun removedOuterKeepsNestedRight() {
        docs.write("Books/Лем/a.fb2", Docs.fb2("Солярис")); add("mem:Books"); docs.revoke("mem:Books"); add("mem:Books/Лем"); titled()
        scan { Library.remove(ctx, Library.index.folders.single { it.id == "mem:Books" }.tree) }
        assertEquals(listOf("mem:Books/Лем"), docs.rights); assertFalse(Library.index.folders.single().lost); assertEquals(listOf("|a.fb2|Солярис"), books)
    }

    /** Файл индекса пропал: папки остаются по правам. Без обхода: среди прав есть и настоящие папки телефона. */
    @Test fun lostIndexKeepsFolders() {
        docs.write("Books/Лем/a.fb2", Docs.fb2("Солярис")); add("mem:Books/Лем"); add("mem:Books")
        ins.runOnMainSync { Library.stop() }; docs.loseIndex(); ins.runOnMainSync { Library.load(ctx) }; waitFor("с диска") { Library.loaded }
        assertEquals(listOf("mem:Books" to "Books"), Library.index.folders.filter { it.tree.startsWith("content://${Docs.AUTHORITY}/") }.map { it.id to it.name })
    }

    /** Файл удалили, пока экран открыт: это "файла нет", а не исключение системы с путем внутри. */
    @Test fun deletedFileIsNotFound() {
        docs.write("Books/a.fb2", Docs.fb2("Солярис")); add("mem:Books"); val uri = Library.uri(Library.index.books.single()); docs.delete("Books/a.fb2")
        for (title in listOf(null, "Солярис")) { val e = assertThrows(FileNotFoundException::class.java) { BookFiles.load(ctx, uri, title) }; assertNull(e.message) }
    }

    @Test fun nestedFolderAndRights() {
        docs.write("Books/Лем/a.fb2", Docs.fb2("Солярис"))
        add("mem:Books/Лем"); titled()
        assertNull(add("mem:Books"))
        assertEquals(listOf("mem:Books"), Library.index.folders.map { it.id }); assertEquals(listOf("Лем|a.fb2|Солярис"), books)
        assertEquals("по праву на вложенную еще открываются последние книги", listOf("mem:Books", "mem:Books/Лем"), docs.rights)
        assertEquals("Books", add("mem:Books/Лем")); assertEquals(1, Library.index.folders.size)
        scan { Library.remove(ctx, Library.index.folders.single().tree) }
        assertEquals(emptyList<String>(), docs.rights); assertTrue(Library.index.books.isEmpty())
    }

    /** Книга из папки не копируется ни при открытии, ни в пачке; убрать ее из списка - не отдать право на папку. */
    @Test fun openedInPlace() {
        docs.write("Books/a.fb2", Docs.fb2("Солярис", "Лем")); docs.write("Books/bad.fb2", "PK\u0003\u0004мусор"); add("mem:Books")
        val copies = File(ctx.filesDir, "books"); val had = copies.list().orEmpty().toSet()
        fun of(name: String) = Library.uri(Library.index.books.single { it.name == name })
        val uri = of("a.fb2")
        try {
            val first = BookFiles.load(ctx, uri, null); first.close(); assertEquals(uri, first.uri); assertEquals("Солярис", first.doc.title)
            val again = BookFiles.load(ctx, uri, "Солярис"); again.close(); assertEquals(first.content, again.content)
            val took = ArrayList<String>(); val kept = BookFiles.keep(ctx, uri, "a.fb2") { took += it }
            assertEquals(uri.toString() to first.content, kept.uri to kept.content); assertEquals("своего не взято", emptyList<String>(), took)
            assertThrows(Exception::class.java) { BookFiles.load(ctx, of("bad.fb2"), null) }
            assertEquals("копий нет", had, copies.list().orEmpty().toSet())
        } finally { BookFiles.delete(ctx, uri) }
        assertEquals(listOf("mem:Books"), docs.rights)
        ctx.contentResolver.openInputStream(uri)!!.close()
        assertEquals(LibRules.file(Docs.AUTHORITY, "mem:Books/a.fb2"), Library.file("$uri")); assertNull(Library.file("file:///a"))
        // папку убрали: читать нечем. Отдается постоянное право, разовое, выданное тестом до перезагрузки, снять отдельно
        scan { Library.remove(ctx, Library.index.folders.single().tree) }
        assertEquals(emptyList<String>(), docs.rights); docs.revoke("mem:Books")
        assertThrows(Exception::class.java) { BookFiles.load(ctx, uri, "Солярис") }
        assertEquals("копий нет", had, copies.list().orEmpty().toSet())
    }

    /** 4466 книг: время обхода и названий в журнал RuVoiceTest. На папку один запрос. */
    @Test fun thousands() {
        docs.many("Books", Docs.BIG, Docs.big("Поздним вечером смотритель запер ворота. ".repeat(500))); docs.queries
        val t = SystemClock.elapsedRealtime(); add("mem:Books"); val t1 = SystemClock.elapsedRealtime()
        assertEquals(Docs.BIG, Library.index.books.size); assertEquals(46, docs.queries)
        waitFor("названия", 300_000) { Library.index.books.all { it.read } }; val t2 = SystemClock.elapsedRealtime()
        assertTrue(Library.index.books.all { it.title.startsWith("Книга ") })
        refresh(); val t3 = SystemClock.elapsedRealtime()
        docs.restart(); ins.runOnMainSync { Library.load(ctx) }; waitFor("с диска") { Library.loaded }
        Log.i("RuVoiceTest", "библиотека ${Docs.BIG}: обход ${t1 - t} мс, названия ${t2 - t1} мс, повторный обход ${t3 - t2} мс, индекс с диска ${SystemClock.elapsedRealtime() - t3} мс")
    }

    /** Книги видны до конца обхода, ход известен; обход не начинается заново без просьбы, а прерванный оставляет найденное. */
    @Test fun partsWhileScanning() {
        docs.many("Books", 1000, Docs.fb2("Книга NN")); docs.lag(700); docs.queries
        val uri = docs.pick("mem:Books"); ins.runOnMainSync { Library.add(ctx, uri) {} }
        waitFor("первая порция") { Library.index.books.isNotEmpty() }; assertTrue(Library.scanning)
        waitFor("ход") { Library.progress?.let { it.folder.startsWith("Полка ") && it.found > 0 && it.all == 0 } == true }
        ins.runOnMainSync { Library.refresh(ctx) }; waitFor("еще порция") { Library.index.books.size in 500..999 }; assertTrue(docs.queries <= 11)
        ins.runOnMainSync { Library.stop() }; waitFor("стоит") { !Library.scanning }; assertNull(Library.progress)
        docs.restart(); ins.runOnMainSync { Library.load(ctx) }; waitFor("с диска") { Library.loaded }
        val some = Library.index.books.size; assertTrue("$some", some in 500..999)
        docs.lag(0); refresh(); assertEquals(1000, Library.index.books.size)
        waitFor("ход названий") { Library.progress?.all == 1000 || Library.index.books.all { it.read } }
        waitFor("названия", 60_000) { Library.index.books.all { it.read } }; waitFor("закончил") { var b = true; ins.runOnMainSync { b = Library.busy }; !b && Library.progress == null }
    }

    @Test fun stopKeepsWhatWasRead() {
        docs.many("Books", 1000, Docs.fb2("Книга NN"))
        val uri = docs.pick("mem:Books"); scan { Library.add(ctx, uri) {} }
        waitFor("часть названий", 60_000) { Library.index.books.any { it.read } }
        ins.runOnMainSync { Library.stop() }
        docs.restart(); ins.runOnMainSync { Library.load(ctx) }; waitFor("с диска") { Library.loaded }
        assertEquals(1000, Library.index.books.size); assertTrue(Library.index.books.any { it.read && it.title.isNotEmpty() })
    }
}
