package ru.kost.ruvoice.reader

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.PlayerService
import java.util.concurrent.CopyOnWriteArrayList

/** Выделение на странице в книге: панель, действия, голос, "Назад", поворот, чтец. */
@RunWith(AndroidJUnit4::class)
class SelectionTest : BookScreen() {
    private lateinit var a: ReaderActivity
    private val pv get() = a.pv
    private val doc get() = PlayerService.doc!!
    private val body by lazy { listOf(listOf("Старик (тихо) сел у печи.", "Кот уснул.") + paras(14), paras(12, seed = 3)) }
    private fun reader(chapters: List<List<String>> = body, test: (ActivityScenario<ReaderActivity>) -> Unit) = ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("s.fb2", fb2("Книга", chapters)))).use { sc ->
        sc.onActivity { a = it }
        waitFor("страница") { main { pv.page } != null }; waitFor("сверстано") { main { pv.book?.estimated() == false } }
        test(sc)
    }
    private fun of(w: String) = doc.chapters.flatMap { it.paras }.first { w in it.text }.let { p -> (p.start + p.text.indexOf(w)).let { it until it + w.length } }
    private fun hold(w: String) { main { pv.onLongPress!!(of(w).first + 1, pv.width / 2f, pv.height / 3f) }; assertEquals(of(w), main { pv.selection }) }
    private fun send(act: Int, x: Float, y: Float) = main { val t = SystemClock.uptimeMillis(); MotionEvent.obtain(t, t, act, x, y, 0).run { pv.dispatchTouchEvent(this); recycle() } }
    /** Дотянуть конец выделения до конца слова [w]. */
    private fun stretch(w: String) {
        val h = main { pv.handle(true)!! }; val now = main { pv.selection!! }
        fun box(r: IntRange) = main { pv.highlight(null, r); RectF().also { pv.wordPath.computeBounds(it, true); pv.highlight(null, null) } }
        val from = box(now.last..now.last); val to = box(of(w).last..of(w).last)
        val x = h.centerX() + to.right - from.right; val y = h.centerY() + to.bottom - from.bottom
        send(MotionEvent.ACTION_DOWN, h.centerX(), h.centerY()); send(MotionEvent.ACTION_MOVE, x, y)
        assertNull("пока тянут, панели нет", main { a.selectBar.mode }); send(MotionEvent.ACTION_UP, x, y)
        assertEquals(now.first..of(w).last, main { pv.selection })
    }
    private fun titles(): List<String> { waitFor("панель") { main { a.selectBar.mode != null } }; return main { a.selectBar.mode!!.menu.children.map { it.title.toString() }.toList() } }
    private fun str(id: Int) = ctx.getString(id)
    private fun back() = main { a.onBackPressedDispatcher.onBackPressed() }
    private fun gone() = waitFor("снято") { main { pv.selection == null && a.selectBar.mode == null } }
    private fun seek(at: Int) = PlayerService.store(ctx).all().first().let { PlayerService.open(ctx, android.net.Uri.parse(it.uri), at, false) }

    @Test fun panelAndCopy() = reader {
        hold("Старик")
        assertEquals(listOf(R.string.reader_read_from_here, android.R.string.copy, R.string.rec_share, R.string.reader_stress).map(::str), titles().take(4)); assertTrue(offers(a, R.string.reader_was))
        seen(withText(R.string.reader_read_from_here), isPlatformPopup())
        stretch("уснул"); assertFalse("ударение - только у слова", offers(a, R.string.reader_stress)); assertFalse(offers(a, R.string.reader_was)); assertTrue(offers(a, R.string.reader_lookup))
        chosen(a, android.R.string.copy)
        assertEquals("Старик (тихо) сел у печи.\nКот уснул", main { a.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString() }); gone()
        hold("Кот"); chosen(a, R.string.reader_read_from_here); waitFor("с начала выделенного", 90_000) { now.playing && now.offset >= of("Кот").first }; gone()
    }

    /** С настройкой читает прямо с выделенного слова из середины предложения: с паузы и на ходу; без нее - с начала предложения. */
    @Test fun readsFromSelectedWord() = reader {
        val at = of("печи").first
        fun heard(): Int { val n = main { states.size }; waitFor("звучит", 90_000) { main { states.drop(n).any { it.playing && it.wordEnd > it.offset } } }; return main { states.drop(n).first { it.playing && it.wordEnd > it.offset }.offset } }
        fun stop() { main { a.findViewById<android.view.View>(R.id.play).performClick() }; waitFor("пауза") { !now.playing } }
        ReadingPrefs(ctx).readFromWord = true
        hold("печи"); chosen(a, R.string.reader_read_from_here); assertEquals("с паузы", at, heard()); stop()
        ReadingPrefs(ctx).readFromWord = false
        hold("печи"); chosen(a, R.string.reader_read_from_here); assertEquals("с предложения", of("Старик").first, heard())
        ReadingPrefs(ctx).readFromWord = true
        val n = main { states.size }; hold("печи"); chosen(a, R.string.reader_read_from_here)
        waitFor("на ходу", 90_000) { main { states.drop(n).any { it.playing && it.offset == at && it.wordEnd > at } } }
    }

    @Test fun sharesSkipsAndLooksUp() = reader {
        val asked = CopyOnWriteArrayList<Intent>()
        val stop = object : Instrumentation.ActivityMonitor() { override fun onStartActivity(i: Intent): Instrumentation.ActivityResult { asked += i; return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null) } }
        @Suppress("DEPRECATION") fun inner() = asked.single().let { it.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: it }
        ins.addMonitor(stop)
        try {
            hold("Старик"); stretch("сел"); chosen(a, R.string.rec_share); waitFor("отправка") { asked.isNotEmpty() }
            assertEquals("Старик (тихо) сел", inner().getStringExtra(Intent.EXTRA_TEXT)); asked.clear(); gone()
            hold("Старик"); stretch("сел"); chosen(a, R.string.reader_lookup); Thread.sleep(500)   // программ для слова на телефоне может не быть
            if (asked.isNotEmpty()) assertEquals("Старик (тихо) сел", inner().let { it.getStringExtra(Intent.EXTRA_PROCESS_TEXT) ?: it.getStringExtra("EXTRA_QUERY") })
        } finally { ins.removeMonitor(stop) }
        hold("Старик"); assertFalse("скобки рядом, но не в слове", offers(a, R.string.reader_skip)); stretch("сел"); chosen(a, R.string.reader_skip)
        tapOn(withText(ctx.resources.getQuantityString(R.plurals.reader_skip_round, 1, 1)), androidx.test.espresso.matcher.RootMatchers.isDialog())
        waitFor("правило") { store.all().single().skips.size == 1 }
    }

    /** Фразу до пяти слов можно сразу взять в замены: окно открывается на поле с нею. */
    @Test fun phraseToReplace() = reader {
        hold("сел"); assertFalse("у слова - ударение", offers(a, R.string.reader_replace)); stretch("печи"); assertFalse(offers(a, R.string.reader_stress)); chosen(a, R.string.reader_replace); gone()
        seen(withId(R.id.readAs), isDialog()); assertEquals("сел у печи", main { a.pronouncing!!.dialog.findViewById<android.widget.TextView>(R.id.readAs)!!.text.toString() })
        androidx.test.espresso.Espresso.onView(withId(R.id.readAs)).inRoot(isDialog()).perform(androidx.test.espresso.action.ViewActions.replaceText("лег")); tapOn(withText(R.string.save), isDialog())
        waitFor("записано") { store.all().single().edits.singleOrNull()?.replacement == "лег" }
        hold("Старик"); stretch("сел"); assertFalse("скобка между словами", offers(a, R.string.reader_replace)); main { pv.deselect() }
    }

    /** Голос ушел со страницы: она на месте, пока выделено; сняли - догоняет. Листнули сами - остается, есть кнопка к чтению. */
    @Test fun pageWaitsForSelection() = reader {
        val first = main { pv.page }!!; val far = doc.chapters[1].start
        hold("Старик"); seek(far); waitFor("голос там") { now.offset == far }; Thread.sleep(500); assertEquals(first, main { pv.page })
        back(); gone(); waitFor("страница у голоса") { main { far in pv.page!!.run { startOffset until endOffset } } }; assertFalse(main { a.isFinishing })
        main { pv.select(far + 1) }; main { pv.onZone!!(Zone.PREV) }; val hand = main { pv.page }!!; assertTrue(hand.endOffset <= far)
        main { pv.deselect() }; Thread.sleep(500); assertEquals("листали сами", hand, main { pv.page }); assertTrue("к чтению", main { a.findViewById<View>(R.id.toVoice).isShown })
    }

    @Test fun backTurnAndReader() = reader { sc ->
        hold("Кот"); back(); gone(); assertFalse(main { a.isFinishing })
        hold("Кот"); assertNotNull(titles()); sc.recreate(); sc.onActivity { a = it }; waitFor("после поворота") { main { pv.page } != null }
        assertNull(main { pv.selection }); assertNull(main { a.selectBar.mode })
        asReader {
            main { pv.onLongPress!!(of("Кот").first + 1, pv.width / 2f, pv.height / 3f) }; seen(withText(R.string.reader_select), isPlatformPopup()); assertNull(main { pv.selection })
            main { a.closeWindows() }
        }
    }

    /** Заголовок в тексте - образец: книга делится по похожим, место и закладка на прежних словах, а из оглавления главы файла возвращаются. */
    @Test fun splitsByHeading() = reader(listOf((1..5).flatMap { listOf("День $it") + paras(5, seed = it) })) {
        val store = PlayerService.store(ctx); val was = doc; val at = of("День 3").first; fun chapters() = PlayerService.doc?.toc?.map { it.title }
        assertEquals(1, was.toc.size); store.all().single().let { e -> store.update(e.uri) { it.copy(bookmarks = listOf(ru.kost.ruvoice.player.Place(at, 1, "День 3"))) } }
        main { a.contents() }; seen(withText(R.string.reader_heads_hint), isDialog()); tapOn(withText(R.string.close), isDialog())
        seek(at); waitFor("место") { now.offset == at && main { pv.page!!.let { at in it.startOffset until it.endOffset } } }
        hold("День")
        chosen(a, R.string.reader_head); seen(withText(ctx.resources.getQuantityString(R.plurals.reader_heads_found, 5, 5)), isDialog()); seen(withText((1..5).joinToString("\n") { "День $it" }), isDialog())
        tapOn(withText(R.string.reader_heads_split), isDialog())
        waitFor("пять глав") { chapters()?.size == 5 && now.uri != null }; assertEquals(was.length, doc.length); assertEquals("место", at, now.offset); assertEquals(at, store.all().single().bookmarks.single().offset); assertFalse(now.playing)
        waitFor("страница") { main { pv.page != null && a.kept.doc === PlayerService.doc } }
        main { a.contents() }; seen(withText("День 4"), isDialog()); tapOn(withText(R.string.reader_heads_file), isDialog()); waitFor("как в файле") { chapters()?.size == 1 && now.uri != null }; assertEquals(at, now.offset)
    }

    /** Книгу читают глазами, голос в начале: после разбивки на экране та же страница. */
    @Test fun splitKeepsPageOfEyes() = reader(listOf((1..5).flatMap { listOf("День $it") + paras(5, seed = it) })) {
        val at = of("День 4").first; while (main { at !in pv.page!!.let { it.startOffset until it.endOffset } }) { main { pv.onZone!!(Zone.NEXT) }; ins.waitForIdleSync() }
        main { pv.onLongPress!!(at + 1, pv.width / 2f, pv.height / 3f) }; chosen(a, R.string.reader_head); tapOn(withText(R.string.reader_heads_split), isDialog())
        waitFor("пять глав") { PlayerService.doc?.toc?.size == 5 && now.uri != null }; waitFor("та же страница") { main { a.kept.doc === PlayerService.doc && pv.page?.let { at in it.startOffset until it.endOffset } == true } }; assertEquals(0, now.offset)
    }

    /** Похожих нет - сказано, и книга та же; у длинного абзаца и у нескольких абзацев такого пункта нет. */
    @Test fun lonelyHeading() = reader(listOf(listOf("Утро в деревне") + paras(6))) {
        val was = doc; hold("Утро"); chosen(a, R.string.reader_head); seen(withText(R.string.reader_heads_none), isDialog()); tapOn(withText(R.string.close), isDialog())
        assertTrue(doc === was); hold(was.chapters[0].paras.first { it.text.length > 100 }.text.substringBefore(' ')); assertFalse(offers(a, R.string.reader_head))
    }
}
