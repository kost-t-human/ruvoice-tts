package ru.kost.ruvoice.reader

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.RootMatchers.isPlatformPopup
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputLayout
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.startsWith
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.kost.ruvoice.R
import ru.kost.ruvoice.player.AwakeMark
import ru.kost.ruvoice.player.Killed
import ru.kost.ruvoice.player.LiveState
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.HeadsetAct
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.Skipped
import ru.kost.ruvoice.player.Trouble
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class ReaderActivityTest : BookScreen() {
    private lateinit var a: ReaderActivity
    private val pv get() = a.pv
    private val page get() = main { pv.page }
    private val doc get() = PlayerService.doc!!
    private fun <V : View> v(id: Int): V = a.findViewById(id)
    private fun shown(id: Int) = main { v<View>(id).isShown }
    private fun text(id: Int) = main { v<TextView>(id).text.toString() }
    private fun said(id: Int) = main { v<View>(id).contentDescription.toString() }
    private fun press(id: Int) = main { v<View>(id).performClick() }
    private fun str(id: Int, vararg x: Any) = ctx.getString(id, *x)

    private val threeChapters by lazy { file("a.fb2", fb2("Старый мост", listOf(paras(12), paras(12, seed = 3), paras(12, seed = 6)))) }

    private fun reader(uri: Uri = threeChapters, test: (ActivityScenario<ReaderActivity>) -> Unit) =
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(uri)).use { sc ->
            sc.onActivity { a = it }
            waitFor("страница") { page != null }
            test(sc)
        }

    /** Палец в точку страницы, [x] - доля ширины. */
    private fun tap(x: Float, y: Float = 0.5f) = main {
        val t = SystemClock.uptimeMillis()
        for ((act, dt) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 40L))
            MotionEvent.obtain(t, t + dt, act, pv.width * x, pv.height * y, 0).let { pv.dispatchTouchEvent(it); it.recycle() }
    }
    /** Провести пальцем по странице: доли ее ширины и высоты. */
    /** [arc]: сначала вдоль, потом все сильнее вбок, как идет большой палец. [back]: перед тем как снять, ведут немного назад. */
    private fun drag(x0: Float, y0: Float, x1: Float, y1: Float, arc: Boolean = false, back: Boolean = false) = main {
        val t = SystemClock.uptimeMillis(); val w = pv.width; val h = pv.height; val at = IntArray(2).also(pv::getLocationInWindow)
        for (i in 0..11) {
            val k = if (back && i > 7) 0.7f - (i - 7) * 0.05f else minOf(i, 10) / 10f
            val act = when (i) { 0 -> MotionEvent.ACTION_DOWN; 11 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            MotionEvent.obtain(t, t + i * 15, act, at[0] + w * (x0 + (x1 - x0) * if (arc) k * k else k), at[1] + h * (y0 + (y1 - y0) * k), 0).let { a.dispatchTouchEvent(it); it.recycle() }   // через окно: яркость пишет оно
        }
    }
    private fun playing() { waitFor("слово", 90_000) { now.playing && now.wordEnd > now.offset } }
    private fun seek(offset: Int) { val n = states.size; ReaderActivityTest.seek(ctx, offset); waitFor("место $offset") { states.size > n && states.drop(n).any { offset in (it.sentence ?: it.offset..it.offset) || it.offset == offset } } }
    private fun action(id: Int, label: String): Boolean = main {
        val view = v<View>(id)
        val act = view.createAccessibilityNodeInfo().actionList.firstOrNull { it.label?.toString() == label }
        act != null && view.performAccessibilityAction(act.id, null)
    }

    @Test fun centerTapTogglesPlay() = reader {
        assertFalse("книга заиграла сама", now.playing)
        assertEquals(str(R.string.player_play), said(R.id.play))
        assertEquals("подписи шагов на одной высоте", main { v<View>(R.id.back).height }, main { v<View>(R.id.forward).height })
        tap(0.5f)
        waitFor("читает") { now.playing }
        waitFor("кнопка") { said(R.id.play) == str(R.string.player_pause) }
        playing()
        waitFor("кольцо убрано") { !shown(R.id.preparing) }
        tap(0.5f)
        waitFor("пауза") { !now.playing }
        waitFor("кнопка") { said(R.id.play) == str(R.string.player_play) }
        assertEquals("первый вход чтеца - на читаемый абзац", now.offset, main { pv.entry })
    }

    /** Яркость - пальцем вверх и вниз по любому из краев, не по середине. */
    @Test fun bothEdgesChangeBrightness() {
        val r = ReadingPrefs(ctx).apply { brightness = 0.5f; edgeThirds = 3 }
        reader {
            val first = page
            for (x in listOf(0.04f, 0.96f)) {
                r.brightness = 0.5f
                drag(x, 0.7f, x, 0.5f); assertEquals("вверх у $x", 0.7f, r.brightness, 0.06f)
                assertEquals(r.brightness, main { a.window.attributes.screenBrightness } / glow, 0.001f)
                val was = r.brightness; drag(x, 0.5f, x, 0.7f); assertTrue("вниз у $x", r.brightness < was - 0.1f)
            }
            r.brightness = 0.5f; drag(0.5f, 0.7f, 0.5f, 0.6f); assertEquals(0.5f, r.brightness)
            // начинать можно только в верхней трети, и до верха палец идет мало: ход вдвое короче
            r.edgeThirds = 1; r.brightness = 0.2f; drag(0.04f, 0.3f, 0.04f, 0.05f); assertEquals("из верхней трети", 0.7f, r.brightness, 0.1f)
            assertEquals(first, page); assertFalse(now.playing)
        }
    }

    /** Темнее минимума - не только страница: шапка, кнопки, листы и меню тоже. */
    @Test fun dimsWholeWindowBelowMinimum() {
        ReadingPrefs(ctx).apply { brightness = 0.1f; theme = ReaderTheme.WHITE }
        reader {
            fun white(): Int { InstrumentationRegistry.getInstrumentation().waitForIdleSync(); Thread.sleep(400)
                val b = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot(); val v = v<View>(R.id.menu); val at = IntArray(2); main { v.getLocationOnScreen(at) }
                return android.graphics.Color.green(b.getPixel(at[0] + 3, at[1] + v.height / 2)) }
            val was = white()
            drag(0.04f, 0.2f, 0.04f, 0.8f)
            assertTrue(ReadingPrefs(ctx).brightness < 0f)
            assertTrue("шапка была $was, стала ${white()}", white() < was * 0.7f)
            press(R.id.tempo); assertEquals("лист", View.LAYER_TYPE_HARDWARE, dv<TextView>(R.id.tempoValue).let { main { it.rootView.layerType } })
            main { a.closeWindows() }
            press(R.id.menu); Thread.sleep(500)
            if (android.os.Build.VERSION.SDK_INT >= 29) assertEquals("меню", View.LAYER_TYPE_HARDWARE, main { android.view.inspector.WindowInspector.getGlobalWindowViews().last().layerType })
        }
    }

    /** Щипок посередине страницы: между пальцами было [from], стало [to], доли ширины. */
    private fun pinch(from: Float, to: Float) = main {
        val t = SystemClock.uptimeMillis(); val w = pv.width; val y = pv.height / 2f
        val ids = Array(2) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun send(dt: Long, act: Int, n: Int, apart: Float) = MotionEvent.obtain(t, t + dt, act, n, ids, Array(2) { i -> MotionEvent.PointerCoords().apply { x = w * (0.5f + (i - 0.5f) * apart); this.y = y; pressure = 1f; size = 1f } }, 0, 0, 1f, 1f, 0, 0, 0, 0)
            .let { pv.dispatchTouchEvent(it); it.recycle() }
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(0, MotionEvent.ACTION_DOWN, 1, from); send(10, MotionEvent.ACTION_POINTER_DOWN or second, 2, from)
        for (i in 1..10) send(10L + i * 15, MotionEvent.ACTION_MOVE, 2, from + (to - from) * i / 10)
        send(170, MotionEvent.ACTION_POINTER_UP or second, 2, to); send(180, MotionEvent.ACTION_UP, 1, to)
    }

    /** Размер шрифта щипком: выключен - ничего; место то же, чтение не прервано, сам жест не листает и не ставит паузу, "Вернуть" возвращает. */
    @Test fun pinchChangesFont() {
        val p = ReadingPrefs(ctx); p.fontSizeSp = 20f; assertFalse(p.pinchFont)
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            seek(doc.chapters[1].start + 700); waitFor("место") { now.offset in page!!.run { startOffset until endOffset } }
            val at = now.offset; val was = page!!
            pinch(0.2f, 0.4f); Thread.sleep(300); assertEquals("выключен", 20f, p.fontSizeSp); assertEquals(was, page)
            p.pinchFont = true; main { pv.pinches = { p.pinchFont } }   // на телефоне может быть включен чтец, а с ним жеста нет
            press(R.id.play); playing()
            pinch(0.2f, 0.3f); assertEquals(30f, p.fontSizeSp)
            waitFor("крупнее, место то же") { page != was && now.offset in page!!.run { startOffset until endOffset } }; assertTrue("читает дальше", now.playing)
            onView(withText(str(R.string.reader_font_now, 30))).check(matches(isDisplayed()))
            // плашка скоро уйдет сама
            tapOn(withText(R.string.reader_font_back), androidx.test.espresso.matcher.RootMatchers.withDecorView(org.hamcrest.Matchers.`is`(main { a.window.decorView })))
            assertEquals(20f, p.fontSizeSp); press(R.id.play); waitFor("пауза") { !now.playing }; waitFor("прежний размер") { now.offset in page!!.run { startOffset until endOffset } }
            assertTrue("назад не ушли", now.offset >= at)
        }
    }

    /** Касание двумя пальцами: по умолчанию ничего; разворачивает, прячет кнопки или то и другое и возвращает как было; чтение не прерывает.
     *  Возвращают и верх страницы, и "Назад". Развели пальцы - не касание. */
    @Test fun twoFingersLeaveText() {
        org.junit.Assume.assumeFalse("чтецу кнопки остаются", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        val p = ReadingPrefs(ctx); p.fontSizeSp = 20f; assertEquals(TwoFingers.NOTHING, p.twoFingers)
        fun help() = Help.parts(ctx, false).flatMap { it.rows }.first { it.first == str(R.string.help_fingers) }.second
        assertTrue(help(), str(R.string.ps_two) in help()); assertTrue(Help.parts(ctx, true).flatMap { it.rows }.none { it.first == str(R.string.help_fingers) })
        fun bars() = main { androidx.core.view.ViewCompat.getRootWindowInsets(pv)!!.isVisible(androidx.core.view.WindowInsetsCompat.Type.statusBars()) }
        fun all() = shown(R.id.panel) && shown(R.id.header) && bars()
        fun none() = !shown(R.id.panel) && !shown(R.id.header) && !bars()
        fun two() = pinch(0.3f, 0.3f)
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            val tall = main { pv.height }
            two(); Thread.sleep(400); assertTrue("выключен", all()); assertFalse(now.playing)
            p.twoFingers = TwoFingers.FULL; assertEquals(str(R.string.help_fingers_full), help())
            two(); waitFor("во весь экран") { !bars() && main { pv.height } > tall }; assertTrue("кнопки на месте", shown(R.id.panel) && shown(R.id.header)); assertTrue(p.fullScreen)
            two(); waitFor("вернулось") { all() && main { pv.height } == tall }; assertFalse(p.fullScreen)
            p.twoFingers = TwoFingers.CONTROLS; assertEquals(str(R.string.help_fingers_controls), help())
            two(); waitFor("без кнопок") { !shown(R.id.panel) && !shown(R.id.header) }; Thread.sleep(300); assertTrue("строка состояния на месте", bars())
            two(); waitFor("вернулось") { all() && main { pv.height } == tall }
            p.twoFingers = TwoFingers.BOTH; assertEquals(str(R.string.help_fingers_both), help())
            press(R.id.play); playing()
            two(); waitFor("один текст") { none() && main { pv.height } > tall }; assertTrue("читает дальше", now.playing); assertFalse(p.fullScreen); assertFalse(p.panelHidden)
            two(); waitFor("вернулось") { all() && main { pv.height } == tall }; assertTrue(now.playing)
            press(R.id.play); waitFor("пауза") { !now.playing }
            pinch(0.2f, 0.5f); Thread.sleep(400); assertTrue("развели", all()); assertEquals(20f, p.fontSizeSp)
            two(); waitFor("один текст") { none() }; tap(0.5f, 0.02f); waitFor("верх вернул") { all() }; assertFalse(now.playing)
            two(); waitFor("один текст") { none() }; androidx.test.espresso.Espresso.pressBackUnconditionally(); waitFor("назад вернул") { all() }; assertFalse(main { a.isFinishing })
            // кнопки были спрятаны и до касания: возвращается только шапка
            swipeDown(); waitFor("без кнопок") { !shown(R.id.panel) }
            two(); waitFor("один текст") { none() }; two(); waitFor("как было") { shown(R.id.header) && bars() }; assertFalse(shown(R.id.panel))
        }
    }

    /** Своя картинка: одна под шапкой, страницей, панелью и под полосами телефона, без швов; поворот, перелистывание и свиток ее не теряют. */
    @Test fun pictureBehindAll() {
        val dir = java.io.File(ctx.cacheDir, "papers-test").apply { deleteRecursively() }; Paper.testDir = dir; val r = ReadingPrefs(ctx); r.theme = ReaderTheme.PAPER; r.paperVeil = 50; r.fontSizeSp = 20f
        // сверху красная, снизу синяя: видно, что кусок у страницы свой, а не картинка сначала
        val pic = android.graphics.Bitmap.createBitmap(60, 100, android.graphics.Bitmap.Config.ARGB_8888).apply { for (y in 0 until 100) for (x in 0 until 60) setPixel(x, y, if (y < 50) 0xFFFF0000.toInt() else 0xFF0000FF.toInt()) }
        val png = ByteArrayOutputStream().also { pic.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        fun half(c: Int) = listOf(16, 8, 0).map { ((c shr it and 255) + (ReaderTheme.PAPER.bg shr it and 255)) / 2 }
        fun look(what: String) {
            waitFor("$what: лист") { main { pv.sheet?.let { it.width == a.window.decorView.width && it.height == a.window.decorView.height } == true } }; Thread.sleep(700)
            val b = ins.uiAutomation.takeScreenshot().copy(android.graphics.Bitmap.Config.ARGB_8888, false); snap("paper-$what")
            val top = main { IntArray(2).also(pv::getLocationOnScreen)[1] }; val low = top + main { pv.height }
            for ((y, want) in listOf(2 to 0xFFFF0000.toInt(), top + 3 to 0xFFFF0000.toInt(), b.height * 2 / 5 to 0xFFFF0000.toInt(), b.height * 3 / 5 to 0xFF0000FF.toInt(), low - 3 to 0xFF0000FF.toInt(), b.height - 3 to 0xFF0000FF.toInt()))
                for (x in listOf(3, b.width / 3).filter { y < 5 || y > b.height - 5 || it == 3 }) b.getPixel(x, y).let { c -> assertTrue("$what $x,$y: ${Integer.toHexString(c)}", listOf(16, 8, 0).map { c shr it and 255 }.zip(half(want)).all { (g, w) -> kotlin.math.abs(g - w) <= 8 }) }
        }
        try {
            r.paperDay = Paper.add(ctx, dir, file("две.png", png), emptySet()); assertEquals("80007f", r.paperDay.take(6).let { if (it == "7f0080" || it == "7f007f" || it == "800080") "80007f" else it })
            r.turnLook = TurnLook.CURL
            reader { look("страница"); val p = page; tap(0.95f); waitFor("листнули") { page != p && !main { pv.flipping } }; look("после листания"); swipeDown(); look("без кнопок"); swipeUp() }
            r.scroll = true; r.fullScreen = true; reader { look("свиток во весь экран") }; r.scroll = false; r.fullScreen = false
            r.orientation = ScreenOrientation.LANDSCAPE
            try { reader { waitFor("на боку") { main { pv.width > pv.height } }; look("на боку") } } finally { r.orientation = ScreenOrientation.PORTRAIT }
            dir.deleteRecursively(); reader { Thread.sleep(500); assertNull("файла нет", main { pv.sheet }) }
        } finally { Paper.testDir = null; dir.deleteRecursively() }
    }

    private fun <T : android.app.Activity> top(c: Class<T>): T? = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }?.takeIf(c::isInstance)?.let(c::cast)
    private fun png(color: Int) = ByteArrayOutputStream().also { o -> Bitmap.createBitmap(50, 80, Bitmap.Config.ARGB_8888).run { eraseColor(color); compress(Bitmap.CompressFormat.PNG, 100, o) } }.toByteArray()
    /** Экран построен заново, один раз. */
    private fun rebuilt(was: ReaderActivity) {
        waitFor("экран заново") { top(ReaderActivity::class.java)?.takeIf { it !== was }?.also { a = it } != null }; waitFor("страница") { page != null }
        Thread.sleep(1500); assertSame("строится без конца", a, top(ReaderActivity::class.java))
    }

    /** Картинку, а потом шрифт выбрали и вышли из настроек, пока они копируются: книга уже на экране и все равно узнает. */
    @Test fun latePictureReachesBook() {
        val dir = java.io.File(ctx.cacheDir, "papers-test").apply { deleteRecursively() }; Paper.testDir = dir; ReadingPrefs(ctx).theme = ReaderTheme.PAPER
        val go = java.util.concurrent.CountDownLatch(1)
        try {
            reader {
                val was = a; main { PlayerSettingsActivity.open(a) }; waitFor("настройки") { top(PlayerSettingsActivity::class.java) != null }
                Paper.queue { go.await(60, java.util.concurrent.TimeUnit.SECONDS) }
                val s = top(PlayerSettingsActivity::class.java)!!; val pic = file("синяя.png", png(0xFF2040C0.toInt())); main { s.addPaper(pic, night = false); s.finish() }
                waitFor("настройки закрыты") { top(ReaderActivity::class.java) === was && main { s.isDestroyed } }; assertNull(main { was.pv.sheet })
                go.countDown(); rebuilt(was); waitFor("картинка под книгой") { main { pv.sheet } != null }
                val old = a; ReadingPrefs(ctx).typeface = "mono"; rebuilt(old)
            }
        } finally { go.countDown(); Paper.testDir = null; dir.deleteRecursively() }
    }

    /** Вид сменили, пока книга не на экране, мимо ее настроек (импорт, файл мест): экран строится заново один раз, книга верстается вся и
     * листается до конца, место и чтение вслух прежние. Не меняли - экран тот же. */
    @Test fun lookChangedElsewhere() = reader { sc ->
        val r = ReadingPrefs(ctx); val uri = now.uri; tap(0.95f); val at = page!!.startOffset
        fun away(change: () -> Unit) { sc.moveToState(Lifecycle.State.CREATED); change(); sc.moveToState(Lifecycle.State.RESUMED) }
        val same = a; away {}; Thread.sleep(700); assertSame("перестроен зря", same, top(ReaderActivity::class.java))
        val set = ru.kost.ruvoice.player.BooksFile.settings(ctx); set.getJSONObject("reading").put("fontSizeSp", 32.0).put("theme", ReaderTheme.BLACK.name)
        val bg = main { (a.window.decorView.background as? android.graphics.drawable.ColorDrawable)?.color }
        away { ru.kost.ruvoice.player.BooksFile.restore(ctx, set) }; rebuilt(same)
        assertEquals(32f, r.fontSizeSp); assertNotEquals("фон окна прежний", bg, main { (a.window.decorView.background as? android.graphics.drawable.ColorDrawable)?.color })
        assertEquals(uri, now.uri); assertTrue("место ушло: $page, $at", at in page!!.run { startOffset until endOffset })
        waitFor("сверстана вся") { !main { pv.book!!.estimated() } }
        var n = 0; while (page!!.endOffset < doc.length) { val p = page; tap(0.95f); waitFor("листается дальше $p") { page != p }; assertTrue(n++ < 300) }
        repeat(8) { tap(0.05f) }; press(R.id.play); playing(); val old = a; away { r.lineSpacing = 1.6f }; rebuilt(old); assertTrue("чтение встало", now.playing)
    }

    /** Свои записи экран не перестраивают: щипок, яркость, спрятанные кнопки, во весь экран. */
    @Test fun ownChangesKeepScreen() = reader { sc ->
        val was = a; val p = page; main { pv.onPinch!!(1.4f) }; waitFor("крупнее") { page != p }; swipeDown(); swipeUp()
        ReadingPrefs(ctx).run { brightness = 0.3f; fullScreen = !fullScreen }
        Thread.sleep(700); sc.moveToState(Lifecycle.State.CREATED); sc.moveToState(Lifecycle.State.RESUMED); Thread.sleep(1000); assertSame(was, top(ReaderActivity::class.java))
    }

    /** Высота окна сменилась и вернулась: прежний лист отдают сразу, и лист чужой высоты, который готов позже, его уже не сменит. Картинку в это
     * время везут из облака: листы ее не ждут. */
    @Test fun lateSheetDoesNotReplace() {
        val dir = java.io.File(ctx.cacheDir, "papers-test").apply { deleteRecursively() }; Paper.testDir = dir; val go = java.util.concurrent.CountDownLatch(1)
        try {
            val look = Paper.Look(Paper.add(ctx, dir, file("лист.png", png(0xFF2040C0.toInt())), emptySet()), false, 0)
            val got = java.util.concurrent.CopyOnWriteArrayList<Int>(); val other = java.util.concurrent.CopyOnWriteArrayList<Int>(); var hold: Bitmap? = null
            Paper.queue { go.await(60, java.util.concurrent.TimeUnit.SECONDS) }
            main { Paper.sheet(ctx, look, 60, 100) { hold = it; got += it!!.height } }; waitFor("лист ждет облака", 10_000) { got.size == 1 }
            main { Paper.sheet(ctx, look, 60, 120) { got += it!!.height }; Paper.sheet(ctx, look, 60, 100) { got += it!!.height }; Paper.sheet(android.content.ContextWrapper(ctx), look, 60, 90) { other += it!!.height } }
            waitFor("у другого экрана свой счет") { other.size == 1 }; assertEquals(listOf(100, 100), got); assertNotNull(hold)
        } finally { go.countDown(); Paper.testDir = null; dir.deleteRecursively() }
    }

    /** Строка состояния и кнопки телефона того же цвета, что страница, а их значки на ней видны: у всех тем, свитком, во весь экран, на боку и
     * там, где прошивка не пускает страницу под панели. */
    @Test fun barsMatchPage() {
        val r = ReadingPrefs(ctx); r.ownBg = 0xFF14213A.toInt(); r.ownText = 0xFFFFFF00.toInt()
        fun look(what: String) {
            Thread.sleep(700); val b = ins.uiAutomation.takeScreenshot().copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            val (bars, bg, dark) = main { Triple(androidx.core.view.ViewCompat.getRootWindowInsets(pv)!!.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()), r.colors(ctx.systemNight()).bg, r.colors(ctx.systemNight()).dark) }
            fun off(x: Int, y: Int) = b.getPixel(x.coerceIn(0, b.width - 1), y.coerceIn(0, b.height - 1)).let { c -> listOf(16, 8, 0).maxOf { kotlin.math.abs((c shr it and 255) - (bg shr it and 255)) } }
            // у углов и у края значков нет
            val at = listOf("сверху" to (b.width / 3 to 2), "слева" to (1 to b.height / 2), "справа" to (b.width - 2 to b.height / 2), "снизу" to (b.width / 3 to b.height - 3))
            for ((side, p) in at) assertTrue("$what, $side: ${Integer.toHexString(b.getPixel(p.first, p.second))} вместо ${Integer.toHexString(bg)}, панели $bars", off(p.first, p.second) <= 3)
            val c = main { androidx.core.view.WindowCompat.getInsetsController(a.window, pv) }; assertEquals("$what, значки", !dark, main { c.isAppearanceLightStatusBars })
            if (android.os.Build.VERSION.SDK_INT >= 26) assertEquals("$what, значки кнопок", !dark, main { c.isAppearanceLightNavigationBars })
        }
        for (t in ReaderTheme.entries) { r.theme = t; r.scroll = t.ordinal % 2 == 1; reader {
            look("$t")
            if (t != ReaderTheme.SEPIA && t != ReaderTheme.BLACK) return@reader
            main { (a.findViewById<ViewGroup>(android.R.id.content).parent as View).setPadding(0, 90, 0, 90) }; look("$t, страницу под панели не пустили")
        } }
        r.theme = ReaderTheme.SEPIA; r.fullScreen = true; reader { look("во весь экран") }; r.fullScreen = false
        r.orientation = ScreenOrientation.LANDSCAPE
        try { reader { waitFor("на боку") { main { pv.width > pv.height } }; look("на боку") } } finally { r.orientation = ScreenOrientation.PORTRAIT }
    }

    /** Двойное касание слова: выключено - каждое касание срабатывает сразу; включено - одно ждет второго, два открывают меню слова,
     *  а быстрые касания в разных местах не теряются. */
    @Test fun doubleTapOnWord() {
        org.junit.Assume.assumeFalse("чтецу жест ни к чему", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        val p = ReadingPrefs(ctx); p.tapCenter = TapCenter.PANEL; assertFalse(p.doubleTap)
        fun help() = Help.parts(ctx, false).flatMap { it.rows }.any { it.first == str(R.string.ps_double) }
        assertFalse(help())
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            val was = shown(R.id.panel); fun toggled() = shown(R.id.panel) != was
            tap(0.5f); waitFor("сразу") { toggled() }; tap(0.5f); waitFor("вернулась") { !toggled() }; Thread.sleep(500)
            p.doubleTap = true; assertTrue(help())
            tap(0.5f); assertFalse("ждет второго", toggled()); waitFor("дождалась") { toggled() }
            tap(0.5f); waitFor("вернулась") { !toggled() }; Thread.sleep(500)
            tap(0.5f); tap(0.5f)
            seen(withText(R.string.reader_read_from_here), androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()); assertFalse("кнопки на месте", toggled()); assertFalse(now.playing)
            main { pv.deselect() }; waitFor("панель закрыта") { main { a.selectBar.mode == null && a.hasWindowFocus() } }; Thread.sleep(400); assertFalse(toggled())
            val at = main { pv.page!!.startOffset }
            tap(0.5f); tap(0.95f); waitFor("оба касания") { toggled() && main { pv.page!!.startOffset } > at }
        }
    }

    /** Одно касание слова открывает его меню, мимо строки - читает; удержание тогда может пускать и ставить на паузу. */
    @Test fun tapOpensWordMenu() {
        org.junit.Assume.assumeFalse("чтецу касание остается прежним", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        val p = ReadingPrefs(ctx); p.tapCenter = TapCenter.WORD; p.tapSides = TapSides.CENTER; p.holdText = HoldText.PLAY
        val menu = androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            for (x in listOf(0.5f, 0.12f)) {
                tap(x); seen(withText(R.string.reader_read_from_here), menu); assertFalse(now.playing)
                main { pv.deselect() }; waitFor("панель закрыта") { main { a.selectBar.mode == null && a.hasWindowFocus() } }
            }
            assertNull("на поле слова нет", main { pv.textAt(1f, pv.height / 2f) })
            main { pv.onLongPress!!(pv.page!!.startOffset + 1, pv.width / 2f, pv.height / 2f) }; playing()
            tap(0.001f); waitFor("мимо слова - пауза") { !now.playing }
        }
    }

    /** Первая книга: о жестах говорит плашка, один раз; ее кнопка и пункт меню открывают справку. Стороны и шаги в ней нынешние. */
    @Test fun helpTellsGestures() {
        ReadingPrefs(ctx).helpTold = false; PlayerPrefs(ctx).skipLong = 7
        fun close() { tapOn(withText(R.string.close), isDialog()); Thread.sleep(400) }
        fun part(title: Int) = Help.parts(ctx, false).single { it.title == str(title) }.rows.toMap()
        reader {
            Thread.sleep(700); snap("help-hint"); onView(withText(R.string.help_hint)).check(matches(isDisplayed()))
            tapOn(withText(R.string.help_title), androidx.test.espresso.matcher.RootMatchers.withDecorView(org.hamcrest.Matchers.`is`(main { a.window.decorView })))
            inWindow(withText(R.string.help_left)).check(matches(isDisplayed())); Thread.sleep(400); snap("help-top")
            inWindow(withText(ctx.resources.getQuantityString(R.plurals.help_sentences, 7, 7).let { str(R.string.help_steps_text, ctx.resources.getQuantityString(R.plurals.help_sentences, PlayerPrefs(ctx).skipShort, PlayerPrefs(ctx).skipShort), it) })).perform(androidx.test.espresso.action.ViewActions.scrollTo()).check(matches(isDisplayed()))
            snap("help-middle"); close()
        }
        assertEquals(str(R.string.help_prev), part(R.string.help_page)[str(R.string.help_left)]); ReadingPrefs(ctx).run { tapZonesMirrored = true; volumeKeysTurnPages = false }
        assertEquals(str(R.string.help_next), part(R.string.help_page)[str(R.string.help_left)]); assertNull(part(R.string.help_page)[str(R.string.help_volume)])
        assertEquals("предел Android 15", android.os.Build.VERSION.SDK_INT >= 35, str(R.string.help_long) in part(R.string.help_buttons))
        assertEquals("папка для двух телефонов", 8, part(R.string.help_two).size)
        assertEquals("чтецу его раздел первым", str(R.string.help_reader), Help.parts(ctx, true).first().title)
        reader {
            Thread.sleep(700); onView(withText(R.string.help_hint_mirrored)).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        }
    }
    private fun snap(name: String) = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().let { b -> java.io.File(java.io.File(ctx.cacheDir, "ui-shots").apply { mkdirs() }, "$name.png").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, it) } }

    /** Выключатель [row] в настройках и назад в книгу. */
    private fun settings(row: Int) {
        main { PlayerSettingsActivity.open(a, row) }
        waitFor("настройки") { runCatching { onView(withText(row)).check(matches(isDisplayed())) }.isSuccess }
        Thread.sleep(700)   // окно еще въезжает, и касание пришлось бы мимо строки
        onView(withText(row)).perform(androidx.test.espresso.action.ViewActions.click()); Thread.sleep(300); pressBack()
        fun top() = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).map { it.javaClass.simpleName } }
        try { waitFor("назад в книгу") { top() == listOf("ReaderActivity") } } catch (e: AssertionError) { throw AssertionError("после настроек сверху ${top()}, а не книга", e) }
    }
    private fun swipeDown() = drag(0.5f, 0.3f, 0.52f, 0.6f)
    private fun swipeUp() = drag(0.5f, 0.6f, 0.48f, 0.3f)

    /** Кнопки внизу: вниз по середине страницы скрывает, вверх возвращает, место прежнее; наискось - листание, края - яркость. */
    @Test fun panelHidesAndComesBack() = reader { sc ->
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        seek(doc.chapters[1].start + 700); waitFor("место") { now.offset in page!!.run { startOffset until endOffset } }
        val at = now.offset; val tall = main { pv.height }
        fun gone() = !shown(R.id.panel)
        fun there() = try { waitFor("место ушло", 10_000) { at in page!!.run { startOffset until endOffset } && main { pv.book!!.pageAt(at) } == page } }
            catch (e: AssertionError) { throw AssertionError("место $at, на экране $page, в книге ${main { pv.book!!.pageAt(at) }}, высота ${main { pv.height }}", e) }
        val was = page!!
        drag(0.75f, 0.4f, 0.3f, 0.5f); waitFor("листнули") { page != was }; assertFalse(gone())
        drag(0.3f, 0.5f, 0.75f, 0.4f); waitFor("вернулись") { page == was }
        drag(0.04f, 0.3f, 0.04f, 0.6f); assertFalse("скрыл край", gone())
        // первый раз - с подсказкой и кнопкой
        swipeDown(); assertTrue(gone()); assertFalse("пауза от жеста", now.playing)
        waitFor("страница выросла") { main { pv.height } > tall }; there()
        assertTrue(main { val r = Rect(); pv.getGlobalVisibleRect(r); r.bottom <= a.window.decorView.height - ViewCompat.getRootWindowInsets(pv)!!.getInsets(WindowInsetsCompat.Type.systemBars()).bottom })
        tapOn(withText(R.string.reader_panel_back), androidx.test.espresso.matcher.RootMatchers.withDecorView(org.hamcrest.Matchers.`is`(main { a.window.decorView })))
        assertFalse(gone()); waitFor("страница прежняя") { main { pv.height } == tall }; there()
        swipeDown(); assertTrue(gone()); there(); swipeDown(); assertTrue(gone())
        Thread.sleep(600); onView(withText(R.string.reader_panel_told)).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        // пересозданный экран помнит; середина читает и без кнопок
        sc.recreate(); sc.onActivity { a = it }; waitFor("страница") { page != null }
        assertTrue(gone()); there()
        tap(0.5f); waitFor("читает") { now.playing }; tap(0.5f); waitFor("пауза") { !now.playing }
        swipeUp(); assertFalse(gone())
        settings(R.string.ps_panel); waitFor("скрыто из настроек") { sc.onActivity { a = it }; gone() && page != null }
        waitFor("страница") { main { pv.height } > tall && now.offset in page!!.run { startOffset until endOffset } }
        // читают глазами: к месту голоса - из меню
        val voice = page; tap(0.95f); waitFor("листнули") { page != voice }
        press(R.id.menu); tapOn(withText(R.string.reader_to_voice), isPlatformPopup()); waitFor("у голоса") { page == voice }
        press(R.id.menu); tapOn(withText(R.string.reader_panel_show), isPlatformPopup()); waitFor("показано из меню") { !gone() }
    }

    /** Середина прячет и возвращает кнопки или не делает ничего. С "ничего" везде и без кнопок внизу пауза и настройки есть в меню. */
    @Test fun centerTapAsChosen() {
        org.junit.Assume.assumeFalse("с чтецом середина всегда читает", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        val r = ReadingPrefs(ctx).apply { panelTold = true; tapCenter = TapCenter.PANEL }
        reader {
            tap(0.5f); assertFalse(shown(R.id.panel)); tap(0.5f); assertTrue(shown(R.id.panel)); assertFalse(now.playing)
            tap(0.5f); r.tapCenter = TapCenter.NOTHING; r.tapSides = TapSides.NOTHING; Thread.sleep(500)
            val was = page; for (x in listOf(0.1f, 0.5f, 0.9f)) tap(x)
            assertEquals(was, page); assertFalse(now.playing); assertFalse(shown(R.id.panel))
            press(R.id.menu); tapOn(withText(R.string.player_play), isPlatformPopup()); waitFor("читает") { now.playing }
            press(R.id.menu); tapOn(withText(R.string.player_pause), isPlatformPopup()); waitFor("пауза") { !now.playing }
            press(R.id.menu); seen(withText(R.string.player_settings), isPlatformPopup()); main { a.closeWindows() }
        }
    }

    /** Случайное касание чтения не включает и кнопок не показывает: вслед за листанием, у края стекла, на ходу свитка, по только что появившимся кнопкам. */
    @Test fun strayTouchesStartNothing() {
        org.junit.Assume.assumeFalse("чтецу все его касания намеренные", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        val r = ReadingPrefs(ctx).apply { panelTold = true; headerTold = true }
        /** Касание через окно, как его получает и панель. */
        fun touch(id: Int) = main {
            val b = Rect(); v<View>(id).getGlobalVisibleRect(b); val t = SystemClock.uptimeMillis()
            for ((act, dt) in listOf(MotionEvent.ACTION_DOWN to 0L, MotionEvent.ACTION_UP to 40L)) MotionEvent.obtain(t, t + dt, act, b.exactCenterX(), b.exactCenterY(), 0).let { a.dispatchTouchEvent(it); it.recycle() }
        }
        fun calm(why: String) { Thread.sleep(500); assertFalse(why, now.playing) }
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            tap(0.95f); tap(0.5f); calm("вслед за листанием касанием")
            drag(0.8f, 0.5f, 0.2f, 0.52f); tap(0.5f); calm("вслед за листанием пальцем")
            tap(0.5f, 0.999f); calm("у нижнего края")
            Thread.sleep(400); r.tapCenter = TapCenter.PAUSE; tap(0.5f); calm("читать только кнопкой"); assertEquals(str(R.string.help_pause), Help.parts(ctx, false).first().rows.toMap()[str(R.string.help_middle)])
            press(R.id.play); waitFor("кнопкой") { now.playing }; tap(0.5f); waitFor("касанием - пауза") { !now.playing }
            // остановить можно и касанием вслед за листанием
            r.tapCenter = TapCenter.PLAY; tap(0.5f); waitFor("читает") { now.playing }; tap(0.95f); tap(0.5f); waitFor("пауза") { !now.playing }; Thread.sleep(1000)
            // появились под пальцем
            swipeDown(); assertFalse(shown(R.id.panel)); Thread.sleep(400); swipeUp(); assertTrue(shown(R.id.panel)); waitFor("на месте") { main { v<View>(R.id.play).height } > 0 }
            main { a.window.decorView.run { measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)); layout(0, 0, width, height) } }
            touch(R.id.play); calm("кнопка только что появилась"); touch(R.id.play); waitFor("теперь нажимается") { now.playing }; touch(R.id.play); waitFor("пауза") { !now.playing }
            // кнопки по касанию середины: вслед за листанием не выскакивают
            r.tapCenter = TapCenter.PANEL; tap(0.5f); assertFalse(shown(R.id.panel)); Thread.sleep(500); tap(0.95f); tap(0.5f); assertFalse("выскочили", shown(R.id.panel))
            Thread.sleep(1000); tap(0.5f); assertTrue(shown(R.id.panel))
        }
        r.scroll = true; r.tapCenter = TapCenter.PLAY
        reader { Thread.sleep(500); drag(0.5f, 0.6f, 0.5f, 0.4f); tap(0.5f); calm("на ходу свитка"); Thread.sleep(1500); tap(0.5f); waitFor("свиток стоит") { now.playing } }
    }

    /** Пуск двумя касаниями, пауза одним; внизу чтение касанием не пускают, а остановить можно и там. */
    @Test fun startsTwiceAndQuietBelow() {
        org.junit.Assume.assumeFalse("чтецу все его касания намеренные", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        val r = ReadingPrefs(ctx).apply { panelTold = true; headerTold = true }
        fun calm(why: String) { Thread.sleep(600); assertFalse(why, now.playing) }
        fun said(row: Int) = Help.parts(ctx, false).first().rows.toMap()[str(row)]
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            val first = page
            tap(0.5f, 0.9f); calm("низ середины"); assertEquals(str(R.string.help_rest), said(R.string.help_band_bottom))
            tap(0.95f, 0.9f); waitFor("бока низа листают") { page != first }; Thread.sleep(600)
            tap(0.5f, 0.6f); waitFor("выше полосы") { now.playing }; tap(0.5f, 0.9f); waitFor("пауза и снизу") { !now.playing }
            r.tapBottom = TapBand.SAME; Thread.sleep(600); tap(0.5f, 0.9f); waitFor("полосы нет") { now.playing }; tap(0.5f); waitFor("пауза") { !now.playing }
            r.tapBottom = TapBand.NOTHING; val at = page; Thread.sleep(600); tap(0.5f, 0.9f); tap(0.95f, 0.9f); calm("ничего"); assertEquals(at, page)
            r.tapBottom = TapBand.REST; r.tapCenter = TapCenter.TWICE; r.doubleTap = true; Thread.sleep(600)
            tap(0.5f); calm("одно касание"); tap(0.5f, 0.35f); tap(0.5f, 0.7f); calm("два в разных местах")
            tap(0.5f, 0.9f); tap(0.5f, 0.9f); calm("дважды, но внизу"); assertEquals(str(R.string.help_start_twice), said(R.string.help_middle))
            tap(0.5f, 0.76f); tap(0.5f, 0.74f); calm("первое - на полосе, второе - выше нее"); Thread.sleep(300)
            tap(0.5f); tap(0.5f); waitFor("двумя") { now.playing }; Thread.sleep(600)
            tap(0.5f); tap(0.5f); waitFor("одним - пауза") { !now.playing }; calm("второе не пускает обратно")
        }
    }

    /** Дважды пустили касанием и сразу остановили - вопрос, один раз; согласие оставляет касанию паузу. Низ страницы сворачивает книгу. */
    @Test fun asksAboutTapAndHides() {
        org.junit.Assume.assumeFalse("чтецу все его касания намеренные", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        val r = ReadingPrefs(ctx).apply { panelTold = true; headerTold = true }
        fun asked() = main { (v<View>(R.id.root).rootView.getTag(R.id.snack) as? com.google.android.material.snackbar.Snackbar)?.isShownOrQueued == true }
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            fun blip() { Thread.sleep(600); tap(0.5f); waitFor("читает") { now.playing }; Thread.sleep(300); tap(0.5f); waitFor("пауза") { !now.playing } }
            blip(); assertFalse("после первого раза рано", r.tapAsked); blip(); waitFor("вопрос") { asked() }; Thread.sleep(600); assertTrue(r.tapAsked); assertEquals(TapCenter.PLAY, r.tapCenter)
            onView(withText(R.string.reader_tap_off)).perform(androidx.test.espresso.action.ViewActions.click()); assertEquals(TapCenter.PAUSE, r.tapCenter)
            Thread.sleep(600); tap(0.5f); Thread.sleep(600); assertFalse("касание больше не пускает", now.playing)
            press(R.id.play); waitFor("кнопкой") { now.playing }
            r.tapBottom = TapBand.AWAY; tap(0.5f, 0.9f); waitFor("свернута") { !main { a.hasWindowFocus() } }; Thread.sleep(500); assertTrue("чтение прервалось", now.playing)
            assertEquals(str(R.string.help_away), Help.parts(ctx, false).first().rows.toMap()[str(R.string.help_band_bottom)])
        }
    }

    /** Яркость только у выбранного края, выключенный край - та же середина: прячет кнопки и листает; движение вниз выключено, вверх - всегда. */
    @Test fun edgeAndDownAsChosen() {
        val r = ReadingPrefs(ctx).apply { brightness = 0.5f; panelTold = true; edgeLight = EdgeLight.LEFT; edgeThirds = 3 }
        fun rows() = Help.parts(ctx, false).single { it.title == str(R.string.help_page) }.rows.map { it.first }
        assertTrue(str(R.string.help_edge_left) in rows())
        reader {
            drag(0.96f, 0.3f, 0.96f, 0.6f); assertEquals("правый выключен", 0.5f, r.brightness); assertFalse("край не как середина", shown(R.id.panel)); swipeUp()
            drag(0.04f, 0.7f, 0.04f, 0.5f); assertEquals(0.7f, r.brightness, 0.06f)
            r.edgeLight = EdgeLight.RIGHT; val was = r.brightness; drag(0.04f, 0.7f, 0.04f, 0.5f); assertEquals(was, r.brightness)
            r.edgeLight = EdgeLight.NONE; drag(0.96f, 0.5f, 0.96f, 0.7f); assertEquals(was, r.brightness); swipeUp(); assertTrue(shown(R.id.panel)); Thread.sleep(600)   // под вернувшиеся кнопки страница верстается заново
            val first = page; drag(0.96f, 0.5f, 0.5f, 0.52f); waitFor("листает и от края") { page != first }
            r.swipePanel = false; swipeDown(); assertTrue(shown(R.id.panel))
            r.swipePanel = true; swipeDown(); assertFalse(shown(R.id.panel)); r.swipePanel = false; swipeUp(); assertTrue("вверх - отдельно", shown(R.id.panel))
            // вверх тоже выключается: кнопки тогда в меню книги
            r.swipePanel = true; r.swipeUp = false; swipeDown(); swipeUp(); assertFalse("вверх выключено", shown(R.id.panel))
            assertTrue(str(R.string.help_down) in rows()); r.swipePanel = false; assertTrue(str(R.string.ps_panel) in rows())
            press(R.id.menu); tapOn(withText(R.string.reader_panel_show), isPlatformPopup()); waitFor("показано из меню") { shown(R.id.panel) }; r.swipeUp = true
        }
        assertTrue(listOf(R.string.help_edge, R.string.help_edge_left, R.string.help_edge_right, R.string.help_down).none { str(it) in rows() }); assertTrue(str(R.string.help_up) in rows())
        // в свитке со спрятанной шапкой до меню не дотянуться: справка говорит, чем вернуть кнопки
        r.scroll = true; r.edgeLight = EdgeLight.BOTH; r.edgeThirds = 1
        fun said(row: Int) = Help.parts(ctx, false).flatMap { it.rows }.first { it.first == str(row) }.second
        assertEquals(str(R.string.help_panel_text), said(R.string.ps_panel)); assertEquals(str(R.string.help_edge_third), said(R.string.help_edge))
        r.hideHeader = true; assertEquals(str(R.string.help_panel_away), said(R.string.ps_panel)); assertTrue(str(R.string.help_top) in rows())
    }

    /** Яркость слушается и чуть дальше от края, и когда палец уходит дугой; с обоих боков одинаково. */
    @Test fun edgeForgivesFinger() {
        val r = ReadingPrefs(ctx).apply { brightness = 0.5f; panelTold = true; edgeLight = EdgeLight.BOTH; edgeThirds = 3 }
        reader {
            for ((x, far) in listOf(0.13f to 0.7f, 0.87f to 0.3f, 0.04f to 0.7f, 0.96f to 0.3f)) for (arc in listOf(false, true)) {
                // прямо - вверх до 0,7, дугой - вниз обратно
                val first = page
                if (arc) drag(x, 0.5f, far, 0.7f, true) else drag(x, 0.7f, x, 0.5f)
                assertEquals("$x, дугой $arc", if (arc) 0.5f else 0.7f, r.brightness, 0.06f); assertTrue("скрыл край", shown(R.id.panel)); assertEquals("листнул", first, page)
            }
        }
    }

    /** "Назад" на паузе закрывает плеер, если так настроено; читающий играет дальше. */
    @Test fun backClosesPaused() {
        val p = PlayerPrefs(ctx); val ui = InstrumentationRegistry.getInstrumentation()
        val notes = ctx.getSystemService(android.app.NotificationManager::class.java); notes.cancelAll()   // итог распаковки из соседних проверок
        fun shade() = notes.activeNotifications.size
        fun back() { ui.waitForIdleSync(); androidx.test.espresso.Espresso.pressBackUnconditionally(); waitFor("ушли") { main { a.isFinishing || a.isDestroyed } } }
        fun heard() { tap(0.5f); playing() }
        reader { heard(); tap(0.5f); waitFor("пауза") { !now.playing }; back(); Thread.sleep(1500); assertTrue("по умолчанию ждет", PlayerService.runningForTest); assertEquals(1, shade()) }
        p.backCloses = true
        reader { heard(); back(); Thread.sleep(1500); assertTrue("читает дальше", now.playing) }
        var at = 0
        reader { Thread.sleep(500); if (!now.playing) tap(0.5f); waitFor("не первое слово", 90_000) { now.playing && now.offset > 0 }; tap(0.5f); waitFor("пауза") { !now.playing }; at = now.offset; back(); waitFor("закрыт") { !PlayerService.runningForTest }; waitFor("из шторки ушел") { shade() == 0 } }
        assertTrue(at > 0); assertEquals("место цело", at, store.all().single().position)
    }

    /** Справка о касаниях - по выбранному; чтецу про середину - как есть у него. */
    @Test fun helpTellsChosenTaps() {
        val r = ReadingPrefs(ctx)
        fun said(spoken: Boolean = false) = Help.parts(ctx, spoken).single { it.title == str(R.string.help_page) }.rows.toMap()
            .let { m -> listOf(R.string.help_left, R.string.help_middle, R.string.help_right).map { m[str(it)] } }
        fun want(vararg s: Int) = s.map { str(it) }
        assertEquals(want(R.string.help_prev, R.string.help_play, R.string.help_next), said())
        r.tapCenter = TapCenter.NOTHING; r.tapSides = TapSides.NOTHING
        assertEquals(want(R.string.help_nothing, R.string.help_nothing, R.string.help_nothing), said()); assertEquals(str(R.string.help_play), said(spoken = true)[1])
        r.tapSides = TapSides.FORWARD; r.tapZonesMirrored = true; r.tapCenter = TapCenter.PANEL
        assertEquals(want(R.string.help_next, R.string.help_panel, R.string.help_next), said())
        r.tapSides = TapSides.CENTER; r.tapCenter = TapCenter.WORD; assertEquals(List(3) { str(R.string.help_tap_word) }, said()); r.tapCenter = TapCenter.PANEL
        r.tapBottom = TapBand.NEXT; r.tapTop = TapBand.CENTER
        Help.parts(ctx, false).single { it.title == str(R.string.help_page) }.rows.toMap().let { assertEquals(str(R.string.help_next), it[str(R.string.help_band_bottom)]); assertEquals(str(R.string.help_panel), it[str(R.string.help_band_top)]) }
        r.scroll = true; r.tapSides = TapSides.TURN; r.hideHeader = true
        assertEquals(want(R.string.help_next_scroll, R.string.help_panel, R.string.help_prev_scroll), said())
        val rows = Help.parts(ctx, false).single { it.title == str(R.string.help_page) }.rows.map { it.first }
        for (s in listOf(R.string.help_roll, R.string.help_top, R.string.ps_panel)) assertTrue(str(s) in rows)
        for (s in listOf(R.string.help_swipe, R.string.help_down, R.string.help_up)) assertFalse(str(s) in rows)
    }

    /** После сна спрятанные кнопки видны, пока есть выбор, откуда читать. */
    @Test fun hiddenPanelBackAfterSleep() {
        PlayerService.open(ctx, threeChapters, null, false); waitFor("открыта") { now.uri != null }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single(); val stop = e.length * 2 / 3
        store.put(e.copy(position = stop, slept = e.length / 3..stop, stoppedByTimer = true, pausedAt = System.currentTimeMillis() - 120_000))
        ReadingPrefs(ctx).run { panelHidden = true; panelTold = true }
        reader(Uri.parse(e.uri)) {
            waitFor("кнопка") { shown(R.id.asleep) }
            swipeDown(); assertFalse("спрятать и здесь можно", shown(R.id.asleep))
            swipeUp(); assertTrue(shown(R.id.asleep)); swipeDown(); assertFalse(shown(R.id.panel))
            swipeUp(); ReadingPrefs(ctx).panelHidden = true
            tap(0.5f); waitFor("читает, выбирать больше не из чего") { now.playing && !shown(R.id.panel) }
        }
    }

    /** Число страниц, пока книга верстается, одно и то же, потом точное; второй раз верно сразу, хотя еще не сверстано. */
    @Test fun pageTotalHoldsAndIsRemembered() {
        val short = List(60) { "Он кивнул." }; val long = paras(12, 40)
        val uri = file("t.fb2", fb2("Разная", List(16) { if (it % 3 == 0) long else short }))
        val totals = java.util.Collections.synchronizedList(ArrayList<Pair<Int, Boolean>>())
        fun look() { main { a.pv.book?.let { b -> b.number(0)?.let { totals += it.second to b.estimated() } } } }
        reader(uri) { while (main { pv.book!!.estimated() }) { look(); Thread.sleep(5) }; look(); waitFor("записано") { store.all().single().pages > 0 } }
        val exact = totals.last().first
        assertTrue("оценка прыгала: $totals", totals.filter { it.second }.map { it.first }.distinct().size <= 1)
        assertEquals(exact, store.all().single().pages)
        totals.clear()
        reader(uri) { look(); waitFor("сверстано") { look(); !main { pv.book!!.estimated() } } }
        assertTrue("$totals", totals.any { it.second }); assertEquals(setOf(exact), totals.map { it.first }.toSet())
    }

    @Test fun edgeTapTurnsPageNotReading() = reader {
        tap(0.5f); playing()
        val first = page!!
        assertFalse(shown(R.id.pill))
        tap(0.95f)
        val second = page!!
        assertEquals(first.endOffset, second.startOffset)
        assertTrue("чтение прыгнуло", now.playing && now.offset < first.endOffset)
        assertEquals(str(R.string.reader_to_reading), text(R.id.pill)); assertTrue(shown(R.id.pill))
        val n = states.size
        waitFor("еще слова") { states.size > n + 3 }
        assertEquals("голос увел страницу, которую листали руками", second, page)
        press(R.id.pill)
        assertEquals(first, page); assertFalse(shown(R.id.pill))
        // и панель перемотки возвращает к чтению
        tap(0.95f); assertTrue(shown(R.id.pill))
        assertTrue(shown(R.id.fromPage) && shown(R.id.back)); assertFalse(shown(R.id.forward)); assertEquals(str(R.string.player_pause), said(R.id.play))
        press(R.id.back)
        waitFor("страница с чтением") { !shown(R.id.pill) && now.offset in page!!.run { startOffset until endOffset } }
        assertTrue(shown(R.id.forward)); assertFalse(shown(R.id.fromPage))
        tap(0.95f); val third = page!!
        press(R.id.fromPage)
        waitFor("читает с видимой страницы") { now.playing && now.offset in third.startOffset until third.endOffset }
        assertFalse(shown(R.id.fromPage))
    }

    @Test fun pageFollowsVoiceAndReturnShowsIt() = reader { sc ->
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        val first = page!!
        val last = doc.paraAt(first.endOffset - 1).let { (c, p) -> doc.chapters[c].paras[p] }
        seek(maxOf(last.start, first.endOffset - 60))
        press(R.id.play); playing()
        waitFor("голос ушел со страницы", 120_000) { now.offset >= first.endOffset }
        waitFor("страница за ним") { now.offset in page!!.run { startOffset until endOffset } }
        // экран закрыт, читают дальше; вернулись - сразу нужная страница и подсветка
        val here = page!!
        sc.moveToState(Lifecycle.State.CREATED)
        seek(doc.chapters[2].start + 200)
        sc.moveToState(Lifecycle.State.RESUMED)
        // далекая глава верстается в фоне, до нее видна прежняя страница
        waitFor("после возврата не то место: $page, ${now.offset}", 3000) { page != here && main { ReaderRules.onPage(pv.page!!, now) } }
        assertEquals(str(R.string.player_pause), said(R.id.play))
    }

    /** Шаг назад на паузе к предложению, которое началось на прошлой странице, показывает его начало, а не хвост. */
    @Test fun stepBackShowsSentenceStart() = reader {
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        var edge = page!!.endOffset
        while (true) { seek(edge); if (now.sentence!!.first < edge) break; edge = main { pv.book!!.pageAt(edge)!!.endOffset } }
        val r = now.sentence!!
        seek(r.last + 2); waitFor("страница с хвостом") { now.offset in page!!.run { startOffset until endOffset } }
        assertTrue("$r не на двух страницах: $page", r.last >= page!!.startOffset && r.first < page!!.startOffset)
        press(R.id.back)
        waitFor("шаг назад") { now.offset == r.first }
        fun start() = waitFor("начало предложения не на экране: $page, $r", 3000) { r.first in page!!.run { startOffset until endOffset } }
        start()
        // и сама пауза на хвосте возвращает к началу
        press(R.id.play); waitFor("голос на хвосте", 120_000) { now.playing && now.offset in page!!.run { startOffset until endOffset } && page!!.startOffset in r }
        press(R.id.play); waitFor("пауза") { !now.playing }
        start()
        // пролистнули к хвосту руками: страницу назад не тянет, "Играть" - про то же предложение
        val head = page!!; tap(0.95f); waitFor("листание") { page != head }
        Thread.sleep(500); assertNotEquals(head, page); assertEquals(str(R.string.player_play), said(R.id.play))
    }

    @Test fun sleptShownAfterTimer() {
        PlayerService.open(ctx, threeChapters, null, false)
        waitFor("открыта") { now.uri != null }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single(); val len = e.length
        val stop = len * 2 / 3; val mark = len / 3
        store.put(e.copy(position = stop, slept = mark..stop, stoppedByTimer = true, pausedAt = System.currentTimeMillis() - 120_000))
        reader(Uri.parse(e.uri)) { sc ->
            assertFalse(now.playing)
            assertTrue("открылась не на проспанном: $page", mark in page!!.run { startOffset until endOffset })
            assertTrue(shown(R.id.asleep)); assertFalse("закрывает текст", shown(R.id.pill)); assertFalse(shown(R.id.back)); assertTrue(shown(R.id.forward))
            fun bar() = main { pv.sleptRect } != null
            assertTrue("полоса", bar()); assertTrue(str(R.string.help_slept) in Help.parts(ctx, false)[0].rows.map { it.first })
            fun again(on: Boolean) { ReadingPrefs(ctx).sleptBar = on; sc.moveToState(Lifecycle.State.CREATED); sc.moveToState(Lifecycle.State.RESUMED) }   // как из настроек
            again(false); waitFor("без полосы") { !bar() }; again(true); waitFor("снова с ней") { bar() }
            press(R.id.asleep)
            onView(withText(startsWith(str(R.string.reader_asleep_touch, "").trim()))).inRoot(isDialog()).check(matches(isDisplayed()))
            tapOn(withText(startsWith(str(R.string.reader_asleep_stop, "").trim())), isDialog())
            playing()
            assertTrue("не с места остановки: ${now.offset}", now.offset in stop - 200..stop + 200)
            waitFor("кнопка убрана") { !shown(R.id.asleep) && shown(R.id.back) }
        }
    }

    /** Уснул не сразу: ворочался уже после касания. Мест три, по порядку от последнего движения, и каждое ведет к себе. */
    @Test fun asleepThreePlaces() {
        PlayerService.open(ctx, threeChapters, null, false)
        waitFor("открыта") { now.uri != null }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single(); val len = e.length; val at = System.currentTimeMillis()
        val touch = len / 5; val quiet = len / 2; val stop = len * 4 / 5
        fun put() = store.put(e.copy(position = stop, marks = listOf(AwakeMark(touch, at - 60_000), AwakeMark(quiet, at - 30_000, stir = true)), slept = quiet..stop, stoppedByTimer = true, pausedAt = at - 120_000))
        for ((i, place) in listOf(quiet, touch, stop).withIndex()) {
            put()
            reader(Uri.parse(e.uri)) {
                waitFor("кнопка") { shown(R.id.asleep) }
                press(R.id.asleep)
                val names = listOf(R.string.reader_asleep_quiet, R.string.reader_asleep_touch, R.string.reader_asleep_stop)
                lateinit var list: android.widget.ListView
                onView(isAssignableFrom(android.widget.ListView::class.java)).inRoot(isDialog()).check { v, _ -> list = v as android.widget.ListView }
                fun rows() = main { List(list.count) { list.getItemAtPosition(it).toString() } }
                waitFor("страницы в окне") { rows().all { Regex("%.*\\d").containsMatchIn(it.substringAfterLast("\n")) } }
                val said = rows()
                assertEquals("$said", 3, said.size)
                names.forEachIndexed { k, id -> assertTrue("$said", said[k].startsWith(str(id) + "\n")) }
                tapOn(withText(said[i]), isDialog())
                playing()
                assertTrue("место $i: ${now.offset}, ждали $place", now.offset in place - 500..place + 200)
            }
            ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        }
    }

    /** Завели таймер, потом еще трогали и уснули: метка на поле, строка в окне "Откуда читать?" и в недавних, и она ведет туда. */
    @Test fun timerStartShown() {
        PlayerService.open(ctx, threeChapters, null, false)
        waitFor("открыта") { now.uri != null }
        val paras = doc.chapters.flatMap { it.paras }.filter { it.text.length > 40 }; val set = paras[3].start; val touch = paras[8].start; val stop = paras[14].start
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single(); val at = System.currentTimeMillis() - 120_000
        store.put(e.copy(position = stop, marks = listOf(AwakeMark(touch, at - 5000)), slept = touch..stop, stoppedByTimer = true, pausedAt = at, timerAt = Place(set, at - 60_000, "Слова таймера")))
        reader(Uri.parse(e.uri)) {
            waitFor("кнопка") { shown(R.id.asleep) }
            fun rect() = main { pv.timerRect }
            assertEquals("метка не на своей странице", set in page!!.run { startOffset until endOffset }, rect() != null)
            press(R.id.contents); waitFor("недавние прочитаны") { main { a.toc?.entry } != null }
            tapOn(withText(R.string.reader_tab_places), isDialog())
            tapOn(withText(org.hamcrest.Matchers.containsString("Слова таймера")), isDialog())
            waitFor("на месте таймера") { now.offset == set }
            waitFor("метка") { rect() != null }; assertTrue("не на поле: ${rect()}", rect()!!.run { left >= 0 && height() > 0 })
        }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        store.put(e.copy(position = stop, marks = listOf(AwakeMark(touch, at - 5000)), slept = touch..stop, stoppedByTimer = true, pausedAt = at, timerAt = Place(set, at - 60_000, "Слова таймера")))
        reader(Uri.parse(e.uri)) {
            waitFor("кнопка") { shown(R.id.asleep) }; press(R.id.asleep)
            tapOn(withText(startsWith(str(R.string.reader_asleep_timer, "").trim())), isDialog())
            playing(); assertTrue("не с места таймера: ${now.offset}, $set", now.offset in set - 500..set + 200)
        }
    }

    /** Отметка и остановка в третьем предложении, отступ 2: с отметки читают первое, и окно говорит об этом. Отступа нет - место одно, окна нет. */
    @Test fun asleepWordsFromRealStart() {
        val uri = file("s.fb2", fb2("Туман", listOf(listOf("Первым делом он встал. Потом открыл окно. Наконец долго смотрел на реку и молчал. Дальше было тихо."))))
        PlayerService.open(ctx, uri, null, false); waitFor("открыта") { now.uri != null }
        val p = doc.chapters.flatMap { it.paras }.first { it.text.startsWith("Первым") }; val third = p.start + p.text.indexOf("Наконец")
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single(); val at = System.currentTimeMillis() - 120_000
        for (back in listOf(2, 0)) {
            PlayerPrefs(ctx).asleepBack = back
            store.put(e.copy(position = third + 20, marks = listOf(AwakeMark(third + 8, at - 5000)), slept = third + 8..third + 20, stoppedByTimer = true, pausedAt = at))
            val n = states.size
            reader(uri) {
                waitFor("кнопка") { shown(R.id.asleep) }
                press(R.id.asleep)
                if (back > 0) {
                    onView(withText(startsWith(str(R.string.reader_asleep_stop) + "\nНаконец"))).inRoot(isDialog()).check(matches(isDisplayed()))
                    tapOn(withText(startsWith(str(R.string.reader_asleep_touch) + "\nПервым")), isDialog())
                }
                playing()
                assertEquals(if (back > 0) p.start else third, states.drop(n).first { it.playing && it.wordEnd > it.offset }.offset)
            }
            ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        }
    }

    @Test fun accessibilityChecksReader() = reader {
        val p = PlayerPrefs(ctx)
        assertEquals(ctx.resources.getQuantityString(R.plurals.player_back, p.skipShort, p.skipShort), said(R.id.back))
        assertEquals(ctx.resources.getQuantityString(R.plurals.player_forward, p.skipShort, p.skipShort), said(R.id.forward))
        for (id in listOf(R.id.back, R.id.play, R.id.forward, R.id.tempo, R.id.timer, R.id.contents, R.id.menu, R.id.pageNumber)) {
            assertTrue("пустая подпись", said(id).isNotBlank())
            val s = 48 * ctx.resources.displayMetrics.density - 1
            assertTrue("цель меньше 48 dp: ${ctx.resources.getResourceEntryName(id)}", main { v<View>(id).run { width >= s && height >= s } })
        }
        // панель, плашки, шапка, страница
        assertEquals(listOf(R.id.over, R.id.header, R.id.page), main { listOf(R.id.panel, R.id.over, R.id.header).map { v<View>(it).accessibilityTraversalBefore } })
        // тот же долгий шаг и главы доступны без жестов
        assertTrue(action(R.id.forward, ctx.resources.getQuantityString(R.plurals.player_forward, p.skipLong, p.skipLong)))
        waitFor("на 10 вперед") { now.offset > 100 }
        assertTrue(action(R.id.forward, str(R.string.reader_next_chapter)))
        waitFor("глава 2") { now.offset == doc.chapters[1].start }
        assertFalse(now.playing)
        // клик Espresso прогоняет проверки доступности по всему окну
        onView(withId(R.id.pageNumber)).perform(click())
        inWindow(withId(R.id.where)).check(matches(withText(startsWith("Глава 2. "))))
        tapOn(withText(R.string.cancel), isDialog())
    }

    private fun inWindow(what: org.hamcrest.Matcher<View>) = onView(what).inRoot(isDialog())
    /** Вид окна; звать не с главного потока. */
    private fun <V : View> dv(id: Int): V { var v: View? = null; inWindow(withId(id)).check { x, e -> if (e != null) throw e; v = x }; @Suppress("UNCHECKED_CAST") return v as V }
    private fun field(id: Int) = dv<EditText>(id).let { main { it.text.toString() } }
    private fun error(id: Int) = dv<TextInputLayout>(id).let { main { it.error } }
    private val slider get() = dv<Slider>(R.id.slider)
    private fun slid() = slider.let { main { it.value } }
    private fun ok() = tapOn(withId(android.R.id.button1), isDialog())
    private fun type(id: Int, text: String) = inWindow(withId(id)).perform(replaceText(text), closeSoftKeyboard())

    /** Шапка: процент перед страницей, у последней 100; чтецу словами. */
    @Test fun headerSaysPercent() = reader {
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        fun check() {
            val (n, all) = main { pv.book!!.number(pv.page!!)!! }; val p = page!!.endOffset * 100 / doc.length
            assertEquals("${str(R.string.books_percent, p)} · $n / $all".replace('\u00a0', ' '), text(R.id.pageNumber).replace('\u00a0', ' '))
            assertEquals(ctx.resources.getQuantityString(R.plurals.reader_percents, p, p) + ", " + str(R.string.reader_page_of, n, all).replaceFirstChar { it.lowercase() }, said(R.id.pageNumber))
        }
        waitFor("точное") { '≈' !in text(R.id.pageNumber) }
        check(); tap(0.95f); check()
        while (page!!.endOffset < doc.length) { val was = page; tap(0.95f); waitFor("листнули") { page != was } }
        check(); assertTrue(text(R.id.pageNumber).startsWith("100"))
    }

    /** Шапка по выбору: время до конца идет от видимой страницы, чтецу все словами; пустая остается кнопкой с обычными словами. */
    @Test fun headerChosenParts() {
        val r = ReadingPrefs(ctx).apply { head = listOf(HeadPart.CHAPTER, HeadPart.BOOK) }
        reader {
            waitFor("время") { str(R.string.reader_left_chapter, "").trim() in said(R.id.pageNumber) }
            val was = said(R.id.pageNumber)
            assertTrue(was, str(R.string.reader_left_book, "").trim() in was); assertFalse(was, "%" in text(R.id.pageNumber)); assertFalse(was, str(R.string.reader_page).lowercase() in was.lowercase())
            while (page!!.endOffset < doc.length) { val p = page; tap(0.95f); waitFor("листнули") { page != p } }
            waitFor("осталось меньше: $was") { said(R.id.pageNumber) != was }
        }
        r.head = emptyList()
        reader {
            waitFor("слова") { main { v<View>(R.id.pageNumber).contentDescription != null } }
            assertEquals("", text(R.id.pageNumber)); assertTrue(said(R.id.pageNumber), str(R.string.reader_page).lowercase() in said(R.id.pageNumber).lowercase())
            press(R.id.pageNumber); assertEquals("та, до которой долистали", "${main { pv.book!!.number(pv.page!!)!!.first }}", field(R.id.goPage)); tapOn(withText(R.string.cancel), isDialog())
        }
    }

    /** Кнопка закладки в шапке - по выбору, ставит на видимой странице. */
    @Test fun headerMark() {
        val r = ReadingPrefs(ctx); reader { assertFalse(main { v<View>(R.id.mark).isShown }) }
        r.head = r.head + HeadPart.MARK
        reader {
            waitFor("номер") { text(R.id.pageNumber).isNotEmpty() }; assertTrue(main { v<View>(R.id.mark).isShown })
            tap(0.95f); waitFor("листнули") { page!!.startOffset > 0 }
            press(R.id.mark); waitFor("закладка") { PlayerService.store(ctx).get(now.uri!!)?.bookmarks.orEmpty().singleOrNull()?.offset?.let { it in page!!.startOffset until page!!.endOffset } == true }
        }
    }

    /** Окно "Перейти": ползунок и два поля показывают одно место; до "Перейти" ничего не прыгает; возврат есть. */
    @Test fun goToPercentAndPage() = reader {
        PlayerPrefs(ctx).backOver = 0   // книга молчит, а тест про кнопку
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        val was = now.offset; val all = main { pv.book!!.number(0)!!.second }
        press(R.id.pageNumber)
        assertEquals("открылось на видимой странице", "1", field(R.id.goPage))
        slider.let { main { it.value = 60f } }
        assertEquals("60", field(R.id.goPercent)); val n = main { pv.book!!.number(ReaderRules.offsetAt(60.0, doc.length))!!.first }
        assertEquals("$n", field(R.id.goPage))
        inWindow(withId(R.id.place)).check(matches(withText(containsString(str(R.string.reader_page_of, n, all)))))
        type(R.id.goPage, "$all")
        assertEquals("100", field(R.id.goPercent)); assertEquals(100f, slid())
        type(R.id.goPercent, "43,5")
        assertEquals(43f, slid()); assertEquals("набранное не переписано", "43,5", field(R.id.goPercent))
        for ((id, bad) in listOf(R.id.goPercent to "101", R.id.goPage to "0", R.id.goPage to "${all + 1}", R.id.goPage to "")) {
            type(id, bad)
            ok()
            assertNotNull("нет ошибки: $bad", error(if (id == R.id.goPage) R.id.goPageBox else R.id.goPercentBox))
        }
        assertEquals("прыгнули раньше кнопки", was, now.offset)
        type(R.id.goPercent, "43.5")
        assertNull("ошибка осталась", error(R.id.goPageBox))
        ok()
        waitFor("перешли") { now.offset >= ReaderRules.offsetAt(43.5, doc.length) }
        waitFor("шапка") { text(R.id.pageNumber).startsWith("43") || text(R.id.pageNumber).startsWith("44") || page!!.let { it.endOffset - it.startOffset } * 100 / doc.length > 1 }
        assertFalse(now.playing); assertEquals(was, now.back!!.offset)
        waitFor("возврат") { shown(R.id.pill) }
        press(R.id.pill); waitFor("вернулись") { now.offset == was }
        // каждая страница открывается той, которую просили
        for (i in listOf(3, 2, all)) {
            press(R.id.pageNumber); type(R.id.goPage, "$i"); ok()
            waitFor("страница $i, а ${text(R.id.pageNumber)}") { main { pv.book!!.number(pv.page!!)!!.first } == i }
        }
        // не тронули ничего - остаемся где были
        val at = now.offset; press(R.id.pageNumber); ok(); Thread.sleep(300); assertEquals(at, now.offset)
    }

    /** Страницы бумажного издания: поле только у книги с ними, открыто на нынешней, прыжок точно на начало страницы. */
    @Test fun goToPrintedPage() {
        reader { press(R.id.pageNumber); assertEquals("поле без страниц", View.GONE, dv<View>(R.id.goPrintedBox).visibility); tapOn(withText(R.string.cancel), isDialog()) }
        reader(file("p.epub", printed(30))) {
            val all = doc.printed; assertEquals(30, all.size)
            press(R.id.pageNumber); assertEquals("iv", field(R.id.goPrinted))
            type(R.id.goPrinted, "77"); ok()
            assertEquals(str(R.string.reader_no_printed, "iv", "29"), error(R.id.goPrintedBox)?.toString())
            type(R.id.goPrinted, "17"); assertNull("ошибка осталась", error(R.id.goPrintedBox)); ok()
            waitFor("страница 17") { now.offset == all[17].offset }
            press(R.id.pageNumber); assertEquals("17", field(R.id.goPrinted))
            type(R.id.goPrinted, "IV"); ok()
            waitFor("страница iv") { now.offset == all[0].offset }
        }
    }

    @Test fun goWhilePlayingKeepsReading() = reader {
        press(R.id.play); playing()
        press(R.id.pageNumber); type(R.id.goPercent, "70"); ok()
        waitFor("читает оттуда", 90_000) { now.playing && now.wordEnd > now.offset && now.offset >= ReaderRules.offsetAt(70.0, doc.length) }
    }

    /** Чтец: у ползунка подпись и проценты, жест двигает и его, и поля. */
    @Test fun goSliderByScreenReader() = reader {
        press(R.id.pageNumber)
        val info = slider.let { main { assertNull("бегунок отдельно", it.accessibilityNodeProvider); androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(it.createAccessibilityNodeInfo()) } }
        assertEquals(str(R.string.reader_place_slider), info.contentDescription); assertEquals(str(R.string.books_percent, slid().toInt()), info.stateDescription)
        val was = slid()
        slider.let { main { it.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null) } }
        assertTrue(slid() > was); assertEquals("${slid().toInt()}", field(R.id.goPercent))
        assertEquals(listOf(str(R.string.reader_percent), str(R.string.reader_page)), listOf(R.id.goPercent, R.id.goPage).map { dv<EditText>(it) }.map { main { it.createAccessibilityNodeInfo().hintText.toString() } })
        tapOn(withText(R.string.cancel), isDialog())
    }

    /** Прыжок по оглавлению на паузе: звука нет, фокус чтеца - на абзаце, куда перешли; окно открыто на текущей главе. */
    @Test fun contentsJumpWhilePaused() = reader {
        seek(doc.chapters[1].start + 300)
        press(R.id.contents)
        val here = main { a.findViewById<View>(R.id.root) }   // активити жива
        assertNotNull(here)
        onView(withId(R.id.where)).inRoot(isDialog()).check(matches(withText(startsWith("Глава 2. "))))
        onView(withText("Глава 2")).inRoot(isDialog()).check { view, _ -> assertEquals(str(R.string.reader_now_here), ViewCompat.getStateDescription(view)?.toString()) }
        // фон текущей главы из своей пары цветов: с текстом окна он на телефоне с высоким контрастом темный на темном
        for ((name, ink) in listOf("Глава 2" to com.google.android.material.R.attr.colorOnSecondaryContainer, "Глава 1" to com.google.android.material.R.attr.colorOnSurface))
            onView(withText(name)).inRoot(isDialog()).check { view, _ -> assertEquals(name, com.google.android.material.color.MaterialColors.getColor(view, ink), (view as TextView).currentTextColor) }
        tapOn(withId(R.id.prevChapter), isDialog())
        waitFor("глава 1") { now.offset == doc.chapters[0].start }
        onView(withId(R.id.where)).inRoot(isDialog()).check(matches(withText(startsWith("Глава 1. "))))
        main { pv.focusTarget = null }
        tapOn(withText("Глава 3"), isDialog())
        waitFor("глава 3") { now.offset == doc.chapters[2].start }
        waitFor("страница главы 3") { page?.startOffset == doc.chapters[2].start }
        waitFor("фокус чтеца") { main { pv.focusTarget } == doc.chapters[2].start }
        assertFalse("прыжок включил звук", now.playing)
        // к странице по номеру
        press(R.id.contents)
        tapOn(withId(R.id.toPage), isDialog())
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        type(R.id.goPage, "2")
        ok()
        waitFor("страница 2") { "\u00a02\u00a0/" in " ${text(R.id.pageNumber)}".replace(' ', '\u00a0') }
        waitFor("оглавление закрыто") { a.toc == null }
        assertFalse(now.playing)
    }

    @Test fun noteOpensAndKeepsPlace() {
        val ps = listOf("Короткий текст со сноской<a l:href=\"#n1\" type=\"note\">[1]</a> в начале.") + paras(6)
        reader(file("n.fb2", fb2("Сноски", listOf(ps), notes = "<body name=\"notes\"><section id=\"n1\"><p>Объяснение слова.</p></section></body>"))) {
            val at = now.offset
            val i = main { pv.nodeIds.indexOfFirst { it % 2 == 1 } }
            assertTrue("метки нет", i >= 0)
            main { pv.accessibilityNodeProvider!!.performAction(pv.nodeIds[i], android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK, null) }
            onView(withText("Объяснение слова.")).inRoot(isDialog()).check(matches(isDisplayed()))
            tapOn(withText(R.string.close), isDialog())
            assertEquals(at, now.offset); assertFalse(now.playing)
        }
    }

    /** Иллюстрация из шапки: просмотр на весь экран, масштаб кнопками; после него та же страница, что была. */
    @Test fun pictureOpensAndReturnsToSamePage() {
        val png = ByteArrayOutputStream().also { Bitmap.createBitmap(6000, 3000, Bitmap.Config.RGB_565).compress(Bitmap.CompressFormat.PNG, 90, it) }.toByteArray()
        val bin = "<binary id=\"p.png\" content-type=\"image/png\">${Base64.encodeToString(png, Base64.NO_WRAP)}</binary>"
        reader(file("p.fb2", fb2("Картинки", listOf(listOf("Начало.", "<image l:href=\"#p.png\" alt=\"Карта острова\"/>") + paras(14)), extra = bin))) {
            assertFalse(shown(R.id.picture))
            seek(doc.chapters[0].paras.last().start)
            waitFor("кнопка иллюстрации") { shown(R.id.picture) }
            assertEquals(str(R.string.reader_image_alt, "Карта острова"), said(R.id.picture))
            tap(0.05f)
            val was = page!!; assertTrue(shown(R.id.toVoice))
            press(R.id.picture)
            fun top() = main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull() }
            waitFor("просмотр") { (top() as? ImageActivity)?.picture?.zoom != null }
            val img = top() as ImageActivity
            assertTrue("в Intent лишнее: ${img.intent.extras?.keySet()}", main { img.intent.extras!!.run { keySet().all { @Suppress("DEPRECATION") get(it) is Int } } })
            val dm = ctx.resources.displayMetrics
            val b = ImageActivity.load(PlayerService.images!!, now.image!!, dm.widthPixels, dm.heightPixels)!!
            assertTrue("декодирована целиком: ${b.width}x${b.height}", b.width <= 3000 && b.width >= minOf(dm.widthPixels, dm.heightPixels * 2))
            main { img.findViewById<View>(R.id.zoomIn).performClick() }
            assertEquals(1.5f, main { img.picture.zoom!!.scale }, 0.01f)
            main { img.findViewById<View>(R.id.close).performClick() }
            waitFor("книга") { top() === a }
            assertEquals("просмотр увел страницу", was, page)
        }
    }

    /** Минут на кнопке таймера; на ней "19:42", а в тесноте минуты. */
    private fun left(): Int = text(R.id.timer).split(":").map { it.toIntOrNull() ?: return -1 }.let { it[0] + if (it.getOrElse(1) { 0 } > 0) 1 else 0 }

    /** Счет ведет экран: плеер молчит, а секунды идут; пауза его держит, полный срок возвращается сразу; чтецу - по минутам. */
    @Test fun timerCountsDownByItself() = reader {
        waitFor("номер") { text(R.id.pageNumber).isNotEmpty() }
        val on = now.copy(playing = true, timerLeftMs = 20 * 60_000L); val desc = str(R.string.reader_timer_desc_left, 20)
        waitFor("20:00") { main { a.onState(on) }; text(R.id.timer) == "20:00" }   // пока страницы не посчитаны, на кнопке одни минуты
        val width = main { v<View>(R.id.timer).width }
        val n = states.size; Thread.sleep(3300)
        assertEquals("плеер молчал", n, states.size)
        assertTrue(text(R.id.timer), text(R.id.timer) in listOf("19:57", "19:56")); assertEquals(desc, said(R.id.timer))
        main { a.onState(on.copy(playing = false, timerLeftMs = 19 * 60_000L + 42_000)) }
        Thread.sleep(1500); assertEquals("на паузе стоит", "19:42", text(R.id.timer))
        main { a.onState(on.copy()) }; assertEquals("20:00", text(R.id.timer))
        Thread.sleep(300); val w = main { v<View>(R.id.timer).width }; Thread.sleep(2100); assertEquals("ширина пляшет", w, main { v<View>(R.id.timer).width })
        main { a.onState(on.copy(timerLeftMs = 19 * 60_000L + 1500)) }; assertEquals(desc, said(R.id.timer))
        Thread.sleep(2600); assertEquals(str(R.string.reader_timer_desc_left, 19), said(R.id.timer))
        // тот же счет в окне таймера
        press(R.id.timer)
        inWindow(withId(R.id.timerTitle)).check(matches(withText(containsString("18:5"))))
        val was = dv<TextView>(R.id.timerTitle).let { main { it.text.toString() } }; Thread.sleep(1500)
        assertNotEquals(was, dv<TextView>(R.id.timerTitle).let { main { it.text.toString() } })
        inWindow(withId(R.id.timerResets)).check(matches(withText(str(R.string.reader_timer_resets, "${str(R.string.reader_resets_touch)}, ${str(R.string.reader_resets_volume)}"))))   // датчик в тестах выключен
        pressBack()
        // ничего не продлевает - и строки нет
        val p = PlayerPrefs(ctx); val mine = p.timerTouch to p.timerVolume
        try {
            p.timerTouch = 2; p.timerVolume = false
            press(R.id.timer)
            inWindow(withId(R.id.timerResets)).check(matches(withEffectiveVisibility(Visibility.GONE)))
            pressBack()
        } finally { p.timerTouch = mine.first; p.timerVolume = mine.second }
        main { a.onState(on.copy(playing = false, timerLeftMs = 0)) }; assertEquals("", text(R.id.timer))
    }

    /** "Секунды таймера" выключены: на кнопке и в окне минуты, и раньше чем через минуту ничего не меняется. */
    @Test fun timerWithoutSeconds() = reader {
        PlayerPrefs(ctx).timerSeconds = false
        waitFor("номер") { text(R.id.pageNumber).isNotEmpty() }
        val on = now.copy(playing = true, timerLeftMs = 20 * 60_000L); val full = str(R.string.reader_timer_min, "20")
        waitFor("20 мин") { main { a.onState(on) }; text(R.id.timer) == full }
        press(R.id.timer); val title = dv<TextView>(R.id.timerTitle); val words = main { title.text.toString() }; assertEquals(str(R.string.reader_timer_left, full), words)
        var changes = 0
        main { for (v in listOf(v<TextView>(R.id.timer), title)) v.doAfterTextChanged { changes++ } }
        Thread.sleep(3300); assertEquals("на экране движение", 0, changes); assertEquals(full, text(R.id.timer)); assertEquals(words, main { title.text.toString() })
        pressBack()
        main { a.onState(on.copy(timerLeftMs = 61_500)) }; assertEquals(str(R.string.reader_timer_min, "2"), text(R.id.timer))
        waitFor("последняя минута", 5000) { text(R.id.timer) == str(R.string.reader_timer_min, "<1") }; assertEquals(str(R.string.reader_timer_desc_left, 1), said(R.id.timer))
    }

    /** Касание страницы возвращает полный срок, и это видно. */
    @Test fun touchReturnsFullTime() {
        var shift = 0L
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        reader {
            press(R.id.play); playing()
            press(R.id.timer); tapOn(withContentDescription(ReaderSheets.term(ctx, 20)), isDialog())
            waitFor("заведен") { left() == 20 }
            shift += 5 * 60_000L
            waitFor("прошло 5") { left() == 15 }
            tap(0.95f)
            waitFor("снова 20", 2000) { left() == 20 }
        }
    }

    @Test fun timerSheetSetsAndExtends() = reader {
        press(R.id.timer)
        onView(withId(R.id.timerOff)).inRoot(isDialog()).check(matches(withEffectiveVisibility(Visibility.GONE)))
        tapOn(withContentDescription(ReaderSheets.term(ctx, 45)), isDialog())
        waitFor("таймер заведен") { now.timerLeftMs > 0 }
        waitFor("остаток в шапке") { left() == 45 }
        assertTrue(action(R.id.timer, str(R.string.player_timer_more, 10)))
        waitFor("+10") { left() == 55 }
        press(R.id.timer)
        onView(withContentDescription(ReaderSheets.term(ctx, 45))).inRoot(isDialog()).check(matches(isChecked()))
        tapOn(withId(R.id.everyStart), isDialog())
        tapOn(withId(R.id.timerOff), isDialog())
        waitFor("выключен") { now.timerLeftMs == 0L && text(R.id.timer).isEmpty() }
        assertTrue(PlayerPrefs(ctx).timerEveryStart)
    }

    /** Осталось 5 минут из 45: касание шапки и листа не заводит таймер заново, "+10" дает 15. */
    @Test fun moreAddsToWhatIsLeft() {
        var shift = 0L
        PlayerService.testNow = { SystemClock.elapsedRealtime() + shift }
        reader {
            tap(0.5f); playing()
            press(R.id.timer); tapOn(withContentDescription(ReaderSheets.term(ctx, 45)), isDialog())
            waitFor("таймер заведен") { left() == 45 }
            shift += 40 * 60_000L
            waitFor("осталось 5") { left() == 5 }
            onView(withId(R.id.timer)).perform(click())
            shift += 2_000   // вне окна, в котором сервис прощает касание перед "+10"
            tapOn(withId(R.id.timerMore), isDialog())
            waitFor("5 + 10") { left() == 15 }
        }
    }

    /** Сбой не остановил чтение: строка сказала и ушла с текста, причина осталась в "Где я"; на паузе она снова видна. */
    @Test fun troubleWhilePlayingLeavesText() = reader {
        val odd = now.copy(playing = true, wordEnd = now.offset + 1, trouble = Trouble.VOICE)
        main { a.onState(odd) }
        assertTrue(shown(R.id.trouble)); assertEquals(str(R.string.reader_trouble_other_voice), text(R.id.troubleText))
        waitFor("строка ушла", 40_000) { !shown(R.id.trouble) }
        main { a.onState(odd.copy(offset = odd.offset + 1, wordEnd = odd.wordEnd + 1)) }
        assertFalse("показалась снова", shown(R.id.trouble))
        press(R.id.pageNumber)
        inWindow(withId(R.id.where)).check(matches(withText(containsString(str(R.string.reader_trouble_other_voice)))))
        main { a.onState(odd.copy(playing = false)) }
        assertEquals(str(R.string.reader_trouble_voice), text(R.id.troubleText)); assertTrue(shown(R.id.trouble))
    }

    @Test fun tempoStepsApplyAfterPause() = reader {
        press(R.id.tempo)
        repeat(3) { onView(withId(R.id.faster)).inRoot(isDialog()).check { view, _ -> view.performClick() } }
        onView(withId(R.id.tempoValue)).inRoot(isDialog()).check(matches(withText("×" + ReaderRules.tempo(1.15f, main { a.resources.configuration.locales[0] }))))
        waitFor("темп") { now.tempo == 1.15f }
        waitFor("шапка") { text(R.id.tempo) == "×" + ReaderRules.tempo(1.15f, main { a.resources.configuration.locales[0] }) }
        pressBack()
    }

    /** Готовые темпы под ползунком: нажатие меняет темп, лист открыт; отмечен равный нынешнему, на промежуточном - ни один. */
    @Test fun tempoPresets() = reader {
        press(R.id.tempo)
        val all = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f); val loc = main { a.resources.configuration.locales[0] }
        fun button(v: Float) = withContentDescription(str(R.string.reader_tempo_desc, ReaderRules.tempo(v, loc)))
        fun marked() = all.filter { v -> var on = false; inWindow(button(v)).check { b, _ -> on = (b as com.google.android.material.button.MaterialButton).isChecked }; on }
        assertEquals(listOf(1f), marked())
        tapOn(button(1.5f), isDialog())
        waitFor("темп") { now.tempo == 1.5f }
        assertEquals(listOf(1.5f), marked()); inWindow(withId(R.id.tempoValue)).check(matches(withText("×" + ReaderRules.tempo(1.5f, loc))))
        tapOn(button(1.5f), isDialog()); assertEquals("второе нажатие отметку не снимает", listOf(1.5f), marked())
        val s = dv<Slider>(R.id.tempoSlider)
        main { s.value = 1.55f }; assertEquals(emptyList<Float>(), marked())
        waitFor("промежуточный") { now.tempo == 1.55f }
        onView(withId(R.id.slower)).inRoot(isDialog()).check { v, _ -> v.performClick() }; assertEquals(listOf(1.5f), marked())
        waitFor("назад") { now.tempo == 1.5f }
        main { s.value = 5.95f }
        repeat(2) { onView(withId(R.id.faster)).inRoot(isDialog()).check { v, _ -> v.performClick() } }
        waitFor("самый быстрый") { now.tempo == 6f }
        pressBack()
    }

    /** Сначала только прочитанное, ближнее первым; дальше по книге - кнопкой. Выбор показывает место и не трогает голоса; "Назад" ведет к нему, еще раз - из книги. */
    @Test fun searchLooksBackFirst() {
        val ch = listOf(listOf("Раньше был красный флаг.") + paras(4), listOf("Вторая глава начинается.") + paras(4, seed = 2), listOf("Потом красный флаг сняли.") + paras(3))
        reader(file("s.fb2", fb2("Поиск", ch))) {
            seek(doc.chapters[1].start)
            press(R.id.menu)
            tapOn(withText(R.string.reader_search), isPlatformPopup())
            onView(withId(R.id.query)).inRoot(isDialog()).perform(replaceText("КРАСНЫЙ ФЛАГ"), closeSoftKeyboard())
            waitFor("найдено назад") { runCatching { onView(withId(R.id.found)).inRoot(isDialog()).check(matches(withText(str(R.string.reader_found, 1)))) }.isSuccess }
            onView(withText("Потом красный флаг сняли.")).inRoot(isDialog()).check(doesNotExist())
            tapOn(withText(R.string.reader_search_ahead), isDialog())
            waitFor("найдено дальше") { runCatching { onView(withText("Потом красный флаг сняли.")).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess }
            tapOn(withText("Раньше был красный флаг."), isDialog())
            waitFor("показано") { page!!.startOffset == 0 }; assertEquals("место чтения прежнее", doc.chapters[1].start, now.offset); assertFalse(now.playing)
            goBack(); waitFor("снова у голоса") { now.offset in page!!.run { startOffset until endOffset } }; assertFalse(main { a.isFinishing })
            goBack(); waitFor("откуда прыгнули во вторую главу") { now.offset == 0 && now.back == null }; assertFalse(main { a.isFinishing })
            goBack(); waitFor("вышли") { main { a.isFinishing } }
        }
    }

    /** Счет вместе с прежними порциями, а назад и вперед - порознь. */
    @Test fun searchCountsAllShown() = reader(file("s3.fb2", fb2("Поиск", listOf(List(23) { "Красный флаг номер $it." }, listOf("Тихая глава.", "Красный флаг сняли.", "Красный флаг забыли."))))) {
        seek(doc.chapters[1].start)
        fun found(text: String) = waitFor(text) { runCatching { onView(withId(R.id.found)).inRoot(isDialog()).check(matches(withText(text))) }.isSuccess }
        press(R.id.menu); tapOn(withText(R.string.reader_search), isPlatformPopup())
        onView(withId(R.id.query)).inRoot(isDialog()).perform(replaceText("красный флаг"), closeSoftKeyboard())
        found(str(R.string.reader_found_near, 20))
        onView(withId(R.id.hits)).inRoot(isDialog()).check { v, _ -> (v as androidx.recyclerview.widget.RecyclerView).scrollToPosition(20) }
        tapOn(withText(R.string.reader_search_more), isDialog()); found(str(R.string.reader_found, 23))
        onView(withId(R.id.hits)).inRoot(isDialog()).check { v, _ -> (v as androidx.recyclerview.widget.RecyclerView).scrollToPosition(24) }
        tapOn(withText(R.string.reader_search_ahead), isDialog()); found(str(R.string.reader_found_ahead, 2))
        pressBack()
    }

    /** Порядок до места чтения - по ходу книги, а по выбору ближние первыми; между прочитанным и дальнейшим черта. Запросы запоминаются, их можно повторить и убрать. */
    @Test fun searchOrderAndPast() = reader(file("s5.fb2", fb2("Поиск", listOf(List(3) { "Красный флаг номер $it." }, listOf("Тихая глава.", "Красный флаг сняли."))))) {
        val mine = SearchPast(ctx).all; SearchPast(ctx).clear()
        try {
            seek(doc.chapters[1].start)
            lateinit var d: androidx.appcompat.app.AlertDialog
            fun open() { d = main { SearchDialog(a, doc, now.offset, place = { "" }) {}.dialog }; onView(withId(R.id.query)).inRoot(isDialog()).perform(closeSoftKeyboard()) }
            fun first(v: View): String? = if (v is android.view.ViewGroup) (0 until v.childCount).firstNotNullOfOrNull { first(v.getChildAt(it)) } else (v as? TextView)?.text?.toString()
            fun rows(): List<String?> = main { val l = d.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hits)!!; (0 until l.childCount).map { first(l.getChildAt(it)) } }
            fun hits(vararg n: Int) = n.map { "Красный флаг номер $it." } + str(R.string.reader_search_here)
            open(); assertEquals("истории нет", emptyList<String>(), rows()); main { d.findViewById<TextView>(R.id.query)!!.text = "красный флаг" }
            waitFor("от начала") { rows() == hits(0, 1, 2) + str(R.string.reader_search_ahead) }
            tapOn(withId(R.id.searchOrder), isDialog()); tapOn(withText(R.string.search_order_near), isPlatformPopup())
            waitFor("ближние первыми") { rows() == hits(2, 1, 0) + str(R.string.reader_search_ahead) }; assertTrue(ReadingPrefs(ctx).searchNear)
            tapOn(withText(R.string.reader_search_ahead), isDialog()); waitFor("дальше - под чертой") { rows() == hits(2, 1, 0) + "Красный флаг сняли." }
            main { d.findViewById<TextView>(R.id.query)!!.text = "тихая" }; main { d.dismiss() }
            open(); waitFor("недавние") { rows() == listOf("тихая", "красный флаг", str(R.string.reader_search_clear)) }
            tapOn(withText("красный флаг"), isDialog()); waitFor("снова найдено") { rows() == hits(2, 1, 0) + str(R.string.reader_search_ahead) }; main { d.dismiss() }
            open(); waitFor("он теперь первый") { rows().firstOrNull() == "красный флаг" }
            tapOn(withContentDescription(str(R.string.reader_search_forget, "тихая")), isDialog()); waitFor("убран") { rows() == listOf("красный флаг", str(R.string.reader_search_clear)) }
            tapOn(withText(R.string.reader_search_clear), isDialog()); waitFor("пусто") { rows().isEmpty() }; main { d.dismiss() }
            assertTrue(SearchPast(ctx).all.isEmpty())
        } finally { SearchPast(ctx).clear(); for (q in mine.asReversed()) SearchPast(ctx).add(q) }
    }

    /** "Где было раньше", а потом дальше по книге: слова, на которое нажали, среди найденного нет. */
    @Test fun searchAheadSkipsPressedWord() = reader(file("s4.fb2", fb2("Поиск", listOf(listOf("Красный флаг подняли.", "Белый флаг сняли.", "Синий флаг забыли."))))) {
        val at = doc.chapters[0].paras.first { "флаг" in it.text }.let { it.start + it.text.indexOf("флаг") }
        val d = main { SearchDialog(a, doc, at, "флаг", { "" }) {}.dialog }
        tapOn(withText(R.string.reader_search_ahead), isDialog())
        waitFor("найдено дальше") { main { d.findViewById<TextView>(R.id.found)!!.text.toString() } == str(R.string.reader_found_ahead, 2) }
        onView(withText("Красный флаг подняли.")).inRoot(isDialog()).check(doesNotExist())
        main { d.dismiss() }
    }

    /** Слова сменили: прежнего найденного нет сразу, а не когда придет ответ. */
    @Test fun searchForgetsOldAnswerAtOnce() = reader(file("s2.fb2", fb2("Поиск", listOf(listOf("Раньше был красный флаг.") + paras(4), paras(4, seed = 2))))) {
        seek(doc.chapters[1].start)
        press(R.id.menu); tapOn(withText(R.string.reader_search), isPlatformPopup())
        onView(withId(R.id.query)).inRoot(isDialog()).perform(replaceText("красный"), closeSoftKeyboard())
        waitFor("найдено") { runCatching { onView(withText("Раньше был красный флаг.")).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess }
        tapOn(withText(R.string.reader_search_ahead), isDialog())
        waitFor("дальше нет") { runCatching { onView(withId(R.id.found)).inRoot(isDialog()).check(matches(withText(R.string.reader_found_ahead_none))) }.isSuccess }
        onView(withId(R.id.query)).inRoot(isDialog()).check { v, _ ->
            (v as TextView).text = "нет такого"
            assertEquals(0, v.rootView.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.hits).adapter!!.itemCount)
        }
        waitFor("не найдено") { runCatching { onView(withId(R.id.found)).inRoot(isDialog()).check(matches(withText(R.string.reader_found_none))) }.isSuccess }
        pressBack()
    }

    /** Текущая фраза: окно держит то, на чем открыто, и ничего не перематывает. */
    @Test fun phraseWindow() = reader {
        seek(doc.chapters[0].paras[2].start)
        val at = now.offset; val phrase = ReaderRules.text(doc, now.sentence!!)
        press(R.id.menu)
        tapOn(withText(R.string.reader_phrase), isPlatformPopup())
        onView(withText(phrase)).inRoot(isDialog()).check { view, _ -> assertTrue((view as TextView).isTextSelectable) }
        tapOn(withText(R.string.close), isDialog())
        assertEquals(at, now.offset); assertFalse(now.playing)
        press(R.id.menu)
        tapOn(withText(R.string.reader_phrase), isPlatformPopup())
        tapOn(withText(R.string.reader_retry), isDialog())
        playing()
        assertTrue("повтор не с этой фразы: ${now.offset}", now.offset in at until at + phrase.length)
    }

    /** Пока чтецом шли по меню, зазвучала следующая фраза: в окне она, и повтор читает ее, а не ту, что звучит потом. */
    @Test fun phraseIsTakenWhenChosen() = reader {
        val (a1, b, c) = doc.chapters[0].paras.drop(2).map { it.start }
        seek(a1); press(R.id.menu)
        seek(b); val phrase = ReaderRules.text(doc, now.sentence!!)
        tapOn(withText(R.string.reader_phrase), isPlatformPopup())
        onView(withText(phrase)).inRoot(isDialog()).check(matches(isDisplayed()))
        seek(c)
        tapOn(withText(R.string.reader_retry), isDialog())
        playing()
        assertTrue("повтор: ${now.offset}, фразы $a1 $b $c", now.offset in b until c)
    }

    /** Отложенный фокус на текущую главу не достается строке другого списка. */
    @Test fun contentsFocusStaysInItsList() = reader {
        val tabs = main { v<View>(R.id.contents).performClick(); a.toc!!.run { assertNotNull(focusing); dialog.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabs)!! } }
        main { tabs.selectTab(tabs.getTabAt(1)); assertNull(a.toc!!.focusing) }
    }

    /** Верх окна и вкладки на одном месте: и с длинным списком глав, и с пустыми закладками. */
    @Test fun contentsKeepPlace() {
        val many = file("many.fb2", fb2("Старый мост", List(30) { paras(1, seed = it) }))
        for (land in listOf(false, true)) {
            ReadingPrefs(ctx).orientation = if (land) ScreenOrientation.LANDSCAPE else ScreenOrientation.PORTRAIT
            reader(many) {
                waitFor("поворот") { runCatching { main { a.resources.configuration.run { screenWidthDp > screenHeightDp } } }.getOrNull() == land && page != null }
                press(R.id.contents); waitFor("закладки") { main { a.toc!!.entry } != null }; Thread.sleep(800)
                val d = a.toc!!.dialog; val tabs = d.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabs)!!
                fun at() = main { listOf(d.window!!.decorView, tabs).map { v -> IntArray(2).also(v::getLocationOnScreen)[1] } }
                val was = at(); val list = main { d.findViewById<View>(R.id.lines)!!.height }
                for (i in listOf(1, 2, 0)) {
                    main { tabs.selectTab(tabs.getTabAt(i)) }; Thread.sleep(400)
                    assertEquals("$land вкладка $i", was, at())
                    assertTrue("закрыть", main { d.getButton(-2).run { android.graphics.Rect().let { getGlobalVisibleRect(it) && it.height() == height } } })
                }
                assertEquals("список глав", list, main { d.findViewById<View>(R.id.lines)!!.height })
                main { a.closeWindows() }
            }
        }
    }

    /** Оглавление закрыли и открыли снова: о закрытии прежнего узнают позже, новое остается на связи. */
    @Test fun closedContentsLeavesNewOne() = reader {
        val (old, new) = main { v<View>(R.id.contents).performClick(); val t = a.toc!!; a.closeWindows(); v<View>(R.id.contents).performClick(); t to a.toc!! }
        ins.waitForIdleSync()
        assertNotSame(old, new); assertSame(new, main { a.toc })
        waitFor("закладки") { main { new.entry } != null }
        assertNull("ответ прежнему окну", main { old.entry })
    }

    /** Окно открыли из меню: фокус чтеца вернулся на осмотренный абзац, а после ручного листания его никто не дергает. */
    @Test fun focusReturnsAfterMenuWindow() = reader {
        // без включенного чтеца фокус не ставится, но просьба о нем видна по focusTarget
        val id = main { pv.nodeIds[2] }
        main { pv.accessibilityNodeProvider!!.performAction(id, android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
        press(R.id.menu); tapOn(withText(R.string.reader_phrase), isPlatformPopup()); tapOn(withText(R.string.close), isDialog())
        waitFor("фокус на абзаце", 3000) { main { pv.focusTarget } == id / 2 }
        main { pv.focusTarget = null }
        press(R.id.menu); tapOn(withText(R.string.reader_phrase), isPlatformPopup())
        main { a.closeWindows(); pv.onZone!!(Zone.NEXT); pv.onZone!!(Zone.PREV) }
        Thread.sleep(700)
        assertNull("фокус отняли", main { pv.focusTarget })
    }

    /** Прыжок запоминает, откуда: кнопка с номером страницы, возврат без звука; потом то же место в "Недавних". */
    @Test fun backReturnsAndPlacesKeepIt() {
        PlayerService.open(ctx, threeChapters, null, false)
        waitFor("открыта") { now.uri != null }
        val from = doc.chapters[1].paras[3].start
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single()
        store.put(e.copy(position = from))
        reader(Uri.parse(e.uri)) { returns(from) }
    }

    /** Бока панели делают выбранное, левая - назад, чтецу остаются и другие шаги; таймер внизу, а без панели - в шапке. */
    @Test fun sidesAndTimerAsChosen() {
        val p = PlayerPrefs(ctx).apply { sideShort = HeadsetAct.PARA_FORWARD; sideLong = HeadsetAct.NEXT_CHAPTER; panelTimer = true }
        ReadingPrefs(ctx).panelTold = true
        val told = Help.parts(ctx, false).single { it.title == str(R.string.help_buttons) }.rows.toMap()[str(R.string.help_steps)]   // у чтеца своя строка с тем же именем
        assertEquals(str(R.string.help_steps_text, str(R.string.ps_side_para).lowercase(), str(R.string.ps_shade_chapter).lowercase()), told)
        reader {
            val paras = doc.chapters[0].paras.map { it.start }
            assertEquals(str(R.string.ps_act_para_forward), said(R.id.forward)); assertEquals(str(R.string.ps_act_para_back), said(R.id.back))
            press(R.id.forward); waitFor("второй абзац") { now.offset == paras[1] }; press(R.id.forward); waitFor("третий") { now.offset == paras[2] }
            press(R.id.back); waitFor("снова второй") { now.offset == paras[1] }
            main { v<View>(R.id.forward).performLongClick() }; waitFor("глава 2") { now.offset == doc.chapters[1].start }
            assertTrue(action(R.id.back, ctx.resources.getQuantityString(R.plurals.player_back, p.skipShort, p.skipShort))); waitFor("предложение назад") { now.offset < doc.chapters[1].start }
            fun low() = main { v<View>(R.id.timer).parent === v<View>(R.id.panel) }
            waitFor("таймер внизу") { low() && shown(R.id.timer) }
            assertTrue("под кнопкой", main { v<View>(R.id.timer).run { height >= 48 * resources.displayMetrics.density - 1 && top >= (v<View>(R.id.play).parent.parent as View).bottom } })
            swipeDown(); assertFalse(shown(R.id.panel)); assertFalse(low()); assertTrue("таймер пропал", shown(R.id.timer))
            swipeUp(); assertTrue(low())
        }
    }

    /** Экран держится столько минут после касания, сколько выбрано; без выбора - сколько держит телефон. */
    @Test fun screenHeldAfterTouch() {
        fun held() = main { a.pv.keepScreenOn }
        val r = ReadingPrefs(ctx)
        reader { swipeUp(); assertFalse("как у телефона", held()) }
        r.screenMinutes = 5
        reader {
            assertTrue("открыли", held()); main { a.litMs = 1500 }
            swipeUp(); assertTrue("коснулись", held()); Thread.sleep(800); swipeUp(); Thread.sleep(1000); assertTrue("срок заново", held())
            waitFor("вышел") { !held() }
        }
    }

    /** Шапка внизу: над кнопками чтения или под ними, вся на экране, меню открывается, без кнопок она остается, а вверху - как было. */
    @Test fun headerLow() {
        val r = ReadingPrefs(ctx); r.panelTold = true; val finger = 48 * ctx.resources.displayMetrics.density - 1
        fun box(id: Int) = main { IntArray(2).also(v<View>(id)::getLocationOnScreen)[1].let { it to it + v<View>(id).height } }
        try {
            r.headerPlace = HeaderPlace.ABOVE
            reader { sc ->
                fun low(place: HeaderPlace) {
                    waitFor("$place") { val h = box(R.id.header); val p = box(R.id.panel); val t = box(R.id.page); when (place) { HeaderPlace.TOP -> h.second <= t.first && t.second <= p.first; HeaderPlace.ABOVE -> t.second <= h.first && h.second <= p.first; HeaderPlace.BELOW -> t.second <= p.first && p.second <= h.first } }
                    val floor = main { v<View>(R.id.root).run { IntArray(2).also(::getLocationOnScreen)[1] + height - paddingBottom } }
                    assertTrue("$place: за краем", box(R.id.header).second <= floor && box(R.id.panel).second <= floor)
                    assertTrue(main { v<View>(R.id.menu).height >= finger })
                }
                low(HeaderPlace.ABOVE)
                fun focused() = main { a.window.decorView.hasWindowFocus() }
                press(R.id.menu); waitFor("меню открыто") { !focused() }; Thread.sleep(500)
                onView(withText(R.string.reader_search)).inRoot(androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()).check(matches(isDisplayed()))
                InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                waitFor("меню закрыто") { focused() }
                swipeDown(); waitFor("кнопок нет, шапка внизу") { !shown(R.id.panel) && shown(R.id.header) && box(R.id.header).first >= box(R.id.page).second }; swipeUp()
                for (p in listOf(HeaderPlace.BELOW, HeaderPlace.TOP, HeaderPlace.ABOVE, HeaderPlace.TOP)) { r.headerPlace = p; sc.moveToState(androidx.lifecycle.Lifecycle.State.STARTED); sc.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED); swipeDown(); swipeUp(); low(p); assertTrue("$p: меню открылось само", focused()) }
            }
        } finally { r.headerPlace = HeaderPlace.TOP }
    }

    /** Колонтитул: с шапкой его нет, без нее - у края страницы; "всегда" - и с ней. Крупный шрифт системы его не меняет. */
    @Test fun footLine() {
        val r = ReadingPrefs(ctx); r.panelTold = true; r.headerTold = true; r.hideHeader = true
        fun foot() = main { val g = a.findViewById<android.view.ViewGroup>(R.id.root); (0 until g.childCount).map(g::getChildAt).filterIsInstance<FootView>().singleOrNull() }
        fun edges(v: View) = main { IntArray(2).also(v::getLocationOnScreen)[1].let { it to it + v.height } }
        var high = 0
        reader {
            assertFalse(main { foot()!!.isShown }); swipeDown(); waitFor("вместо шапки") { !shown(R.id.header) && main { foot()!!.isShown } && foot()!!.height > 0 }
            waitFor("под страницей") { edges(a.pv).second <= edges(foot()!!).first }; high = foot()!!.height; assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, foot()!!.importantForAccessibility)
            swipeUp(); waitFor("шапка вернулась") { shown(R.id.header) && !main { foot()!!.isShown } }
        }
        r.footAlways = true; r.footPlace = FootPlace.TOP; r.footSize = 24
        reader { waitFor("между шапкой и страницей") { main { foot()!!.isShown } && edges(v(R.id.header)).second <= edges(foot()!!).first && edges(foot()!!).second <= edges(a.pv).first }; assertTrue(foot()!!.height > high) }
        // отступ - только у самого края: под шапкой его нет, без нее есть
        r.footTop = 40; val gap = (40 * ctx.resources.displayMetrics.density).toInt()
        reader { waitFor("под шапкой") { shown(R.id.header) && foot()!!.height > high }; val was = foot()!!.height; swipeDown(); waitFor("у края") { !shown(R.id.header) && foot()!!.height - was in gap - 2..gap + 2 }; swipeUp(); waitFor("снова под шапкой") { foot()!!.height == was } }
        r.footPlace = FootPlace.BOTTOM; r.footTop = 0; r.footBottom = 40
        reader { waitFor("над кнопками") { shown(R.id.panel) && foot()!!.height > high }; val was = foot()!!.height; swipeDown(); waitFor("у нижнего края") { !shown(R.id.panel) && foot()!!.height - was in gap - 2..gap + 2 } }
        r.footPlace = FootPlace.OFF
        reader { assertNull(foot()) }
    }

    /** Подсказка по долгому нажатию есть у каждой кнопки значком, у которой нет своего долгого. Картинку показывает выключатель, и все, кроме номера и
     * меню, из шапки можно убрать. */
    @Test fun tipsAndSwitches() {
        val r = ReadingPrefs(ctx); r.headButtons = BookAct.entries.toList()
        reader {
            waitFor("номер") { text(R.id.pageNumber).isNotEmpty() }
            val own = listOf(R.id.timer, R.id.back, R.id.forward)
            fun icons(g: android.view.ViewGroup): List<View> = (0 until g.childCount).map(g::getChildAt).flatMap { if (it is android.view.ViewGroup) icons(it) else listOf(it) }
            fun check() = main { for (b in icons(v(R.id.header)) + icons(v(R.id.panel))) if (b.isShown && (b is com.google.android.material.button.MaterialButton && b.icon != null || b.id == R.id.tempo))
                assertEquals(ctx.resources.getResourceEntryName(b.id), if (b.id in own) null else if (b.id == R.id.tempo) str(R.string.act_voice) else b.contentDescription.toString(), b.tooltipText?.toString()) }
            if (android.os.Build.VERSION.SDK_INT >= 26) check()
            main { v<View>(R.id.play).performClick() }; waitFor("читает") { now.playing }; ins.waitForIdleSync(); if (android.os.Build.VERSION.SDK_INT >= 26) check()
            assertEquals((BookAct.entries.map { it.id } + R.id.picture + R.id.pageNumber + R.id.menu).toSet(), main { (0 until v<android.view.ViewGroup>(R.id.header).childCount).map { v<android.view.ViewGroup>(R.id.header).getChildAt(it).id }.toSet() })
            val pic = now.copy(image = ru.kost.ruvoice.book.ImageRef("p.png", "Карта"))
            main { val b = v<View>(R.id.picture)   // читает: свое состояние придет сразу после
                a.onState(pic); assertTrue(b.isShown); if (android.os.Build.VERSION.SDK_INT >= 26) assertEquals(b.contentDescription, b.tooltipText)
                a.onState(pic.copy(image = null)); r.headImage = false; a.onState(pic); assertFalse(b.isShown) }
        }
    }

    /** Автолистание: страница уходит сама, касание середины останавливает, голос тоже; свиток едет, экран не гаснет. */
    @Test fun autoTurns() {
        val r = ReadingPrefs(ctx); r.autoSpeed = 800
        fun at() = main { pv.page!!.startOffset }
        reader { sc ->
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            val from = at(); main { a.act(BookAct.AUTO) }; assertTrue(main { pv.keepScreenOn })
            waitFor("листнула", 30_000) { at() > from }; assertFalse(now.playing)
            recreate(sc); val turned = at(); waitFor("и после поворота", 30_000) { at() > turned }
            tap(0.5f); waitFor("остановлено") { !main { pv.keepScreenOn } }; assertFalse("касание не читает", now.playing)
            val stays = at(); Thread.sleep(4000); assertEquals(stays, at())
            main { a.act(BookAct.AUTO) }; press(R.id.play); playing(); waitFor("голос важнее") { !main { a.autoOn } }
            press(R.id.play)
        }
        r.scroll = true
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            val from = at(); main { a.act(BookAct.AUTO) }; waitFor("едет", 20_000) { at() > from }
            tap(0.5f); waitFor("встал") { !main { a.autoOn } }; val stays = at(); Thread.sleep(1500); assertEquals(stays, at())
        }
    }

    /** Свиток едет и на обычной скорости, и без плавной прокрутки: стоял почти минуту, пока не прочтут экран. Обрезанные строки на ходу не прячутся. */
    @Test fun autoCreepsWithoutSmooth() {
        val r = ReadingPrefs(ctx); r.scroll = true; r.autoSpeed = 200; r.scrollSmooth = false; r.scrollWhole = true
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            val from = main { pv.page!!.startOffset }; main { a.act(BookAct.AUTO) }
            waitFor("едет", 10_000) { main { pv.page!!.startOffset } > from }; assertNull(main { pv.whole() })
            tap(0.5f); waitFor("встал") { !main { a.autoOn } }; assertNotNull(main { pv.whole() })
        }
    }

    /** Автолистание предлагает свою кнопку в шапку; она включает и выключает, а предложения больше нет. */
    @Test fun autoOffersButton() {
        val r = ReadingPrefs(ctx); assertFalse(BookAct.AUTO in r.headButtons)
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            val b = main { a.findViewById<View>(R.id.auto) }; assertFalse(main { b.isShown })
            main { a.act(BookAct.AUTO) }; tapOn(withText(R.string.auto_add), androidx.test.espresso.matcher.RootMatchers.withDecorView(org.hamcrest.Matchers.`is`(main { a.window.decorView })))
            waitFor("кнопка в шапке") { main { b.isShown } }; assertEquals(BookAct.AUTO, r.headButtons.last()); assertTrue(main { a.autoOn && b.isSelected })
            press(R.id.auto); waitFor("выключено") { !main { a.autoOn || b.isSelected } }
            press(R.id.auto); waitFor("включено") { main { a.autoOn && b.isSelected } }; onView(withText(R.string.auto_add)).check(doesNotExist())
            press(R.id.auto); waitFor("снова выключено") { !main { a.autoOn } }
        }
    }

    /** Кнопки шапки: выбранные и по порядку; быстрое меню открывается кнопкой, значок закрывает его и делает свое. */
    @Test fun quickMenu() {
        val r = ReadingPrefs(ctx); r.headButtons = listOf(BookAct.QUICK, BookAct.CONTENTS, BookAct.VOICE); r.quick = listOf(BookAct.FIND, BookAct.FULL)
        reader {
            waitFor("номер") { text(R.id.pageNumber).isNotEmpty() }
            fun x(id: Int) = main { v<View>(id).left }
            assertTrue(shown(R.id.quick) && x(R.id.quick) < x(R.id.contents) && x(R.id.contents) < x(R.id.tempo)); assertFalse(shown(R.id.timer)); assertFalse(shown(R.id.dicts))
            press(R.id.quick); val grid = dv<android.view.ViewGroup>(R.id.quickGrid); assertEquals(1, main { grid.childCount })
            tapOn(withText(R.string.ps_full), isDialog()); waitFor("во весь экран") { r.fullScreen }; waitFor("лист закрыт") { main { a.hasWindowFocus() } }
            press(R.id.quick); tapOn(withText(R.string.reader_search), isDialog())
            waitFor("поиск") { !main { a.hasWindowFocus() } }
        }
        r.quick = BookAct.entries.toList()
        reader {
            press(R.id.quick); val grid = dv<android.view.ViewGroup>(R.id.quickGrid); ins.waitForIdleSync()
            main { for (i in 0 until grid.childCount) (grid.getChildAt(i) as android.view.ViewGroup).let { g -> for (k in 0 until g.childCount) (g.getChildAt(k) as? TextView)?.run {
                val l = layout; val lines = (0 until l.lineCount).map { text.substring(l.getLineStart(it), l.getLineEnd(it)) }
                assertEquals("обрезано: $text, $lines", 0, (0 until l.lineCount).sumOf(l::getEllipsisCount)); assertTrue("разорвано: $lines", lines.dropLast(1).all { it.endsWith(' ') })
                assertTrue("не влезло: $text", l.height + compoundPaddingTop + compoundPaddingBottom <= height)
            } } }
        }
    }

    /** "Предыдущая книга" меняет две последние местами, а с единственной говорит, что других нет. */
    @Test fun previousBook() {
        ReadingPrefs(ctx).quick = listOf(BookAct.PREV); ReadingPrefs(ctx).headButtons = listOf(BookAct.QUICK)
        fun prev() { press(R.id.quick); tapOn(withText(R.string.act_prev), isDialog()); waitFor("лист закрыт") { main { a.hasWindowFocus() } } }
        reader { prev(); waitFor("других нет") { runCatching { onView(withText(R.string.act_prev_none)).check(matches(isDisplayed())) }.isSuccess } }
        reader(file("b.fb2", fb2("Другая", listOf(paras(12))))) {
            waitFor("другая") { doc.title == "Другая" }
            prev(); waitFor("прежняя") { doc.title == "Старый мост" && page != null }
            prev(); waitFor("обратно") { doc.title == "Другая" && page != null }
        }
    }

    /** Касание названия в колонтитуле - "О книге", главы - оглавление, мимо них ничего. */
    @Test fun footerTitleTap() {
        val r = ReadingPrefs(ctx); r.footAlways = true; r.foot = listOf(FootPart.TIME, FootPart.TITLE, FootPart.PAGE)
        fun touch(x: Float) = main { a.findViewById<android.view.ViewGroup>(R.id.root).let { g -> (0 until g.childCount).map(g::getChildAt) }.first { it is FootView }.let { v -> val t = SystemClock.uptimeMillis()
            for (k in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) MotionEvent.obtain(t, t + 30, k, v.width * x, v.height / 2f, 0).let { v.dispatchTouchEvent(it); it.recycle() } } }
        reader {
            waitFor("колонтитул") { text(R.id.pageNumber).isNotEmpty() }; Thread.sleep(500)
            touch(0.05f); touch(0.97f); Thread.sleep(500); assertTrue("мимо названия", main { a.hasWindowFocus() })
            touch(0.5f); waitFor("о книге") { runCatching { onView(withText(R.string.book_about_none)).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess || runCatching { onView(withText(containsString(str(R.string.book_about_none)))).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess }
        }
        r.foot = listOf(FootPart.TIME, FootPart.NAME, FootPart.PAGE)
        reader { waitFor("колонтитул") { text(R.id.pageNumber).isNotEmpty() }; Thread.sleep(500); touch(0.5f); waitFor("оглавление") { main { a.toc } != null } }
    }

    /** Порядок закладок выбирают в самом списке, он запоминается; с одной закладкой выбирать нечего. */
    @Test fun marksOrder() = reader {
        val e = store.all().single(); val c = doc.chapters.map { it.start }
        fun put(vararg p: Pair<Int, Long>) = store.put(e.copy(bookmarks = p.map { (o, at) -> Place(o, at, "Место $o") }))
        fun open() { press(R.id.contents); waitFor("закладки") { main { a.toc?.entry } != null }; tapOn(withText(R.string.reader_tab_marks), isDialog()); ins.waitForIdleSync() }
        fun rows() = dv<androidx.recyclerview.widget.RecyclerView>(R.id.lines).let { l -> main { (0 until l.childCount).map { l.getChildAt(it).findViewById<TextView>(R.id.line).text.toString().substringAfter("Место ").substringBefore("\n").toInt() } } }
        put(c[1] to 5L); open(); assertFalse("одна", main { a.toc!!.dialog.findViewById<View>(R.id.marksOrder)!!.isShown }); tapOn(withText(R.string.close), isDialog())
        put(c[1] to 5L, c[0] to 9L, c[2] to 7L); open()
        assertEquals(listOf(c[0], c[1], c[2]), rows())
        for ((o, want) in listOf(MarkOrder.BACK to listOf(c[2], c[1], c[0]), MarkOrder.NEW to listOf(c[0], c[2], c[1]))) {
            tapOn(withId(R.id.marksOrder), isDialog()); tapOn(withText(o.label), isPlatformPopup())
            waitFor("порядок $o") { rows() == want }
        }
        tapOn(withText(R.string.close), isDialog()); open(); assertEquals(listOf(c[0], c[2], c[1]), rows())
    }

    /** Сборник: стрелка сворачивает главу, кнопка все сразу и запоминается, ветка с текущей главой видна и тогда. */
    @Test fun contentsFold() = reader {
        val ps = doc.chapters.flatMap { it.paras }.take(6)
        val nested = doc.copy(chapters = listOf(0, 1, 1, 0, 1, 0).mapIndexed { i, l -> ru.kost.ruvoice.book.Chapter("Глава $i", listOf(ps[i]), l) })
        fun open(d: ru.kost.ruvoice.book.BookDoc, at: Int) = main { TocDialog(a, d, {}, null, { "" }, {}, {}, {}, {}, {}, {}, true, {}).also { it.update({ "" }, at) } }
        fun TocDialog.list() = dialog.findViewById<RecyclerView>(R.id.lines)!!
        fun TocDialog.rows() = main { list().run { (0 until childCount).map { getChildAt(it).findViewById<TextView>(R.id.line).text.toString().last() }.joinToString("") } }
        fun TocDialog.arrow(i: Int) = main { list().findViewHolderForAdapterPosition(i)!!.itemView.findViewById<View>(R.id.fold) }
        fun TocDialog.state(i: Int) = main { androidx.core.view.ViewCompat.getStateDescription(list().findViewHolderForAdapterPosition(i)!!.itemView.findViewById(R.id.line)).toString() }
        fun TocDialog.wants(rows: String) { waitFor("строки $rows") { rows() == rows }; ins.waitForIdleSync() }
        val here = str(R.string.reader_now_here); val shut = str(R.string.state_collapsed); val opened = str(R.string.state_expanded)
        var t = open(nested, 4); t.wants("012345")
        assertEquals(listOf(true, false, false, true, false, false), (0..5).map { i -> t.arrow(i).let { main { it.isShown } } })
        t.arrow(0).let { v -> main { assertTrue("${v.width}x${v.height}", minOf(v.width, v.height) >= 48 * v.resources.displayMetrics.density - 1); v.performClick() } }
        t.wants("0345"); assertEquals(shut, t.state(0)); assertEquals(opened, t.state(1)); assertEquals(here, t.state(2))
        t.arrow(1).let { main { it.performClick() } }; t.wants("035"); assertEquals("ветка с текущей", "$here, $shut", t.state(1))
        main { t.update({ "" }, 1) }; t.wants("01235"); assertEquals("чтение перешло в свернутую", here, t.state(1))
        main { t.dialog.findViewById<View>(R.id.foldAll)!!.performClick() }; t.wants("01235"); assertTrue(ReadingPrefs(ctx).tocFolded)
        main { t.dialog.dismiss() }
        t = open(nested, 5); t.wants("035")
        main { t.dialog.findViewById<View>(R.id.foldAll)!!.performClick() }; t.wants("012345"); assertFalse(ReadingPrefs(ctx).tocFolded); main { t.dialog.dismiss() }
        t = open(doc, 0); waitFor("главы") { t.rows().isNotEmpty() }
        assertFalse("без вложенных", main { t.dialog.findViewById<View>(R.id.foldAll)!!.isShown }); assertFalse(t.arrow(0).let { main { it.isShown } }); main { t.dialog.dismiss() }
    }

    /** Лист "Голос": высота и громкость пишутся туда, что сейчас действует, и строки названы. */
    @Test fun voiceSheet() {
        val engine = ru.kost.ruvoice.Prefs(ctx); val pitch = engine.pitch; val player = PlayerPrefs(ctx)
        try {
            reader {
                press(R.id.tempo)
                val g = dv<android.view.ViewGroup>(R.id.voiceRows)
                fun sliders() = main { (0 until g.childCount).mapNotNull { g.getChildAt(it).findViewById<com.google.android.material.slider.Slider>(R.id.slider) } }
                assertEquals(listOf(str(R.string.ps_pitch), str(R.string.ps_loud)), sliders().map { it.contentDescription })
                main { sliders()[0].value = 1.2f; sliders()[1].value = 1.5f }
                waitFor("общая высота") { engine.pitch == 1.2f }; waitFor("громкость книг") { player.loudness == 1.5f }; assertEquals(1f, player.pitch)
                onView(withText(R.string.act_dict)).inRoot(isDialog()).check(matches(isEnabled()))
            }
        } finally { engine.pitch = pitch }
    }

    /** Голос и движок меняют поверх книги: она остается на экране, а новый голос пишется сразу. Чужой движок читает только с согласия. */
    @Test fun voiceAndEngineOverBook() {
        val engine = ru.kost.ruvoice.Prefs(ctx); val was = engine.fgOn to engine.fgEngine; val p = PlayerPrefs(ctx); engine.fgOn = false
        try {
            reader {
                fun row(title: Int) { press(R.id.tempo); tapOn(org.hamcrest.Matchers.allOf(withId(R.id.title), withText(title)), isDialog()) }
                fun here() = assertTrue(main { a.hasWindowFocus() || !a.isFinishing } && ActivityLifecycleMonitorRegistry.getInstance().let { r -> main { r.getActivitiesInStage(Stage.RESUMED).singleOrNull() } } === a)
                val names = ru.kost.ruvoice.Speaker.names(ru.kost.ruvoice.SileroModels.speakers(ctx), ru.kost.ruvoice.Packs.installed(ctx.filesDir))
                press(R.id.play); playing()
                row(R.string.ps_voice); here(); tapOn(withText(ru.kost.ruvoice.Speaker.label(names[1])), isDialog()); waitFor("голос") { p.voice == names[1] }
                val at = now.offset; waitFor("читает дальше", 60_000) { now.playing && now.offset > at }; press(R.id.play); waitFor("пауза") { !now.playing }
                val mute = ru.kost.ruvoice.EnglishProxy.engines(ctx).firstOrNull { it.pkg == ctx.packageName + ".test" } ?: ru.kost.ruvoice.EnglishProxy.engines(ctx).first()
                row(R.string.fe_engine); here(); tapOn(withText(mute.label), isDialog()); tapOn(withText(R.string.cancel), isDialog()); assertFalse("передумали", engine.fgOn)
                row(R.string.fe_engine); tapOn(withText(mute.label), isDialog()); tapOn(withText(android.R.string.ok), isDialog()); waitFor("движок") { engine.fgEngine == mute.pkg }
                engine.fgOn = true; onView(withText(R.string.cancel)).also { runCatching { tapOn(withText(R.string.cancel), isDialog()) } }
                row(R.string.fe_engine); tapOn(withText(R.string.app_name), isDialog()); tapOn(withText(android.R.string.ok), isDialog()); waitFor("снова RuVoice") { !engine.fgOn }; here()
            }
        } finally { p.voice = ""; engine.fgOn = was.first; engine.fgEngine = was.second }
    }

    private fun goBack() = main { a.onBackPressedDispatcher.onBackPressed() }

    /** Нашли в поиске, пока книга читает: чтение идет дальше, видна "К чтению". У находки сказано, где она. На паузе "Играть" читает с нее. */
    @Test fun searchKeepsVoice() = reader {
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        val at = doc.chapters[2].paras[0].start; val word = doc.chapters[2].paras[0].text.take(25)
        val where = main { str(R.string.reader_hit_place, str(R.string.books_percent, ReaderRules.percent(at, doc.length)), "${pv.book!!.number(at)!!.first}") }
        fun find() {
            press(R.id.menu); tapOn(withText(R.string.reader_search), isPlatformPopup())
            onView(withId(R.id.query)).inRoot(isDialog()).perform(replaceText(word), closeSoftKeyboard())
            tapOn(withText(R.string.reader_search_ahead), isDialog()); tapOn(withText(where), isDialog()); waitFor("страница находки") { at in page!!.run { startOffset until endOffset } }
        }
        press(R.id.play); playing(); val was = now.offset; find()
        assertTrue(now.playing); waitFor("читает дальше") { now.offset > was }; assertTrue(now.offset < doc.chapters[1].start); waitFor("к чтению") { shown(R.id.pill) }
        // без включенного чтеца фокус не ставится, но просьба о нем видна
        waitFor("чтецу - найденный абзац") { main { pv.focusTarget } == at }
        goBack(); waitFor("у голоса") { now.offset in page!!.run { startOffset until endOffset } && !shown(R.id.pill) }; assertTrue(now.playing)
        press(R.id.play); waitFor("пауза") { !now.playing }; find(); press(R.id.play); waitFor("читает с находки") { now.playing && now.offset >= page!!.startOffset && now.offset >= doc.chapters[1].start }
        press(R.id.play)
    }

    /** "Назад" после оглавления - на прежнее место, потом из книги; спрятанные кнопки возвращает раньше; "никогда" - сразу из книги. */
    @Test fun backReturnsAfterJump() {
        val r = ReadingPrefs(ctx); r.panelTold = true; r.headerTold = true; r.hideHeader = true; fun toc() { press(R.id.contents); tapOn(withText("Глава 3"), isDialog()); waitFor("глава 3") { now.back != null && now.offset >= doc.chapters[2].start }; ins.waitForIdleSync() }
        reader {
            toc(); goBack(); waitFor("прежнее место") { now.back == null && now.offset == 0 && page!!.startOffset == 0 }; assertFalse(main { a.isFinishing })
            toc(); swipeDown(); waitFor("спрятаны") { !shown(R.id.header) }; goBack(); waitFor("кнопки") { shown(R.id.header) }; assertTrue(now.offset >= doc.chapters[2].start)
            goBack(); waitFor("прежнее место") { now.offset == 0 }
            // читать начали с выбранного места: "Назад" это не отменяет
            toc(); main { pv.onReadHere!!(doc.chapters[1].start) }; waitFor("читает") { now.playing && now.offset < doc.chapters[2].start }; goBack(); waitFor("вышли") { main { a.isFinishing } }
        }
        r.panelHidden = false; PlayerPrefs(ctx).returnMin = 0
        reader { toc(); goBack(); waitFor("вышли") { main { a.isFinishing } } }
    }

    /** Возврат без срока: рядом "Скрыть", поворот кнопку не теряет, "Скрыть" убирает, а в меню возврат остается. */
    @Test fun backStaysUntilClosed() = reader { sc ->
        PlayerPrefs(ctx).backSeconds = -1
        PlayerPrefs(ctx).backOver = 0   // книга молчит, а тест про кнопку
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        assertFalse("\"Скрыть\" без кнопки", shown(R.id.pillClose))
        fun jump() { press(R.id.contents); tapOn(withText("Глава 3"), isDialog()); waitFor("кнопка возврата") { shown(R.id.pill) } }
        jump(); assertTrue(shown(R.id.pillClose))
        recreate(sc); waitFor("после поворота") { shown(R.id.pill) && shown(R.id.pillClose) }
        press(R.id.pillClose); waitFor("убрана") { !shown(R.id.pill) && !shown(R.id.pillClose) }
        assertNotNull("возврат в меню", now.back)
        val n = main { pv.book!!.number(now.back!!.offset)!!.first }
        press(R.id.menu); tapOn(withText(str(R.string.reader_back_page, n)), isPlatformPopup()); waitFor("вернулись") { now.back == null }
    }

    /** Прыжок в пределах страницы кнопки возврата не дает и "Назад" не занимает; следующий прыжок той же серии дает, а с приходом на прежнюю страницу она уходит. */
    @Test fun noReturnToSamePage() = reader {
        PlayerPrefs(ctx).run { backSeconds = -1; backOver = 0 }
        val link = main { ru.kost.ruvoice.reader.PlayerLink(ctx) }
        fun leap(to: Int) = main { link.run { it.sendCustomCommand(androidx.media3.session.SessionCommand(PlayerService.SEEK, android.os.Bundle.EMPTY), android.os.Bundle().apply { putInt(PlayerService.ARG, to) }) } }
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        val near = main { PlayerService.sentenceFrom(page!!.endOffset / 2) }; assertTrue(near in 1 until page!!.endOffset)
        leap(near); waitFor("прыжок") { now.back?.offset == 0 && now.offset == near }; Thread.sleep(300); assertFalse("та же страница", shown(R.id.pill))
        leap(doc.chapters[2].start); waitFor("другая страница") { shown(R.id.pill) && shown(R.id.pillClose) }
        assertEquals(str(R.string.rec_hide), text(R.id.pillClose)); assertEquals(str(R.string.reader_back_close), said(R.id.pillClose))
        leap(near); waitFor("снова та же") { now.offset == near && !shown(R.id.pill) && !shown(R.id.pillClose) }
        goBack(); waitFor("вышли") { main { a.isFinishing } }; main { link.release() }
    }

    /** Кнопка возврата поверх текста: по умолчанию только пока книга читает; "всегда" - и на паузе; "никогда" - и при чтении, а меню возвращает. */
    @Test fun backButtonOnlyWhileReading() = reader {
        val p = PlayerPrefs(ctx); p.backSeconds = -1; assertEquals(1, p.backOver)
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        fun jump(n: Int) { press(R.id.contents); tapOn(withText("Глава $n"), isDialog()); waitFor("глава $n") { now.back != null && now.offset in doc.chapters[n - 1].start until (doc.chapters.getOrNull(n)?.start ?: doc.length) && now.offset in page!!.run { startOffset until endOffset } }; Thread.sleep(500) }
        fun none() = !shown(R.id.pill) && !shown(R.id.pillClose)
        jump(3); assertTrue("всплыла на молчащей книге", none())
        press(R.id.play); playing(); waitFor("пошло чтение, срок не вышел") { shown(R.id.pill) }
        press(R.id.play); waitFor("пауза") { !now.playing }; waitFor("на паузе убрана") { none() }
        p.backOver = 0; jump(2); assertTrue("всегда", shown(R.id.pill) && shown(R.id.pillClose))
        p.backOver = 2; press(R.id.play); playing(); jump(1); assertTrue("никогда", none())
        tap(0.95f); assertTrue("и \"К чтению\"", none()); assertFalse(now.offset in page!!.run { startOffset until endOffset })
        press(R.id.menu); tapOn(withText(R.string.reader_to_reading), isPlatformPopup()); waitFor("у голоса") { now.offset in page!!.run { startOffset until endOffset } }
        assertTrue(now.playing); assertNotNull(now.back)
    }

    /** У "К чтению" свой срок: каждое листание начинает его заново, вышел - страница остается, вернуться можно из меню. */
    @Test fun toReadingExpires() {
        org.junit.Assume.assumeFalse("чтецу не меньше 30 секунд", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        val p = PlayerPrefs(ctx); assertEquals(-1, p.readingSeconds); p.readingSeconds = 3
        reader {
            press(R.id.play); playing()
            tap(0.95f); assertTrue(shown(R.id.pill)); Thread.sleep(2000)
            tap(0.95f); Thread.sleep(2000); assertTrue("срок не начался заново", shown(R.id.pill))
            val far = page!!; waitFor("срок вышел", 5000) { !shown(R.id.pill) }; assertEquals(far, page); assertTrue(now.playing)
            press(R.id.menu); tapOn(withText(R.string.reader_to_reading), isPlatformPopup()); waitFor("у голоса") { now.offset in page!!.run { startOffset until endOffset } }
            p.readingSeconds = -1; tap(0.95f); Thread.sleep(3500); assertTrue("без срока", shown(R.id.pill))
        }
    }

    /** Поворот не съедает срок кнопки и не продлевает его. */
    @Test fun toReadingOutlivesTurn() {
        org.junit.Assume.assumeFalse("чтецу не меньше 30 секунд", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        PlayerPrefs(ctx).readingSeconds = 12
        reader { sc ->
            press(R.id.play); playing(); tap(0.95f); assertTrue(shown(R.id.pill))
            recreate(sc); waitFor("кнопка после поворота", 6000) { shown(R.id.pill) }
            waitFor("срок вышел", 14000) { !shown(R.id.pill) }; assertTrue(now.playing)
        }
    }

    private fun returns(from: Int) {
        PlayerPrefs(ctx).backOver = 0   // книга молчит, а тест про кнопку
        waitFor("сверстано") { !main { pv.book!!.estimated() } }
        assertNull(now.back)
        press(R.id.contents)
        // у глав справа страница, чтецу она же словами
        val third = main { "${pv.book!!.number(doc.chapters[2].start)!!.first}" }
        onView(org.hamcrest.Matchers.allOf(withText("Глава 3"), androidx.test.espresso.matcher.ViewMatchers.withContentDescription("Глава 3, " + str(R.string.reader_toc_page, third)))).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(org.hamcrest.Matchers.allOf(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.linePage), withText(third), androidx.test.espresso.matcher.ViewMatchers.hasSibling(withText("Глава 3")))).inRoot(isDialog()).check(matches(isDisplayed()))
        tapOn(withText("Глава 3"), isDialog())
        waitFor("глава 3") { now.offset == doc.chapters[2].start && now.back != null }
        waitFor("кнопка возврата") { shown(R.id.pill) }
        val n = main { pv.book!!.number(now.back!!.offset)!!.first }
        assertEquals(str(R.string.reader_back_page, n), text(R.id.pill))
        assertTrue("возврата нет в действиях", main { v<View>(R.id.pageNumber).createAccessibilityNodeInfo().actionList.any { it.label?.toString() == str(R.string.reader_back_page, n) } })
        press(R.id.pill)
        waitFor("вернулись") { now.offset == from && now.back == null }
        waitFor("шаг вперед") { shown(R.id.pill) && text(R.id.pill).startsWith(str(R.string.reader_ahead_page, 0).dropLast(1)) }; press(R.id.pill)
        waitFor("снова глава 3") { now.offset == doc.chapters[2].start && now.ahead == null }; press(R.id.pill); waitFor("и назад") { now.offset == from && now.back == null }
        waitFor("кнопка убрана") { !shown(R.id.pill) }
        assertFalse(now.playing)
        press(R.id.contents); tapOn(withText(R.string.reader_tab_places), isDialog())
        onView(withText(startsWith(ReaderRules.firstWords(doc, from, 3).trimEnd('…')))).inRoot(isDialog()).check(matches(isDisplayed()))
        pressBack()
        // отсюда же и начали слушать: строка "До последнего запуска" есть, второй такой же нет
        store.update(now.uri!!) { it.copy(sessionStart = it.places.last { p -> p.offset == from }) }
        press(R.id.contents); tapOn(withText(R.string.reader_tab_places), isDialog())
        onView(withText(startsWith(str(R.string.reader_session_start, "").trim().trimEnd(',')))).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText(startsWith(ReaderRules.firstWords(doc, from, 3).trimEnd('…')))).inRoot(isDialog()).check(doesNotExist())
        pressBack()
    }

    /** Закладка из меню, она же в окне оглавления: переход и удаление обычной кнопкой. */
    @Test fun bookmarkFromMenuOpensAndRemoves() = reader {
        seek(doc.chapters[1].paras[2].start)
        val at = now.offset
        press(R.id.menu); tapOn(withText(R.string.player_mark), isPlatformPopup())
        waitFor("закладка") { store.all().single().bookmarks.map { it.offset } == listOf(at) }
        seek(0)
        press(R.id.contents); tapOn(withText(R.string.reader_tab_marks), isDialog())
        tapOn(withText(startsWith(store.all().single().bookmarks[0].words)), isDialog())
        waitFor("перешли") { now.offset == at }
        assertFalse(now.playing)
        press(R.id.contents); tapOn(withText(R.string.reader_tab_marks), isDialog())
        tapOn(withContentDescription(str(R.string.reader_mark_remove, store.all().single().bookmarks[0].words)), isDialog())
        waitFor("удалена") { store.all().single().bookmarks.isEmpty() }
        onView(withText(R.string.reader_no_marks)).inRoot(isDialog()).check(matches(isDisplayed()))
        pressBack()
    }

    /** После таймера ушли в другую главу и вернулись: выбор тот же, и "После последнего касания" читает оттуда, а не с остановки. */
    @Test fun lastTouchAfterJumpAndBack() {
        PlayerService.open(ctx, threeChapters, null, false)
        waitFor("открыта") { now.uri != null }
        val stop = doc.chapters[2].paras[2].start   // начало предложения: "Вернуться" ставит на него
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single(); val touch = e.length / 3
        PlayerPrefs(ctx).backOver = 0   // книга молчит, а тест про кнопку
        store.put(e.copy(position = stop, slept = touch..stop, stoppedByTimer = true, pausedAt = System.currentTimeMillis() - 120_000))
        reader(Uri.parse(e.uri)) {
            press(R.id.contents); tapOn(withText("Глава 1"), isDialog())
            waitFor("глава 1") { now.offset == 0 && now.back != null }
            waitFor("кнопка возврата") { shown(R.id.pill) }
            press(R.id.pill)
            waitFor("у остановки") { now.offset == stop && shown(R.id.asleep) }
            waitFor("на экране место, с которого начнет \"Читать\"") { now.offset in page!!.run { startOffset until endOffset } }
            press(R.id.asleep)
            tapOn(withText(startsWith(str(R.string.reader_asleep_touch, "").trim())), isDialog())
            playing()
            assertTrue("не с последнего касания: ${now.offset}, $touch..$stop", now.offset in touch - 500..touch + 200)
        }
    }

    /** Молчащую книгу читают глазами: закладка на видимой странице, а не там, где голос. */
    @Test fun markOnVisiblePage() = reader {
        repeat(2) { tap(0.95f) }
        val p = page!!
        press(R.id.menu); tapOn(withText(R.string.player_mark), isPlatformPopup())
        waitFor("закладка") { store.all().single().bookmarks.isNotEmpty() }
        assertTrue(store.all().single().bookmarks.single().offset in p.startOffset until p.endOffset)
        assertEquals("место голоса сдвинулось", 0, now.offset)
    }

    /** Закладка не записалась: сказано, и "Повторить" ставит ее туда же, хотя страницу уже перелистнули. */
    @Test fun failedMarkOffersRepeat() = reader {
        repeat(2) { tap(0.95f) }
        val p = page!!; val good = PlayerService.storeFileForTest
        PlayerService.storeFileForTest = java.io.File(java.io.File(ctx.cacheDir, "test-books/a.fb2"), "books.json")   // папка тут - файл
        try {
            press(R.id.menu); tapOn(withText(R.string.player_mark), isPlatformPopup())
            fun told() = runCatching { onView(withText(R.string.reader_mark_failed)).check(matches(isDisplayed())) }.isSuccess
            waitFor("сказано", 5000) { told() }
        } finally { PlayerService.storeFileForTest = good }
        tap(0.95f)
        onView(withId(com.google.android.material.R.id.snackbar_action)).perform(androidx.test.espresso.action.ViewActions.click())
        waitFor("закладка") { store.all().single().bookmarks.isNotEmpty() }
        assertTrue(store.all().single().bookmarks.single().offset in p.startOffset until p.endOffset)
    }

    /** Звук не дали: причина видна, листание ее убирает, новая попытка показывает снова. */
    @Test fun refusalShownUntilPageTurned() = reader {
        PlayerService.testFocus = { false }
        try {
            press(R.id.play)
            waitFor("причина") { shown(R.id.trouble) && text(R.id.troubleText) == str(R.string.reader_trouble_focus) }
            tap(0.95f)
            assertFalse("закрывает текст", shown(R.id.trouble))
            press(R.id.play)
            waitFor("снова") { shown(R.id.trouble) }
            tap(0.95f); assertFalse(shown(R.id.trouble))
            press(R.id.menu); tapOn(withText(R.string.reader_phrase), isPlatformPopup()); tapOn(withText(R.string.reader_retry), isDialog())
            waitFor("и после \"Повторить\"") { shown(R.id.trouble) }
        } finally { PlayerService.testFocus = null }
        press(R.id.play); playing()
        assertFalse(shown(R.id.trouble))
    }

    /** Следующая книга серии названа строкой с кнопкой; листают глазами - строка уходит. */
    @Test fun nextInSeriesRow() = reader {
        main { a.onState(now.copy(next = "Следующая: Мост, книга 2")) }
        assertTrue(shown(R.id.trouble)); assertEquals("Следующая: Мост, книга 2", text(R.id.troubleText)); assertEquals(str(R.string.player_play), text(R.id.troubleFix))
        tap(0.95f); assertFalse("закрывает текст", shown(R.id.trouble))
    }

    @Test fun killedRowGoesWithPageTurn() = reader {
        main { a.onState(now.copy(killed = Killed(System.currentTimeMillis(), 0))) }
        assertTrue(shown(R.id.trouble)); assertTrue(text(R.id.troubleText).startsWith(str(R.string.reader_broken, "").trim()))
        tap(0.95f)
        assertFalse(shown(R.id.trouble))
    }

    /** Памяти не хватило: про батарею ни слова, кнопка читает дальше. */
    @Test fun outOfMemoryRowReadsOn() = reader {
        main { a.onState(now.copy(killed = Killed(System.currentTimeMillis(), 13, "MemoryLimiter"))) }
        assertTrue(text(R.id.troubleText).startsWith(str(R.string.reader_no_memory, "").trim()))
        press(R.id.troubleFix); waitFor("читает") { now.playing }
    }

    /** Окно о батарее: общие слова и строка своей марки. Закрываем мимо кнопок: ответ пользователя не записан. */
    @Test fun batteryHintNamesThePhone() = reader {
        main { a.showBattery("samsung") }
        inWindow(withText(containsString(str(R.string.reader_battery_samsung)))).check(matches(withText(containsString(str(R.string.reader_battery_text)))))
        inWindow(withText(R.string.reader_battery_no)).check(matches(isCompletelyDisplayed()))
        main { a.closeWindows() }
    }

    @Test fun skippedToldInWhere() = reader {
        val s = doc.chapters[1].paras[1].start
        main { a.onState(now.copy(skipped = Skipped(2, s))) }
        press(R.id.pageNumber)
        inWindow(withId(R.id.where)).check(matches(withText(containsString(ctx.resources.getQuantityString(R.plurals.reader_skipped, 2, 2)))))
        tapOn(withId(R.id.showFirst), isDialog())
        waitFor("у пропущенного") { now.offset == s }
        assertFalse(now.playing)
    }

    /** Телефон лежит: в оглавлении видно хотя бы две строки списка. */
    @Test fun contentsUsableInLandscape() {
        ReadingPrefs(ctx).orientation = ScreenOrientation.LANDSCAPE
        reader {
            waitFor("лежит") { runCatching { main { a.resources.configuration.run { screenWidthDp > screenHeightDp } } }.getOrDefault(false) }
            waitFor("страница") { page != null }
            press(R.id.contents)
            Thread.sleep(800)
            onView(withId(R.id.lines)).inRoot(isDialog()).check { v, _ -> assertTrue("список ${v.height}", v.height >= 96 * v.resources.displayMetrics.density) }
            pressBack()
        }
    }

    /** Кривая ссылка от чужого приложения: окно закрывается, а не падает. */
    @Test fun brokenFileLinkRefused() {
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(Uri.parse("file:///x%00"))).use { assertEquals(Lifecycle.State.DESTROYED, it.state) }
    }

    /** В пачке от чужого приложения ссылки на наши внутренние файлы: ни один не открыт и в список не попал. */
    @Test fun ownFilesInSharedPackRefused() {
        val own = listOf("a.txt", "b.txt").mapTo(ArrayList()) { file(it, "Раз и два."); Uri.fromFile(java.io.File(ctx.cacheDir, "test-books/$it")) }
        val i = Intent(ctx, ReaderActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, own)
        ActivityScenario.launch<ReaderActivity>(i).use { assertEquals(Lifecycle.State.DESTROYED, it.state) }
        Thread.sleep(1000)
        assertTrue(store.all().isEmpty()); assertTrue(states.all { it.uri == null })
    }

    /** Пока выбранные файлы добавляются, кнопка относится к ним: "Играть" прочтет первый, "Пауза" остановит прежнюю книгу, и они
     * откроются молча. */
    @Test fun playPauseWhileFilesAdded() = reader { sc ->
        val first = a.intent
        fun add(vararg files: Uri, press: () -> Unit) {
            val gate = java.util.concurrent.CountDownLatch(1)
            PlayerService.ioForTest { gate.await(30, java.util.concurrent.TimeUnit.SECONDS) }
            try {
                sc.onActivity { it.startActivity(Intent(ctx, ReaderActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, files.toCollection(ArrayList()))) }
                waitFor("добавляются") { main { a.kept.adding } != 0 }
                press()
            } finally { gate.countDown() }
        }
        fun opened(start: String) = now.uri != null && PlayerService.doc?.chapters?.first()?.paras?.first()?.text?.startsWith(start) == true
        add(file("1.txt", "Раз и два. " + paras(1)[0]), file("2.txt", "Три и четыре.")) {
            press(R.id.play)
            assertEquals(str(R.string.player_pause), said(R.id.play))
            Thread.sleep(500); assertFalse("заиграла прежняя", now.playing)
        }
        waitFor("читает первый") { opened("Раз и два.") && now.playing }
        playing()
        add(file("3.txt", "Пять и шесть."), file("4.txt", "Семь и восемь.")) {
            press(R.id.play)
            waitFor("прежняя замолчала") { !now.playing && said(R.id.play) == str(R.string.player_play) }
        }
        waitFor("открыт первый") { opened("Пять и шесть.") }
        Thread.sleep(1000); assertFalse(now.playing); assertEquals(0, main { a.kept.adding })
        main { a.intent = first }   // по нему ActivityScenario узнает активити, чтобы закрыть
    }

    /** Листали, пока добавлялись файлы, а список не записался: кнопка снова относится к книге на экране и говорит, что прочтет страницу. */
    @Test fun failedFilesGiveButtonBack() = reader { sc ->
        val first = a.intent; val good = PlayerService.storeFileForTest
        val gate = java.util.concurrent.CountDownLatch(1)
        PlayerService.ioForTest { gate.await(30, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            val files = arrayListOf(file("1.txt", "Раз и два."), file("2.txt", "Три и четыре."))
            PlayerService.storeFileForTest = java.io.File(ctx.cacheDir, "test-books/1.txt/books.json")   // каталогом файл не станет
            sc.onActivity { it.startActivity(Intent(ctx, ReaderActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, files)) }
            waitFor("добавляются") { main { a.kept.adding } != 0 }
            PlayerService.storeFileForTest = good
            tap(0.95f)
            assertEquals(str(R.string.player_play), said(R.id.play))
        } finally { PlayerService.storeFileForTest = good; gate.countDown() }
        waitFor("не добавились") { main { a.kept.adding } == 0 }
        assertEquals(str(R.string.reader_from_page), said(R.id.play))
        main { a.intent = first }
    }

    /** "Где я" со временем до конца главы и книги. */
    @Test fun whereTellsTimeLeft() = reader {
        waitFor("страниц столько-то") { main { pv.book!!.number(pv.page!!) } != null }
        press(R.id.pageNumber)
        inWindow(withId(R.id.where)).check { v, _ ->
            val t = (v as TextView).text.toString()
            assertTrue(t, t.startsWith("Глава 1. ") && t.contains(str(R.string.reader_left_chapter, "")) && t.contains(str(R.string.reader_left_book, "")))
        }
    }

    /** Файл из пачки: какой он по счету и сколько еще впереди; время - до конца файла, а не книги. */
    @Test fun whereTellsPartOfPack() {
        val files = (1..3).map { file("$it.fb2", fb2("Файл $it", listOf(paras(8, seed = it)))) }
        var r: Result<PlayerService.Companion.Added>? = null
        main { PlayerService.addAll(ctx, files) { r = it } }; waitFor("пачка") { r != null }
        reader(r!!.getOrThrow().first) {
            waitFor("место в пачке") { main { a.kept.part } != null }
            press(R.id.pageNumber)
            inWindow(withId(R.id.where)).check { v, _ ->
                val t = (v as TextView).text.toString()
                assertTrue(t, str(R.string.reader_part, 1, 3) + ", " + ctx.resources.getQuantityString(R.plurals.reader_part_ahead, 2, 2) in t.lines())
                assertTrue(t, str(R.string.reader_left_file, "") in t && str(R.string.reader_left_book, "") !in t)
            }
        }
    }

    /** Редкое - во втором окошке меню: переключатели, окно чисел, справка, ночная тема. */
    @Test fun moreInMenu() = reader { sc ->
        val p = PlayerPrefs(ctx); val notes = p.footnotes; fun pick(row: Int) { press(R.id.menu); extras(); tapOn(withText(row), isPlatformPopup()) }
        pick(R.string.reader_read_notes); waitFor("сноски") { p.footnotes != notes }
        pick(R.string.signs_title); inWindow(withText(R.string.signs_title)).check(matches(isDisplayed())); main { a.closeWindows() }
        pick(R.string.help_title); inWindow(withText(R.string.help_page)).check(matches(isDisplayed())); main { a.closeWindows() }
        val old = a; val dark = ReadingPrefs(ctx).theme.dark; pick(R.string.reader_night)
        waitFor("тема") { sc.onActivity { a = it }; a !== old && page != null }; assertEquals(!dark, ReadingPrefs(ctx).theme.dark)
    }

    /** Сноски вслух не читаются: последняя пройденная голосом открывается из меню; до первой и с чтением сносок пункта нет. */
    @Test fun lastNoteFromMenu() {
        val ps = listOf("Начало главы. Короткий текст со сноской<a l:href=\"#n1\" type=\"note\">[1]</a> в начале. Дальше без них.") + paras(6)
        reader(file("n.fb2", fb2("Сноски", listOf(ps), notes = "<body name=\"notes\"><section id=\"n1\"><p>Объяснение слова.</p></section></body>"))) {
            val note = withText(R.string.reader_last_note)
            fun none(why: String) { press(R.id.menu); waitFor("меню") { runCatching { onView(withText(R.string.reader_search)).inRoot(isPlatformPopup()).check(matches(isDisplayed())) }.isSuccess }; onView(note).inRoot(isPlatformPopup()).check { v, _ -> assertNull(why, v) }; pressBack() }
            PlayerPrefs(ctx).footnotes = false
            none("до сноски")
            seek(doc.chapters[0].paras.first { it.notes.isNotEmpty() }.run { start + text.indexOf("Дальше") })
            press(R.id.menu); tapOn(note, isPlatformPopup())
            inWindow(withText("Объяснение слова.")).check(matches(isDisplayed())); tapOn(withText(R.string.close), isDialog())
            PlayerPrefs(ctx).footnotes = true; none("сноски читаются")
        }
    }

    /** Карточка звучащей сноски: сама приходит и уходит, длинная не выше трети экрана, крестик убирает до конца сноски, на паузе
     * стоит и после поворота, фраза от нее не обрывается. */
    @Test fun noteCardFollowsVoice() {
        fun mark(n: Int) = "<a l:href=\"#n$n\" type=\"note\">[$n]</a>"
        val long = "Очень длинное объяснение. " + "Слово за словом и строка за строкой. ".repeat(40).trim()
        val book = file("n.fb2", fb2("Сноски", listOf(listOf("Первый${mark(1)} абзац.", "Второй${mark(2)} абзац.", "Третий${mark(3)} абзац.") + paras(6)),
            notes = "<body name=\"notes\">" + listOf("Короткое объяснение слова.", long, "Третье объяснение.").mapIndexed { i, t -> "<section id=\"n${i + 1}\"><p>$t</p></section>" }.joinToString("") + "</body>"))
        fun para(n: Int) = doc.chapters[0].paras.filter { it.notes.isNotEmpty() }[n]
        reader(book) { sc ->
            assertFalse(shown(R.id.noteCard))
            tap(0.5f)
            waitFor("карточка", 90_000) { shown(R.id.noteCard) }
            assertEquals("Короткое объяснение слова.", text(R.id.noteText)); assertEquals(str(R.string.reader_note_close), said(R.id.noteClose))
            assertEquals("чтецу молчит", View.ACCESSIBILITY_LIVE_REGION_NONE, main { v<View>(R.id.noteCard).accessibilityLiveRegion or v<View>(R.id.noteText).accessibilityLiveRegion })
            val from = states.size
            waitFor("ушла сама") { !shown(R.id.noteCard) }
            assertTrue("чтение не прервалось", states.drop(from).all { it.playing })

            waitFor("длинная", 90_000) { shown(R.id.noteCard) }
            main {
                val card = v<View>(R.id.noteCard); val screen = a.resources.displayMetrics.heightPixels
                assertTrue("${card.height} из $screen", card.height <= screen / 3 + 1); assertTrue("прокручивается", (v<View>(R.id.noteText).parent as View).canScrollVertically(1))
                assertTrue("крестик", v<View>(R.id.noteClose).run { minOf(width, height) >= 48 * resources.displayMetrics.density - 1 })
            }
            press(R.id.play); waitFor("пауза") { !now.playing }
            assertTrue("на паузе стоит", shown(R.id.noteCard))
            recreate(sc)
            waitFor("и после поворота") { shown(R.id.noteCard) }; assertEquals(long, text(R.id.noteText))
            press(R.id.noteClose); assertFalse(shown(R.id.noteCard))
            press(R.id.play); playing()
            Thread.sleep(1500); assertFalse("закрытая не возвращается", shown(R.id.noteCard)); assertTrue(now.playing)

            seek(para(2).start); ReadingPrefs(ctx).pageNotes = true
            playing(); waitFor("третий абзац позади", 90_000) { now.offset > para(2).start + para(2).notes[0].at }
            assertFalse("сноски внизу страницы", shown(R.id.noteCard))
        }
    }

    /** Карточку закрыли на паузе в одной книге, а в другой метка на том же месте: там она появляется. Сноски выключили на паузе - уходит. */
    @Test fun noteCardIsOfItsBook() {
        PlayerPrefs(ctx).footnotes = true
        fun book(name: String) = file("$name.fb2", fb2(name, listOf(listOf("Первый<a l:href=\"#n1\" type=\"note\">[1]</a> абзац.") + paras(6)),
            notes = "<body name=\"notes\"><section id=\"n1\"><p>Очень длинное объяснение. ${"Слово за словом и строка за строкой. ".repeat(20).trim()}</p></section></body>"))
        val first = book("Мост"); val second = book("Река")
        fun stand() { press(R.id.play); waitFor("карточка", 90_000) { shown(R.id.noteCard) }; press(R.id.play); waitFor("пауза") { !now.playing }; assertTrue(shown(R.id.noteCard)) }
        reader(first) {
            stand(); press(R.id.noteClose); val was = now.uri
            main { ReaderActivity.open(a, second) }; waitFor("другая книга") { now.uri != null && now.uri != was && page != null }
            assertFalse("молчащая сама не показывает", shown(R.id.noteCard)); stand()
            PlayerPrefs(ctx).footnotes = false; PlayerService.notesChanged(); waitFor("сноски выключены", 3000) { !shown(R.id.noteCard) }
            main { a.intent = Intent(a.intent).setData(first) }   // по нему ActivityScenario узнает экран, чтобы закрыть
        }
    }

    private fun marks() = store.all().single().bookmarks
    /** Закладка на [n]-м абзаце главы, как будто ее поставили раньше. */
    private fun putMark(n: Int): Int = doc.chapters[0].paras[n].let { p ->
        store.update(store.all().single().uri) { it.copy(bookmarks = it.bookmarks + Place(p.start, 1, p.text.take(30))) }
        PlayerService.marksChanged(); p.start
    }
    private fun ribbonTap(i: Int = 0) { val r = main { pv.ribbons[i].second }; tap(0.97f, r.centerY() / pv.height) }

    /** Выключено - ни меток, ни кнопки заметки; включено - касание метки открывает заметку, поворот не теряет написанного. */
    @Test fun markNotesOnPageAndInList() = reader { sc ->
        val at = putMark(1); waitFor("закладка у плеера") { main { PlayerService.marks } == listOf(at) }
        assertTrue(main { pv.ribbons }.isEmpty())
        press(R.id.contents); waitFor("закладки") { main { a.toc?.entry?.bookmarks?.size == 1 } }
        tapOn(withText(R.string.reader_tab_marks), isDialog())
        inWindow(withId(R.id.note)).check(matches(withEffectiveVisibility(Visibility.GONE))); tapOn(withText(R.string.close), isDialog())

        ReadingPrefs(ctx).markNotes = true
        recreate(sc); waitFor("метка") { main { pv.ribbons.map { it.first } } == listOf(at) }
        val was = page
        ribbonTap(); waitFor("окно") { main { a.noting?.isShowing } == true }
        assertEquals("не листает", was, page)
        type(R.id.field, "Кто этот смотритель?")
        recreate(sc); waitFor("окно с тем же текстом") { main { a.noting?.isShowing } == true && field(R.id.field) == "Кто этот смотритель?" }
        ok(); waitFor("записана") { marks().single().note == "Кто этот смотритель?" }

        press(R.id.contents); waitFor("закладки") { main { a.toc?.entry?.bookmarks?.size == 1 } }
        tapOn(withText(R.string.reader_tab_marks), isDialog())
        inWindow(withText(containsString(str(R.string.reader_mark_line, "Кто этот смотритель?")))).check(matches(isDisplayed()))
        dv<View>(R.id.note).let { v -> main { assertTrue("${v.width}x${v.height}", minOf(v.width, v.height) >= 48 * v.resources.displayMetrics.density - 1) } }
        tapOn(withId(R.id.note), isDialog()); waitFor("окно заметки") { main { a.noting?.isShowing } == true }
        onView(withId(R.id.field)).inRoot(isDialog()).perform(replaceText("Сторож"), closeSoftKeyboard())
        ok(); waitFor("поправлена") { marks().single().note == "Сторож" }
        tapOn(withId(R.id.remove), isDialog()); tapOn(withText(R.string.cancel), isDialog()); assertEquals(1, marks().size)
        tapOn(withId(R.id.remove), isDialog()); tapOn(withText(R.string.delete), isDialog())
        waitFor("удалена") { marks().isEmpty() && main { pv.ribbons }.isEmpty() }
    }

    /** Удаление не записалось: следующая правка заметки не выдается чтецу за удаление, а удалось - сказано один раз. */
    @Test fun removedMarkIsToldOnlyWhenGone() = reader {
        putMark(1); putMark(2); val e = store.all().single(); val asked = ArrayList<Place>()
        val said = java.util.concurrent.CopyOnWriteArrayList<String>(); val gone = str(R.string.reader_mark_removed)
        ins.uiAutomation.setOnAccessibilityEventListener { if (it.eventType == android.view.accessibility.AccessibilityEvent.TYPE_ANNOUNCEMENT) said += it.text.joinToString("") }
        try {
            val t = main { TocDialog(a, doc, {}, null, { "" }, {}, {}, {}, { asked += it }, {}, {}, true, {}).also { it.entry = e } }
            main { t.dialog.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabs)!!.run { selectTab(getTabAt(1)) } }
            fun remove() { val n = asked.size; waitFor("удаление") { main { t.dialog.findViewById<RecyclerView>(R.id.lines)!!.getChildAt(0)?.findViewById<View>(R.id.remove)?.performClick() }; asked.size > n } }
            remove(); main { t.entry = e.copy(bookmarks = e.bookmarks.map { it.copy(note = "Сторож") }) }
            Thread.sleep(1000); assertFalse("$said", gone in said)
            main { t.entry = e }; remove(); main { t.entry = e.copy(bookmarks = e.bookmarks - asked.last()) }
            waitFor("сказано") { gone in said }; Thread.sleep(500); assertEquals(1, said.count { it == gone })
            main { t.dialog.dismiss() }
        } finally { ins.uiAutomation.setOnAccessibilityEventListener(null) }
    }

    /** Телефон выгрузил программу, пока писали заметку: окно возвращается с текстом. Как после смерти процесса, [ReaderActivity.kept]
     * у нового экрана пуст, плеера нет, есть только Bundle прежнего. */
    @Test fun noteDraftOutlivesProcess() {
        ReadingPrefs(ctx).markNotes = true
        reader { sc ->
            val at = putMark(1); waitFor("метка") { main { pv.ribbons.map { it.first } } == listOf(at) }
            ribbonTap(); waitFor("окно") { main { a.noting?.isShowing } == true }
            type(R.id.field, "Кто этот смотритель?")
            val old = main { a.kept.also { a.viewModelStore.clear() } }
            ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
            recreate(sc); assertNotSame(old, main { a.kept })
            waitFor("окно с тем же текстом") { main { a.noting?.isShowing } == true && field(R.id.field) == "Кто этот смотритель?" }
            ok(); waitFor("записана") { marks().single().run { offset == at && note == "Кто этот смотритель?" } }
        }
    }

    /** Закладку ставят во время чтения: метка есть сразу, фраза не прервалась; окно заметки чтение не останавливает. */
    @Test fun markShownWhileReading() {
        ReadingPrefs(ctx).markNotes = true
        reader {
            tap(0.5f); playing()
            val from = states.size
            press(R.id.menu); tapOn(withText(R.string.player_mark), isPlatformPopup())
            waitFor("метка") { main { pv.ribbons }.isNotEmpty() }
            ribbonTap(); waitFor("окно") { main { a.noting?.isShowing } == true }
            val n = states.size; waitFor("еще слова") { states.size > n + 3 }
            assertTrue("чтение не прервалось", states.drop(from).all { it.playing }); pressBack()
        }
    }

    /** Другая книга в открытый экран, поворот и смена темы: страницы не верстаются заново, место на месте. */
    @Test fun nightToggleKeepsPagesNewIntentReplacesBook() = reader { sc ->
        val first = a.intent
        seek(doc.chapters[1].start)
        waitFor("страница главы 2") { page?.startOffset == doc.chapters[1].start }
        val pages = main { a.kept.pages }; val was = page
        val old = a
        settings(R.string.reader_night)
        assertTrue("касание тему не сменило", ReadingPrefs(ctx).theme.dark)
        waitFor("пересоздана") { sc.onActivity { a = it }; a !== old && page != null }
        assertSame(pages, main { a.kept.pages }); assertEquals(was, page)
        assertTrue(ReadingPrefs(ctx).theme.dark)
        assertEquals(Lifecycle.State.RESUMED, main { a.lifecycle.currentState })

        val uri = file("b.fb2", fb2("Туман над рекой", listOf(paras(5))))
        main { ReaderActivity.open(a, uri) }
        waitFor("другая книга") { PlayerService.doc?.title == "Туман над рекой" && main { a.kept.doc } === PlayerService.doc && page?.startOffset == 0 }
        assertFalse(now.playing)
        main { a.intent = first }   // по нему ActivityScenario узнает активити, чтобы закрыть
    }

    /** Книга не открылась: причина словами, запись цела, есть куда нажать. */
    @Test fun lostFileKeepsEntryAndOffersPick() {
        val gone = "content://ru.kost.ruvoice.debugfiles/none/x.fb2"
        store.put(ru.kost.ruvoice.player.BookEntry(gone, "Старый мост", "", 300, 1, emptyList(), null, false, emptyList(), length = 1000))
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(Uri.parse(gone))).use { sc ->
            sc.onActivity { a = it }
            waitFor("причина") { shown(R.id.pickAgain) }
            assertNotEquals(str(R.string.player_opening), text(R.id.stateText)); assertTrue(text(R.id.stateText).isNotBlank())
            assertEquals(300, store.get(gone)!!.position)
        }
    }

    /** Кнопки громкости листают только молчащую книгу. */
    @Test fun volumeKeysTurnSilentBook() = reader {
        val first = page!!
        main { a.onKeyDown(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)) }
        assertEquals(first.endOffset, page!!.startOffset)
        main { a.onKeyDown(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)) }
        assertEquals(first, page)
    }

    /** Громкость водит читающую книгу, если попросили: шаг на нажатие, сколько ни держи; срок таймера заново; на паузе - листает. */
    @Test fun volumeKeysStepWhileReading() {
        val prefs = ReadingPrefs(ctx)
        fun help(spoken: Boolean = false) = Help.parts(ctx, spoken).single { it.title == str(R.string.help_page) }.rows.toMap()[str(R.string.help_volume)]
        assertEquals("без настройки справка прежняя", str(R.string.help_volume_text), help()); assertNull("чтецу это громкость", help(spoken = true))
        prefs.volumeKeysAloud = VolumeAloud.PARAGRAPH; prefs.volumeKeysWithReader = true
        PlayerPrefs(ctx).run { timerMinutes = 20; timerEveryStart = true }
        assertTrue("${help(true)}", str(R.string.help_volume_aloud, str(R.string.ps_side_para).lowercase()) in help(true)!!)
        fun key(code: Int, repeat: Int = 0) = main { a.onKeyDown(code, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, repeat)) }
        fun up(code: Int) = main { a.onKeyUp(code, KeyEvent(KeyEvent.ACTION_UP, code)) }
        reader {
            tap(0.5f); playing()
            val paras = doc.chapters.flatMap { it.paras }.map { it.start }; fun para() = paras.indexOfLast { it <= now.offset }
            waitFor("таймер") { now.timerLeftMs > 0 }; Thread.sleep(3000)
            val from = para()   // название главы голос уже прошел
            val n = states.size
            assertTrue(key(KeyEvent.KEYCODE_VOLUME_DOWN)); for (r in 1..8) assertTrue(key(KeyEvent.KEYCODE_VOLUME_DOWN, r)); assertTrue("отпускание съедено", up(KeyEvent.KEYCODE_VOLUME_DOWN))
            waitFor("абзац вперед") { para() == from + 1 }; Thread.sleep(500); assertEquals("удержание - один шаг", from + 1, para())
            assertTrue("срок таймера заново", states.drop(n).any { it.timerLeftMs > 20 * 60_000L - 1000 })
            key(KeyEvent.KEYCODE_VOLUME_UP); up(KeyEvent.KEYCODE_VOLUME_UP); waitFor("и назад") { para() == from }
            assertTrue("чтение идет", now.playing)
            tap(0.5f); waitFor("пауза") { !now.playing }
            val at = now.offset; val first = page!!
            key(KeyEvent.KEYCODE_VOLUME_DOWN); assertEquals("на паузе листает", first.endOffset, page!!.startOffset); assertEquals(at, now.offset)
        }
    }

    // --- по ревью ---

    private fun recreate(sc: ActivityScenario<ReaderActivity>) { sc.recreate(); sc.onActivity { a = it }; waitFor("страница после пересоздания") { page != null } }

    /** Поворот и смена темы не отменяют листание: ни во время чтения, ни на паузе; кнопка после сна тоже остается. */
    @Test fun recreateKeepsTurnedPage() = reader { sc ->
        tap(0.5f); playing()
        tap(0.95f); tap(0.95f)
        val far = page!!
        recreate(sc)
        val n = states.size
        waitFor("еще слова") { states.size > n + 3 }
        assertEquals("голос увел страницу после поворота", far, page)
        assertTrue("нет кнопки возврата", shown(R.id.pill))
    }

    @Test fun recreateKeepsAsleepPill() {
        PlayerService.open(ctx, threeChapters, null, false)
        waitFor("открыта") { now.uri != null }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single()
        store.put(e.copy(position = e.length / 2, slept = 0..e.length / 2, stoppedByTimer = true, pausedAt = System.currentTimeMillis() - 120_000))
        reader(Uri.parse(e.uri)) { sc ->
            waitFor("кнопка") { shown(R.id.asleep) }
            recreate(sc)
            assertTrue("кнопка пропала", shown(R.id.asleep))
            assertEquals("вход чтеца", 0, main { pv.entry })
        }
    }

    /** Открывается другая книга или она не открылась: прежней для чтеца и касаний больше нет, ее окна закрыты. */
    @Test fun oldBookHiddenWhileOtherFails() = reader {
        tap(0.95f)
        press(R.id.contents)
        main { ReaderActivity.open(a, Uri.parse("content://ru.kost.ruvoice.debugfiles/none/x.fb2")) }
        waitFor("не открылась") { shown(R.id.pickAgain) }
        assertFalse("страница прежней книги жива", main { pv.isShown }); assertFalse(shown(R.id.pill))
        assertFalse("оглавление доступно", main { v<View>(R.id.contents).isEnabled })
        assertFalse("листает спрятанную", main { a.onKeyDown(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)) })
        waitFor("окно прежней книги закрыто") { main { a.hasWindowFocus() } }
        main { a.intent = Intent(a.intent).setData(threeChapters) }
    }

    /** Не открылась новая - кнопка возвращает прошлую на ее место и молча; прошлой нет - нет и кнопки. */
    @Test fun failedBookOffersPast() {
        val gone = Uri.parse("content://ru.kost.ruvoice.debugfiles/none/x.fb2")
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(gone)).use { sc ->
            sc.onActivity { a = it }; waitFor("не открылась") { shown(R.id.pickAgain) }
            Thread.sleep(500); assertFalse("возвращаться некуда", shown(R.id.toPast))
        }
        reader {
            seek(paras(12)[0].length + 5); val at = now.offset; assertTrue("$at", at > 0); val past = now.uri   // без права на адрес книга открыта из своей копии
            main { ReaderActivity.open(a, gone) }
            waitFor("прошлая предложена") { shown(R.id.toPast) }
            assertEquals(str(R.string.reader_past, "Старый мост"), text(R.id.toPast)); assertTrue("причина сказана", text(R.id.stateText).isNotBlank())
            assertTrue(main { v<View>(R.id.toPast).height } >= 48 * a.resources.displayMetrics.density - 1)
            main { a.intent = Intent(a.intent).setData(threeChapters) }
            // sc.recreate() не годится: новый адрес он проглядел и экран считает остановленным
            val old = a; main { old.recreate() }
            waitFor("новый экран") { main { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull { it !== old } as? ReaderActivity }?.also { a = it } != null }
            waitFor("и после поворота") { shown(R.id.toPast) }
            press(R.id.toPast)
            waitFor("прошлая открыта") { now.uri == past && main { pv.isShown } && page != null }
            assertEquals("на своем месте", at, now.offset); assertFalse(shown(R.id.toPast))
            Thread.sleep(1000); assertFalse("на паузе", now.playing)
            main { a.intent = Intent(a.intent).setData(threeChapters) }   // по нему ActivityScenario узнает экран, чтобы закрыть
        }
    }

    private fun archive() = ByteArrayOutputStream().also { o -> java.util.zip.ZipOutputStream(o).use { z ->
        for ((n, b) in listOf("Том/Мост.fb2" to fb2("Старый мост", listOf(paras(3))), "Туман.fb2" to fb2("Туман", listOf(paras(4))), "x.djvu" to "AT&TFORM")) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(b.toByteArray()); z.closeEntry() }
    } }.toByteArray()

    /** Архив с несколькими книгами: список переживает поворот, строка читается целиком, выбранная открывается, второй раз - та же запись. */
    @Test fun archiveAsksWhichBook() {
        val uri = file("two.zip", archive())
        repeat(2) {
            ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(uri)).use { sc ->
                val row = withContentDescription(startsWith("Туман.fb2, FB2, "))
                fun seen() = runCatching { onView(row).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess
                sc.onActivity { a = it }
                waitFor("список") { seen() }
                sc.recreate(); sc.onActivity { a = it }
                waitFor("список после поворота") { seen() }
                onView(withText(str(R.string.book_skipped, 1))).inRoot(isDialog()).check(matches(isDisplayed()))
                assertFalse("ошибка под списком", shown(R.id.pickAgain))
                tapOn(row, isDialog())
                waitFor("страница") { page != null }
                assertEquals("Туман", doc.title)
            }
        }
        assertEquals(listOf("Туман"), store.all().map { it.title })
    }

    /** Список закрыли без выбора: экран уходит, книг в списке не прибавилось. */
    @Test fun archiveListClosedGoesBack() {
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(file("two.zip", archive()))).use { sc ->
            sc.onActivity { a = it }
            waitFor("список") { runCatching { onView(withText(R.string.book_err_many)).inRoot(isDialog()).check(matches(isDisplayed())) }.isSuccess }
            androidx.test.espresso.Espresso.pressBackUnconditionally()   // экран последний, за ним выход
            waitFor("экран закрыт") { main { a.isFinishing } }
            assertTrue(store.all().isEmpty())
        }
    }

    /** Файл обрезан: книга открыта, о порче сказано один раз. */
    @Test fun damagedToldOnce() {
        val uri = file("cut.fb2", fb2("Обрыв", listOf(paras(3))).substringBefore("</body>"))
        fun told() = runCatching { onView(withText(R.string.book_damaged)).check(matches(isDisplayed())) }.isSuccess
        reader(uri) { waitFor("сказано", 5000) { told() } }
        reader(uri) { Thread.sleep(1000); assertFalse("второй раз", told()) }
    }

    /** Анимация листания: касанием, пальцем до конца и не до конца, голосом; выключена - страница меняется сразу. */
    @Test fun turnMotion() {
        val r = ReadingPrefs(ctx); assertEquals(TurnLook.NONE, r.turnLook)
        reader {
            val first = page!!; tap(0.9f); assertFalse("выключена", main { pv.flipping }); waitFor("вторая") { page != first }; val second = page!!; tap(0.1f); assertEquals(first, page)
            r.turnMs = 400
            for (look in TurnLook.entries - TurnLook.NONE) {
                r.turnLook = look; fun still() = waitFor("$look доехала") { !main { pv.flipping } }
                tap(0.9f); assertTrue("$look касание", main { pv.flipping }); assertEquals("номер сразу новый", second, page); Thread.sleep(150); snap("turn-$look")
                still(); assertEquals(second, page)
                // обычный холст: так же лист рисуется до Android 10, где снимков нет
                if (look == TurnLook.BEND || look == TurnLook.TILT || look == TurnLook.CURL) {
                    tap(0.1f); Thread.sleep(100); val b = android.graphics.Bitmap.createBitmap(main { pv.width }, main { pv.height }, android.graphics.Bitmap.Config.ARGB_8888)
                    main { assertTrue(pv.flipping); pv.draw(android.graphics.Canvas(b)) }; java.io.File(ctx.cacheDir, "ui-shots/turn-$look-soft.png").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    still(); assertEquals(first, page); tap(0.9f); still(); assertEquals(second, page)
                }
                drag(0.3f, 0.5f, 0.9f, 0.5f); still(); assertEquals("$look назад пальцем", first, page)
                drag(0.6f, 0.5f, 0.45f, 0.5f, back = true); still(); assertEquals("$look не дотянули", first, page)
                tap(0.9f); tap(0.9f); still(); assertTrue("$look подряд", page!!.startOffset >= second.endOffset); tap(0.1f); tap(0.1f); still(); assertEquals(first, page)
                drag(0.3f, 0.5f, 0.8f, 0.5f); still(); assertEquals("$look начало книги", first, page)
            }
            // листают подряд: нажатие движения не обрывает, недотянутая страница под ним сразу на месте
            fun finger(act: Int) = main { val t = SystemClock.uptimeMillis(); MotionEvent.obtain(t, t, act, pv.width / 2f, pv.height / 2f, 0).let { pv.dispatchTouchEvent(it); it.recycle() } }
            tap(0.9f); finger(MotionEvent.ACTION_DOWN); assertTrue("встала под пальцем", main { pv.flipping }); finger(MotionEvent.ACTION_CANCEL); waitFor("доехала") { !main { pv.flipping } }; assertEquals(second, page)
            drag(0.45f, 0.5f, 0.6f, 0.5f, back = true); finger(MotionEvent.ACTION_DOWN); assertFalse("возврат не кончился", main { pv.flipping }); finger(MotionEvent.ACTION_CANCEL); assertEquals(second, page); tap(0.1f); waitFor("доехала") { !main { pv.flipping } }; assertEquals(first, page)
            r.turnVoice = false; main { pv.turn(pv.book!!.pageAt(first.endOffset), byVoice = true) }; assertFalse("голос без анимации", main { pv.flipping })
            r.turnVoice = true; main { pv.turn(first, byVoice = true) }; assertTrue("голос", main { pv.flipping }); waitFor("доехала") { !main { pv.flipping } }
        }
    }

    /** Листнули, и пока страница едет, сменился размер шрифта: заготовка соседней по прежней верстке не рисуется. */
    @Test fun fontChangedWhileTurning() {
        val r = ReadingPrefs(ctx); r.turnLook = TurnLook.SLIDE; r.turnMs = 700; r.fontSizeSp = 16f; r.pinchFont = true
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }; main { pv.pinches = { r.pinchFont } }
            for ((from, to) in listOf(0.4f to 0.2f, 0.2f to 0.4f, 0.4f to 0.2f)) { tap(0.9f); ins.waitForIdleSync(); pinch(from, to); Thread.sleep(1200); waitFor("доехала") { page != null && !main { pv.flipping } } }
        }
    }

    /** Страницу тянут и держат, а голос тем временем перешел на нее: отпустили - она остается, и экран по-прежнему идет за голосом. */
    @Test fun heldPageCatchesVoice() {
        val r = ReadingPrefs(ctx); r.turnLook = TurnLook.SLIDE
        reader {
            waitFor("сверстано") { !main { pv.book!!.estimated() } }
            val first = page!!; seek(first.endOffset - 60); waitFor("та же страница") { page == first }; press(R.id.play); playing(); assertEquals("голос уже дальше", first, page)
            val t = SystemClock.uptimeMillis(); fun finger(act: Int, x: Float) = main { MotionEvent.obtain(t, SystemClock.uptimeMillis(), act, pv.width * x, pv.height / 2f, 0).let { pv.dispatchTouchEvent(it); it.recycle() } }
            finger(MotionEvent.ACTION_DOWN, 0.6f); for (x in listOf(0.55f, 0.5f, 0.46f)) { finger(MotionEvent.ACTION_MOVE, x); Thread.sleep(30) }
            val next = page!!; assertEquals(first.endOffset, next.startOffset); waitFor("голос перешел", 30_000) { now.offset >= next.startOffset }
            Thread.sleep(200); finger(MotionEvent.ACTION_MOVE, 0.46f); finger(MotionEvent.ACTION_UP, 0.46f); waitFor("доехала") { !main { pv.flipping } }; Thread.sleep(300)
            assertTrue("ушла от голоса", now.offset in page!!.run { startOffset until endOffset }); assertNotEquals("отцеплена", R.string.reader_to_reading, main { v<View>(R.id.pill).tag }); press(R.id.play); waitFor("пауза") { !now.playing }
        }
    }

    /** Страницы еще нет: клавиши громкости меняют громкость, а не пропадают. */
    @Test fun volumeWithoutPage() {
        ActivityScenario.launch<ReaderActivity>(Intent(ctx, ReaderActivity::class.java).setData(Uri.parse("content://gone/x.fb2"))).use { sc ->
            sc.onActivity { a = it }; Thread.sleep(1500); assertNull(page)
            assertFalse(main { a.onKeyDown(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)) })
        }
    }

    /** Один текст, а после таймера сна кнопки вернулись: первое же касание двумя пальцами их прячет. */
    @Test fun twoFingersAfterSleep() {
        org.junit.Assume.assumeFalse("чтецу кнопки остаются", ru.kost.ruvoice.ScreenReaders.anyActive(ctx))
        val r = ReadingPrefs(ctx); r.twoFingers = TwoFingers.BOTH; r.textOnly = true
        PlayerService.open(ctx, threeChapters, null, false); waitFor("открыта") { now.uri != null }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single(); store.put(e.copy(position = e.length / 2, slept = e.length / 3..e.length / 2, stoppedByTimer = true, pausedAt = System.currentTimeMillis() - 120_000))
        reader(Uri.parse(e.uri)) {
            waitFor("кнопки после сна") { shown(R.id.panel) }; Thread.sleep(500)
            pinch(0.3f, 0.3f); waitFor("один текст") { !shown(R.id.panel) && !shown(R.id.header) }; assertTrue(r.textOnly)
            pinch(0.3f, 0.3f); waitFor("вернулись") { shown(R.id.panel) && shown(R.id.header) }
        }
    }

    /** Снимки двух страниц живут только пока страницу ведет палец: отпустили, сменили настройки, повернули, ушли с экрана - память видеокарты свободна. */
    @Test fun leavesDropped() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        val r = ReadingPrefs(ctx); r.turnLook = TurnLook.CURL; r.theme = ReaderTheme.BLACK; r.fontSizeSp = 40f
        fun mem() = android.os.Debug.MemoryInfo().also(android.os.Debug::getMemoryInfo).getMemoryStat("summary.graphics").toInt() / 1024
        reader { sc ->
            fun finger(act: Int, x: Float) = main { val t = SystemClock.uptimeMillis(); MotionEvent.obtain(t, t, act, pv.width * x, pv.height / 2f, 0).let { pv.dispatchTouchEvent(it); it.recycle() } }
            fun check(what: String, act: () -> Unit) {
                Thread.sleep(500); val was = mem()
                finger(MotionEvent.ACTION_DOWN, 0.8f); for (x in listOf(0.7f, 0.6f, 0.55f)) { finger(MotionEvent.ACTION_MOVE, x); Thread.sleep(50) }
                val leaves = main { pv.leaves }!!.map { it as android.graphics.RenderNode }; assertTrue("$what: снимков нет", main { leaves.all { it.hasDisplayList() } }); val held = mem()
                act(); waitFor("$what: снимки остались") { main { leaves.none { it.hasDisplayList() } && pv.leaves == null } }
                Thread.sleep(500); android.util.Log.i("PROBE", "$what: память видеокарты $was, под пальцем $held, после ${mem()} МБ")
            }
            check("отпустили") { finger(MotionEvent.ACTION_UP, 0.55f) }
            val p = page; check("ушли с экрана") { sc.moveToState(Lifecycle.State.CREATED) }
            assertEquals("недотянутая не вернулась", p, page); sc.moveToState(Lifecycle.State.RESUMED); finger(MotionEvent.ACTION_CANCEL, 0.55f)
            check("другие настройки") { r.theme = ReaderTheme.GRAY; r.fontSizeSp = 30f; recreate(sc) }
            check("повернули") { r.orientation = ScreenOrientation.LANDSCAPE; recreate(sc); waitFor("на боку") { main { pv.width > pv.height } } }
            r.orientation = ScreenOrientation.PORTRAIT
        }
    }

    /** Большой epub нарезали: скольких глав нет, сказано один раз. */
    @Test fun slicedToldOnce() {
        val b = java.io.ByteArrayOutputStream(); java.util.zip.ZipOutputStream(b).use { z ->
            fun put(n: String, s: String) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(s.toByteArray()); z.closeEntry() }
            put("META-INF/container.xml", "<container/>"); put("2.html", "<html><body><p>" + "Дождь шел весь день. ".repeat(20) + "</p></body></html>")
            put("a.opf", "<package><metadata><dc:title>Мост</dc:title></metadata><manifest>" + (1..4).joinToString("") { "<item id=\"c$it\" href=\"$it.html\"/>" } + "</manifest><spine>" + (1..4).joinToString("") { "<itemref idref=\"c$it\"/>" } + "</spine></package>")
        }
        val uri = file("cut.epub", b.toByteArray())
        fun told() = runCatching { onView(withText(ctx.getString(R.string.book_gap, 3, 4))).check(matches(isDisplayed())) }.isSuccess
        reader(uri) { waitFor("сказано", 5000) { told() } }
        reader(uri) { Thread.sleep(1000); assertFalse("второй раз", told()) }
    }

    /** Пока книга разбирается, открыли другую: разбор прерван, на экране другая, ни ошибки, ни следов первой. */
    @Test fun openingOtherCancelsFirst() {
        val big = file("big.fb2", fb2("Большая", List(60) { paras(200, seed = it) }))
        PlayerService.open(ctx, big, null, false)
        waitFor("открывается") { main { PlayerService.selfForTest?.bookUri == big } }
        Thread.sleep(150)
        assertNull("уже открыта, тест ничего не проверил", main { PlayerService.doc })
        val t = SystemClock.elapsedRealtime()
        reader { assertEquals("Старый мост", doc.title); assertFalse(shown(R.id.state)) }
        android.util.Log.i("ReaderActivityTest", "другая книга через ${SystemClock.elapsedRealtime() - t} мс")
        assertEquals(listOf("Старый мост"), store.all().map { it.title })
        assertFalse("копия прерванной", java.io.File(ctx.filesDir, "books").list().orEmpty().any { it.endsWith(".tmp") })
    }

    /** Молчащую книгу читают глазами: поверх текста ничего нет, вернулись на экран и после смерти плеера - та же страница. */
    @Test fun silentBookKeepsEyesPage() {
        lateinit var far: Page
        reader { sc ->
            repeat(3) { tap(0.95f) }
            far = page!!
            assertFalse("кнопка поверх текста", shown(R.id.pill))
            sc.moveToState(Lifecycle.State.CREATED); sc.moveToState(Lifecycle.State.RESUMED)
            Thread.sleep(500)
            assertEquals("страница ушла к голосу", far, page)
        }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        reader(Uri.parse(store.all().single().uri)) {
            waitFor("страница, где читали глазами: $page вместо $far") { page?.startOffset == far.startOffset }
            assertFalse(now.playing)
            waitFor("подпись") { said(R.id.play) == str(R.string.reader_from_page) }
            press(R.id.play); playing()
            assertTrue("не с этой страницы: ${now.offset}, $far", now.offset in far.startOffset until far.endOffset)
        }
    }

    /** Молчащая книга, страница не там, где голос: слева "К месту голоса", с этой страницы читает сама "Играть", высота страницы та же. */
    @Test fun silentAwayPlaysVisiblePage() = reader {
        val first = page!!; val h = main { pv.height }; val here = str(R.string.reader_from_page)
        assertFalse(shown(R.id.toVoice)); assertTrue(shown(R.id.back)); assertEquals(str(R.string.player_play), said(R.id.play))
        tap(0.95f)
        assertTrue(shown(R.id.toVoice)); for (id in listOf(R.id.fromPage, R.id.back, R.id.forward)) assertFalse(shown(id))
        assertEquals(here, said(R.id.play))
        assertEquals("страница переверстается", h, main { pv.height })
        val s = 48 * ctx.resources.displayMetrics.density - 1
        assertTrue(main { v<View>(R.id.toVoice).run { width >= s && height >= s } })
        press(R.id.toVoice)
        assertEquals(first, page); assertFalse(shown(R.id.toVoice)); assertFalse(now.playing); assertEquals(str(R.string.player_play), said(R.id.play))
        tap(0.95f)
        val second = page!!; val from = main { PlayerService.sentenceFrom(second.startOffset) }
        press(R.id.play); playing()
        assertEquals("не с первого предложения страницы", from, states.first { it.playing }.offset)
        assertEquals(second, page); assertEquals(str(R.string.player_pause), said(R.id.play)); assertTrue(shown(R.id.back) && shown(R.id.forward))
        waitFor("место глазами стерто") { store.all().single().view == -1 }
        waitFor("прежнее место в недавних") { store.all().single().places.any { it.offset in first.startOffset until first.endOffset } }
        press(R.id.play); waitFor("пауза") { !now.playing }
        // место голоса на экране - со слова, хотя страницу листали туда и обратно
        val stop = now.offset
        tap(0.95f); tap(0.05f)
        assertEquals(second, page); assertEquals(str(R.string.player_play), said(R.id.play))
        press(R.id.play); playing()
        assertTrue("прыгнуло к началу страницы: ${now.offset}, было $stop", now.offset >= stop)
        press(R.id.play); waitFor("пауза") { !now.playing }
        main { assertNotNull(now.back) }
        press(R.id.menu); tapOn(withText(startsWith(str(R.string.reader_back_page, 0).substringBefore("0").trim())), isPlatformPopup())
        waitFor("вернулись к прежнему месту") { now.offset in first.startOffset until first.endOffset }
    }

    /** Уснул и листал: решает страница на экране. Выбор места после сна - на странице проспанного, как и был. */
    @Test fun asleepAndTurnedPlaysPage() {
        PlayerService.open(ctx, threeChapters, null, false)
        waitFor("открыта") { now.uri != null }
        ctx.stopService(Intent(ctx, PlayerService::class.java)); waitFor("сервис") { !PlayerService.runningForTest }
        val e = store.all().single(); val stop = e.length * 2 / 3
        store.put(e.copy(position = stop, slept = e.length / 3..stop, stoppedByTimer = true, pausedAt = System.currentTimeMillis() - 120_000))
        reader(Uri.parse(e.uri)) {
            assertTrue(shown(R.id.asleep)); assertEquals(str(R.string.player_play), said(R.id.play))
            val was = page
            tap(0.95f); waitFor("следующая глава сверстана") { page != was }   // место сна у конца главы
            val p = page!!
            assertEquals(str(R.string.reader_from_page), said(R.id.play)); assertFalse(shown(R.id.asleep))
            press(R.id.toVoice); assertTrue(shown(R.id.asleep))
            tap(0.95f); waitFor("та же страница") { page == p }; Thread.sleep(500); tap(0.5f); playing()   // сразу после листания касание чтение не запускает
            assertTrue("не с этой страницы: ${now.offset}, $p", now.offset in p.startOffset until p.endOffset)
        }
    }

    /** Кнопка гарнитуры и шторки на экран не смотрит: место голоса, хотя листали дальше. */
    @Test fun headsetPlaysFromVoice() = reader {
        val first = page!!
        repeat(2) { tap(0.95f) }
        val link = main { PlayerLink(ctx).also { l -> l.run { it.play() } } }
        try { playing(); assertTrue("${now.offset}", now.offset in first.startOffset until first.endOffset) } finally { main { link.release() } }
    }

    /** Звук не давали, полистали и попросили снова: пока читать не начали, прежняя причина новой не считается. */
    @Test fun oldTroubleNotRepeatedByPlayFromPage() = reader {
        PlayerService.testFocus = { false }
        try { press(R.id.play); waitFor("причина") { shown(R.id.trouble) } } finally { PlayerService.testFocus = null }
        tap(0.95f)
        var again = false
        main { v<View>(R.id.trouble).run { addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (isShown) again = true } } }
        press(R.id.play); playing()
        assertFalse("сказали о прежнем отказе", again)
    }

    /** Темп вернули к исходному и сразу закрыли лист: применяется последнее выбранное, а не промежуточное. */
    @Test fun tempoReturnedBeforeCloseIsKept() = reader {
        press(R.id.tempo)
        onView(withId(R.id.faster)).inRoot(isDialog()).check { view, _ -> view.performClick() }
        waitFor("темп") { now.tempo == 1.05f }
        onView(withId(R.id.slower)).inRoot(isDialog()).check { view, _ -> view.performClick(); a.closeWindows() }
        waitFor("прежний темп") { now.tempo == 1f }
    }

    /** "готовлю речь" - только если ждем дольше 2 с: раньше чтец говорил бы это после каждого нажатия. */
    @Test fun preparingSaidOnlyAfterWait() = reader {
        press(R.id.play)
        val t = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t < 1500) {
            assertNull(main { ViewCompat.getStateDescription(v(R.id.play)) }); Thread.sleep(30)
        }
        playing()
        waitFor("звук") { main { ViewCompat.getStateDescription(v(R.id.play)) } == null }
    }

    private companion object {
        /** Перейти, как это сделал бы экран: команда через его же контроллер недоступна тесту. */
        fun seek(ctx: android.content.Context, offset: Int) = PlayerService.store(ctx).all().first().let { PlayerService.open(ctx, Uri.parse(it.uri), offset, false) }
    }
}
