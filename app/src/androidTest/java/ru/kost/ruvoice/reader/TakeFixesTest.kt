package ru.kost.ruvoice.reader

import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SynthJob
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerService

/** Правки из прошлого тома и из другой книги. */
@RunWith(AndroidJUnit4::class)
class TakeFixesTest : BookScreen() {
    private val docs = Docs(ctx)
    private lateinit var a: ReaderActivity
    @Before fun docs() { docs.start() }
    @After fun noDocs() { SynthJob.toModel = null; main { Library.stop() }; docs.finish() }

    private fun whole(word: String, say: String) = ParaEdit(ParaEdit.BOOK, 0, 0, say, word)
    private val orm = whole("орм", "Арм"); private val lissa = whole("лисса", "Лусса")
    private fun str(id: Int, vararg x: Any) = ctx.getString(id, *x)
    private fun count(id: Int, n: Int) = ctx.resources.getQuantityString(id, n, n)
    private fun entry(uri: String, title: String, vararg e: ParaEdit) = BookEntry(uri, title, "Петров", 5, 1, emptyList(), null, false, e.toList(), content = uri, length = 1000)
    private fun screen(uri: Uri, test: () -> Unit) = ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(uri)).use { sc ->
        sc.onActivity { a = it }; waitFor("страница") { main { a.pv.page } != null }; waitFor("поиск правок") { main { a.kept.takes } != null }; test()
    }
    private fun bar() = main { a.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.takeIf { it.isShown }?.text?.toString() }
    private fun act() = main { a.findViewById<Button>(com.google.android.material.R.id.snackbar_action).performClick() }
    private fun menu(text: String) { main { a.findViewById<View>(R.id.menu).performClick() }; extras(); tapOn(withText(text), isPlatformPopup()) }
    private fun row(word: String) = tapOn(withText(containsString(word)), isDialog())

    /** Второй том: предложили один раз, выбрали одну правку, плеер ее взял; отмена вернула список, но не тронула сделанное после. */
    @Test fun offeredOnceTakenAndUndone() {
        for (i in 1..2) docs.write("Books/$i.fb2", Docs.fb2("Книга $i", text = "Орм и Лисса шли. Орм устал.", series = "<sequence name=\"Мосты\" number=\"$i\"/>"))
        val tree = docs.pick("mem:Books"); main { Library.add(ctx, tree) {} }
        waitFor("серия") { Library.index.books.run { size == 2 && all { it.read } } }
        fun book(n: Int) = Library.uri(Library.index.books.single { it.number == n.toDouble() })
        store.put(entry("${book(1)}", "Книга 1", orm, lissa, whole("марта", "Мирта"), ParaEdit(0, 0, 3, "тут", "Орм")))
        fun edits() = store.get("${book(2)}")!!.edits
        screen(book(2)) {
            waitFor("предложение") { bar() == str(R.string.take_offer, "Книга 1", 2) }
            waitFor("запомнено") { store.get("${book(2)}")!!.offered }
            act(); row("орм")   // снять отметку
            val was = main { PlayerService.revision }
            tapOn(withText(R.string.take_ok), isDialog()); waitFor("взята") { edits() == listOf(lissa) && bar() == count(R.plurals.take_done, 1) }
            waitFor("плеер взял") { main { PlayerService.revision } > was }
            val own = ParaEdit(0, 0, 3, "мое", "Орм"); store.update("${book(2)}") { it.copy(edits = it.edits + own) }
            act(); waitFor("отменено") { edits() == listOf(own) }
        }
        screen(book(2)) {
            Thread.sleep(2500); assertNotEquals("второй раз не предлагают", str(R.string.take_offer, "Книга 1", 2), bar())
            menu(str(R.string.take_menu, "Книга 1")); tapOn(withText(R.string.take_clear), isDialog()); tapOn(withText(R.string.take_all), isDialog())
            tapOn(withText(R.string.take_ok), isDialog()); waitFor("взяты обе") { edits().filter { it.whole }.toSet() == setOf(orm, lissa) }
            waitFor("брать больше нечего") { main { a.kept.takes!!.from.isEmpty() } }
            val sent = java.util.concurrent.CopyOnWriteArrayList<String>(); SynthJob.toModel = { sent += it.lowercase().replace("+", "") }
            main { a.findViewById<View>(R.id.play).performClick() }; waitFor("слышно", 90_000) { sent.any { "лусса" in it } }
        }
    }

    /** Без серии: не предлагают, книгу выбирают в меню; свое слово не предлагается, из своего текста не берется ничего. */
    @Test fun fromAnotherBook() {
        val uri = file("b.fb2", fb2("Книга", listOf(listOf("Орм и Лисса шли.") + paras(3))))
        store.put(entry("content://gone/1", "Другая", orm, lissa)); store.put(entry("content://gone/2", "Пустая", whole("марта", "Мирта")))
        store.put(entry("file:///data/user/0/ru.kost.ruvoice/files/books/text-${"a".repeat(40)}.txt", "Мой текст", orm))
        screen(uri) {
            assertNull(main { a.kept.takes!!.series }); assertEquals(listOf("Другая"), main { a.kept.takes!!.from.map { it.book.title } })
            val id = main { a.kept.uri!! }
            store.update(id) { it.copy(edits = listOf(whole("орм", "мое"))) }   // правка после поиска: список считается заново
            menu(str(R.string.take_other)); waitFor("пересчитано") { main { a.kept.takes!!.own.size } == 1 }
            row("Другая"); onView(withText(containsString("орм"))).inRoot(isDialog()).check(doesNotExist())
            tapOn(withText(R.string.take_ok), isDialog()); waitFor("взята") { store.get(id)!!.edits == listOf(whole("орм", "мое"), lissa) }
        }
    }
}
