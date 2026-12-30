package ru.kost.ruvoice.reader

import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.checkbox.MaterialCheckBox
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlayerService
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Список книг: выбрать несколько, убрать разом и вернуть. */
@RunWith(AndroidJUnit4::class)
class BooksPickTest : BookScreen() {
    private val docs = Docs(ctx)
    @Before fun docs() = docs.start()
    @After fun noDocs() = docs.finish()

    private lateinit var a: BooksActivity
    private lateinit var sc: ActivityScenario<BooksActivity>
    private fun entry(uri: String, title: String, at: Long) = BookEntry(uri, title, "Петров", 400, at, emptyList(), null, false,
        listOf(ParaEdit(0, 0, 1, "а", "А")), content = title, length = 1000, bookmarks = listOf(Place(1, 1, "м", "заметка", 2)))
    /** Своя копия, как после Telegram. */
    private fun copy(): BookEntry {
        PlayerService.open(ctx, file("copy.fb2", fb2("Копия", listOf(paras(3), paras(2)))), null, false)
        waitFor("открыта") { now.uri != null && store.all().any { it.title == "Копия" } }
        return store.all().single { it.title == "Копия" }
    }
    /** Чужой файл, на который взято право. */
    private fun chosen(): Uri {
        docs.write("Books/own.fb2", Docs.fb2("Своя")); val u = docs.pickToWrite("mem:Books/own.fb2", tree = false)
        ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); store.put(entry("$u", "Своя", 500)); return u
    }
    private fun held(u: Uri) = ctx.contentResolver.persistedUriPermissions.any { it.uri == u && it.isReadPermission }
    private fun many(n: Int) = (1..n).forEach { store.put(entry("content://gone/$it.fb2", "Книга $it", it * 10L)) }

    private fun screen(test: () -> Unit) = ActivityScenario.launch(BooksActivity::class.java).use { s -> sc = s; s.onActivity { a = it }; test() }
    /** Постоянных прав уже под предел: книга копируется к нам, иначе система молча отобрала бы право у папки библиотеки. */
    @Test fun copiedWhenNoRightsLeft() {
        docs.write("Books/own.fb2", Docs.fb2("Своя")); val u = docs.pickToWrite("mem:Books/own.fb2", tree = false)
        try {
            BookFiles.roomForTest = 0
            BookFiles.load(ctx, u, null).run { close(); assertEquals("file", uri.scheme) }; assertFalse(held(u))
            BookFiles.roomForTest = null
            BookFiles.load(ctx, u, null).run { close(); assertEquals(u, uri) }; assertTrue(held(u))
        } finally { BookFiles.roomForTest = null }
    }

    /** -e bench 1: тысяча книг с правками и закладками. */
    @Test fun benchThousand() {
        org.junit.Assume.assumeTrue(androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("bench") == "1")
        fun ms(f: () -> Unit) = System.nanoTime().let { t -> f(); (System.nanoTime() - t) / 1_000_000 }
        val edits = (0 until 50).map { ParaEdit(it * 10, 0, 5, "слово", "сл+ово") }; val marks = (0 until 20).map { Place(it * 20, 1, "Поздним вечером старый смотритель") }
        store.edit { (1..1000).map { entry("content://gone/$it.fb2", "Книга $it", it * 10L).copy(edits = edits, bookmarks = marks) } }
        val all = ms { store.all() }; val write = (1..5).map { n -> ms { store.update("content://gone/500.fb2") { it.copy(position = n) } } }
        val open = ms { screen { waitFor("строки") { main { a.findViewById<RecyclerView>(R.id.books).childCount } > 3 } } }
        android.util.Log.i("RuVoiceTest", "BENCH тысяча книг: прочесть $all мс, записать место $write мс, экран открыт и закрыт $open мс")
    }

    private fun turn() { sc.recreate(); sc.onActivity { a = it } }
    private fun rows() = main { a.findViewById<ViewGroup>(R.id.books).let { l -> (0 until l.childCount).map { l.getChildAt(it) } } }
    private fun name(r: View) = r.findViewById<TextView>(R.id.title).text.toString()
    private fun titles() = main { rows().map(::name) }
    private fun row(title: String) = main { rows().single { name(it) == title } }
    private fun ticked() = main { rows().filter { r -> r.findViewById<MaterialCheckBox>(R.id.picked).run { isShown && isChecked } }.map(::name) }
    private fun tap(title: String) = main { assertTrue(row(title).findViewById<View>(R.id.book).performClick()) }
    private fun press(id: Int) = main { assertTrue(a.findViewById<View>(id).run { isShown && isEnabled && performClick() }) }
    private fun head() = main { a.findViewById<MaterialToolbar>(R.id.toolbar).title.toString() }
    private fun picked(n: Int) = ctx.getString(R.string.books_picked, n)
    private fun startPick() {
        main { a.findViewById<MaterialToolbar>(R.id.toolbar).showOverflowMenu() }
        tapOn(withText(R.string.books_pick_many), isPlatformPopup()); waitFor("выбирают") { head() == picked(0) && main { a.hasWindowFocus() } }
    }
    private fun remove() { press(R.id.pickRemove); tapOn(withText(R.string.books_remove), isDialog()) }
    private fun undoButton() = main { a.findViewById<View>(com.google.android.material.R.id.snackbar_action)?.takeIf { it.isShown } }
    private fun undo() { waitFor("плашка") { undoButton() != null }; Thread.sleep(500); main { undoButton()!!.performClick() } }

    /** Пока плашка на экране, целы запись, копия и право; отмена возвращает все, как было. Чужой файл цел и после. */
    @Test fun severalRemovedAndReturned() {
        many(2); val own = chosen(); val c = copy(); val f = File(Uri.parse(c.uri).path!!); screen {
            waitFor("четыре") { titles() == listOf("Копия", "Своя", "Книга 2", "Книга 1") }
            startPick(); tap("Копия"); tap("Своя"); tap("Книга 1"); assertEquals(picked(3), head()); assertEquals(listOf("Копия", "Своя", "Книга 1"), ticked())
            tap("Книга 1"); assertEquals(picked(2), head()); assertEquals(listOf("Копия", "Своя"), ticked())
            press(R.id.pickRemove)
            seen(withText(ctx.resources.getQuantityString(R.plurals.books_remove_many, 2, 2)), isDialog()); seen(withText(containsString(ctx.getString(R.string.books_remove_texts))), isDialog())
            tapOn(withText(R.string.books_remove), isDialog())
            waitFor("двух нет") { titles() == listOf("Книга 2", "Книга 1") }; assertEquals(ctx.getString(R.string.books_title), head())
            waitFor("открытая закрыта") { now.uri == null }; Thread.sleep(300); val was = store.all(); assertEquals(4, was.size); assertTrue(f.exists()); assertTrue(held(own))
            undo(); waitFor("вернулись") { titles() == listOf("Копия", "Своя", "Книга 2", "Книга 1") }
            assertEquals(was, store.all()); assertTrue(f.exists()); assertTrue(held(own))

            startPick(); tap("Копия"); tap("Своя"); remove(); waitFor("двух нет") { titles() == listOf("Книга 2", "Книга 1") }
            sc.moveToState(Lifecycle.State.CREATED)   // ушли с экрана: отменить уже нельзя
            waitFor("убраны", 5000) { store.all().map { it.title } == listOf("Книга 2", "Книга 1") && !f.exists() && !held(own) }
            sc.moveToState(Lifecycle.State.RESUMED); waitFor("двух нет") { titles() == listOf("Книга 2", "Книга 1") }; waitFor("плашка ушла") { undoButton() == null }
            assertEquals("чужой файл цел", listOf("own.fb2"), docs.files("Books"))
        }
    }

    /** Плашка ушла сама. */
    @Test fun timeRunsOut() {
        many(3); screen {
            waitFor("три") { rows().size == 3 }; startPick(); press(R.id.pickAll); remove(); waitFor("пусто") { main { a.findViewById<View>(R.id.empty).isShown } }
            assertEquals(3, store.all().size); waitFor("убраны", 45_000) { store.all().isEmpty() }
        }
    }

    /** Поворот не снимает выбор и не отнимает "Отменить". */
    @Test fun turnKeepsPickAndUndo() {
        many(3); screen {
            waitFor("три") { rows().size == 3 }; startPick(); tap("Книга 1"); tap("Книга 3"); turn()
            waitFor("выбор цел") { ticked() == listOf("Книга 3", "Книга 1") }; assertEquals(picked(2), head())
            remove(); waitFor("одна") { titles() == listOf("Книга 2") }; turn()
            waitFor("одна") { titles() == listOf("Книга 2") }; assertEquals(3, store.all().size)
            undo(); waitFor("все") { rows().size == 3 }; assertEquals(3, store.all().size)
            startPick(); main { a.onBackPressedDispatcher.onBackPressed() }; assertEquals("\"Назад\" кончает выбор", ctx.getString(R.string.books_title), head()); assertFalse(a.isFinishing)
        }
    }

    /** "Выбрать все" при поиске - только видимые; выбранная раньше остается, и окно о ней говорит. Вход - меню книги, долгое нажатие по-прежнему открывает его. */
    @Test fun allTakesVisible() {
        many(BooksActivity.FEW); store.put(entry("content://gone/x.fb2", "Мост", 5)); store.put(entry("content://gone/y.fb2", "Мост 2", 4)); screen {
            fun search(q: String, n: Int) { main { a.findViewById<TextView>(R.id.shelfQuery).text = q }; waitFor("поиск $q") { main { a.findViewById<RecyclerView>(R.id.books).adapter!!.itemCount } == n } }
            waitFor("строки") { rows().isNotEmpty() }
            main { row("Книга 6").findViewById<View>(R.id.book).performLongClick() }; tapOn(withText(R.string.books_pick_many), isPlatformPopup())
            waitFor("одна выбрана") { ticked() == listOf("Книга 6") }
            search("мост", 2); press(R.id.pickAll); assertEquals(picked(3), head()); assertEquals(listOf("Мост", "Мост 2"), ticked())
            press(R.id.pickAll); assertEquals("видимые сняты", picked(1), head()); press(R.id.pickAll)
            press(R.id.pickRemove); seen(withText(containsString(ctx.getString(R.string.books_remove_unseen, 1))), isDialog()); tapOn(withText(R.string.books_remove), isDialog())
            search("", BooksActivity.FEW - 1); assertFalse("Книга 6" in titles())
        }
    }

    /** Пока висит плашка, эту же книгу открыли снова: она открыта и остается открытой, с начала. */
    @Test fun reopenedBookStays() {
        many(1); val c = copy(); store.update(c.uri) { it.copy(position = 300) }; screen {
            waitFor("две") { rows().size == 2 }; startPick(); tap("Копия"); remove(); waitFor("одна") { titles() == listOf("Книга 1") }
            main { ReaderActivity.open(a, uriOf("copy.fb2")) }
            waitFor("открыта") { now.uri == c.uri }; Thread.sleep(1500); assertEquals(c.uri, now.uri)
            assertEquals(0, store.get(c.uri)!!.position); assertTrue(File(Uri.parse(c.uri).path!!).exists())
            main { androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).forEach { it.finish() } }
        }
    }

    /** Чтец слышит, выбрана ли строка и сколько всего; после удаления фокус на соседней, после отмены - на вернувшейся. */
    @Test fun readerHearsPick() {
        many(4); val said = CopyOnWriteArrayList<String>()
        fun focused() = main { rows().filter { it.findViewById<View>(R.id.book).isAccessibilityFocused }.map(::name) }
        fun state(t: String) = main { ViewCompat.getStateDescription(row(t).findViewById(R.id.book))?.toString() }
        asReader {
            ins.uiAutomation.setOnAccessibilityEventListener { if (it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT) said += it.text.joinToString("") }
            try { screen {
                waitFor("четыре") { rows().size == 4 }; assertNull(state("Книга 3")); startPick()
                waitFor("фокус в списке", 5000) { focused().isNotEmpty() }
                tap("Книга 3"); tap("Книга 2"); assertEquals(ctx.getString(R.string.books_pick_on), state("Книга 3")); assertEquals(ctx.getString(R.string.books_pick_off), state("Книга 4"))
                waitFor("сказано") { picked(2) in said }
                remove(); waitFor("две") { rows().size == 2 }; waitFor("на соседней", 5000) { focused() == listOf("Книга 1") }; assertNull(state("Книга 1"))
                main { row("Книга 1").findViewById<View>(R.id.book).performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null) }
                undo(); waitFor("все") { rows().size == 4 }; waitFor("на вернувшейся", 5000) { focused() == listOf("Книга 3") }
                startPick(); press(R.id.pickAll); remove(); waitFor("пусто, фокус на кнопке", 5000) { main { a.findViewById<View>(R.id.open).isAccessibilityFocused } }
            } } finally { ins.uiAutomation.setOnAccessibilityEventListener(null) }
        }
    }
}
