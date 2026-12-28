package ru.kost.ruvoice.reader

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.pressBackUnconditionally
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.ScreenReaders
import ru.kost.ruvoice.player.PlayerService
import kotlin.math.abs

/** Книга свитком на настоящем экране. */
@RunWith(AndroidJUnit4::class)
class ScrollScreenTest : BookScreen() {
    private lateinit var a: ReaderActivity
    private val pv get() = a.pv
    private val page get() = main { a.pv.page }
    private val prefs by lazy { ReadingPrefs(ctx) }
    private fun shown(id: Int) = main { a.findViewById<View>(id).isShown }
    private fun text(id: Int) = main { a.findViewById<TextView>(id).text.toString() }
    private fun press(id: Int) = main { a.findViewById<View>(id).performClick() }
    private fun menu(item: Int) { press(R.id.menu); tapOn(withText(item), isPlatformPopup()) }
    private val doc get() = PlayerService.doc!!
    private fun seek(at: Int) = PlayerService.store(ctx).all().first().let { PlayerService.open(ctx, Uri.parse(it.uri), at, false) }
    private val book by lazy { file("s.fb2", fb2("Свиток", listOf(paras(12), paras(3, seed = 3), paras(1, 1), paras(14, seed = 6)))) }

    @Before fun on() { prefs.run { scroll = true; panelTold = true; headerTold = true } }

    private fun reader(book: Uri = this.book, test: (ActivityScenario<ReaderActivity>) -> Unit) =
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(book)).use { sc ->
            sc.onActivity { a = it }
            waitFor("страница") { page != null }; laidOut()
            test(sc)
        }
    private fun laidOut() = waitFor("сверстано") { main { a.pv.book?.estimated() == false } }
    private fun settled() { waitFor("остановился") { main { !pv.moving && !pv.touching } }; ins.waitForIdleSync() }

    private fun event(act: Int, t: Long, dt: Long, x: Float, y: Float) = main {
        val at = IntArray(2).also(pv::getLocationInWindow)   // через окно: яркость пишет оно
        MotionEvent.obtain(t, t + dt, act, at[0] + pv.width * x, at[1] + y, 0).let { a.dispatchTouchEvent(it); it.recycle() }
    }
    private fun tap(x: Float, y: Float = 0.5f) { val t = SystemClock.uptimeMillis(); val h = pv.height * y; event(MotionEvent.ACTION_DOWN, t, 0, x, h); event(MotionEvent.ACTION_UP, t, 40, x, h) }
    /** Провести на [dy] px (вниз больше 0) и подержать: без броска. */
    private fun drag(dy: Int, x: Float = 0.5f, x1: Float = x) {
        val t = SystemClock.uptimeMillis(); val y = pv.height / 2f - dy / 2f; val n = 20
        event(MotionEvent.ACTION_DOWN, t, 0, x, y)
        for (i in 1..n) event(MotionEvent.ACTION_MOVE, t, i * 16L, x + (x1 - x) * i / n, y + dy.toFloat() * i / n)
        for (i in 1..12) event(MotionEvent.ACTION_MOVE, t, (n + i) * 16L, x1, y + dy)
        event(MotionEvent.ACTION_UP, t, 700, x1, y + dy)
    }
    private fun fling(up: Boolean) {
        val t = SystemClock.uptimeMillis(); val h = pv.height
        event(MotionEvent.ACTION_DOWN, t, 0, 0.5f, h * if (up) 0.8f else 0.2f)
        for (i in 1..6) event(MotionEvent.ACTION_MOVE, t, i * 10L, 0.5f, h * if (up) 0.8f - 0.1f * i else 0.2f + 0.1f * i)
        event(MotionEvent.ACTION_UP, t, 65, 0.5f, h * if (up) 0.2f else 0.8f)
    }
    private fun shot(): Bitmap = main { Bitmap.createBitmap(pv.width, pv.height, Bitmap.Config.ARGB_8888).also { pv.draw(Canvas(it)) } }
    private fun rebuild() = main { PageView::class.java.getDeclaredMethod("build").run { isAccessible = true; invoke(pv) } }

    /** Маркер у низа: текст едет под ним, выделение растет; отпустили - стоит. Касание мимо снимает и ничего не двигает. */
    @Test fun edgeRollsWhileSelecting() = reader {
        val at = page!!.startOffset; main { assertTrue(pv.select(at + 1)) }; val start = main { pv.selection }!!.first; val h = main { pv.handle(true)!! }
        val t = SystemClock.uptimeMillis(); val x = 0.5f; val low = pv.height - 4f
        event(MotionEvent.ACTION_DOWN, t, 0, h.centerX() / pv.width, h.centerY()); event(MotionEvent.ACTION_MOVE, t, 20, x, low); val end = main { pv.selection }!!.last
        waitFor("едет", 5_000) { page!!.startOffset > end }
        event(MotionEvent.ACTION_UP, t, 3000, x, low); settled(); val stood = page
        main { pv.selection!!.let { assertEquals(start, it.first); assertTrue("$it $stood", it.last in stood!!.startOffset - 200..stood.endOffset + 200) } }
        Thread.sleep(400); assertEquals("стоит", stood, page); assertNull("начало за экраном", main { pv.handle(false) })
        drag(pv.height / 4); settled(); assertNotNull("свиток ведут и с выделением", main { pv.selection }); val moved = page; assertTrue(moved!!.startOffset < stood!!.startOffset)
        tap(0.5f, 0.3f); assertNull(main { pv.selection }); settled(); assertEquals(moved, page); assertFalse(now.playing)
    }

    /** Палец ведет текст, вбок и вниз - ничего другого; сдвинутый холст рисует то же, что построенный заново. */
    @Test fun fingerScrolls() = reader {
        val first = page!!; val h = main { pv.height }
        val panel = shown(R.id.panel)
        drag(-h / 3); settled()
        val now = page!!
        assertTrue("${first.startOffset} ${now.startOffset}", now.startOffset > first.startOffset && now.startOffset < first.endOffset)
        assertEquals(panel, shown(R.id.panel)); assertFalse(this.now.playing)
        val moved = shot(); rebuild(); assertTrue("сдвинутый и построенный рисуются по-разному", moved.sameAs(shot()))
        drag(h / 3); settled(); assertEquals("вернулся", first, page)
        drag(h / 3); settled(); assertEquals("выше начала некуда", first, page); assertTrue("вниз прячет кнопки", shown(R.id.panel))
        drag(20, 0.8f, 0.2f); settled(); assertEquals("вбок листает", first, page)
    }

    /** Через все главы до конца и обратно: ни одна строка не пропущена, номер страницы доходит до последнего. */
    @Test fun screensCoverBook() = reader {
        var was = page!!; val total = main { pv.book!!.number(pv.page!!)!!.second }; var number = 1; var n = 0
        while (was.endOffset < doc.length) {
            tap(0.95f); settled(); val p = page!!
            assertTrue("пропуск: ${was.endOffset} ${p.startOffset}", p.startOffset <= was.endOffset); assertTrue("стоит", p.endOffset > was.endOffset)
            val i = main { pv.book!!.number(p)!!.first }; assertTrue(i >= number); number = i
            assertEquals(main { doc.length <= p.endOffset }, i == total && p.endOffset >= doc.length); was = p
            assertTrue("круг", ++n < 200)
        }
        assertEquals("номер последней", total, number); assertTrue(text(R.id.pageNumber), "$total" in text(R.id.pageNumber))
        tap(0.95f); settled(); assertEquals(was, page)
        while (page!!.startOffset > 0) { was = page!!; tap(0.05f); settled(); assertTrue(page!!.endOffset >= was.startOffset && page!!.startOffset < was.startOffset); assertTrue("круг", ++n < 400) }
    }

    /** Свиток стоит: у полей только целые строки, а под пальцем и на ходу текст до краев. Без настройки обрезанные видно. */
    @Test fun wholeLinesAtRest() = reader {
        fun empty(b: Bitmap, y: Int) = (0 until b.width).all { b.getPixel(it, y) == b.getPixel(0, y) }
        fun cut() = shot().let { b -> main { pv.whole() }.let { w -> (0 until b.height).count { y -> !empty(b, y) && (w == null || y < w.first - drift() || y > w.second - drift()) } } }
        drag(-pv.height / 3 - 7); settled()
        assertNull(main { pv.whole() }); val all = shot()
        prefs.scrollWhole = true; main { pv.invalidate() }
        val (top, bottom) = main { pv.whole() }!!
        assertTrue("$top $bottom", bottom - top > pv.height / 2 && bottom - top <= pv.height)
        assertEquals("строки за краем", 0, cut()); assertFalse("нечего было прятать", all.sameAs(shot()))
        val now = shot(); val d = drift()   // целые строки на своих местах
        for (y in (top - d).toInt() + 1 until (bottom - d).toInt() - 1) assertEquals("строка $y", all.getPixel(pv.width / 2, y), now.getPixel(pv.width / 2, y))
        val t = SystemClock.uptimeMillis(); val y = pv.height / 2f
        event(MotionEvent.ACTION_DOWN, t, 0, 0.5f, y); for (i in 1..10) event(MotionEvent.ACTION_MOVE, t, i * 16L, 0.5f, y - i * 10)
        assertNull("под пальцем", main { pv.whole() })
        event(MotionEvent.ACTION_UP, t, 700, 0.5f, y - 100); settled(); assertNotNull("палец сняли", main { pv.whole() })
        fling(up = true); assertTrue("не поехал", main { pv.moving }); assertNull("на ходу", main { pv.whole() }); settled(); assertNotNull("после броска", main { pv.whole() }); assertEquals("строки за краем", 0, cut())
    }
    private fun drift() = main { PageView::class.java.getDeclaredField("drift").run { isAccessible = true; getInt(pv) } }

    /** Бросок едет сам, палец его останавливает и ничего не нажимает. */
    @Test fun flingAndCatch() = reader {
        val first = page!!
        fling(up = true); assertTrue("не поехал", main { pv.moving })
        waitFor("едет") { page!!.startOffset > first.startOffset }
        tap(0.5f); settled(); val at = page; Thread.sleep(300)
        assertEquals("не остановлен", at, page); assertFalse("заиграла", now.playing)
        repeat(12) { fling(up = true); settled() }
        assertEquals(doc.length, page!!.endOffset.coerceAtMost(doc.length))
        val bottom = shot(); rebuild(); assertTrue(bottom.sameAs(shot()))
    }

    /** Край с яркостью меняет ее, без яркости - прокручивает, как середина. */
    @Test fun edges() {
        prefs.run { brightness = 0.5f; edgeLight = EdgeLight.LEFT; edgeThirds = 3 }
        reader {
            val first = page!!; val d = main { pv.height } / 4
            drag(-d, 0.03f); settled(); assertEquals(first, page); assertTrue("${prefs.brightness}", prefs.brightness > 0.6f)
            val was = prefs.brightness; drag(-d, 0.97f); settled(); assertTrue(page!!.startOffset > first.startOffset); assertEquals(was, prefs.brightness)
            // палец начал ниже верхней трети: край прокручивает; выше - яркость
            prefs.edgeThirds = 1; val low = page!!.startOffset; drag(-d, 0.03f); settled(); assertEquals("ниже трети", was, prefs.brightness); assertTrue("не прокрутил", page!!.startOffset > low)
            val stay = page!!; drag(d * 2, 0.03f); settled(); assertTrue("сверху ${prefs.brightness}", prefs.brightness < was - 0.1f); assertEquals(stay, page)
        }
    }

    /** Кнопки прячет меню; с шапкой - возвращают верх страницы и "Назад". Верхняя строка на месте. */
    @Test fun hidesControls() {
        assumeFalse("чтецу шапка остается", ScreenReaders.anyActive(ctx))
        reader {
            drag(-pv.height / 3); settled(); val top = page!!.startOffset; val tall = main { pv.height }
            menu(R.string.reader_panel_hide); waitFor("спрятаны") { !shown(R.id.panel) }; waitFor("выше") { main { pv.height } > tall }; settled()
            assertTrue(shown(R.id.header)); waitFor("$top, а не ${page!!.startOffset}") { page!!.startOffset == top }
            menu(R.string.reader_panel_show); waitFor("видны") { shown(R.id.panel) }
            prefs.hideHeader = true
            menu(R.string.reader_header_hide); waitFor("все спрятано") { !shown(R.id.panel) && !shown(R.id.header) }; settled(); assertEquals(top, page!!.startOffset)
            tap(0.5f, 0.02f); waitFor("верх вернул") { shown(R.id.panel) && shown(R.id.header) }; assertFalse(now.playing)
            settled(); menu(R.string.reader_header_hide); waitFor("все спрятано") { !shown(R.id.header) }
            pressBackUnconditionally(); waitFor("назад вернул") { shown(R.id.header) && shown(R.id.panel) }; assertFalse(main { a.isFinishing })
        }
    }

    @Test fun fullScreen() {
        fun bars() = main { ViewCompat.getRootWindowInsets(pv)!!.isVisible(WindowInsetsCompat.Type.statusBars()) }
        reader {
            assertTrue(bars()); val tall = main { pv.height }
            menu(R.string.ps_full); waitFor("нет строки состояния") { !bars() }; waitFor("страница выше") { main { pv.height } > tall }; assertTrue(prefs.fullScreen)
            press(R.id.menu); main { a.closeWindows() }; waitFor("после окна снова нет") { !bars() }
            menu(R.string.reader_full_off); waitFor("вернулась") { bars() && main { pv.height } == tall }; assertFalse(prefs.fullScreen)
        }
    }

    private fun seen(at: Int) = page!!.let { at >= it.startOffset && at < it.endOffset }

    /** Свиток едет за голосом, а от увиденного глазами не отъезжает: к голосу зовет кнопка. */
    @Test fun followsVoice() = reader {
        tap(0.5f); waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
        val far = doc.chapters[3].paras[6].start
        seek(far); waitFor("у голоса") { settled(); seen(far) && now.offset >= far }
        repeat(3) { fling(up = false) }; settled(); val at = page!!; assertFalse(seen(now.offset))
        val was = now.offset; waitFor("дочитал дальше", 60_000) { now.offset > was + 40 }; assertEquals("утащило", at, page)
        tap(0.5f); waitFor("пауза") { !now.playing }
    }

    /** Голос посередине. */
    @Test fun keepsVoiceInMiddle() {
        prefs.scrollFollow = ScrollFollow.CENTER
        reader {
            tap(0.5f); waitFor("читает", 90_000) { now.playing && now.wordEnd > now.offset }
            val far = doc.chapters[3].paras[6].start; seek(far)
            waitFor("посередине", 60_000) { settled(); main {
                val c = pv.book!!.ready(3) ?: return@main false; val o = now.offset
                now.offset > far && pv.offsetAt(pv.width / 2f, pv.height / 2f)?.let { abs(it - o) < 200 } == true && c.height > 0
            } }
            tap(0.5f); waitFor("пауза") { !now.playing }
        }
    }

    /** Чтецу: листание действием, абзацы целиком, за концом книги действия нет. */
    @Test fun readerScrolls() = reader {
        asReader {
            fun act(x: AccessibilityNodeInfo.AccessibilityAction) = main { pv.accessibilityNodeProvider.createAccessibilityNodeInfo(-1)!!.actionList.contains(x) }
            assertTrue(act(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)); assertFalse(act(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD))
            var was = page!!; var n = 0; val heard = HashSet<String>()
            while (true) {
                heard += main { pv.nodeIds.map { pv.accessibilityNodeProvider.createAccessibilityNodeInfo(it)!!.run { text ?: contentDescription }.toString() } }
                if (!act(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)) break
                assertTrue(main { pv.accessibilityNodeProvider.performAction(-1, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null) }); settled()
                assertTrue(page!!.endOffset > was.endOffset); was = page!!; assertTrue(++n < 200)
            }
            val all = doc.chapters.flatMap { it.paras }.map { it.text }
            assertEquals("абзацы не целиком или не все", emptyList<String>(), all.filter { t -> heard.none { t in it } })
        }
    }

    /** Главы из одного заголовка подряд не останавливают: пальцем - до самого конца. */
    @Test fun tinyChaptersInRow() = reader(file("t.fb2", fb2("Мелочь", listOf(paras(9)) + List(30) { listOf("Да.") } + listOf(paras(9, seed = 2))))) {
        var n = 0
        while (page!!.endOffset < doc.length) { val was = page!!; drag(-pv.height / 2); settled(); assertTrue("встал на ${was.startOffset}", page!!.endOffset > was.endOffset); assertTrue("круг", ++n < 80) }
    }

    /** Прокрутка, пока место еще верстается, показа не отменяет. */
    @Test fun dragBeforeLayout() {
        val long = file("l.fb2", fb2("Длинная", List(6) { paras(150, 8, it) }))
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(long)).use { sc ->
            sc.onActivity { a = it }
            waitFor("вьюха книги") { main { pv.book != null } }; drag(-300); waitFor("первая страница") { page != null }; settled()
            drag(2000); settled()   // страница могла успеть до пальца: ушедший от голоса экран за ним не едет
            val far = PlayerService.doc!!.chapters[5].paras[20].start; seek(far)
            waitFor("место $far", 10_000) { now.offset == far }; drag(-300); drag(-300)   // раньше места - это уход от голоса, за ним экран не едет
            waitFor("дошел до ${far}, а не ${page!!.startOffset}") { settled(); page!!.startOffset > far / 2 }
        }
    }

    /** Другая ширина и обратно: место не ползет. Два быстрых шага на паузе: показан последний. */
    @Test fun placeHoldsAndQuickSteps() = reader {
        val far = doc.chapters[3].paras[5].start + 60; seek(far); waitFor("место") { settled(); seen(far) }; val at = page!!.startOffset
        repeat(3) { for (size in listOf(6f, -6f)) { prefs.fontSizeSp += size; main { ReaderActivity::class.java.getDeclaredMethod("fit").run { isAccessible = true; invoke(a) } }; Thread.sleep(200); waitFor("сверстано") { main { pv.book!!.pageAt(pv.book!!.anchor) } != null }; laidOut(); settled() } }
        assertEquals("уползло", at, page!!.startOffset)
        repeat(8) { press(R.id.back) }; Thread.sleep(300); waitFor("место ${now.offset}, а видно ${page!!.startOffset}") { settled(); seen(now.offset) }; assertTrue(now.offset < far)
    }

    /** Кадры длинного пути: сколько рисует сама страница и сколько кадров опоздало. */
    @Test fun frames() = reader {
        val draw = ArrayList<Long>(); val gaps = ArrayList<Long>(); var last = 0L
        main { pv.onDrawn = { draw += pv.drawNs; val t = System.nanoTime(); if (last != 0L) gaps += t - last; last = t } }
        repeat(6) { main { last = 0 }; fling(up = it < 4); settled() }
        main { pv.onDrawn = null }
        fun ms(l: List<Long>, k: Double) = l.sorted()[((l.size - 1) * k).toInt()] / 1e6
        android.util.Log.i("ScrollFrames", "кадров ${draw.size}, рисование мс 50 % ${ms(draw, .5)} 95 % ${ms(draw, .95)} макс ${ms(draw, 1.0)}; между кадрами 50 % ${ms(gaps, .5)} 95 % ${ms(gaps, .95)} 99 % ${ms(gaps, .99)} макс ${ms(gaps, 1.0)}")
        assertTrue("${ms(draw, .95)}", ms(draw, .95) < 16)
    }

    /** Место то же после поворота экрана и пересоздания; из страниц в свиток и обратно. */
    @Test fun keepsPlace() = reader { sc ->
        repeat(3) { tap(0.95f); settled() }; val at = page!!.startOffset
        sc.recreate(); sc.onActivity { a = it }; waitFor("страница") { page != null }; settled(); assertEquals(at, page!!.startOffset)
        prefs.scroll = false; sc.recreate(); sc.onActivity { a = it }; waitFor("страница") { page != null }; assertTrue(seen(at))
        prefs.scroll = true; sc.recreate(); sc.onActivity { a = it }; waitFor("страница") { page != null }; laidOut(); assertTrue(page!!.startOffset <= at && at < page!!.endOffset)
    }
}
