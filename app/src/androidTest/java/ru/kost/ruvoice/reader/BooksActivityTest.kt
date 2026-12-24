package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.android.material.appbar.MaterialToolbar
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.library.LibOrder
import ru.kost.ruvoice.library.LibSort
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlayerPrefs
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
        store.update(a.uri) { it.copy(position = it.length / 2, openedAt = 1000, bookmarks = List(8) { i -> Place(i, 1, "м") }) }
        ActivityScenario.launch(BooksActivity::class.java).use { sc ->
            waitFor("две строки") { rows(sc).size == 2 }
            assertEquals(listOf("Туман над рекой", "Старый мост"), rows(sc).map { it.first })
            assertTrue(rows(sc)[1].second, rows(sc)[1].second.startsWith(ctx.getString(R.string.books_percent, 50)))
            // обычный путь к действиям строки, не жест: кнопка "⋮"
            onView(withContentDescription(ctx.getString(R.string.books_more, "Старый мост"))).perform(click())
            onView(withText(R.string.books_remove)).inRoot(androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()).perform(click())
            val lost = listOf(ctx.getString(R.string.books_lose_place), ctx.resources.getQuantityString(R.plurals.books_lose_marks, 8, 8)).joinToString(ctx.getString(R.string.list_comma))
            onView(withText("${ctx.getString(R.string.books_lose, lost)} ${ctx.getString(R.string.books_remove_text)}")).inRoot(isDialog()).check(matches(isDisplayed()))   // правок нет - о них ни слова
            onView(withText(R.string.books_remove)).inRoot(isDialog()).perform(click())
            waitFor("убрана") { store.all().map { it.title } == listOf("Туман над рекой") && rows(sc).size == 1 }
            waitFor("копия удалена") { !File(Uri.parse(a.uri).path!!).exists() }   // следом за списком, в своем потоке
            assertTrue(File(Uri.parse(b.uri).path!!).exists())
        }
    }

    /** Книга открыта в плеере: отметка его не трогает, "Начать сначала" закрывает, и старое место он поверх не запишет. */
    @Test fun openBookMarkedAndRestarted() {
        val b = opened("a.fb2", "Старый мост"); PlayerService.open(ctx, Uri.parse(b.uri), 200, false)
        waitFor("место записано") { now.uri == b.uri && store.get(b.uri)!!.position > 0 }
        val at = store.get(b.uri)!!.position
        ActivityScenario.launch(BooksActivity::class.java).use { sc ->
            waitFor("строка") { rows(sc).size == 1 }
            fun choose(item: Int) { onView(withContentDescription(ctx.getString(R.string.books_more, "Старый мост"))).perform(click()); tapOn(withText(item), androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()) }
            choose(R.string.books_mark); waitFor("дочитана") { ctx.getString(R.string.books_finished) in rows(sc)[0].second }   // впереди "На паузе"
            assertEquals("книга не закрыта", b.uri, now.uri); assertEquals(at, store.get(b.uri)!!.position)
            choose(R.string.books_restart); waitFor("сначала") { store.get(b.uri)!!.position == 0 && now.uri == null }
            Thread.sleep(500)
            store.get(b.uri)!!.run { assertEquals(0, position); assertEquals(0L, finishedAt); assertTrue(places.any { it.offset == at }) }
        }
    }

    /** Список темнеет вместе с темой книги и ее яркостью ниже минимума; пока его не было видно, тему сменили - заново один раз. */
    @Test fun darkAndDimWithBook() {
        val r = ReadingPrefs(ctx); val made = ArrayList<Activity>()
        fun night(a: Activity) = a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        fun layer(a: Activity) = a.window.decorView.layerType
        val watch = androidx.test.runner.lifecycle.ActivityLifecycleCallback { a, s -> if (s == Stage.CREATED && a is BooksActivity) made += a }
        main { ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(watch) }
        try {
            ActivityScenario.launch(BooksActivity::class.java).use { sc ->
                var system = false
                sc.onActivity { system = night(it); assertEquals(View.LAYER_TYPE_NONE, layer(it)) }
                for ((theme, bright, want) in listOf(Triple(ReaderTheme.BLACK, -0.3f, true), Triple(ReaderTheme.WHITE, -1f, system))) {
                    val n = made.size
                    sc.moveToState(androidx.lifecycle.Lifecycle.State.CREATED); r.theme = theme; r.brightness = bright; sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                    Thread.sleep(1500)
                    assertTrue("$theme: заново ${made.size - n} раз", made.size - n <= 1)
                    val a = resumed()!!
                    main { assertEquals("$theme", want, night(a)); assertEquals("$theme", if (bright > -1f) View.LAYER_TYPE_HARDWARE else View.LAYER_TYPE_NONE, layer(a)) }
                }
            }
        } finally { main { ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(watch) } }
    }

    // --- поиск, фильтр и порядок над последними книгами ---

    private lateinit var a: BooksActivity
    private val stages get() = ctx.resources.getStringArray(R.array.library_stages)
    private val sorts get() = ctx.resources.getStringArray(R.array.library_sorts)
    private fun books(n: Int) = ctx.resources.getQuantityString(R.plurals.library_books, n, n)
    private fun n(what: String, n: Int) = ctx.getString(R.string.shelf_count, what, n)
    /** Книги разных форматов: две новые, две начатые, две дочитанные; без шестой, [sixth], кнопок над списком нет. */
    private fun shelf() {
        fun put(file: String, title: String, author: String, position: Int, at: Long, marks: Int = 0, edits: Int = 0) =
            store.put(entry("content://gone/$file", title, at).copy(author = author, position = position, bookmarks = List(marks) { Place(1, 1, "м") }, edits = List(edits) { ParaEdit(0, 0, 1, "а") }))
        put("1.fb2", "Солярис", "Лем", 0, 7000); put("2.epub", "Остров", "Верн", 400, 6000); put("3.txt", "Мост", "", 900, 5000)
        put("4.fb2", "Сон", "Абдуллаев", 100, 4000, marks = 1); put("5.fb2", "Туман", "Ким", 0, 3000, edits = 1)
    }
    private fun sixth() = store.put(entry("content://gone/6.fb2", "Ночь", 2000).copy(author = "Яров", position = 950))
    private fun recent(test: (ActivityScenario<BooksActivity>) -> Unit) = ActivityScenario.launch(BooksActivity::class.java).use { sc -> sc.onActivity { a = it }; test(sc) }
    /** Все строки по порядку, и те, что ниже экрана. */
    @Suppress("UNCHECKED_CAST") private fun all() = main { a.findViewById<RecyclerView>(R.id.books).let { l -> (l.adapter as RecyclerView.Adapter<RecyclerView.ViewHolder>).run {
        (0 until itemCount).map { i -> createViewHolder(l, 0).also { bindViewHolder(it, i) }.itemView.findViewById<TextView>(R.id.title).text.toString() } } } }
    // у библиотеки кнопки с теми же id, но она на экране вторая
    private fun seen(id: Int) = main { a.findViewById<View>(id).isShown }
    private fun press(id: Int) = main { assertTrue(a.findViewById<View>(id).run { isShown && performClick() }) }
    /** Меню открывается с числами, а они считаются вслед за строками. */
    private fun choose(id: Int, label: String) { Thread.sleep(500); press(id); tapOn(withText(label), isPlatformPopup()); waitFor("меню закрыто") { main { a.hasWindowFocus() } } }
    private fun status() = main { a.findViewById<TextView>(R.id.recentStatus).run { if (isShown) text.toString() else "" } }

    @Test fun fewBooksHaveNoTools() {
        shelf(); PlayerPrefs(ctx).recentSort = LibOrder(LibSort.NAME)
        recent { sc ->
            waitFor("пять книг, недавние сверху") { all() == listOf("Солярис", "Остров", "Мост", "Сон", "Туман") }
            assertFalse(seen(R.id.shelfTools)); assertFalse(seen(R.id.shelfSearch))
            sc.moveToState(androidx.lifecycle.Lifecycle.State.CREATED); sixth(); sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            waitFor("шестая - и свой порядок") { all() == listOf("Мост", "Ночь", "Остров", "Солярис", "Сон", "Туман") }
            assertTrue(seen(R.id.shelfTools)); assertTrue(seen(R.id.shelfSearch))
        }
        // одна книга - и та без автора
        store.edit { l -> l.filter { it.title == "Мост" } }
        recent { waitFor("одна") { all() == listOf("Мост") }; assertFalse(seen(R.id.shelfTools)) }
    }

    @Test fun searchFilterAndOrder() {
        shelf(); sixth(); val usual = listOf("Солярис", "Остров", "Мост", "Сон", "Туман", "Ночь")
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        ins.uiAutomation.setOnAccessibilityEventListener { if (it.eventType == android.view.accessibility.AccessibilityEvent.TYPE_ANNOUNCEMENT) said += it.text.joinToString("") }
        try { recent { sc ->
            waitFor("недавно открытые") { all() == usual }
            main { a.findViewById<TextView>(R.id.shelfQuery).text = "лем" }; waitFor("по автору") { all() == listOf("Солярис") }
            assertEquals(ctx.getString(R.string.library_found, books(1)), status())
            main { a.onBackPressedDispatcher.onBackPressed() }; waitFor("поиск убран") { all() == usual }

            choose(R.id.shelfFilter, n(stages[4], 1)); waitFor("с закладками") { all() == listOf("Сон") }
            choose(R.id.shelfFilter, n(stages[5], 1)); waitFor("с правками") { all() == listOf("Туман") }
            choose(R.id.shelfFilter, n(stages[2], 2)); waitFor("начатые") { all() == listOf("Остров", "Сон") }
            waitFor("сказано") { ctx.getString(R.string.library_shown, stages[2], books(2)) in said }
            choose(R.id.shelfFilter, n("FB2", 1)); waitFor("и fb2") { all() == listOf("Сон") }
            assertEquals(ctx.getString(R.string.library_shown, listOf(stages[2], "FB2").joinToString(ctx.getString(R.string.list_comma)), books(1)), status())
            press(R.id.shelfAll); waitFor("все") { all() == usual && !seen(R.id.shelfAll) }

            choose(R.id.shelfSort, sorts[LibSort.AUTHOR.ordinal]); waitFor("по автору, неизвестный в конце") { all() == listOf("Сон", "Остров", "Туман", "Солярис", "Ночь", "Мост") }
            press(R.id.shelfBack); waitFor("обратно, неизвестный в конце") { all() == listOf("Ночь", "Солярис", "Туман", "Остров", "Сон", "Мост") }
            waitFor("сказано") { ctx.getString(R.string.library_shown, ctx.getString(R.string.shelf_order_back, sorts[LibSort.AUTHOR.ordinal]), books(6)) in said }

            choose(R.id.shelfFilter, n(stages[1], 2)); waitFor("новые") { all() == listOf("Солярис", "Туман") }
            main { a.findViewById<TextView>(R.id.shelfQuery).text = "туман" }; waitFor("поиск в новых") { all() == listOf("Туман") }
            sc.recreate(); sc.onActivity { a = it }; waitFor("после поворота") { all() == listOf("Туман") }
            main {
                assertEquals("туман", a.findViewById<TextView>(R.id.shelfQuery).text.toString()); assertTrue((a.findViewById<View>(R.id.shelfBack) as android.widget.Checkable).isChecked)
                a.findViewById<View>(R.id.library).run { assertEquals("", findViewById<TextView>(R.id.shelfQuery).text.toString()); assertEquals(stages[0], findViewById<TextView>(R.id.shelfFilter).text.toString()) }
            }
        } } finally { ins.uiAutomation.setOnAccessibilityEventListener(null) }
        val prefs = PlayerPrefs(ctx); assertEquals(LibOrder(), prefs.librarySort)
        recent { waitFor("порядок помнится, фильтр нет") { all() == listOf("Ночь", "Солярис", "Туман", "Остров", "Сон", "Мост") } }
        prefs.keepFilter = true
        recent { waitFor("строки") { all().size == 6 }; choose(R.id.shelfFilter, n(stages[1], 2)); waitFor("новые") { all().size == 2 } }
        recent { waitFor("фильтр помнится") { all() == listOf("Солярис", "Туман") }; assertTrue(seen(R.id.shelfAll)) }
    }

    /** Книга ушла из-под фильтра: фокус чтеца на соседней, а не осталось ни одной - на "Показать все". Книг стало мало - на первой строке, кнопок больше нет. */
    @Test fun bookLeavesFilter() {
        shelf(); sixth()
        fun rows() = a.findViewById<android.view.ViewGroup>(R.id.books).let { l -> (0 until l.childCount).map { l.getChildAt(it) as android.view.ViewGroup } }
        fun name(r: View) = r.findViewById<TextView>(R.id.title).text.toString()
        fun focused() = main { rows().filter { r -> (0 until r.childCount).any { r.getChildAt(it).isAccessibilityFocused } || r.isAccessibilityFocused }.map(::name) }
        fun View.all(): List<View> = listOf(this) + ((this as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).flatMap { g.getChildAt(it).all() } }.orEmpty())
        fun View.id() = if (id == View.NO_ID) javaClass.simpleName else resources.getResourceEntryName(id)
        /** Не дождались: где фокус чтеца и обычный. */
        fun stands(what: String, title: String) = runCatching { waitFor(what, 5000) { focused() == listOf(title) } }.getOrElse { throw AssertionError("$what: чтец " +
            main { "${a.window.decorView.all().filter { it.isAccessibilityFocused }.map { it.id() }}, обычный ${a.currentFocus?.id()}, касания ${a.window.decorView.isInTouchMode}, окно ${a.hasWindowFocus()}, строки ${rows().map(::name)}" }, it) }
        fun more(title: String, item: Int) { main { rows().single { name(it) == title }.findViewById<View>(R.id.more).performClick() }; tapOn(withText(item), isPlatformPopup()) }
        asReader { recent {
            waitFor("строки") { all().size == 6 }
            choose(R.id.shelfFilter, n(stages[2], 2)); waitFor("начатые") { all() == listOf("Остров", "Сон") }
            main { a.findViewById<View>(R.id.shelfQuery).requestFocus() }   // курсор остался в поиске, а чтец уже в списке
            Thread.sleep(1500); more("Остров", R.string.books_mark); waitFor("дочитана") { all() == listOf("Сон") }
            stands("на соседней", "Сон")
            more("Сон", R.string.books_remove); tapOn(withText(R.string.books_remove), isDialog())
            waitFor("пусто, и сказано почему") { seen(R.id.shelfNoneAll) && main { a.findViewById<TextView>(R.id.shelfNoneText).text.toString() } == ctx.getString(R.string.shelf_none, stages[2]) }
            assertFalse("книги есть, приглашения нет", seen(R.id.empty)); assertTrue("под фильтром кнопки видны и у пяти", seen(R.id.shelfTools))
            waitFor("на кнопке", 5000) { main { a.findViewById<View>(R.id.shelfNoneAll).isAccessibilityFocused } }
            press(R.id.shelfNoneAll); waitFor("все пять") { all() == listOf("Солярис", "Остров", "Мост", "Туман", "Ночь") && !seen(R.id.shelfTools) }
            stands("на первой", "Солярис")
        } }
    }

    /** Настоящий палец: список "Последние" едет за ним, касание строки открывает ее книгу. Поверх списка лежала невидимая прокрутка. */
    @Test fun fingerReachesRows() {
        val b = opened("a.fb2", "Старый мост"); store.update(b.uri) { it.copy(openedAt = 1) }
        for (i in 1..30) store.put(entry("content://gone/$i.fb2", "Книга $i", 1000L + i))
        fun send(act: Int, x: Float, y: Float, down: Long) = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), act, x, y, 0).let { it.source = android.view.InputDevice.SOURCE_TOUCHSCREEN; assertTrue(ins.uiAutomation.injectInputEvent(it, true)); it.recycle() }
        ActivityScenario.launch(BooksActivity::class.java).use { sc ->
            waitFor("строки") { rows(sc).size > 3 }; assertFalse(rows(sc).any { it.first == "Старый мост" })
            lateinit var a: BooksActivity; sc.onActivity { a = it }; val list = main { a.findViewById<RecyclerView>(R.id.books) }
            val at = main { IntArray(2).also(list::getLocationOnScreen) }; val x = at[0] + main { list.width } / 2f
            for (n in 1..20) {
                if (rows(sc).any { it.first == "Старый мост" }) break
                val h = main { android.graphics.Rect().also(list::getGlobalVisibleRect).height() }; val t = android.os.SystemClock.uptimeMillis(); var y = at[1] + h * 0.85f
                send(android.view.MotionEvent.ACTION_DOWN, x, y, t); repeat(10) { y -= h * 0.07f; send(android.view.MotionEvent.ACTION_MOVE, x, y, t) }; send(android.view.MotionEvent.ACTION_UP, x, y, t); Thread.sleep(700)
            }
            assertTrue("список не едет", rows(sc).any { it.first == "Старый мост" }); Thread.sleep(700)
            val row = main { (0 until list.childCount).map(list::getChildAt).single { it.findViewById<TextView>(R.id.title).text.toString() == "Старый мост" }.findViewById<TextView>(R.id.title).let { v -> IntArray(2).also(v::getLocationOnScreen).let { (l, t) -> l + v.width / 4f to t + v.height / 2f } } }
            val t = android.os.SystemClock.uptimeMillis(); send(android.view.MotionEvent.ACTION_DOWN, row.first, row.second, t); Thread.sleep(60); send(android.view.MotionEvent.ACTION_UP, row.first, row.second, t)
            waitFor("книга открыта") { resumed() is ReaderActivity }; main { resumed()?.finish() }
        }
    }

    @Test fun emptyListInvites() {
        ActivityScenario.launch(BooksActivity::class.java).use {
            waitFor("пусто") { runCatching { onView(withId(R.id.empty)).check(matches(isDisplayed())) }.isSuccess }
            onView(withId(R.id.open)).check(matches(isDisplayed()))
            onView(withId(R.id.books)).check { v, _ -> assertFalse("пустой список - остановка чтеца", v.isImportantForAccessibility) }
        }
    }

    /** "Книги" в шапке настроек синтезатора - то же, что второй значок. "Назад" возвращает в настройки. */
    @Test fun openedFromSettings() {
        ActivityScenario.launch(SettingsActivity::class.java).use { sc ->
            onView(withText(R.string.books_title)).check(matches(isCompletelyDisplayed())).perform(click())
            waitFor("книги") { resumed() is BooksActivity }
            ins.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            waitFor("настройки") { resumed() is SettingsActivity }
        }
    }
    private fun resumed(): Activity? { var a: Activity? = null; ins.runOnMainSync { a = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }; return a }

    /** "Книги" в настройках движка: открытые из настроек книги лежат в ее же окне, оттуда - к списку книг, из своего окна - как значок. */
    @Test fun booksButtonFromEngineSettings() {
        fun engine(from: Class<out Activity>, test: (SettingsActivity) -> Unit) {
            ActivityScenario.launch(from).use { sc ->
                if (from != SettingsActivity::class.java) sc.onActivity { it.startActivity(Intent(it, SettingsActivity::class.java)) }
                waitFor("настройки движка") { resumed() is SettingsActivity }
                test(resumed() as SettingsActivity)
            }
        }
        engine(PlayerSettingsActivity::class.java) { a ->
            main { a.findViewById<MaterialToolbar>(R.id.toolbar).menu.performIdentifierAction(R.id.books, 0) }
            waitFor("список книг", 5000) { resumed() is BooksActivity }
            waitFor("настройки закрыты", 5000) { a.isDestroyed }
            resumed()!!.let { b -> main { b.finish() } }
        }
        engine(SettingsActivity::class.java) { a -> assertEquals("ru.kost.ruvoice.Books", main { BooksActivity.fromSettings(a).component!!.className }) }
    }

    /** Значок открывает последнюю книгу, "Назад" - список, еще раз - выход, и значок снова ведет в книгу. Дочитанная остается в списке. */
    @Test fun iconOpensLastBook() {
        val b = opened("a.fb2", "Старый мост")
        fun icon() = ctx.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(ctx, "ru.kost.ruvoice.Books").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        fun back() = ins.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        fun leave() { waitFor("список") { resumed() is BooksActivity }; val list = resumed()!!; back(); waitFor("список закрыт") { list.isDestroyed } }
        repeat(2) {
            icon(); waitFor("книга") { resumed() is ReaderActivity }
            waitFor("та самая") { states.lastOrNull()?.uri == b.uri }
            back(); leave()
        }
        store.update(b.uri) { it.copy(position = it.length) }
        icon(); waitFor("список") { resumed() is BooksActivity }
        Thread.sleep(1500); assertTrue("дочитанная открылась сама", resumed() is BooksActivity)
        leave()
    }

    /** Так настроено: значок открывает список, хотя книга начата. */
    @Test fun iconOpensListIfAsked() {
        opened("a.fb2", "Старый мост"); PlayerPrefs(ctx).openList = true
        ctx.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClassName(ctx, "ru.kost.ruvoice.Books").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("список") { resumed() is BooksActivity }
        Thread.sleep(1500); val list = resumed(); assertTrue("книга открылась сама", list is BooksActivity)
        ins.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK); waitFor("список закрыт") { list!!.isDestroyed }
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

    /** Новый телефон: места сохранены в файл, загружены в пустой список, тот же файл книги открывается с того же места. */
    @Test fun placesMoveToNewPhone() {
        val b = opened("a.fb2", "Старый мост")
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        store.update(b.uri) { it.copy(position = 300, tempo = 1.5f, bookmarks = listOf(Place(300, 5, "Туман"))) }
        PlayerPrefs(ctx).tempo = 2f; ReadingPrefs(ctx).fontSizeSp = 30f
        val json = file("places.json", "")
        val m = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(i: Intent) = if (i.action == Intent.ACTION_CREATE_DOCUMENT || i.action == Intent.ACTION_OPEN_DOCUMENT) Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(json)) else null
        }
        fun choose(sc: ActivityScenario<BooksActivity>, item: Int) {
            sc.onActivity { it.findViewById<MaterialToolbar>(R.id.toolbar).showOverflowMenu() }
            tapOn(withText(item), androidx.test.espresso.matcher.RootMatchers.isPlatformPopup())
        }
        ins.addMonitor(m)
        try {
            ActivityScenario.launch(BooksActivity::class.java).use { sc ->
                waitFor("строка") { rows(sc).size == 1 }
                choose(sc, R.string.books_save)
                tapOn(withText(R.string.save), isDialog())
                waitFor("файл") { ctx.contentResolver.openInputStream(json)!!.use { it.readBytes() }.size > 100 }
                store.remove(b.uri)
                PlayerPrefs(ctx).tempo = 1f; ReadingPrefs(ctx).fontSizeSp = 20f
                choose(sc, R.string.books_load)
                tapOn(withText(R.string.books_load_yes), isDialog())
                waitFor("книга в списке без файла") { rows(sc) == listOf("Старый мост" to ctx.getString(R.string.books_reopen)) }
                assertEquals(2f, PlayerPrefs(ctx).tempo); assertEquals(30f, ReadingPrefs(ctx).fontSizeSp)
            }
        } finally { ins.removeMonitor(m) }
        PlayerService.open(ctx, uriOf("a.fb2"), null, false)
        waitFor("открыта") { now.uri != null }
        assertEquals(300, now.offset); assertEquals(1.5f, now.tempo)
        val e = store.all().single()
        assertEquals(now.uri, e.uri); assertEquals(listOf(300), e.bookmarks.map { it.offset })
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

    /** Открытая книга помечена в своей строке, и пометка меняется на ходу; "вслух" есть у остальных и запускает чтение. */
    @Test fun openBookToldInRowAndOtherReadAloud() {
        val b = opened("b.fb2", "Туман над рекой")
        PlayerService.open(ctx, file("a.fb2", fb2("Старый мост", listOf(paras(20)))), null, true)
        waitFor("читает", 60_000) { now.playing && now.uri != null && now.uri != b.uri }
        store.update(b.uri) { it.copy(position = 100, openedAt = 1000) }   // не раньше: закрываясь, книга пишет свое место
        ActivityScenario.launch(BooksActivity::class.java).use { sc ->
            fun row(i: Int) = (resumed() as BooksActivity).let { a -> main { titles(a)[i].second } }
            fun menu(name: String, vararg items: Int): Boolean {
                onView(withContentDescription(ctx.getString(R.string.books_more, name))).perform(click())
                fun seen(t: Int) = runCatching { onView(withText(t)).inRoot(androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()).check(matches(isDisplayed())) }.isSuccess
                waitFor("меню", 5000) { seen(R.string.books_remove) }
                return items.any(::seen)
            }
            waitFor("звучит") { rows(sc).size == 2 && row(0).startsWith(ctx.getString(R.string.books_sounds)) }
            assertFalse(row(1), row(1).startsWith(ctx.getString(R.string.books_sounds)))
            assertFalse("звучащую включать незачем", menu("Старый мост", R.string.books_aloud_on, R.string.books_aloud))
            androidx.test.espresso.Espresso.pressBack()
            onView(withId(R.id.nowToggle)).perform(click())
            waitFor("на паузе") { row(0).startsWith(ctx.getString(R.string.books_paused)) }
            assertTrue("${store.get(b.uri)}", menu("Туман над рекой", R.string.books_aloud_on))
            tapOn(withText(R.string.books_aloud_on), androidx.test.espresso.matcher.RootMatchers.isPlatformPopup())
            waitFor("читает другую", 60_000) { now.playing && now.uri == b.uri }
            main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).forEach { it.finish() } }
        }
    }
}
