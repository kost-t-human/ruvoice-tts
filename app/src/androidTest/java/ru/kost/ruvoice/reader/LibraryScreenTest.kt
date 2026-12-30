package ru.kost.ruvoice.reader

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
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.ListView
import android.widget.RadioButton
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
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
import ru.kost.ruvoice.library.LibBy
import ru.kost.ruvoice.library.LibIndex
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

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
    /** Поиск и кнопки над списком есть у обеих вкладок под одними id: здесь нужны библиотечные. */
    private fun <V : View> v(id: Int): V = a.findViewById<View>(R.id.library).findViewById<V?>(id) ?: a.findViewById(id)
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
            waitFor("приглашение") { main { v<View>(R.id.libraryEmpty).isShown && v<View>(R.id.libraryPick).isShown && !v<View>(R.id.shelfSearch).isShown } }
            pick("mem:Books")
            waitFor("книги") { titles() == listOf("Лем", "Старый мост") }
            assertTrue(rows()[0].second, books(2) in rows()[0].second)
            assertEquals(ctx.getString(R.string.library_tab_count, ctx.getString(R.string.library_tab), books(3)), main { v<TabLayout>(R.id.tabs).getTabAt(1)!!.contentDescription.toString() })
            tap("Лем"); waitFor("в папке") { titles().sorted() == listOf("Непобедимый", "Солярис") }
            assertEquals("Лем", main { v<TextView>(R.id.libraryWhere).run { assertTrue(isShown); text.toString() } })
            back(); waitFor("назад") { titles() == listOf("Лем", "Старый мост") }
            main { v<EditText>(R.id.shelfQuery).setText("лем непоб") }; waitFor("поиск") { titles() == listOf("Непобедимый") }
            assertEquals(ctx.getString(R.string.library_found, books(1)), main { v<TextView>(R.id.libraryStatus).text.toString() })
            back(); waitFor("поиск убран") { titles().size == 2 }
            tap("Старый мост"); waitFor("книга открыта", 60_000) { states.lastOrNull()?.uri != null }
            val e = store.all().single()
            assertEquals(main { Library.uri(Library.index.books.single { it.title == "Старый мост" }).toString() }, e.uri); assertEquals("копии нет", copies, File(ctx.filesDir, "books").list().orEmpty().toSet())
            main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).filterIsInstance<ReaderActivity>().forEach { it.finish() } }
            // плеер, закрываясь, пишет свое место: сначала дождаться его
            ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис остановлен", 10_000) { !PlayerService.runningForTest }
            store.update(e.uri) { it.copy(position = it.length / 2) }
            tab(0); tab(1); main { a.recreate() }; again()
            waitFor("вкладка та же, процент виден") { rows().any { it.first == "Старый мост" && it.second.startsWith(ctx.getString(R.string.books_percent, 50)) } }
        }
    }

    /** Слово есть только в описании: книга найдена, и сказано почему; "О книге" показывает описание, в меню и у чтеца. */
    @Test fun aboutBook() {
        docs.write("Books/a.fb2", Docs.fb2("Солярис", "Лем", series = "<sequence name=\"Мир\" number=\"2\"/>", about = "<p>Планета и океан.</p><p>Второй абзац.</p>")); docs.write("Books/b.fb2", Docs.fb2("Мост"))
        screen {
            pick("mem:Books"); waitFor("книги") { titles().toSet() == setOf("Мост", "Солярис") }
            main { v<EditText>(R.id.shelfQuery).setText("океан") }; waitFor("по описанию") { titles() == listOf("Солярис") && ctx.getString(R.string.library_by_about) in rows()[0].second }
            main { v<EditText>(R.id.shelfQuery).setText("солярис") }; waitFor("по названию") { titles() == listOf("Солярис") && ctx.getString(R.string.library_by_about) !in rows()[0].second }
            val name = ctx.getString(R.string.book_about)
            assertTrue("у чтеца", main { ViewCompat.getAccessibilityDelegate(row("Солярис")); row("Солярис").createAccessibilityNodeInfo().actionList.any { it.label?.toString() == name } })
            main { (row("Солярис").parent as View).findViewById<View>(R.id.more).performClick() }; tapOn(withText(name), isPlatformPopup())
            seen(androidx.test.espresso.matcher.ViewMatchers.withText("Планета и океан.\nВторой абзац."), isDialog()); tapOn(withText(R.string.close), isDialog())
            // заметка к книге, которую не открывали: в "Последних" она от этого не появляется
            main { (row("Солярис").parent as View).findViewById<View>(R.id.more).performClick() }; tapOn(withText(name), isPlatformPopup()); tapOn(withText(R.string.about_note_add), isDialog())
            androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.field)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.replaceText("Мыслящий океан")); tapOn(withText(R.string.save), isDialog())
            seen(androidx.test.espresso.matcher.ViewMatchers.withSubstring(ctx.getString(R.string.about_note, "Мыслящий океан")), isDialog()); tapOn(withText(R.string.close), isDialog())
            store.all().single().run { assertEquals("Мыслящий океан", note); assertEquals(0, openedAt) }
            back(); waitFor("все") { titles().size == 2 }; main { (row("Мост").parent as View).findViewById<View>(R.id.more).performClick() }; tapOn(withText(name), isPlatformPopup())
            seen(androidx.test.espresso.matcher.ViewMatchers.withSubstring(ctx.getString(R.string.book_about_none)), isDialog()); tapOn(withText(R.string.close), isDialog())
        }
    }

    /** Описание в строке книги: само - только по настройке, у найденной словом из него - вокруг слова и жирным. */
    @Test fun aboutLines() {
        docs.write("Books/a.fb2", Docs.fb2("Солярис", "Лем", about = "<p>" + "Долгое вступление к книге. ".repeat(9) + "Планета и Океан.</p>")); docs.write("Books/b.fb2", Docs.fb2("Мост"))
        val p = ru.kost.ruvoice.player.PlayerPrefs(ctx)
        screen { sc ->
            fun about(t: String) = main { (row(t).findViewById<TextView>(R.id.about)).run { if (visibility == View.VISIBLE) text else "" } }
            pick("mem:Books"); waitFor("книги") { titles().toSet() == setOf("Мост", "Солярис") && Library.index.books.all { it.read } }; assertEquals("", about("Солярис").toString())
            main { v<EditText>(R.id.shelfQuery).setText("океан") }; waitFor("вокруг слова") { titles() == listOf("Солярис") && "Планета и Океан" in about("Солярис") }
            val t = about("Солярис"); assertTrue("$t", t.startsWith("…"))
            (t as android.text.Spanned).run { getSpans(0, length, android.text.style.StyleSpan::class.java).single().let { assertEquals("Океан", substring(getSpanStart(it), getSpanEnd(it))) } }
            p.aboutLines = 2; back(); away(sc); waitFor("начало") { titles().size == 2 && about("Солярис").startsWith("Долгое вступление") }; assertEquals(2, main { row("Солярис").findViewById<TextView>(R.id.about).maxLines }); assertEquals("", about("Мост").toString())
        }
    }

    /** Долгий обход: книги и ход видны сразу, уход с экрана его не прерывает, процесс держит служба. */
    @Test fun longScanGoesOn() {
        docs.many("Books", 1000, Docs.fb2("Книга NN")); docs.lag(1000)
        fun line() = main { v<TextView>(R.id.libraryStatus).run { if (isShown) text.toString() else "" } }
        fun held() = @Suppress("DEPRECATION") ctx.getSystemService(android.app.ActivityManager::class.java).getRunningServices(100).any { it.service.className.endsWith("LibraryService") && it.foreground }
        screen { sc ->
            pick("mem:Books"); waitFor("книги до конца обхода") { titles().isNotEmpty() && Library.scanning }
            waitFor("ход") { ctx.getString(R.string.library_progress, "|", "Полка ").substringAfter("|").dropLast(1) in line() }
            waitFor("служба") { held() }
            sc.moveToState(Lifecycle.State.CREATED); waitFor("обход дошел", 30_000) { !Library.scanning && Library.index.books.size == 1000 }
            waitFor("названия", 60_000) { Library.index.books.all { it.read } }; waitFor("служба ушла") { !held() }
            sc.moveToState(Lifecycle.State.RESUMED); waitFor("строка пуста") { line() == "" && titles().isNotEmpty() }
        }
    }

    /** Обложка крупнее и название целиком - сразу, как вернулись из настроек. */
    @Test fun coverSizeAndFullTitles() {
        val long = "Удивительные приключения барона Мюнхгаузена на суше и на море, рассказанные им самим в кругу друзей за бутылкой вина, а также его дядей и другими родственниками с полным перечнем стран и островов"
        docs.write("Books/a.fb2", Docs.fb2(long)); val p = ru.kost.ruvoice.player.PlayerPrefs(ctx)
        screen { sc ->
            pick("mem:Books"); waitFor("книга") { titles().size == 1 }
            fun wide() = main { row(long).findViewById<View>(R.id.cover).width }
            fun cut() = main { row(long).findViewById<TextView>(R.id.title).run { layout.getEllipsisCount(lineCount - 1) > 0 } }
            val was = wide(); assertTrue("обрезано", cut())
            p.coverSize = 200; p.fullTitles = true; away(sc); waitFor("крупнее, целиком") { wide() in was * 2 - 2..was * 2 + 2 && !cut() }
        }
    }

    /** Папка не прочлась: под поиском строка, по нажатию - какая. */
    @Test fun tellsUnreadFolders() {
        docs.write("Books/ABC/a.fb2", Docs.fb2("Первая")); docs.write("Books/b.fb2", Docs.fb2("Вторая")); docs.shut("ABC")
        screen {
            pick("mem:Books"); val said = ctx.resources.getQuantityString(R.plurals.library_failed, 1, 1); fun line() = main { v<TextView>(R.id.libraryStatus).run { if (isShown) text.toString() else "" } }
            waitFor("сказано") { titles() == listOf("Вторая") && line() == said }
            main { v<View>(R.id.libraryStatus).performClick() }; seen(androidx.test.espresso.matcher.ViewMatchers.withSubstring("Books/ABC"), isDialog())
            docs.shut(null); tapOn(withText(R.string.library_refresh), isDialog()); waitFor("прочлась") { titles() == listOf("ABC", "Вторая") && line() == "" }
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
            pick("mem:Books"); waitFor("полки", 60_000) { main { v<RecyclerView>(R.id.libraryRows).adapter!!.itemCount } == 30 }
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
        for (n in listOf("Books", "Audio", "Comics", "Texts")) docs.write("$n/a.fb2", Docs.fb2("Книга $n"))
        asReader { screen {
            pick("mem:Books"); waitFor("на первой строке") { focused() == listOf("Книга Books") }
            main { row("Книга Books").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS, null) }
            for ((n, late) in listOf("Audio" to false, "Comics" to true)) {
                // курсор в поиск до конца обхода или после него, когда перенос фокуса уже назначен: 500 мс от конца обхода всегда раньше, чем 500 мс от показа строк
                val folders = Library.index.folders.size + 1; var set = false
                val type = { set = true; v<EditText>(R.id.shelfQuery).requestFocus() }
                val off = main { Library.watch(object : Library.Watcher {
                    override fun onIndex() { if (!late && !set && Library.index.folders.size == folders) type() }
                    override fun onScanned(news: Boolean) { if (late && !set) { set = true; v<View>(R.id.shelfQuery).postDelayed({ type() }, 500) } }
                }) }
                try { pick("mem:$n"); waitFor("папка $n") { titles().run { size == folders && n in this } }; Thread.sleep(1500) } finally { main { off() } }
                assertTrue("$n: курсор ушел из поиска", main { v<EditText>(R.id.shelfQuery).hasFocus() })
                assertEquals("$n: печатает в поиске", emptyList<String>(), focused())
                main { v<EditText>(R.id.shelfQuery).clearFocus() }
            }
            pick("mem:Texts"); waitFor("четыре папки") { titles() == listOf("Audio", "Books", "Comics", "Texts") }
            main { row("Books").performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }; Thread.sleep(1500)
            assertEquals("читает список", listOf("Books"), focused())
        } }
    }
    /** Отметил книгу, и отбор ее спрятал: фокус чтеца на строке, которая встала на ее место. */
    @Test fun markedAwayMovesReaderFocus() {
        for (n in 1..3) docs.write("Books/$n.fb2", Docs.fb2("Книга $n"))
        asReader { screen {
            pick("mem:Books"); waitFor("на первой строке") { focused() == listOf("Книга 1") }
            choose(R.id.shelfFilter, ctx.resources.getStringArray(R.array.library_stages)[1]); waitFor("новые") { titles().size == 3 }
            main { row("Книга 2").performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }; waitFor("на второй") { focused() == listOf("Книга 2") }
            act("Книга 2", R.string.books_mark); waitFor("на соседней", 5000) { focused() == listOf("Книга 3") }
        } }
    }
    private fun focused() = main { v<ViewGroup>(R.id.libraryRows).children.filter { r -> (r as ViewGroup).descendants.any { it.isAccessibilityFocused } }.map { it.findViewById<TextView>(R.id.title).text.toString() }.toList() }

    /** Выбрать [label] на кнопке [id] над списком, в меню фильтра за ним бывает число книг. Возвращает пункты меню и отмечен ли каждый, как меню открылось. */
    private fun choose(id: Int, label: String): List<Pair<String, Boolean>> {
        main { assertTrue(v<View>(id).run { isShown && performClick() }) }
        lateinit var list: ListView
        waitFor("меню") { runCatching { onView(isAssignableFrom(ListView::class.java)).inRoot(isPlatformPopup()).check { v, _ -> list = v as ListView } }.isSuccess && main { list.childCount } > 0 }
        val items = main { list.children.map { r -> (r as ViewGroup).descendants.run { texts(r).first { it.text.isNotEmpty() }.text.toString() to filterIsInstance<RadioButton>().single().isChecked } }.toList() }
        tapOn(withText(items.map { it.first }.first { it == label || it.startsWith(ctx.getString(R.string.shelf_count, label, 0).dropLast(1)) }), isPlatformPopup())
        waitFor("меню закрыто") { main { a.hasWindowFocus() } }
        return items
    }
    /** Действие чтеца [name] на строке. */
    private fun act(title: String, name: Int) = main {
        val r = row(title); val n = AccessibilityNodeInfo.obtain(); r.onInitializeAccessibilityNodeInfo(n)
        assertTrue(r.performAccessibilityAction(n.actionList.first { it.label == ctx.getString(name) }.id, null))
    }
    /** Действия чтеца на строке, кроме открытия. */
    private fun actions(title: String) = main { AccessibilityNodeInfo.obtain().also { row(title).onInitializeAccessibilityNodeInfo(it) }.actionList.filter { it.id != AccessibilityNodeInfo.ACTION_CLICK }.mapNotNull { it.label?.toString() } }
    private fun names(vararg id: Int) = id.map { ctx.getString(it) }
    private fun series(name: String, n: String) = "<sequence name=\"$name\" number=\"$n\"/>"

    /** Серии и авторы: стопки, внутри серии по номеру, "назад" на ту же строку; вид живет дольше экрана, выбранное чтец слышит. */
    @Test fun seriesAndAuthors() {
        for ((n, t) in listOf("12" to "Сон", "2.5" to "Ночь", "2" to "Холод")) docs.write("Books/$t.fb2", Docs.fb2(t, "Абдуллаев", series = series("Дронго", n)))
        docs.write("Books/Лем/a.fb2", Docs.fb2("Солярис", "Лем")); docs.write("Books/b.fb2", Docs.fb2("Одна", "Верн", series = series("Начатая", "1")))
        val said = CopyOnWriteArrayList<String>()
        ins.uiAutomation.setOnAccessibilityEventListener { if (it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT) said += it.text.joinToString("") }
        try { screen { sc ->
            assertFalse("без книг выбирать нечего", main { v<View>(R.id.shelfTools).isShown })
            pick("mem:Books"); waitFor("папки") { rows().contains("Сон" to ctx.getString(R.string.library_in_series, "Дронго", "12")) }
            val (bys, sorts) = listOf(R.array.library_bys, R.array.library_sorts).map { ctx.resources.getStringArray(it) }
            assertEquals(listOf(true, false, false, false), choose(R.id.libraryBy, bys[1]).map { it.second })
            waitFor("серии") { titles() == listOf("Дронго", "Одна", "Солярис") }
            assertEquals(listOf(ctx.getString(R.string.library_series), books(3)).joinToString(" · "), rows()[0].second)
            waitFor("сказано") { ctx.getString(R.string.library_shown, bys[1], books(5)) in said }
            assertEquals(ctx.getString(R.string.library_by, bys[1]), main { v<View>(R.id.libraryBy).contentDescription })
            tap("Дронго"); waitFor("по номерам") { titles() == listOf("Холод", "Ночь", "Сон") }
            assertEquals("Дронго", main { v<TextView>(R.id.libraryWhere).run { assertTrue(isShown); text.toString() } })
            main { a.recreate() }; again(); waitFor("та же серия") { titles() == listOf("Холод", "Ночь", "Сон") }
            back(); waitFor("все серии") { titles() == listOf("Дронго", "Одна", "Солярис") }
            assertEquals(listOf(false, true, false, false), choose(R.id.libraryBy, bys[2]).map { it.second })
            waitFor("авторы") { titles() == listOf("Абдуллаев", "Верн", "Лем") }
            choose(R.id.shelfSort, sorts[2]); waitFor("порядок") { ctx.getString(R.string.library_shown, sorts[2], books(5)) in said }
            main { v<EditText>(R.id.shelfQuery).setText("дронго") }; waitFor("поиск по серии") { titles().sorted() == listOf("Ночь", "Сон", "Холод") }
        } } finally { ins.uiAutomation.setOnAccessibilityEventListener(null) }
        screen { waitFor("авторы и на новом экране") { titles().toSet() == setOf("Абдуллаев", "Верн", "Лем") } }
    }

    /** Отбор и отметка "дочитана": неоткрытую отмечают из библиотеки, в "Последних" ее нет; отбор прячет строку сразу. */
    @Test fun marksAndFilter() {
        docs.write("Books/мост.fb2", fb2("Старый мост", listOf(paras(30)))); docs.write("Books/a.fb2", Docs.fb2("Солярис")); docs.write("Books/b.fb2", Docs.fb2("Туман"))
        val stages = ctx.resources.getStringArray(R.array.library_stages)
        fun status() = main { v<TextView>(R.id.libraryStatus).run { if (isShown) text.toString() else "" } }
        fun recent() = main { a.findViewById<RecyclerView>(R.id.books).adapter!!.itemCount }
        screen { sc ->
            pick("mem:Books"); waitFor("книги") { titles().sorted() == listOf("Солярис", "Старый мост", "Туман") }
            PlayerService.open(ctx, main { Library.uri(Library.index.books.single { it.title == "Старый мост" }) }, null, false); waitFor("открыта", 60_000) { store.all().any { it.length > 0 } }
            ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
            val uri = store.all().single().uri; val half = store.all().single().length / 2
            store.update(uri) { it.copy(position = half, tempo = 2f) }; PlayerPrefs(ctx).charsPerMin = 100
            away(sc)
            val state = ctx.getString(R.string.books_percent_left, BookRules.percent(store.get(uri)!!), ctx.getString(R.string.reader_min, BookRules.left(store.get(uri)!!, 100)))
            waitFor("осталось") { rows() == listOf("Солярис" to "", "Старый мост" to state, "Туман" to "") }
            val pin = names(R.string.book_about) + if (androidx.core.content.pm.ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) names(R.string.books_pin) else emptyList()
            assertEquals(names(R.string.books_aloud, R.string.books_mark) + pin, actions("Солярис")); assertEquals(names(R.string.books_aloud_on, R.string.books_mark, R.string.books_restart) + pin, actions("Старый мост"))

            choose(R.id.shelfFilter, stages[1]); waitFor("новые") { titles() == listOf("Солярис", "Туман") }
            assertEquals(ctx.getString(R.string.library_shown, stages[1], books(2)), status())
            act("Солярис", R.string.books_mark); waitFor("ушла из новых") { titles() == listOf("Туман") }
            assertEquals(1, recent())
            choose(R.id.shelfFilter, stages[3]); waitFor("дочитанные") { rows() == listOf("Солярис" to ctx.getString(R.string.books_finished)) }
            main { a.recreate() }; again(); waitFor("отбор пережил поворот") { titles() == listOf("Солярис") }
            assertEquals(ctx.getString(R.string.library_show, stages[3]), main { v<View>(R.id.shelfFilter).contentDescription })
            act("Солярис", R.string.books_unmark); waitFor("отбор пуст, приглашения нет") { titles().isEmpty() && status() == ctx.getString(R.string.library_shown, stages[3], books(0)) && !main { v<View>(R.id.libraryEmpty).isShown } }
            assertEquals("неоткрытую продолжать нечего", uri, store.last()!!.uri)

            choose(R.id.shelfFilter, stages[2]); waitFor("начатые") { titles() == listOf("Старый мост") }
            main { row("Старый мост").performLongClick() }; tapOn(withText(R.string.books_mark), isPlatformPopup()); waitFor("дочитана") { titles().isEmpty() }
            assertEquals("место прежнее", half, store.get(uri)!!.position)
            waitFor("сказано, почему пусто") { main { v<View>(R.id.shelfNoneAll).isShown && v<TextView>(R.id.shelfNoneText).text.toString() == ctx.getString(R.string.shelf_none, stages[2]) } }
            main { v<View>(R.id.shelfNoneAll).performClick() }; waitFor("все") { titles().size == 3 && !main { v<View>(R.id.shelfNone).isShown } }
            act("Старый мост", R.string.books_restart); waitFor("снова новая") { rows().all { it.second == "" } }
            assertEquals(listOf(half), store.get(uri)!!.run { assertEquals(0, position); assertEquals(0L, finishedAt); places.map { it.offset } })
        }
    }

    /** Формат вместе с состоянием: числа в меню, папка без подходящих книг спрятана, в остальных считаются только подходящие, снимается одним касанием. */
    @Test fun formatAndCounts() {
        docs.write("Books/Лем/a.fb2", Docs.fb2("Солярис")); docs.write("Books/Лем/b.txt", "Записки."); docs.write("Books/Верн/c.fb2", Docs.fb2("Остров")); docs.write("Books/d.txt", "Пьеса.")
        val stages = ctx.resources.getStringArray(R.array.library_stages); fun n(s: String, n: Int) = ctx.getString(R.string.shelf_count, s, n)
        screen {
            pick("mem:Books"); waitFor("книги") { titles() == listOf("Верн", "Лем", "d") }
            waitFor("названия") { Library.index.books.all { it.read } }; Thread.sleep(1000)
            assertFalse("снимать нечего", main { v<View>(R.id.shelfAll).isShown })
            val items = choose(R.id.shelfFilter, "TXT")
            assertEquals(listOf(n(stages[0], 4), n(stages[1], 4), n(stages[2], 0), n(stages[3], 0), n(stages[4], 0), n(stages[5], 0), n(ctx.getString(R.string.shelf_formats), 4), n("FB2", 2), n("TXT", 2)), items.map { it.first })
            assertEquals("отмечены все книги и все форматы", listOf(0, 6), items.indices.filter { items[it].second })
            waitFor("только txt") { titles() == listOf("Лем", "d") }; assertTrue(rows()[0].second, rows()[0].second.endsWith(books(1)))
            choose(R.id.shelfFilter, stages[1]); val both = listOf(stages[1], "TXT").joinToString(ctx.getString(R.string.list_comma))
            waitFor("вместе") { main { v<TextView>(R.id.libraryStatus).text.toString() } == ctx.getString(R.string.library_shown, both, books(2)) }
            assertEquals(ctx.getString(R.string.library_show, both), main { v<View>(R.id.shelfFilter).contentDescription })
            main { assertTrue(v<View>(R.id.shelfAll).run { isShown && performClick() }) }; waitFor("все") { titles() == listOf("Верн", "Лем", "d") }
            main { v<View>(R.id.shelfBack).performClick() }; waitFor("обратный порядок") { titles() == listOf("Лем", "Верн", "d") }
        }
    }

    /** Открыли книгу и вернулись: список стоит, где стоял. */
    @Test fun scrollStaysAfterReading() {
        docs.many("Books", 60, Docs.fb2("Книга NN"))
        screen { sc ->
            pick("mem:Books"); waitFor("полки", 60_000) { titles().firstOrNull() == "Полка 0" }
            waitFor("названия") { Library.index.books.all { it.read } }
            choose(R.id.libraryBy, ctx.resources.getStringArray(R.array.library_bys)[2]); waitFor("автор") { titles() == listOf("Петров") }
            tap("Петров"); waitFor("книги") { titles().size > 3 }
            val lm = main { v<RecyclerView>(R.id.libraryRows).run { scrollToPosition(40); layoutManager as LinearLayoutManager } }; Thread.sleep(500)
            val was = main { lm.findFirstVisibleItemPosition() }; assertTrue("$was", was > 20)
            val e = main { Library.index.books.first().let { BookEntry(Library.uri(it).toString(), it.title, "", 5, 1000, emptyList(), null, false, emptyList(), length = 1000) } }
            store.put(e); away(sc); Thread.sleep(1000)
            assertEquals(was, main { lm.findFirstVisibleItemPosition() })
        }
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
            pick("mem:Books"); waitFor("полки", 60_000) { main { v<RecyclerView>(R.id.libraryRows).adapter!!.itemCount } == 30 }
            tap("Полка 0"); waitFor("книги") { titles().firstOrNull()?.startsWith("Книга") == true }
            var worst = 0L; val t = SystemClock.elapsedRealtime()
            while (Library.index.books.any { !it.read } && SystemClock.elapsedRealtime() - t < 120_000) { val s = SystemClock.elapsedRealtime(); main {}; worst = maxOf(worst, SystemClock.elapsedRealtime() - s); Thread.sleep(15) }
            Log.i("RuVoiceTest", "библиотека ${Docs.BIG}: главный поток ждал не больше $worst мс, названия за ${SystemClock.elapsedRealtime() - t} мс")
        }
        docs.restart(); val t = SystemClock.elapsedRealtime()
        screen { waitFor("первый показ") { titles().isNotEmpty() }; Log.i("RuVoiceTest", "библиотека ${Docs.BIG}: первый показ ${SystemClock.elapsedRealtime() - t} мс") }
        for (by in listOf(LibBy.SERIES, LibBy.AUTHORS)) {
            PlayerPrefs(ctx).libraryBy = by; docs.restart(); val s = SystemClock.elapsedRealtime()
            screen { waitFor("первый показ") { titles().isNotEmpty() }; Log.i("RuVoiceTest", "библиотека ${Docs.BIG}: первый показ $by ${SystemClock.elapsedRealtime() - s} мс") }
        }
    }

    private fun sh(cmd: String) = ParcelFileDescriptor.AutoCloseInputStream(ins.uiAutomation.executeShellCommand(cmd)).bufferedReader().use { it.readText().trim() }

    /** Обычный и крупный шрифт: ничего не обрезано, картинки экрана в cache/ui-shots. Рисует само окно, без чужих уведомлений сверху. */
    @Test fun looksAtBothFontSizes() {
        docs.write("Книги/Станислав Лем/Солярис.fb2", Docs.fb2("Солярис", "Лем", series = series("Библиотека современной фантастики", "4"))); docs.write("Книги/Станислав Лем/Непобедимый.fb2", Docs.fb2("Непобедимый", "Лем", series = series("Библиотека современной фантастики", "2.5")))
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
                store.edit { l -> l.map { it.copy(position = it.length / 3, tempo = 1f) } }
                away(it)
                waitFor("папки и книги") { titles().first() == "Аудиоспектакли, тексты" }; shot("$n-2-папки и книги")
                main { v<RecyclerView>(R.id.libraryRows).run { scrollToPosition(adapter!!.itemCount - 1) } }; shot("$n-3-книги")
                main { v<RecyclerView>(R.id.libraryRows).scrollToPosition(0) }; waitFor("наверх") { ("Станислав Лем" in titles()).also { if (!it) main { v<RecyclerView>(R.id.libraryRows).scrollToPosition(2) } } }
                tap("Станислав Лем"); waitFor("в папке") { titles().sorted() == listOf("Непобедимый", "Солярис") }; shot("$n-4-внутри папки")
                main { v<EditText>(R.id.shelfQuery).setText("лем") }; waitFor("найдено") { main { v<TextView>(R.id.libraryStatus).run { isShown && text.toString() == ctx.getString(R.string.library_found, books(2)) } } }; shot("$n-5-поиск")
                main { v<EditText>(R.id.shelfQuery).setText("") }; waitFor("поиск убран") { main { v<TextView>(R.id.libraryStatus).run { !isShown } } }
                val bys = ctx.resources.getStringArray(R.array.library_bys); val stages = ctx.resources.getStringArray(R.array.library_stages)
                choose(R.id.libraryBy, bys[1]); waitFor("серии") { titles().first() == "Библиотека современной фантастики" }; shot("$n-8-серии")
                tap(titles().first()); waitFor("в серии") { titles() == listOf("Непобедимый", "Солярис") }; shot("$n-9-внутри серии")
                choose(R.id.libraryBy, bys[0]); choose(R.id.shelfFilter, stages[2]); waitFor("начатые") { titles() == listOf("Таинственный остров") }; shot("$n-10-начатые")
                choose(R.id.shelfFilter, stages[0]); waitFor("все") { "Станислав Лем" in titles() }; tap("Станислав Лем"); waitFor("в папке") { titles().size == 2 }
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
