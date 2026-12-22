package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.PlayerService
import java.io.File

@RunWith(AndroidJUnit4::class)
class BooksActivityTest : BookScreen() {
    private fun entry(uri: String, title: String, at: Long, content: String = "") =
        BookEntry(uri, title, "Петров", 400, at, emptyList(), null, false, emptyList(), content = content, length = 1000)

    private fun titles(a: BooksActivity) = a.findViewById<RecyclerView>(R.id.books).let { l ->
        (0 until l.childCount).map { l.getChildAt(it).findViewById<TextView>(R.id.title).text.toString() to l.getChildAt(it).findViewById<TextView>(R.id.meta).text.toString() } }
    private fun rows(sc: ActivityScenario<BooksActivity>): List<Pair<String, String>> { var r = emptyList<Pair<String, String>>(); sc.onActivity { r = titles(it) }; return r }

    /** Книга, открытая и отпущенная: своя копия в filesDir/books, как после Telegram. */
    private fun opened(name: String, title: String): BookEntry {
        PlayerService.open(ctx, file(name, fb2(title, listOf(paras(3), paras(2)))), null, false)
        waitFor("открыта $title") { store.all().any { it.title == title } }
        return store.all().first { it.title == title }
    }

    @Test fun listShowsRecentAndRemoves() {
        val a = opened("a.fb2", "Старый мост"); val b = opened("b.fb2", "Туман над рекой")
        store.update(a.uri) { it.copy(position = it.length / 2, openedAt = 1000) }
        ActivityScenario.launch(BooksActivity::class.java).use { sc ->
            waitFor("две строки") { rows(sc).size == 2 }
            assertEquals(listOf("Туман над рекой", "Старый мост"), rows(sc).map { it.first })
            assertTrue(rows(sc)[1].second, rows(sc)[1].second.startsWith(ctx.getString(R.string.books_percent, 50)))
            // обычный путь к действиям строки, не жест: кнопка "⋮"
            onView(withContentDescription(ctx.getString(R.string.books_more, "Старый мост"))).perform(click())
            onView(withText(R.string.books_remove)).inRoot(androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()).perform(click())
            onView(withText(R.string.books_remove)).inRoot(isDialog()).perform(click())
            waitFor("убрана") { store.all().map { it.title } == listOf("Туман над рекой") && rows(sc).size == 1 }
            assertFalse("копия удалена", File(Uri.parse(a.uri).path!!).exists())
            assertTrue(File(Uri.parse(b.uri).path!!).exists())
        }
    }

    @Test fun emptyListInvites() {
        ActivityScenario.launch(BooksActivity::class.java).use {
            waitFor("пусто") { runCatching { onView(withId(R.id.empty)).check(matches(isDisplayed())) }.isSuccess }
            onView(withId(R.id.open)).check(matches(isDisplayed()))
        }
    }

    /** Права на файл больше нет: запись цела, строка предлагает выбрать файл снова, у той же книги место остается. */
    @Test fun lostFilePickedAgainKeepsPlace() {
        val b = opened("a.fb2", "Старый мост")
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        store.remove(b.uri); store.put(b.copy(uri = "content://gone/1", position = 300))
        val m = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(i: Intent) = if (i.action == Intent.ACTION_OPEN_DOCUMENT) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uriOf("a.fb2"))) else null
        }
        ins.addMonitor(m)
        try {
            ActivityScenario.launch(BooksActivity::class.java).use { sc ->
                waitFor("строка") { rows(sc).size == 1 }
                assertEquals(ctx.getString(R.string.books_reopen), rows(sc)[0].second)
                sc.onActivity { it.findViewById<View>(R.id.book).performClick() }   // не касанием: на занятом телефоне оно выходит долгим
                waitFor("выбор файла") { m.hits == 1 }
                waitFor("книга открыта") { states.lastOrNull()?.uri != null }
                assertEquals("место переехало к новому uri", 300, now.offset)
                assertEquals(1, store.all().size)
                assertNotEquals("content://gone/1", store.all()[0].uri)
                // открытый экран книги держит сервис: закрыть и его
                main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).forEach { it.finish() } }
            }
        } finally { ins.removeMonitor(m) }
    }

    /** Идет чтение: наверху строка с паузой; после паузы строка остается, чтобы фокус чтеца не пропал. */
    @Test fun nowReadingStrip() {
        PlayerService.open(ctx, file("a.fb2", fb2("Старый мост", listOf(paras(20)))), null, true)
        waitFor("читает", 60_000) { now.playing && now.uri != null }
        ActivityScenario.launch(BooksActivity::class.java).use {
            onView(withId(R.id.nowTitle)).check(matches(withText(ctx.getString(R.string.now_reading, "Старый мост"))))
            onView(withId(R.id.nowToggle)).perform(click())
            waitFor("пауза") { !now.playing }
            onView(withId(R.id.nowTitle)).check(matches(withText(ctx.getString(R.string.now_paused, "Старый мост"))))
            onView(withId(R.id.nowToggle)).check { v, _ -> assertEquals(ctx.getString(R.string.player_play), (v as View).contentDescription) }
        }
    }
}
