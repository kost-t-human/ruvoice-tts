package ru.kost.ruvoice.reader

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.android.material.tabs.TabLayout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.library.Docs
import ru.kost.ruvoice.library.LibIndex
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.PlayerService
import java.io.File

/** Вкладка "Библиотека". Папки дает TestDocs из тестового пакета, вместо системного окна - ответ теста. */
@RunWith(AndroidJUnit4::class)
class LibraryScreenTest : BookScreen() {
    private val docs = Docs(ctx)
    private var picks: Uri? = null
    private val picker = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(i: Intent) = if (i.action == Intent.ACTION_OPEN_DOCUMENT_TREE) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(picks)) else null
    }
    @Before fun docs() { docs.start(); ins.addMonitor(picker) }
    @After fun noDocs() { ins.removeMonitor(picker); docs.finish() }

    private lateinit var a: BooksActivity
    private fun screen(test: (ActivityScenario<BooksActivity>) -> Unit) = ActivityScenario.launch(BooksActivity::class.java).use { sc -> sc.onActivity { a = it }; tab(1); test(sc) }
    private fun tab(i: Int) = main { a.findViewById<TabLayout>(R.id.tabs).run { selectTab(getTabAt(i)) } }
    private fun <V : View> v(id: Int): V = a.findViewById(id)
    /** Строки на экране: название и подпись. */
    private fun rows() = main { v<RecyclerView>(R.id.libraryRows).run { (0 until childCount).map { getChildAt(it) }.map { r -> r.findViewById<TextView>(R.id.title).text.toString() to r.findViewById<TextView>(R.id.meta).run { if (visibility == View.VISIBLE) text.toString() else "" } } } }
    private fun titles() = rows().map { it.first }
    private fun tap(title: String, news: Boolean = false) = main { row(title).performClick(); if (news) repeat(3) { a.library.onIndex() } }
    private fun back() = main { a.onBackPressedDispatcher.onBackPressed() }
    private fun books(n: Int) = ctx.resources.getQuantityString(R.plurals.library_books, n, n)
    private fun pick(id: String) { picks = docs.pick(id); main { v<View>(R.id.libraryPick).performClick() } }

    @Test fun pickedFolderFillsLibrary() {
        docs.write("Books/Лем/Том 10.fb2", Docs.fb2("Непобедимый", "Лем")); docs.write("Books/Лем/Том 2.fb2", Docs.fb2("Солярис", "Лем")); docs.write("Books/мост.fb2", fb2("Старый мост", listOf(paras(4))))
        val copies = File(ctx.filesDir, "books").list().orEmpty().toSet()
        screen {
            waitFor("приглашение") { main { v<View>(R.id.libraryEmpty).isShown && v<View>(R.id.libraryPick).isShown && !v<View>(R.id.librarySearch).isShown } }
            pick("mem:Books")
            waitFor("книги") { titles() == listOf("Лем", "Старый мост") }
            assertTrue(rows()[0].second, books(2) in rows()[0].second)
            assertEquals(ctx.getString(R.string.library_tab_count, ctx.getString(R.string.library_tab), books(3)), main { v<TabLayout>(R.id.tabs).getTabAt(1)!!.contentDescription.toString() })
            tap("Лем"); waitFor("в папке") { titles().sorted() == listOf("Непобедимый", "Солярис") }
            assertEquals("Лем", main { v<TextView>(R.id.libraryWhere).run { assertTrue(isShown); text.toString() } })
            back(); waitFor("назад") { titles() == listOf("Лем", "Старый мост") }
            main { v<EditText>(R.id.libraryQuery).setText("лем непоб") }; waitFor("поиск") { titles() == listOf("Непобедимый") }
            assertEquals(ctx.getString(R.string.library_found, books(1)), main { v<TextView>(R.id.libraryStatus).text.toString() })
            back(); waitFor("поиск убран") { titles().size == 2 }
            tap("Старый мост"); waitFor("книга открыта", 60_000) { states.lastOrNull()?.uri != null }
            val e = store.all().single()
            assertEquals(main { Library.uri(Library.index.books.single { it.title == "Старый мост" }).toString() }, e.uri); assertEquals("копии нет", copies, File(ctx.filesDir, "books").list().orEmpty().toSet())
            main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<ReaderActivity>().forEach { it.finish() } }
            store.update(e.uri) { it.copy(position = it.length / 2) }
            tab(0); tab(1); main { a.recreate() }; again()
            waitFor("вкладка та же, процент виден") { rows().any { it.first == "Старый мост" && it.second == ctx.getString(R.string.books_percent, 50) } }
        }
    }

    /** Ушли с экрана и вернулись. */
    private fun away(sc: ActivityScenario<BooksActivity>) { sc.moveToState(Lifecycle.State.CREATED); sc.moveToState(Lifecycle.State.RESUMED) }
    private fun again() = waitFor("экран заново") { (main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() } as? BooksActivity)?.takeIf { it !== a }?.also { a = it } != null }

    /** Телефон мог и не повернуться: экран остается прежним. */
    private fun turn(to: Int) {
        val want = if (to == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        main { a.requestedOrientation = to }
        waitFor("поворот") { (main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() } as? BooksActivity)?.takeIf { it.resources.configuration.orientation == want }?.also { a = it } != null }
    }

    /** Новость от обхода приходит между касанием и показом строк: папка все равно названа, а назад - на строку, из которой вошли. */
    @Test fun newsDoesNotLoseEntry() {
        docs.many("Books", 3000, Docs.fb2("Книга NN"))
        screen {
            pick("mem:Books"); waitFor("полки", 60_000) { titles().firstOrNull() == "Полка 0" }
            fun pane() = main { ViewCompat.getAccessibilityPaneTitle(v<View>(R.id.libraryRows))?.toString() }
            main { v<RecyclerView>(R.id.libraryRows).scrollToPosition(25) }; waitFor("нижние") { "Полка 25" in titles() }
            tap("Полка 25", news = true); waitFor("вошли") { titles().first().startsWith("Книга") }
            assertEquals("Полка 25", pane())
            main { a.onBackPressedDispatcher.onBackPressed(); repeat(3) { a.library.onIndex() } }; waitFor("вышли") { titles().first().startsWith("Полка") }
            assertEquals("Books", pane())
            waitFor("на той же строке") { main { (v<RecyclerView>(R.id.libraryRows).layoutManager as LinearLayoutManager).run { 25 in findFirstVisibleItemPosition()..findLastVisibleItemPosition() } } }
        }
    }

    /** Вышли из папки, которая ниже первого экрана: ее строка видна целиком, шапка ее не вытолкнула. */
    @Test fun backToRowBelowScreen() {
        for (i in 1..30) docs.write("Books/Полка $i/a.fb2", Docs.fb2("Книга $i"))
        for (scale in listOf("1.0", "2.0")) atFont(scale) { screen {
            turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
            if (Library.index.folders.isEmpty()) pick("mem:Books")
            waitFor("полки") { titles().firstOrNull() == "Полка 1" }
            main { v<RecyclerView>(R.id.libraryRows).scrollToPosition(25) }; waitFor("нижние") { "Полка 26" in titles() }
            tap("Полка 26"); waitFor("вошли") { titles() == listOf("Книга 26") }
            back(); waitFor("вышли") { "Полка 26" in titles() }; Thread.sleep(300)
            main { val row = row("Полка 26"); val r = Rect(); assertTrue("шрифт $scale: строки не видно", row.getGlobalVisibleRect(r)); assertEquals("шрифт $scale: строка видна не целиком", row.height, r.height()) }
        } }
    }
    private fun row(title: String): View = v<RecyclerView>(R.id.libraryRows).run { (0 until childCount).map { getChildAt(it) }.single { it.findViewById<TextView>(R.id.title).text.toString() == title }.findViewById(R.id.book) }

    /** Обход закончился: фокус чтеца идет на первую строку, только если человек еще ничем не занят - не в списке и не в поиске. */
    @Test fun scanEndKeepsReaderFocus() {
        for (n in listOf("Books", "Audio", "Texts")) docs.write("$n/a.fb2", Docs.fb2("Книга $n"))
        val ui = ins.uiAutomation; val flags = ui.serviceInfo.flags
        fun touch(f: Int) { ui.serviceInfo = ui.serviceInfo.apply { this.flags = f } }
        fun focused() = main { v<ViewGroup>(R.id.libraryRows).children.filter { r -> (r as ViewGroup).descendants.any { it.isAccessibilityFocused } }.map { it.findViewById<TextView>(R.id.title).text.toString() }.toList() }
        try {
            touch(flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)   // без него система фокус чтеца не дает
            waitFor("режим чтеца") { ctx.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled }
            screen {
                pick("mem:Books"); waitFor("на первой строке") { focused() == listOf("Книга Books") }
                main { row("Книга Books").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null) }
                pick("mem:Audio"); waitFor("две папки") { titles() == listOf("Audio", "Books") }
                main { v<EditText>(R.id.libraryQuery).requestFocus() }; Thread.sleep(1500)
                assertEquals("печатает в поиске", emptyList<String>(), focused())
                main { v<EditText>(R.id.libraryQuery).clearFocus() }
                pick("mem:Texts"); waitFor("три папки") { titles() == listOf("Audio", "Books", "Texts") }
                main { row("Books").performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }; Thread.sleep(1500)
                assertEquals("читает список", listOf("Books"), focused())
            }
        } finally { touch(flags) }
    }

    /** Карту вынули: список прежний, об этом сказано. Папку убрали: книг нет, в "Последних" книга ждет файла со своим местом. */
    @Test fun lostAndRemovedFolder() {
        docs.write("Books/мост.fb2", fb2("Старый мост", listOf(paras(4))))
        screen {
            pick("mem:Books"); waitFor("книга") { titles() == listOf("Старый мост") }
            PlayerService.open(ctx, main { Library.uri(Library.index.books.single()) }, null, false); waitFor("открыта") { store.all().size == 1 }
            docs.card(there = false); main { Library.refresh(ctx, byUser = true) }
            waitFor("сказано") { main { v<TextView>(R.id.libraryStatus).run { isShown && text.toString() == ctx.getString(R.string.library_lost) } } }
            assertEquals(listOf("Старый мост"), titles())
            docs.card(there = true)
            main { Library.remove(ctx, Library.index.folders.single().tree) }
            waitFor("снова приглашение") { main { v<View>(R.id.libraryEmpty).isShown } }
            tab(0); away(it)
            waitFor("ждет файла") { main { a.findViewById<RecyclerView>(R.id.books).getChildAt(0)?.findViewById<TextView>(R.id.meta)?.text.toString() == ctx.getString(R.string.books_reopen) } }
        }
    }

    @Test fun nestedFolderIsTold() {
        docs.write("Books/Лем/a.fb2", Docs.fb2("Солярис")); docs.write("Audio/b.fb2", Docs.fb2("Туман"))
        screen {
            pick("mem:Books"); waitFor("книги") { titles() == listOf("Лем") }
            pick("mem:Books/Лем"); waitFor("сказано") { runCatching { tapSeen(ctx.getString(R.string.library_inside, "Books")) }.isSuccess }
            assertEquals(1, Library.index.folders.size)
            pick("mem:Audio"); waitFor("две папки") { titles() == listOf("Audio", "Books") }
            main { a.findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar).showOverflowMenu() }
            tapOn(withText(R.string.library_folders), androidx.test.espresso.matcher.RootMatchers.isPlatformPopup())
            assertTrue(main { texts(a.library.dialog!!.window!!.decorView).any { it.text.toString() == "Audio, ${books(1)}" } })
            tapOn(withContentDescription(ctx.getString(R.string.library_remove_name, "Audio")), isDialog()); tapOn(withText(R.string.library_remove), isDialog())
            waitFor("одна папка") { titles() == listOf("Лем") }
        }
    }
    private fun tapSeen(text: String) { androidx.test.espresso.Espresso.onView(withText(text)).check(androidx.test.espresso.assertion.ViewAssertions.matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed())) }

    /** 4466 книг: первый показ готового индекса и самая долгая задержка главного потока, пока идут обход и названия. */
    @Test fun thousandsOnScreen() {
        docs.many("Books", Docs.BIG, Docs.big())
        screen {
            pick("mem:Books"); waitFor("полки", 60_000) { titles().firstOrNull() == "Полка 0" }
            tap("Полка 0"); waitFor("книги") { titles().firstOrNull()?.startsWith("Книга") == true }
            var worst = 0L; val t = SystemClock.elapsedRealtime()
            while (Library.index.books.any { !it.read } && SystemClock.elapsedRealtime() - t < 120_000) { val s = SystemClock.elapsedRealtime(); main {}; worst = maxOf(worst, SystemClock.elapsedRealtime() - s); Thread.sleep(15) }
            Log.i("RuVoiceTest", "библиотека ${Docs.BIG}: главный поток ждал не больше $worst мс, названия за ${SystemClock.elapsedRealtime() - t} мс")
        }
        docs.restart(); val t = SystemClock.elapsedRealtime()
        screen { waitFor("первый показ") { titles().isNotEmpty() }; Log.i("RuVoiceTest", "библиотека ${Docs.BIG}: первый показ ${SystemClock.elapsedRealtime() - t} мс") }
    }

    private fun sh(cmd: String) = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(cmd)).bufferedReader().use { it.readText().trim() }

    /** Обычный и крупный шрифт: ничего не обрезано, картинки экрана в cache/ui-shots. Рисует само окно, без чужих уведомлений сверху. */
    @Test fun looksAtBothFontSizes() {
        docs.write("Книги/Станислав Лем/Солярис.fb2", Docs.fb2("Солярис", "Лем")); docs.write("Книги/Станислав Лем/Непобедимый.fb2", Docs.fb2("Непобедимый", "Лем"))
        docs.write("Книги/Детективы/Собака.fb2", Docs.fb2("Собака Баскервилей", "Дойл")); docs.write("Книги/Аудиоспектакли, тексты/Пьеса.txt", "Пьеса.")
        docs.write("Книги/Остров.fb2", fb2("Таинственный остров", listOf(paras(4)))); docs.write("Книги/Капитан.fb2", Docs.fb2("Пятнадцатилетний капитан", "Верн"))
        docs.write("Книги/Записки о путешествии по северным рекам, часть 2.txt", "Записки.")
        val dir = File(ctx.cacheDir, "ui-shots").apply { deleteRecursively(); mkdirs() }
        fun shot(name: String) {
            Thread.sleep(700)
            val b = main { a.window.decorView.run { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { draw(Canvas(it)) } } }
            File(dir, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            main { for (v in texts(a.findViewById(R.id.library))) assertFalse("$name обрезано: ${v.text}", v.isShown && v.layout?.run { getEllipsisCount(lineCount - 1) > 0 || height > v.height } == true) }
        }
        for ((n, scale) in listOf("обычный" to "1.0", "крупный" to "2.0")) atFont(scale) {
            docs.restart(); File(ctx.cacheDir, "test-library.txt").writeText(LibIndex().text())
            screen {
                turn(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                waitFor("пусто") { main { v<View>(R.id.libraryEmpty).isShown } }; shot("$n-1-пусто")
                pick("mem:Книги"); waitFor("названия") { Library.index.books.run { isNotEmpty() && all { it.read } } }
                PlayerService.open(ctx, main { Library.uri(Library.index.books.single { it.title == "Таинственный остров" }) }, null, false); waitFor("открыта", 60_000) { store.all().isNotEmpty() }
                store.edit { l -> l.map { it.copy(position = it.length / 3) } }
                away(it)
                waitFor("папки и книги") { titles().first() == "Аудиоспектакли, тексты" }; shot("$n-2-папки и книги")
                main { v<RecyclerView>(R.id.libraryRows).run { scrollToPosition(adapter!!.itemCount - 1) } }; shot("$n-3-книги")
                main { v<RecyclerView>(R.id.libraryRows).scrollToPosition(0) }; waitFor("наверх") { ("Станислав Лем" in titles()).also { if (!it) main { v<RecyclerView>(R.id.libraryRows).scrollToPosition(2) } } }
                tap("Станислав Лем"); waitFor("в папке") { titles().sorted() == listOf("Непобедимый", "Солярис") }; shot("$n-4-внутри папки")
                main { v<EditText>(R.id.libraryQuery).setText("лем") }; waitFor("найдено") { main { v<TextView>(R.id.libraryStatus).run { isShown && text.toString() == ctx.getString(R.string.library_found, books(2)) } } }; shot("$n-5-поиск")
                main { v<EditText>(R.id.libraryQuery).setText("") }; waitFor("поиск убран") { main { v<TextView>(R.id.libraryStatus).run { !isShown } } }
                turn(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE); waitFor("лежа") { titles().isNotEmpty() }; shot("$n-6-лежа")
                // короткий список сам не прокручивается, чтец листает весь экран вместе с шапкой
                assertTrue(main { v<View>(R.id.library).performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null) }); shot("$n-7-лежа, прокручено")
                main { val r = Rect(); v<View>(R.id.libraryHead).run { assertFalse("шапка на месте", getGlobalVisibleRect(r)) }; v<View>(R.id.libraryRows).getGlobalVisibleRect(r); assertTrue("списку осталось ${r.height()}", r.height() > 88 * a.resources.displayMetrics.density) }
            }
            ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
            store.edit { emptyList() }
        }
    }
    private fun atFont(scale: String, test: () -> Unit) {
        val old = sh("settings get system font_scale")
        try { sh("settings put system font_scale $scale"); waitFor("шрифт") { ctx.resources.configuration.fontScale == scale.toFloat() }; test() }
        finally { if (old == "null" || old.isEmpty()) sh("settings delete system font_scale") else sh("settings put system font_scale $old") }
    }
    private fun texts(v: View): List<TextView> = if (v is TextView) listOf(v) else (v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { texts(g.getChildAt(it)) } }.orEmpty()
}
