package ru.kost.ruvoice.reader

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.AccentBatch
import ru.kost.ruvoice.AccentQueue.Step
import ru.kost.ruvoice.AccentQueue.Stop
import ru.kost.ruvoice.BookAccent
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.BookRecorder
import ru.kost.ruvoice.player.PlayerService
import java.io.File

/** "Несколько книг" на вкладке "Проверка": настоящие права, служба и модели ударений. Файлы - тестового пакета ([Docs]). */
@RunWith(AndroidJUnit4::class)
class AccentBatchDeviceTest : BookScreen() {
    private val docs = Docs(ctx)
    private val dir = File(ctx.noBackupFilesDir, "accent")
    private val look = BookAccent.Look(plus = true, hardE = false, abbr = true, homoOnly = false)
    private val state get() = AccentBatch.state.value
    private val rights get() = ctx.contentResolver.persistedUriPermissions.filter { it.uri.authority == Docs.AUTHORITY }.map { it.uri }.toSet()

    @Before fun own() { check(!File(dir, "queue").exists()) { "на телефоне незаконченная разметка человека, тест ее сотрет" }; docs.start(); docs.write("out/.keep", "") }
    @After fun drop() {
        AccentBatch.cancel(); waitFor("встала", 60_000) { AccentBatch.job == null }
        AccentBatch.discard(ctx); waitFor("убрана") { !dir.exists() && state == null }
        for (u in rights) runCatching { ctx.contentResolver.releasePersistableUriPermission(u, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        docs.finish()
    }

    private fun book(name: String, text: String): Uri { docs.write("in/$name", text); return docs.pickToWrite("mem:in/$name", tree = false) }
    private fun long(title: String) = Docs.fb2(title, text = (1..400).joinToString("</p><p>") { "Поздним вечером старый смотритель номер $it запер ворота." })
    private fun pick(vararg books: Uri) {
        AccentBatch.pick(ctx, books.toList(), look, false) { n -> n!! to n.substringBefore('.') + " (ударения).fb2" }
        waitFor("выбрано") { state?.queue?.books?.size == books.size }
    }
    private fun start(folder: Uri? = docs.pickToWrite("mem:out", tree = true), again: Boolean = false) {
        // короткая очередь кончается между двумя взглядами
        var went = false; val watch = androidx.lifecycle.Observer<AccentBatch.State?> { if (it?.running == true) went = true }
        main { AccentBatch.state.observeForever(watch) }
        try { AccentBatch.start(ctx, folder, again); waitFor("пошла") { main { went } } } finally { main { AccentBatch.state.removeObserver(watch) } }
    }
    private fun end() = waitFor("кончилась", 300_000) { AccentBatch.job == null && state?.running == false }

    /** Книги рядом с битой и чужой: обе размечены, неудачные с причинами, исходники прежние, чужой файл цел, права отданы. */
    @Test fun marksAll() {
        val fb2 = Docs.fb2("Туман"); docs.write("out/a (ударения).fb2", "чужая")
        val b = book("b.txt", "Старый смотритель запер ворота."); store.put(BookEntry("$b", "Б", "", 0, 1, emptyList(), null, false, emptyList()))
        pick(book("a.fb2", fb2), book("bad.fb2", fb2.take(fb2.length - 30)), b, book("c.pdf", "%PDF-1.4 мимо")); assertEquals(4, rights.size)
        start(); end()
        val q = state!!.queue
        assertEquals(listOf(Step.DONE, Step.FAILED, Step.DONE, Step.FAILED), q.books.map { it.step }); assertEquals("DAMAGED" to "UNSUPPORTED", q.failed[0].why to q.failed[1].why)
        assertEquals(listOf(".keep", "a (ударения) (1).fb2", "a (ударения).fb2", "b (ударения).fb2"), docs.files("out")); assertEquals("чужая", docs.read("out/a (ударения).fb2"))
        for (n in listOf("a (ударения) (1).fb2", "b (ударения).fb2")) docs.read("out/$n").let { assertTrue(it, "смотр+итель" in it && it.trimEnd().endsWith("</FictionBook>")) }
        assertEquals("то же, что у одной книги", BookAccent.make(ctx, fb2.toByteArray(), "a", look) { _, _ -> true }, docs.read("out/a (ударения) (1).fb2"))
        assertEquals(fb2, docs.read("in/a.fb2")); assertEquals("неудачные, папка и книга из списка плеера", 4, rights.size)
        AccentBatch.discard(ctx); waitFor("убрана") { state == null }; assertEquals(setOf(b), rights)
    }

    /** Остановили на второй, процесс умер: первая не пишется заново, вторая - с начала и целиком. */
    @Test fun goesOnAfterDeath() {
        pick(book("a.fb2", Docs.fb2("А")), book("b.fb2", long("Б"))); start()
        waitFor("вторая", 120_000) { state?.run { queue.done == 1 && percent > 5 } == true }; AccentBatch.cancel(); end()
        assertEquals(Stop.PAUSED, state!!.queue.stop); assertEquals(listOf(".keep", "a (ударения).fb2"), docs.files("out"))
        docs.write("out/a (ударения).fb2", "тронута?"); main { AccentBatch.restart() }
        AccentBatch.recall(ctx); waitFor("вспомнила") { state?.queue?.done == 1 }; start(folder = null); end()
        assertEquals(2, state!!.queue.done); assertEquals("тронута?", docs.read("out/a (ударения).fb2")); assertEquals(400, Regex("смотр\\+итель").findAll(docs.read("out/b (ударения).fb2")).count())
        assertEquals(emptySet<Uri>(), rights); assertFalse(dir.exists())
    }

    /** Карту вынули: очередь стоит и говорит об этом, вернули - идет дальше. Папка без переименования. */
    @Test fun folderLostAndPlain() {
        docs.plain(true); pick(book("a.fb2", Docs.fb2("А"))); val out = docs.pickToWrite("mem:out", tree = true)
        docs.card(false); start(out); end(); assertEquals(Stop.FOLDER, state!!.queue.stop); assertEquals(0, state!!.queue.failed.size)
        docs.card(true); start(folder = null); end(); assertEquals(1, state!!.queue.done); assertEquals(listOf(".keep", "a (ударения).fb2"), docs.files("out"))
    }

    /** Книгу убрали из списка плеера, а папку - из библиотеки, пока очередь стоит, и процесс умер: права дождались ее и ушли с ней. */
    @Test fun rightsWaitForQueue() {
        val a = book("a.fb2", Docs.fb2("А")); val out = docs.pickToWrite("mem:out", tree = true)
        ctx.contentResolver.takePersistableUriPermission(a, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        store.put(BookEntry("$a", "А", "", 0, 1, emptyList(), null, false, emptyList()))
        main { Library.add(ctx, out) {} }; waitFor("папка в библиотеке") { Library.index.folders.any { it.tree == "$out" } }
        pick(a); docs.card(false); start(out); end(); docs.card(true); assertEquals(Stop.FOLDER, state!!.queue.stop)
        main { AccentBatch.restart() }
        PlayerService.remove(ctx, a); waitFor("убрана из списка") { store.get("$a") == null }
        Library.remove(ctx, "$out"); waitFor("папки в библиотеке нет") { Library.index.folders.none { it.tree == "$out" } }
        assertEquals(setOf(a, out), rights)
        AccentBatch.recall(ctx); waitFor("вспомнила") { state != null }; start(folder = null); end()
        assertEquals(1, state!!.queue.done); assertEquals(emptySet<Uri>(), rights)
    }

    /** Папку, право на которую взяла очередь, добавили в библиотеку, и индекс потеряли: она там остается, и право ее, а не очереди. */
    @Test fun folderAddedToLibrary() {
        pick(book("a.fb2", Docs.fb2("А"))); val out = docs.pickToWrite("mem:out", tree = true)
        docs.card(false); start(out); end(); docs.card(true); assertEquals(out, AccentBatch.borrowed(ctx))
        var added = false; main { Library.add(ctx, out) { added = true } }; waitFor("папка в библиотеке") { main { added } }; assertNull(AccentBatch.borrowed(ctx))
        docs.loseIndex(); assertTrue(Library.now(ctx).folders.any { it.tree == "$out" })
        start(folder = null); end(); assertEquals(1, state!!.queue.done); assertEquals(setOf(out), rights)
    }

    /** То же, но очередь убрали раньше, чем библиотека прочла права: папка в ней все равно соберется. */
    @Test fun folderAddedToLibraryOutlivesQueue() {
        pick(book("a.fb2", Docs.fb2("А"))); val out = docs.pickToWrite("mem:out", tree = true)
        docs.card(false); start(out); end(); docs.card(true)
        var added = false; main { Library.add(ctx, out) { added = true } }; waitFor("папка в библиотеке") { main { added } }
        docs.loseIndex(); main { AccentBatch.restart() }; assertFalse(Library.loaded)
        AccentBatch.discard(ctx); waitFor("убрана") { !dir.exists() }
        assertFalse(Library.loaded); assertEquals(setOf(out), rights); assertTrue(Library.now(ctx).folders.any { it.tree == "$out" })
    }

    /** В папке очереди лежит последняя запись книги: очередь убрали, а право читать остается записи и уходит с ней. */
    @Test fun rightGoesToRecording() {
        val recorded = File(ctx.noBackupFilesDir, "recorded"); val was = recorded.takeIf { it.exists() }?.readBytes()   // запись человека
        try {
            pick(book("a.fb2", Docs.fb2("А"))); val out = docs.pickToWrite("mem:out", tree = true); docs.write("out/Туман/01.m4a", "звук")
            docs.card(false); start(out); end(); docs.card(true)
            recorded.writeText("\n${DocumentsContract.buildDocumentUriUsingTree(out, "mem:out/Туман")}")
            AccentBatch.discard(ctx); waitFor("убрана") { !dir.exists() }
            assertEquals(setOf(out), rights); assertTrue(ctx.contentResolver.persistedUriPermissions.none { it.uri == out && it.isWritePermission })
            assertEquals(out, BookRecorder.borrowed(ctx)); assertEquals(1, BookRecorder.recorded(ctx).size)
            BookRecorder.forget(ctx); assertEquals(emptySet<Uri>(), rights)
        } finally { if (was == null) recorded.delete() else recorded.writeBytes(was) }
    }

    /** Очередь, какой ее застала смерть процесса на ходу. */
    private fun dieRunning() { val f = File(dir, "queue"); f.writeText(f.readText().replace("\"PAUSED\"", "\"\"")); main { AccentBatch.restart() } }

    /** Поднятую системой очередь остановили раньше, чем служба за нее взялась: она встала как положено, и ее можно продолжить. */
    @Test fun pausedBeforeStart() {
        pick(book("a.fb2", long("А"))); start(); waitFor("пошла", 120_000) { (state?.percent ?: 0) > 2 }; AccentBatch.cancel(); end(); dieRunning()
        var ends = 0
        AccentBatch.revive(ctx) { AccentBatch.cancel(); repeat(2) { AccentBatch.run(ctx) { ends++ } } }
        waitFor("встала", 60_000) { ends > 0 && AccentBatch.job == null }; assertEquals(1, main { ends }); assertEquals(Stop.PAUSED, state!!.queue.stop)
        start(folder = null); end(); assertEquals(1, state!!.queue.done)
    }

    /** Система поднимает службу в тот самый миг, когда очередь убирают: убранная не идет. */
    @Test fun discardBeatsRevive() {
        pick(book("a.fb2", long("А"))); start(); waitFor("пошла", 120_000) { (state?.percent ?: 0) > 2 }; AccentBatch.cancel(); end()
        dieRunning()
        var got: Any? = "нет ответа"
        AccentBatch.discard(ctx); AccentBatch.revive(ctx) { got = it }
        waitFor("ответ") { got != "нет ответа" }; assertNull(got); assertNull(AccentBatch.job); assertFalse(dir.exists()); assertEquals(listOf(".keep"), docs.files("out"))
    }

    /** Вкладка: строка очереди, окно с причиной, "Убрать". */
    @Test fun onScreen() {
        pick(book("c.pdf", "%PDF-1.4 мимо")); start(); end(); assertEquals(1, state!!.queue.failed.size)
        ActivityScenario.launch<SettingsActivity>(SettingsActivity.audit(ctx)).use {
            onView(withId(R.id.many)).check(matches(isDisplayed())); onView(withId(R.id.many)).check(matches(withText(containsString(ctx.getString(R.string.accent_many_failed, 1)))))
            onView(withId(R.id.many)).perform(androidx.test.espresso.action.ViewActions.click())
            seen(withText(containsString(ctx.getString(R.string.book_err_format, "PDF"))), isDialog())
            tapOn(withText(R.string.accent_many_remove), isDialog()); waitFor("убрана") { state == null }
            waitFor("строки нет") { runCatching { onView(withId(R.id.many)).check(matches(not(isDisplayed()))) }.isSuccess }
        }
    }
}
