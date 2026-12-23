package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.core.view.children
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.tabs.TabLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.library.LibBy
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/** Обложки в списке книг. Папки дает TestDocs, как в [LibraryScreenTest]. */
@RunWith(AndroidJUnit4::class)
class CoversTest : BookScreen() {
    private val docs = Docs(ctx)
    private var picks: Uri? = null
    private val picker = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(i: Intent) = if (i.action == Intent.ACTION_OPEN_DOCUMENT_TREE) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(picks)) else null
    }
    @Before fun docs() {
        docs.start(); ins.addMonitor(picker)
        ReadingPrefs(ctx).dimImagesAtNight = false   // телефон может быть и в темной теме
    }
    @After fun noDocs() { ins.removeMonitor(picker); docs.finish() }

    private lateinit var a: BooksActivity
    private fun screen(test: (ActivityScenario<BooksActivity>) -> Unit) = ActivityScenario.launch(BooksActivity::class.java).use { sc -> sc.onActivity { a = it }; tab(1); test(sc) }
    private fun tab(i: Int) = main { a.findViewById<TabLayout>(R.id.tabs).run { selectTab(getTabAt(i)) } }
    private fun pick() { picks = docs.pick("mem:Books"); main { a.findViewById<View>(R.id.libraryPick).performClick() } }
    private fun away(sc: ActivityScenario<BooksActivity>, change: () -> Unit) { sc.moveToState(Lifecycle.State.CREATED); change(); sc.moveToState(Lifecycle.State.RESUMED); sc.onActivity { a = it } }
    private val rows get() = a.findViewById<RecyclerView>(if (a.findViewById<View>(R.id.library).isShown) R.id.libraryRows else R.id.books).children.toList()
    private fun row(title: String) = rows.firstOrNull { it.findViewById<TextView>(R.id.title).text.toString() == title }

    private fun fb2(title: String, color: Int): String {
        val pic = Bitmap.createBitmap(300, 450, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val png = Base64.encodeToString(ByteArrayOutputStream().also { pic.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray(), Base64.NO_WRAP)
            .replace(Regex("(?<=N)N|(?<=P)P"), "\n$0")   // Docs.many ставит номер вместо NN и PP
        return Docs.fb2(title, series = "<coverpage><image l:href=\"#c.png\"/></coverpage>").replace("</FictionBook>", "<binary id=\"c.png\" content-type=\"image/png\">$png</binary></FictionBook>")
    }
    /** Что нарисовано посередине обложки: "red", "blue", "dim" - красный приглушен, "" - буква. */
    private fun look(r: View?): String {
        val v = r?.findViewById<View>(R.id.cover) ?: return "нет строки"
        val c = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888).also { v.draw(Canvas(it)) }.getPixel(v.width / 2, v.height / 2)
        val (red, green, blue) = listOf(Color.red(c), Color.green(c), Color.blue(c))
        return when { red > 235 && green < 60 && blue < 60 -> "red"; red in 190..230 && green < 60 && blue < 60 -> "dim"; blue > 235 && red < 60 && green < 60 -> "blue"; else -> "" }
    }
    private fun waitLook(title: String, want: String) = waitFor("$title: $want") { main { look(row(title)) } == want }

    /** Обе вкладки, книга без обложки и битая - буква; файл заменили - обложка новая; настройка и темная тема. */
    @Test fun bothTabs() {
        docs.write("Books/a.fb2", fb2("Мост", Color.RED)); docs.write("Books/b.fb2", Docs.fb2("Туман")); docs.write("Books/c.fb2", "<FictionBook><description><title-info><book-title>Битая</book-title><coverpage><image href=\"#c\"/></coverpage></title-info></description><binary id=\"c\">AAAA</binary>")
        screen { sc ->
            pick(); waitLook("Мост", "red"); Thread.sleep(500)
            main { for (t in listOf("Туман", "Битая")) { assertEquals(t, "", look(row(t))); assertEquals(t.take(1), row(t)!!.findViewById<TextView>(R.id.cover).text.toString()) } }
            PlayerService.open(ctx, main { Library.uri(Library.index.books.single { it.title == "Мост" }) }, null, false); waitFor("открыта", 60_000) { store.all().any { it.length > 0 } }
            away(sc) {}; tab(0); waitLook("Мост", "red"); tab(1)

            docs.write("Books/a.fb2", fb2("Мост", Color.BLUE)); main { Library.refresh(ctx) }; waitLook("Мост", "blue")
            tab(0); away(sc) {}; waitLook("Мост", "blue")
            away(sc) { PlayerPrefs(ctx).covers = false }; waitLook("Мост", "")
            docs.write("Books/a.fb2", fb2("Мост", Color.RED)); away(sc) { PlayerPrefs(ctx).covers = true; ReadingPrefs(ctx).run { theme = ReaderTheme.BLACK; dimImagesAtNight = true } }; Thread.sleep(1500)   // тему сменили: экран строится заново
            a = resumed() as BooksActivity; waitLook("Мост", "dim")
            away(sc) { ReadingPrefs(ctx).dimImagesAtNight = false }; a = resumed() as BooksActivity; waitLook("Мост", "red")
            docs.delete("Books/a.fb2"); away(sc) {}; a = resumed() as BooksActivity; waitLook("Мост", "")
        }
    }
    private fun resumed() = main { androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED).firstOrNull() }

    /** Чтец на строке, а у нее появляется обложка: фокус на месте, о перемене чтецу не сообщают. */
    @Test fun readerDoesNotNotice() {
        docs.write("Books/a.fb2", fb2("Мост", Color.RED)); docs.write("Books/b.fb2", fb2("Туман", Color.RED)); PlayerPrefs(ctx).covers = false
        asReader { screen { sc ->
            pick(); waitFor("книги") { main { row("Туман") } != null }; waitFor("названия") { Library.index.books.all { it.read } }; Thread.sleep(2500)
            fun book() = row("Туман")!!.findViewById<View>(R.id.book)
            main { book().performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }; waitFor("фокус") { main { book().isAccessibilityFocused } }
            val news = CopyOnWriteArrayList<String>(); PlayerPrefs(ctx).covers = true
            ins.uiAutomation.setOnAccessibilityEventListener { if (it.packageName == ctx.packageName) news += AccessibilityEvent.eventTypeToString(it.eventType) }
            try { main { a.covers.start() }; waitLook("Туман", "red"); Thread.sleep(500) } finally { ins.uiAutomation.setOnAccessibilityEventListener(null) }
            assertEquals(emptyList<String>(), news.toList())
            main {
                assertTrue(book().isAccessibilityFocused)
                assertTrue("обложка чтецу не видна", !row("Туман")!!.findViewById<View>(R.id.cover).isImportantForAccessibility)
            }
        } }
    }

    /** 4466 книг с обложками: прокрутка сверху донизу; главный поток не ждет, внизу обложки есть. */
    @Test fun thousandsScroll() {
        // у всех один автор: одна стопка на все книги
        docs.many("Books", Docs.BIG, fb2("Книга NN", Color.RED)); PlayerPrefs(ctx).libraryBy = LibBy.AUTHORS
        screen {
            pick(); waitFor("названия", 240_000) { Library.index.books.run { size == Docs.BIG && all { it.read } } }; waitFor("автор") { main { row("Петров") } != null }
            main { row("Петров")!!.findViewById<View>(R.id.book).performClick() }; waitFor("книги") { main { rows.size } > 3 }
            val list = main { a.findViewById<RecyclerView>(R.id.libraryRows) }
            var worst = 0L; var sum = 0L; var n = 0; val t = SystemClock.elapsedRealtime()
            while (main { list.canScrollVertically(1) } && n < 600) {
                val s = SystemClock.elapsedRealtime(); main { list.scrollBy(0, if (n < 300) 400 else 4000) }; val d = SystemClock.elapsedRealtime() - s
                worst = maxOf(worst, d); sum += d; n++; Thread.sleep(16)
            }
            Log.i("RuVoiceTest", "обложки, ${Docs.BIG} книг: шаг прокрутки в среднем ${sum / n} мс, самый долгий $worst мс, шагов $n за ${SystemClock.elapsedRealtime() - t} мс")
            val s = SystemClock.elapsedRealtime(); waitFor("обложки на экране", 10_000) { main { rows.all { look(it) == "red" } } }
            Log.i("RuVoiceTest", "обложки: экран заполнен через ${SystemClock.elapsedRealtime() - s} мс")
            assertTrue("шаг $worst мс", worst < 200)
        }
    }
}
