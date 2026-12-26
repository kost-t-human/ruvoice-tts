package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Instrumentation.ActivityMonitor
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.widget.CompoundButton
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.IntentCompat
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.hamcrest.Matchers.endsWith
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.App
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.player.BookFiles
import ru.kost.ruvoice.player.BookRecording
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.RecordError
import ru.kost.ruvoice.player.RecordLog
import ru.kost.ruvoice.player.RecordMode
import ru.kost.ruvoice.player.RecordRequest
import ru.kost.ruvoice.player.RecordSplit
import ru.kost.ruvoice.player.RecordState
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Запись в аудиофайл глазами экрана: сама запись и системный выбор файла подменены. */
@RunWith(AndroidJUnit4::class)
class RecordDialogTest : BookScreen() {
    private lateinit var a: ReaderActivity
    private val state = MutableLiveData<RecordState>(RecordState.Idle)
    private val started = CopyOnWriteArrayList<RecordRequest>()
    private val modes = CopyOnWriteArrayList<RecordMode>()
    @Volatile private var cancels = 0
    @Volatile private var discards = 0
    /** Сколько раз спрошено, показать ли окно о незаконченной, и сколько раз можно. */
    private var asks = 0
    private var limit = 99
    private val asked = CopyOnWriteArrayList<Intent>()
    /** Что выбрали; null - передумали. */
    private var target: Uri? = Uri.parse("content://test/one")
    private var onPick = {}
    private val picker = object : ActivityMonitor() {
        override fun onStartActivity(i: Intent): ActivityResult? {
            if (i.action != Intent.ACTION_CREATE_DOCUMENT && i.action != Intent.ACTION_OPEN_DOCUMENT_TREE) return null
            asked += i; onPick()
            return target?.let { ActivityResult(Activity.RESULT_OK, Intent().setData(it)) } ?: ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }

    private val place = App.recordPlace(ctx)
    @Before fun fake() { App.setRecordPlace(ctx, null); ReaderActivity.recorder = Recorder(state, { _, r, m -> modes += m; started += r }, { cancels++ }, { discards++; state.value = RecordState.Idle }, { asks++ < limit }, { log }); ins.addMonitor(picker) }
    @After fun real() { ReaderActivity.recorder = Recorder(); ins.removeMonitor(picker); logDir.deleteRecursively(); App.setRecordPlace(ctx, place) }
    private val logDir = File(ctx.cacheDir, "test-missed")
    /** Дневник готовой записи с непрочитанным. */
    private var log: RecordLog? = null
    private fun lost(uri: String, content: String, at: List<Int>, all: Int = at.size) {
        val head = RecordLog.Head(uri, 0, 1, RecordSplit.ONE, 1f, "$target", "Смотритель", "Петров", null, 24000, content, BookParser.VERSION, 1)
        log = RecordLog.start(logDir.apply { mkdirs() }, head, listOf(RecordLog.Mark(0, 0, 1, 1, all - at.size, 100, 0, false, "", "") + at.map { it..it + 5 }))
    }
    private fun lines() = main { a.missing?.dialog?.takeIf { it.isShowing }?.findViewById<RecyclerView>(R.id.hits)?.children?.map { (it as TextView).text.toString() }?.toList().orEmpty() }
    private fun found() = main { a.missing?.dialog?.findViewById<TextView>(R.id.found)?.text?.toString().orEmpty() }
    private fun button(id: Int) = main { ArrayList<View>().also { a.window.decorView.findViewsWithText(it, str(id), View.FIND_VIEWS_WITH_TEXT) }.single { it.isClickable } as TextView }

    private fun str(id: Int, vararg x: Any) = ctx.getString(id, *x)
    private fun book() = file("r.fb2", fb2("Смотритель", listOf(paras(12), paras(24, seed = 3))).replace("Глава 1", "Утро").replace("Глава 2", "Вечер"))
    private fun reader(uri: Uri = book(), test: (ActivityScenario<ReaderActivity>) -> Unit) =
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(uri)).use { sc ->
            sc.onActivity { a = it }
            waitFor("страница") { main { a.pv.page } != null }
            test(sc)
        }
    private fun menu(text: String, more: Boolean = false) { main { a.findViewById<View>(R.id.menu).performClick() }; if (more) extras(); tapOn(withText(text), isPlatformPopup()) }
    private val d get() = a.recordChoice!!.dialog
    private fun open(): AlertDialog { menu(str(R.string.rec_menu), more = true); waitFor("окно") { main { a.recordChoice?.dialog?.isShowing == true } }; return d }
    private fun <V : View> v(id: Int): V = d.findViewById(id)!!
    private fun text(id: Int) = main { v<TextView>(id).text.toString() }
    private fun shown(id: Int) = main { v<View>(id).isShown }
    private fun tap(id: Int) = tapOn(withId(id), isDialog())
    private fun write() { tapOn(withText(R.string.rec_start), isDialog()); waitFor("спросили, куда") { asked.isNotEmpty() } }
    private fun set(s: RecordState) = main { state.value = s }
    private fun running(percent: Int, chapter: String = "Утро", waiting: Boolean = false) = RecordState.Running(started.last(), percent, chapter, waiting)
    private fun bar() = main { a.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString() }
    private fun noBar() = waitFor("плашка ушла") { bar() == null }

    /** Начать запись всей книги одним файлом. */
    private fun record() { open(); tap(R.id.wholeBook); write(); waitFor("запись") { started.isNotEmpty() } }

    @Test fun oneChapter() = reader {
        open()
        assertEquals("Утро", text(R.id.hint)); assertFalse(shown(R.id.files)); assertFalse("темп 1", shown(R.id.bookTempo))
        assertEquals(str(R.string.rec_license_silero), text(R.id.license))
        val short = text(R.id.estimate)
        tap(R.id.chapter)
        for (n in listOf("Утро", "Вечер")) onView(withText(n)).inRoot(isDialog()).check(matches(isDisplayed()))
        tapOn(withText("Вечер"), isDialog())
        waitFor("глава") { text(R.id.hint) == "Вечер" }
        assertNotEquals("оценка о выбранном", short, text(R.id.estimate))
        write()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, asked[0].action); assertEquals("audio/mp4", asked[0].type)
        assertEquals("02 Вечер.m4a", asked[0].getStringExtra(Intent.EXTRA_TITLE))
        waitFor("запись") { started.isNotEmpty() }
        assertEquals(listOf(RecordRequest(main { a.kept.uri!! }, 1..1, RecordSplit.ONE, 1f, target!!, "Смотритель")), started.toList())
    }

    /** Выбор места начинается с папки прошлой записи, файлом она была или по главам. Передумали или папку не узнать - прежняя. */
    @Test fun startsAtLastFolder() {
        val card = "com.android.externalstorage.documents"
        fun hint() = asked.last().let { IntentCompat.getParcelableExtra(it, "android.provider.extra.INITIAL_URI", Uri::class.java) }
        reader {
            fun next(byChapter: Boolean, to: Uri?): Uri? {
                target = to; val n = asked.size; open(); tap(R.id.wholeBook); tap(if (byChapter) R.id.byChapter else R.id.oneFile)
                tapOn(withText(R.string.rec_start), isDialog()); waitFor("спросили, куда") { asked.size > n }; Thread.sleep(700)
                return hint()
            }
            fun place(id: String) = DocumentsContract.buildDocumentUri(card, id).takeIf { Build.VERSION.SDK_INT >= 26 }
            assertNull("еще не записывали", next(false, DocumentsContract.buildDocumentUri(card, "primary:Книги/Мост.m4a")))
            assertEquals(place("primary:Книги"), next(true, DocumentsContract.buildTreeDocumentUri(card, "1A2B-3C4D:Аудио")))
            assertEquals(place("1A2B-3C4D:Аудио"), next(true, null))
            assertEquals("передумали", place("1A2B-3C4D:Аудио"), next(false, Uri.parse("content://test/one")))
            assertEquals("папку не узнать", place("1A2B-3C4D:Аудио"), next(false, null))
        }
    }

    /** Пустых глав в списке нет, а записи нужен номер вместе с ними; одинаковые главы не путаются. */
    @Test fun emptyChaptersCount() = reader {
        val p = PlayerService.doc!!.chapters[0].paras[0]
        val same = { Chapter("Глава", listOf(p.copy())) }
        val doc = PlayerService.doc!!.copy(chapters = listOf(Chapter("Часть", emptyList()), same(), Chapter("Часть", emptyList()), same()))
        var got: Int? = -1
        val w = main { RecordDialog(a, doc, 0, 1f, {}) { chapter, _, _ -> got = chapter } }
        main { w.dialog.findViewById<View>(R.id.chapter)!!.performClick() }
        onView(withClassName(endsWith("ListView"))).inRoot(isDialog()).check { v, _ -> (v as ListView).let { assertEquals(2, it.count); it.performItemClick(it.getChildAt(1), 1, 1) } }
        Thread.sleep(500); tapOn(withText(R.string.rec_start), isDialog())
        waitFor("глава") { got != -1 }; assertEquals(3, got)
    }

    @Test fun wholeBook() = reader {
        main { a.findViewById<View>(R.id.tempo).performClick() }
        repeat(6) { tapOn(withId(R.id.faster), isDialog()) }
        waitFor("темп") { now.tempo == 1.3f }; main { a.closeWindows() }
        open(); tap(R.id.wholeBook)
        assertFalse(shown(R.id.chapter)); assertTrue(shown(R.id.files)); assertTrue(main { v<CompoundButton>(R.id.bookTempo).isChecked })
        assertEquals(str(R.string.rec_tempo, ReaderRules.tempo(1.3f, main { a.resources.configuration.locales[0] })), text(R.id.bookTempo))
        val one = text(R.id.estimate); tap(R.id.byChapter); assertNotEquals("файлов много", one, text(R.id.estimate))
        target = Uri.parse("content://test/tree/dir")
        write()
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, asked[0].action)
        assertTrue("память телефона видна", asked[0].getBooleanExtra("android.content.extra.SHOW_ADVANCED", false)); assertFalse("и облако тоже", asked[0].getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        waitFor("запись") { started.isNotEmpty() }
        assertEquals(RecordRequest(main { a.kept.uri!! }, 0..1, RecordSplit.CHAPTERS, 1.3f, target!!, "Смотритель"), started[0])
        // одним файлом и обычным темпом
        open(); tap(R.id.wholeBook); assertTrue("деление помнится", main { v<CompoundButton>(R.id.byChapter).isChecked }); tap(R.id.oneFile); val fast = text(R.id.estimate); tap(R.id.bookTempo)
        assertNotEquals("без темпа дольше", fast, text(R.id.estimate))
        write(); waitFor("вторая") { started.size == 2 }
        assertEquals("Смотритель.m4a", asked[1].getStringExtra(Intent.EXTRA_TITLE))
        assertEquals(RecordRequest(started[0].uri, 0..1, RecordSplit.ONE, 1f, target!!, "Смотритель"), started[1])
        open(); assertFalse("и темп тоже", main { v<CompoundButton>(R.id.bookTempo).isChecked }); tap(R.id.wholeBook); assertTrue(main { v<CompoundButton>(R.id.oneFile).isChecked })
        tapOn(withText(R.string.cancel), isDialog())
    }

    /** Качество из настроек: другая оценка, и записи оно передано. */
    @Test fun chosenQuality() {
        PlayerPrefs(ctx).recordKbps = 48
        reader(file("q.fb2", fb2("Рассказ", listOf(paras(40))))) {
            open(); val small = text(R.id.estimate); tapOn(withText(R.string.cancel), isDialog())
            PlayerPrefs(ctx).recordKbps = 64; open(); assertNotEquals(small, text(R.id.estimate)); tapOn(withText(R.string.cancel), isDialog())
            PlayerPrefs(ctx).recordKbps = 48; open(); write(); waitFor("запись") { started.isNotEmpty() }; assertEquals(48, started[0].kbps)
        }
    }

    /** Выбирать не из чего: ни главы, ни деления. */
    @Test fun singleChapterBook() = reader(file("s.fb2", fb2("Рассказ", listOf(paras(4))))) {
        open()
        for (id in listOf(R.id.what, R.id.chapter, R.id.files)) assertFalse(shown(id))
        write(); waitFor("запись") { started.isNotEmpty() }
        assertEquals("Рассказ.m4a", asked[0].getStringExtra(Intent.EXTRA_TITLE)); assertEquals(PlayerService.doc!!.toc.indices to RecordSplit.ONE, started[0].chapters to started[0].split)
    }

    /** Книга на полсуток звука одним файлом - совет делить по главам; от выбора окно не прыгает. */
    @Test fun longBook() = reader {
        val doc = PlayerService.doc!!; val p = doc.chapters[0].paras[0]
        fun long(hours: Int, chapters: Int = 2) = (hours * 60 * 800 / chapters).let { n -> doc.copy(chapters = List(chapters) { Chapter("Глава $it", listOf(p.copy(text = "а".repeat(n - 1), start = n * it))) }) }
        fun open(doc: BookDoc, tempo: Float = 1f, test: (AlertDialog, () -> Boolean) -> Unit) {
            val w = main { RecordDialog(a, doc, 0, tempo, {}) { _, _, _ -> } }.dialog
            test(w) { main { w.findViewById<View>(R.id.tooLong)!!.isShown } }; main { w.dismiss() }
        }
        open(long(13)) { w, shown ->
            fun place() = main { w.window!!.decorView.let { v -> IntArray(2).also(v::getLocationOnScreen).toList() + v.height } }
            Thread.sleep(500); val was = place()
            assertFalse("глава", shown()); tap(R.id.wholeBook); assertTrue(shown()); tap(R.id.byChapter); assertFalse(shown()); tap(R.id.oneFile); assertTrue(shown())
            assertEquals(was, place())
        }
        open(long(11)) { _, shown -> tap(R.id.wholeBook); assertFalse("короче", shown()) }
        // быстрее - короче
        open(long(13), 1.3f) { _, shown -> tap(R.id.wholeBook); assertFalse(shown()); tap(R.id.bookTempo); assertTrue(shown()) }
        open(long(13, chapters = 1)) { _, shown -> assertFalse("делить не на что", shown()) }
    }

    @Test fun changedMind() = reader {
        target = null; open(); write(); Thread.sleep(700)
        assertTrue(started.isEmpty()); assertNull(main { a.recording })
        target = Uri.parse("content://test/two"); asked.clear(); record()
        assertEquals(target, started[0].target)
    }

    /** Пока выбирали, куда писать, экран пересоздали: выбранное не потерялось, иначе остался бы пустой файл. */
    @Test fun screenRecreatedWhilePicking() = reader { sc ->
        val old = a
        onPick = { old.recreate() }
        record()
        sc.onActivity { a = it }; assertNotSame(old, a)
        assertEquals(0..1 to RecordSplit.ONE, started.single().chapters to started.single().split); assertEquals(target to "Смотритель", started.single().let { it.target to it.title })
        set(running(3)); waitFor("ход записи") { main { a.recording?.dialog?.isShowing == true } }
    }

    @Test fun progress() = reader {
        val said = CopyOnWriteArrayList<String>()
        ins.uiAutomation.setOnAccessibilityEventListener { if (it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT) said += it.text.joinToString("") }
        try {
            record()
            set(running(0)); waitFor("ход записи") { main { a.recording?.dialog?.isShowing == true } }
            fun p(id: Int) = main { a.recording!!.dialog.findViewById<TextView>(id)!!.let { if (it.isShown) it.text.toString() else null } }
            waitFor("проценты") { p(R.id.percent) == str(R.string.rec_percent, 0) }
            assertEquals("Утро", p(R.id.chapter)); assertNull(p(R.id.waiting)); assertEquals("Смотритель", p(R.id.book))
            for (n in 1..35) set(running(n, "Вечер", waiting = n > 30))
            assertEquals(str(R.string.rec_percent, 35), p(R.id.percent)); assertEquals("Вечер", p(R.id.chapter)); assertEquals(str(R.string.rec_waiting), p(R.id.waiting))
            waitFor("чтец") { said.size >= 3 }; Thread.sleep(500)
            assertEquals(listOf(10, 20, 30).map { str(R.string.rec_percent, it) }, said.toList())
            // скрыли: запись идет, новые проценты окно не открывают
            tapOn(withText(R.string.rec_hide), isDialog()); waitFor("скрыто") { main { a.recording } == null }
            set(running(34)); Thread.sleep(400); assertNull(main { a.recording }); assertEquals(0, cancels)
            menu(str(R.string.rec_menu_percent, 34)); waitFor("снова") { main { a.recording } != null }
            tapOn(withText(R.string.rec_cancel), isDialog())
            waitFor("отмена") { cancels == 1 && main { a.recording } == null }; assertNull(bar())
            set(RecordState.Idle); waitFor("сказано") { bar() == "Смотритель\n" + str(R.string.rec_cancelled) }
            main { a.findViewById<View>(R.id.menu).performClick() }; extras(); seen(withText(R.string.rec_menu), isPlatformPopup()); onView(withText(R.string.rec_menu)).inRoot(isPlatformPopup()).check(matches(isDisplayed())); main { a.closeWindows() }
        } finally { ins.uiAutomation.setOnAccessibilityEventListener(null) }
    }

    private fun left(s: RecordState.Stopped) { set(s); waitFor("окно остатка") { main { a.unfinished?.dialog?.isShowing == true } } }
    private fun gone() = waitFor("окно закрыто") { main { a.unfinished } == null }
    private fun labels() = main { listOf(-1, -2, -3).mapNotNull { n -> a.unfinished!!.dialog.getButton(n)?.takeIf { it.isShown }?.text?.toString() } }

    /** Запись встала: дальше, сохранить, удалить с вопросом или решить потом - тогда о ней напомнит меню вместо новой записи. */
    @Test fun unfinishedAsks() = reader {
        record(); set(running(35)); waitFor("ход записи") { main { a.recording } != null }
        val r = started[0]; val s = RecordState.Stopped(r, 35, "Вечер", 0, null)
        left(s); assertNull(main { a.recording }); assertNull("не отменена", bar())
        onView(withText("Смотритель\n" + str(R.string.rec_until, 35, "Вечер"))).inRoot(isDialog()).check(matches(isDisplayed()))
        assertEquals(listOf(R.string.rec_go_on, R.string.rec_save, R.string.delete).map { str(it) }, labels())
        tapOn(withText(R.string.rec_go_on), isDialog()); waitFor("дальше") { started.size == 2 }; gone(); assertEquals(r to RecordMode.RESUME, started[1] to modes[1])
        set(running(36)); left(s.copy(percent = 40, reason = RecordError.OTHER))
        main { a.unfinished!!.dialog.dismiss() }; gone()
        menu(str(R.string.rec_menu_left, 40)); waitFor("из меню") { main { a.unfinished } != null }
        tapOn(withText(R.string.rec_save), isDialog()); waitFor("как есть") { started.size == 3 }; gone(); assertEquals(r to RecordMode.SAVE, started[2] to modes[2])
        set(running(40)); left(s.copy(percent = 41))
        tapOn(withText(R.string.delete), isDialog()); onView(withText(R.string.rec_cancel_file)).inRoot(isDialog()).check(matches(isDisplayed()))
        tapOn(withText(R.string.cancel), isDialog()); Thread.sleep(400); assertEquals(0, discards); assertNotNull(main { a.unfinished })
        tapOn(withText(R.string.delete), isDialog()); Thread.sleep(400); tapOn(withText(R.string.delete), isDialog()); waitFor("удалена") { discards == 1 }; gone()
        main { a.findViewById<View>(R.id.menu).performClick() }; extras(); seen(withText(R.string.rec_menu), isPlatformPopup()); onView(withText(R.string.rec_menu)).inRoot(isPlatformPopup()).check(matches(withEffectiveVisibility(Visibility.VISIBLE))); main { a.closeWindows() }
    }

    /** Незаконченная с прошлого раза: окно само два запуска, поворот не в счет, дальше только из меню. Встала на глазах - всегда. */
    @Test fun unfinishedTwiceThenMenu() {
        val s = RecordState.Stopped(RecordRequest("book", 0..0, RecordSplit.ONE, 1f, target!!, "Смотритель"), 40, "", 0, null); limit = 2
        fun shown() = main { a.unfinished?.dialog?.isShowing == true }
        for (n in 1..2) {
            set(s.copy())   // новый запуск приложения - новый объект
            reader { sc ->
                waitFor("окно, запуск $n") { shown() }
                sc.recreate(); sc.onActivity { a = it }; waitFor("после поворота") { shown() }; assertEquals("поворот посчитан", n, asks)
                main { a.unfinished!!.dialog.dismiss() }; gone()
            }
        }
        set(s.copy())
        reader { sc ->
            Thread.sleep(1500); assertFalse("третий раз", shown())
            sc.recreate(); sc.onActivity { a = it }; Thread.sleep(1500); assertFalse(shown()); assertEquals(3, asks)
            waitFor("страница") { main { a.pv.page } != null }
            menu(str(R.string.rec_menu_left, 40)); waitFor("из меню") { shown() }
            tapOn(withText(R.string.rec_go_on), isDialog()); waitFor("дальше") { started.size == 1 }
            set(running(40)); left(s.copy(percent = 41))
        }
    }

    /** Прежнее место не годится - выбрать другое, и о нем сказать записи; книга изменилась - продолжать не предлагаем. */
    @Test fun unfinishedElsewhere() = reader {
        record(); val r = started[0]; asked.clear()
        left(RecordState.Stopped(r, 99, "Вечер", 0, RecordError.BUSY)); assertEquals(listOf(R.string.rec_other_file, R.string.delete).map { str(it) }, labels())
        target = Uri.parse("content://test/other"); tapOn(withText(R.string.rec_other_file), isDialog()); waitFor("запись") { started.size == 2 }
        assertEquals("Смотритель.m4a", asked.single().getStringExtra(Intent.EXTRA_TITLE)); assertEquals(r.copy(target = target!!) to RecordMode.MOVE, started[1] to modes[1])
        set(running(99)); left(RecordState.Stopped(r.copy(split = RecordSplit.CHAPTERS), 60, "", 1, RecordError.CHANGED)); assertEquals(listOf(R.string.rec_save, R.string.delete).map { str(it) }, labels())
    }

    private val done get() = "Смотритель\n" + str(R.string.rec_done)

    /** Итог висит в состоянии до следующей записи, а говорят о нем один раз. */
    @Test fun doneIsToldOnce() {
        reader {
            record(); set(running(99)); waitFor("ход записи") { main { a.recording } != null }
            set(RecordState.Done(started[0], 1)); waitFor("записан") { bar() == done }; assertNull(main { a.recording })
            noBar()
        }
        reader { Thread.sleep(1500); assertNull(bar())
            record(); set(running(1)); set(RecordState.Done(started[0].copy(split = RecordSplit.CHAPTERS), 5))
            waitFor("новая запись") { bar() == "Смотритель\n" + ctx.resources.getQuantityString(R.plurals.rec_done_files, 5, 5) }
            set(running(1)); set(RecordState.Done(started[1], 1, skipped = 2)); waitFor("пропущенное") { bar() == done + "\n" + str(R.string.rec_skipped, 2) }
        }
    }

    /** Экран пересоздали вместе с плашкой: ее не дочитали, и новый экран скажет снова. */
    @Test fun doneIsToldAgainAfterScreenGone() = reader { sc ->
        record(); set(running(99)); set(RecordState.Done(started[0], 1)); waitFor("записан") { bar() == done }
        sc.recreate(); sc.onActivity { a = it }
        waitFor("снова") { bar() == done }; noBar()
        sc.recreate(); sc.onActivity { a = it }; Thread.sleep(1500); assertNull("дочитали", bar())
    }

    /** "Открыть" и "Поделиться" в плашке, при крупном шрифте целиком. Открыли - плашка ждет, поделились - дело сделано, больше не скажет. */
    @Test fun doneIsHandedOut() = reader { sc ->
        val sent = CopyOnWriteArrayList<String>()
        val m = object : ActivityMonitor() { override fun onStartActivity(i: Intent) = if (i.component?.className != RecordedActivity::class.java.name) null else ActivityResult(0, null).also { sent += i.action!! } }
        ins.addMonitor(m)
        try {
            main { redress(a) { fontScale = 2f } }
            record(); set(running(99)); set(RecordState.Done(started[0], 1)); waitFor("записан") { bar() == done }
            Thread.sleep(600)
            for (b in listOf(R.string.rec_open, R.string.rec_share).map(::button)) main {
                val r = android.graphics.Rect(); assertTrue("${b.text} видна целиком", b.getGlobalVisibleRect(r) && r.height() == b.height && r.width() == b.width)
                assertTrue("${b.text}: ${b.height}", b.height >= (48 * a.resources.displayMetrics.density).toInt()); assertEquals("${b.text} в строку", 1, b.lineCount)
            }
            button(R.string.rec_open).let { main { it.performClick() } }; assertEquals("плашка ждет", done, bar())
            button(R.string.rec_share).let { main { it.performClick() } }; noBar()
            assertEquals(listOf(false, true).map { RecordedActivity.intent(ctx, it).action }, sent.toList())
            sc.recreate(); sc.onActivity { a = it }; Thread.sleep(1500); assertNull("поделились", bar())
        } finally { ins.removeMonitor(m) }
    }

    /** Непрочитанное: из плашки список по главам, поворот его не теряет, касание - место в книге. Снова он в меню, а оттуда глава
     * пишется заново обычным окном. */
    @Test fun missedPlaces() = reader { sc ->
        val doc = PlayerService.doc!!; val uri = main { a.kept.uri!! }; waitFor("книга в списке") { store.get(uri)?.content?.isNotEmpty() == true }
        val morning = doc.chapters[0].paras[2].start; val evening = doc.chapters[1].paras[3].start
        lost(uri, store.get(uri)!!.content, listOf(morning, evening), all = 5)
        record(); set(running(99)); set(RecordState.Done(started[0], 1, skipped = 5)); waitFor("записан") { bar() == done + "\n" + str(R.string.rec_skipped, 5) }
        Thread.sleep(600); button(R.string.rec_missed_show).let { main { it.performClick() } }
        val want = listOf("Утро\n" + ReaderRules.firstWords(doc, morning), str(R.string.rec_missed_again, "Утро"), "Вечер\n" + ReaderRules.firstWords(doc, evening), str(R.string.rec_missed_again, "Вечер"))
        waitFor("список") { lines() == want }; assertEquals(str(R.string.rec_missed_shown, 2, 5) + "\n" + str(R.string.rec_missed_hint), found())
        sc.recreate(); sc.onActivity { a = it }; waitFor("после поворота") { lines() == want }
        tapOn(withText(want[2]), isDialog()); waitFor("у места") { now.offset == evening }; assertFalse(now.playing); waitFor("закрыт") { main { a.missing } == null }
        sc.recreate(); sc.onActivity { a = it }; Thread.sleep(1000); assertNull("закрытый не вернулся", main { a.missing })
        waitFor("страница") { main { a.pv.page } != null }
        menu(str(R.string.rec_menu_missed, 5), more = true); waitFor("из меню") { lines() == want }
        tapOn(withText(want[1]), isDialog()); waitFor("окно записи") { main { a.recordChoice?.dialog?.isShowing == true } }
        assertEquals("глава места, а не голоса", "Утро", text(R.id.hint)); assertTrue(main { v<CompoundButton>(R.id.oneChapter).isChecked })
        write(); waitFor("запись") { started.size == 2 }; assertEquals(0..0 to RecordMode.NEW, started[1].chapters to modes[1])
    }

    /** На экране другая книга: места берутся из книги записи, и открывается она. Книга уже не та или ее нет - сказано. */
    @Test fun missedInOtherBook() {
        val b = BookFiles.load(ctx, file("other.fb2", fb2("Мост", listOf(paras(6, seed = 1), paras(9, seed = 4)))), null).also { it.close() }
        val at = b.doc.chapters[1].paras[4].start
        reader {
            fun fromNote() = main { a.startActivity(ReaderActivity.missed(ctx)) }
            val first = main { a.intent }
            for ((uri, content) in listOf("${b.uri}" to "другая", "${Uri.fromFile(File(ctx.filesDir, "books/none.fb2"))}" to b.content)) {
                lost(uri, content, listOf(at)); fromNote(); waitFor("сказано, $content") { found() == str(R.string.rec_missed_gone) }; assertEquals(emptyList<String>(), lines())
                main { a.missing!!.dialog.dismiss() }; waitFor("закрыт") { main { a.missing } == null }
            }
            lost("${b.uri}", b.content, listOf(at)); fromNote(); waitFor("список") { lines().size == 2 }; assertEquals("Глава 2\n" + ReaderRules.firstWords(b.doc, at), lines()[0])
            tapOn(withText(lines()[0]), isDialog()); waitFor("та книга у места") { now.uri == "${b.uri}" && now.offset == at }
            main { a.intent = first }   // по нему ActivityScenario узнает экран, чтобы закрыть
        }
    }

    /** Поверх экрана окно: плашка под ним пропала бы незамеченной и ждет, пока его закроют. */
    @Test fun doneWaitsForWindow() = reader {
        record(); set(running(50)); waitFor("ход записи") { main { a.recording } != null }
        tapOn(withText(R.string.rec_hide), isDialog()); waitFor("скрыто") { main { a.recording == null && a.hasWindowFocus() } }
        menu(str(R.string.reader_search)); waitFor("поиск") { !main { a.hasWindowFocus() } }
        set(RecordState.Done(started[0], 1)); Thread.sleep(1000); assertNull(bar())
        main { a.closeWindows() }; waitFor("после окна") { bar() == done }
    }

    /** Листают глазами: "Играть" начнет с видимой страницы, и глава для записи - ее. */
    @Test fun chapterOfVisiblePage() = reader {
        open(); assertEquals("Утро", text(R.id.hint)); main { d.dismiss() }
        val evening = PlayerService.doc!!.chapters[1].start
        for (i in 0..60) { if (main { a.pv.page!!.startOffset } >= evening) break
            val was = main { a.pv.page!!.startOffset }; main { a.pv.onZone!!(Zone.NEXT) }; waitFor("лист") { main { a.pv.page?.startOffset }.let { it != null && it != was } } }
        assertTrue("голос остался", now.offset < evening)
        open(); assertEquals("Вечер", text(R.id.hint))
    }

    /** Сбой ждет, пока его закроют: поворот не в счет. Пришел без экрана - виден при открытии, и открытие книги окно не закрывает. */
    @Test fun failureWaitsForReader() {
        val r = RecordRequest("book", 0..2, RecordSplit.CHAPTERS, 1f, target!!, "Другая книга")
        set(RecordState.Failed(r, RecordError.NO_SPACE, 2))
        val why = "Другая книга\n" + str(R.string.rec_no_space) + "\n" + str(R.string.rec_ready, 2)
        fun visible() = onView(withText(why)).inRoot(isDialog()).check(matches(isDisplayed()))
        reader { sc ->
            Thread.sleep(700); visible()
            sc.recreate(); sc.onActivity { a = it }; Thread.sleep(700); visible()
            tapOn(withText(R.string.close), isDialog()); Thread.sleep(400)
            sc.recreate(); sc.onActivity { a = it }; Thread.sleep(1500); assertTrue("закрыто насовсем", main { a.hasWindowFocus() })
        }
        for ((e, id) in listOf(RecordError.NO_VOICE to R.string.rec_no_voice, RecordError.NO_ACCESS to R.string.rec_no_access, RecordError.BUSY to R.string.rec_busy, RecordError.TIME to R.string.rec_time, RecordError.OTHER to R.string.rec_other)) reader {
            set(RecordState.Failed(r, e, 0)); onView(withText("Другая книга\n" + str(id))).inRoot(isDialog()).check(matches(isDisplayed())); tapOn(withText(R.string.close), isDialog())
        }
    }

    /** Смена выбора не двигает окно, кнопки видны всегда, низ можно докрутить; без касаний окно открывается с начала. */
    @Test fun windowKeepsPlace() {
        for (land in listOf(false, true)) for (font in listOf(1f, 2f)) {
            ReadingPrefs(ctx).orientation = if (land) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT
            reader {
                main { redress(a) { fontScale = font } }
                val at = "$land $font"
                ins.setInTouchMode(false)
                main { a.record() }; Thread.sleep(1200)
                val scroll = main { generateSequence(v<View>(R.id.what).parent) { it.parent }.first { it is ScrollView } as ScrollView }
                main { assertEquals("$at с начала", 0, scroll.scrollY); assertTrue("$at фокус ${d.currentFocus}", d.currentFocus?.parent === v<View>(R.id.what)) }
                ins.setInTouchMode(true)
                fun place() = main { d.window!!.decorView.let { w -> IntArray(2).also(w::getLocationOnScreen).toList() + w.height } }
                fun whole(w: View) = main { android.graphics.Rect().let { w.getGlobalVisibleRect(it) && it.height() == w.height } }
                val was = place()
                for (id in listOf(R.id.wholeBook, R.id.byChapter, R.id.oneFile, R.id.oneChapter)) {
                    main { v<View>(id).performClick() }; Thread.sleep(300)
                    assertEquals("$at место", was, place()); for (b in listOf(-1, -2)) assertTrue("$at кнопки", whole(d.getButton(b)))
                }
                main { scroll.scrollTo(0, 9999) }; Thread.sleep(300); assertTrue("$at низ", whole(v(R.id.license)))
                for (id in listOf(R.id.oneChapter, R.id.wholeBook, R.id.chapter, R.id.oneFile, R.id.byChapter)) assertTrue("$at 48 dp", main { v<View>(id).height } >= (48 * ctx.resources.displayMetrics.density).toInt())
                main { d.dismiss() }
            }
        }
    }
}
