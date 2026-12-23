package ru.kost.ruvoice.reader

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider.HOST_VIEW_ID
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

/** Страница глазами экранного чтеца: его место занимает UiAutomation с исследованием касанием. */
@RunWith(AndroidJUnit4::class)
class PageA11yTest : BookScreen() {
    private lateinit var a: ReaderActivity
    private val page get() = main { a.pv.page!! }
    private val pages get() = main { a.kept.pages!! }

    private class Seen(val type: Int, val cls: String, val text: String, val at: IntRange, val count: Int)
    private val seen = CopyOnWriteArrayList<Seen>()
    private fun turns() = seen.filter { it.type == AccessibilityEvent.TYPE_VIEW_SCROLLED }
    private fun said() = seen.filter { it.type == AccessibilityEvent.TYPE_ANNOUNCEMENT }.map { it.text }

    private fun reader(uri: Uri, whole: Boolean = true, test: () -> Unit) {
        val ui = ins.uiAutomation; val flags = ui.serviceInfo.flags
        fun touch(f: Int) { ui.serviceInfo = ui.serviceInfo.apply { this.flags = f } }
        touch(flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE)
        ui.setOnAccessibilityEventListener { if (it.packageName == ctx.packageName) seen += Seen(it.eventType, "${it.className}", it.text.joinToString(""), it.fromIndex..it.toIndex, it.itemCount) }
        try {
            waitFor("чтец") { ctx.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled }
            ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(uri)).use { sc ->
                sc.onActivity { a = it }
                waitFor("сверстано") { main { a.pv.page != null && (!whole || a.kept.pages?.estimated() == false) } }
                if (whole) quiet(); test()
            }
        } finally { ui.setOnAccessibilityEventListener(null); touch(flags) }
    }

    /** События долетают не сразу. */
    private fun quiet() { var n = -1; while (n != seen.size) { n = seen.size; Thread.sleep(400) } }
    private fun act(id: Int, action: Int) = main { a.pv.accessibilityNodeProvider!!.performAction(id, action, null) }
    private fun info(id: Int) = main { a.pv.accessibilityNodeProvider!!.createAccessibilityNodeInfo(id)!! }
    private fun focus(id: Int) { main { a.pv.entry = null }; assertTrue(act(id, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)); assertEquals(id, main { a.pv.focusedNode }) }
    /** Абзацы страницы без меток сносок. */
    private fun paras() = main { a.pv.nodeIds }.filter { it % 2 == 0 }

    private val chapters = List(3) { c -> List(9) { "Глава ${c + 1}, абзац ${it + 1}. " + paras(1, 7, c + it).single() } }

    /** "Читать далее" сквозь всю книгу: лист называется прокручиваемым, на каждое листание одно событие, после смены узлов,
     * и фокус на первом абзаце; абзацы сложились в текст книги. */
    @Test fun readerWalksWholeBook() = reader(file("w.fb2", fb2("Обход", chapters))) {
        assertEquals("android.widget.ScrollView", info(HOST_VIEW_ID).className)
        val heard = ArrayList<String>()
        var slowest = 0L
        while (true) {
            heard += paras().map { info(it).text.toString() }
            if (page.endOffset >= pages.length) break
            val read = paras().last(); focus(read); quiet(); seen.clear()
            val was = page; val t = System.nanoTime()
            assertTrue(act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            waitFor("чтец ждет события не дольше секунды", 1000) { turns().isNotEmpty() }
            slowest = maxOf(slowest, (System.nanoTime() - t) / 1_000_000)
            assertEquals(was.endOffset, page.startOffset)
            assertEquals("фокус не на первом абзаце", paras().first(), main { a.pv.focusedNode })
            assertNull("прочитанный абзац еще живой: чтец перелистнет второй раз", main { a.pv.accessibilityNodeProvider!!.createAccessibilityNodeInfo(read) })
            quiet()
            val e = turns().single(); val (n, all) = main { a.kept.pages!!.number(a.pv.page!!)!! }
            assertEquals("android.widget.ScrollView", e.cls); assertEquals(n - 1..n - 1, e.at); assertEquals(all, e.count)
            assertTrue("событие раньше новых абзацев", seen.indexOf(e) > seen.indexOfLast { it.type == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED })
        }
        android.util.Log.i("PageA11yTest", "самое долгое листание $slowest мс")
        assertFalse(act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
        val book = PlayerService.doc!!.chapters.flatMap { it.paras }.joinToString(" ") { it.text }
        fun String.flat() = filterNot { it.isWhitespace() || it == '\u00A0' }
        assertEquals(book.flat(), heard.joinToString("").flat())
    }

    /** Громкость при чтеце листает, только если попросили: фокус встает на первый абзац новой страницы, где бы ни стоял. */
    @Test fun volumeKeysTurnWithReader() = reader(file("w.fb2", fb2("Обход", chapters))) {
        fun key(code: Int) = main { a.onKeyDown(code, android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code)) }
        val down = android.view.KeyEvent.KEYCODE_VOLUME_DOWN; val up = android.view.KeyEvent.KEYCODE_VOLUME_UP
        val first = page
        key(down); assertEquals("без настройки это громкость", first, page)
        ReadingPrefs(ctx).volumeKeysWithReader = true
        main { a.findViewById<View>(R.id.menu).performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
        key(down); assertEquals(first.endOffset, page.startOffset)
        waitFor("фокус на странице", 3000) { main { a.pv.focusedNode } == paras().first() }
        key(up); assertEquals(first, page); assertEquals("и обратно", paras().first(), main { a.pv.focusedNode })
    }

    /** "Где я" из меню при чтеце говорит он сам, книга молчит. Без настройки пункта нет. */
    @Test fun whereAmISaidByReader() {
        PlayerPrefs(ctx).whereAloud = true
        reader(file("w.fb2", fb2("Обход", chapters))) {
            main { a.findViewById<View>(R.id.menu).performClick() }
            seen.clear(); tapOn(withText(R.string.reader_where), isPlatformPopup())
            waitFor("сказано") { said().any { ctx.getString(R.string.reader_left_book, "").trim() in it } }
            assertFalse(PlayerService.reading)
        }
    }

    /** Следующая глава верстается заранее: из глав в одну строку, на которые у чтеца уходит две секунды, он попадает в большую
     * вовремя. Опоздай она на секунду, TalkBack уйдет со страницы и замолчит. */
    @Test fun bigChapterReadyInTime() = reader(file("g.fb2", fb2("Большая", listOf(listOf("Часть первая."), listOf("Утро."), paras(700, 5)))), whole = false) {
        repeat(2) {
            Thread.sleep(2000); seen.clear()
            val t = System.nanoTime(); val was = page
            assertTrue(act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
            waitFor("глава не успела", 1000) { turns().isNotEmpty() }
            android.util.Log.i("PageA11yTest", "стык глав ${(System.nanoTime() - t) / 1_000_000} мс, глава ${was.chapter} -> ${page.chapter}")
        }
        assertEquals(2, page.chapter)
    }

    /** Страница начинается с картинки или со сноски: фокус на них. Страницы с одними украшениями чтец пролистывает. */
    @Test fun pagesOfPicturesAndNotes() {
        val png = ByteArrayOutputStream().also { Bitmap.createBitmap(900, 4000, Bitmap.Config.RGB_565).compress(Bitmap.CompressFormat.PNG, 90, it) }.toByteArray()
        val bin = listOf("p", "o").joinToString("") { "<binary id=\"$it.png\" content-type=\"image/png\">${Base64.encodeToString(png, Base64.NO_WRAP)}</binary>" }
        val o = "<image l:href=\"#o.png\"/>"
        val ps = listOf("Начало.", "<image l:href=\"#p.png\" alt=\"Карта\"/>", "<a l:href=\"#n1\" type=\"note\">[1]</a> Слово и дело.", o, o, "После украшений.", o, o, o, o, "Конец.")
        reader(file("o.fb2", fb2("Картинки", listOf(ps), notes = "<body name=\"notes\"><section id=\"n1\"><p>Объяснение.</p></section></body>", extra = bin))) {
            val landed = ArrayList<String>()
            while (page.endOffset < pages.length) {
                paras().last().let { if (main { a.pv.focusedNode } != it) focus(it) }; quiet(); seen.clear()
                assertTrue(act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                waitFor("событие", 1000) { turns().isNotEmpty() }
                assertEquals(paras().first(), main { a.pv.focusedNode })
                landed += info(paras().first()).text.toString(); quiet(); assertEquals(1, turns().size)
            }
            assertEquals(listOf(ctx.getString(R.string.reader_image_alt, "Карта"), "[1] Слово и дело.", "После украшений.", "Конец."), landed)
        }
    }

    @Test fun backwardLandsOnLastParagraph() = reader(file("b.fb2", fb2("Назад", chapters))) {
        repeat(2) { act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
        focus(paras().first()); quiet(); seen.clear()
        val was = page
        assertTrue(act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        assertEquals(was.startOffset, page.endOffset)
        assertTrue(paras().size > 1); assertEquals(paras().last(), main { a.pv.focusedNode })
        quiet(); assertEquals(1, turns().size)
        // палец листает как раньше: на первый абзац и без события
        main { a.pv.onZone!!(Zone.PREV) }
        assertEquals(paras().first(), main { a.pv.focusedNode })
        quiet(); assertEquals(1, turns().size)
    }

    /** Глава еще верстается: событие, когда страница пришла, а не раньше. Голос листает молча, и просьба чтеца за него не сойдет. */
    @Test fun lateAndVoicePages() = reader(file("l.fb2", fb2("Поздно", chapters))) {
        main { a.pv.onZone = {} }
        fun next() = main { a.kept.pages!!.next(a.pv.page!!)!! }
        focus(paras().last()); quiet(); seen.clear()
        assertTrue(act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)); quiet()
        assertEquals("страницы еще нет", 0, turns().size)
        next().let { main { a.pv.page = it } }; quiet()
        assertEquals(1, turns().size); assertEquals(paras().first(), main { a.pv.focusedNode })
        seen.clear()
        next().let { main { a.pv.turn(it, byVoice = true) } }; quiet()
        assertEquals(0, turns().size)
        act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        next().let { main { a.pv.turn(it, byVoice = true) } }
        next().let { main { a.pv.page = it } }; quiet()
        assertEquals("листание голоса приняли за свое", 0, turns().size)
    }

    /** Объявление обрывает "читать далее": пока листает чтец, молчим. */
    @Test fun quietWhileReaderTurns() {
        PlayerService.open(ctx, file("q.fb2", fb2("Тихо", chapters)), null, false)
        waitFor("открыта") { now.uri != null }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single(); val stop = e.length / 2
        store.put(e.copy(position = stop, slept = e.length / 3..stop, stoppedByTimer = true, pausedAt = System.currentTimeMillis()))
        reader(Uri.parse(e.uri)) {
            fun asleep() = main { a.findViewById<View>(R.id.asleep).isShown }
            val gone = ctx.getString(R.string.reader_asleep_gone)
            waitFor("плашка") { asleep() }; quiet(); seen.clear()
            act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            assertFalse(asleep()); quiet()
            assertEquals(emptyList<String>(), said())
            Thread.sleep(2000)
            main { a.findViewById<View>(R.id.toVoice).performClick() }; waitFor("плашка снова") { asleep() }
            main { a.pv.onZone!!(Zone.NEXT) }
            assertFalse(asleep()); quiet()
            assertEquals(listOf(gone), said())
        }
    }

    /** Сноски внизу страницы - после ее абзацев, каждая один раз; с последней "читать далее" уходит на первый абзац следующей
     * страницы, даже если та же сноска стоит и на ней. */
    @Test fun pageNotesReadOnce() {
        ReadingPrefs(ctx).pageNotes = true
        val ps = paras(16, 6).map { "Слово<a l:href=\"#n1\" type=\"note\">[1]</a>. $it" }
        reader(file("n.fb2", fb2("Сноски", listOf(ps), notes = "<body name=\"notes\"><section id=\"n1\"><p>Объяснение.</p></section></body>"))) {
            val said = ctx.getString(R.string.reader_note_text, ctx.getString(R.string.reader_note, "1"), "Объяснение.")
            repeat(2) {
                val ids = main { a.pv.nodeIds }
                assertEquals(1, ids.count { info(it).contentDescription?.toString() == said })
                assertEquals(said, info(ids.last()).contentDescription.toString())
                focus(ids.last()); quiet(); seen.clear()
                assertTrue(act(HOST_VIEW_ID, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                waitFor("событие", 1000) { turns().isNotEmpty() }
                assertEquals(paras().first(), main { a.pv.focusedNode }); quiet(); assertEquals(1, turns().size)
            }
        }
    }
}
